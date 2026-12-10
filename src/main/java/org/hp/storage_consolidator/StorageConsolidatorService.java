package org.hp.storage_consolidator;

import com.tom.storagemod.block.AbstractStorageTerminalBlock;
import com.tom.storagemod.block.InventoryProxyBlock;
import com.tom.storagemod.gui.StorageTerminalMenu;
import com.tom.storagemod.tile.InventoryProxyBlockEntity;
import com.tom.storagemod.tile.StorageTerminalBlockEntity;
import com.tom.storagemod.util.FilteredInventoryHandler;
import com.tom.storagemod.util.IProxy;
import com.tom.storagemod.util.MultiItemHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.WorldlyContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.wrapper.InvWrapper;
import net.minecraftforge.items.wrapper.SidedInvWrapper;
import org.hp.storage_consolidator.access.SophisticatedInventoryAccess;
import org.hp.storage_consolidator.access.TomStorageMultiItemHandlerAccess;
import org.hp.storage_consolidator.access.TomStorageSourceLocation;
import org.hp.storage_consolidator.access.TomStorageTerminalAccess;
import org.hp.storage_consolidator.compat.ConsolidationScope;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 在服务端执行 Tom's Storage 1.20.1 的物理槽位堆叠合并与高容量聚合整理。
 */
public final class StorageConsolidatorService {
    private static final int STANDARD_STACK_LIMIT = 64;
    private static final int MAX_CHUNKS_PER_STEP = 16;
    private static final int SCAN_BATCH_SIZE = 32;
    private static final ItemStack PROBE_STACK_64 = new ItemStack(Items.STONE, 1);

    // 按处理器类缓存反射字段，避免热路径重复查找内部包装成员。
    private static final Map<Class<?>, Optional<Field>> UNWRAP_FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Field SIDED_INV_FIELD = findField(SidedInvWrapper.class, "inv");
    private static final Field SIDED_SIDE_FIELD = findField(SidedInvWrapper.class, "side");
    private static final Field FILTERED_PARENT_FIELD = findField(FilteredInventoryHandler.class, "parent");

    private static ConsolidationJob activeJob;

    private StorageConsolidatorService() {
    }

    /**
     * 验证当前终端并提交分帧整理任务。
     */
    public static void consolidate(ServerPlayer player) {
        Storage_consolidator.LOGGER.debug("Storage consolidation request: player={}, menu={}",
                player.getGameProfile().getName(), player.containerMenu.getClass().getName());
        if (!(player.containerMenu instanceof StorageTerminalMenu menu)) {
            Storage_consolidator.LOGGER.debug("Storage consolidation request rejected: reason=not_terminal_menu");
            return;
        }

        StorageTerminalBlockEntity terminal = menu.getTerminal();
        if (terminal == null || !(terminal instanceof TomStorageTerminalAccess access)) {
            player.displayClientMessage(Component.translatable("message.storage_consolidator.unavailable"), true);
            return;
        }
        if (!(terminal.getLevel() instanceof ServerLevel level)) {
            return;
        }
        if (!terminal.canInteractWith(player)) {
            Storage_consolidator.LOGGER.debug("Storage consolidation request rejected: reason=cannot_interact");
            return;
        }

        IItemHandler network = access.storageConsolidator$getItemHandler();
        if (network == null || network.getSlots() <= 0) {
            player.displayClientMessage(Component.translatable("message.storage_consolidator.no_network"), true);
            return;
        }

        // 全服务器同时仅执行一个整理任务，避免多玩家并发叠加每 tick 预算。
        if (activeJob != null) {
            Storage_consolidator.LOGGER.debug("Storage consolidation request rejected: reason=busy, stage={}, ticks={}, moved={}",
                    activeJob.stage, activeJob.ticks, activeJob.moved);
            player.displayClientMessage(Component.translatable("message.storage_consolidator.busy"), true);
            return;
        }

        activeJob = new ConsolidationJob(player, terminal, level, network);
        Storage_consolidator.LOGGER.info(
                "Storage consolidation started: player={}, terminal={}, baseBudgetMs={}, adaptive={}, adaptiveCapMs={}",
                player.getGameProfile().getName(), terminal.getBlockPos(),
                Config.maxTickBudgetMs, Config.adaptiveTickBudget, Config.adaptiveMaxTickBudgetMs);
        player.displayClientMessage(Component.translatable("message.storage_consolidator.started"), true);
    }

    /**
     * 在服务端 tick 末尾按自适应时间预算推进整理，界面关闭不会取消已提交任务。
     */
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        ConsolidationJob job = activeJob;
        if (job == null) {
            return;
        }
        long start = System.nanoTime();
        try {
            TomStorageTerminalAccess access = (TomStorageTerminalAccess) (Object) job.terminal;
            if (event.getServer().getPlayerList().getPlayer(job.player.getUUID()) != job.player
                    || !job.level.isLoaded(job.terminal.getBlockPos())
                    || job.terminal.isRemoved()
                    || (job.ticks % 20 == 0 && access.storageConsolidator$getItemHandler() != job.root)) {
                if (job.moved > 0 && job.level.isLoaded(job.terminal.getBlockPos()) && !job.terminal.isRemoved()) {
                    access.storageConsolidator$markDirty();
                }
                job.player.displayClientMessage(Component.translatable("message.storage_consolidator.cancelled"), true);
                activeJob = null;
                Storage_consolidator.LOGGER.info(
                        "Storage consolidation cancelled by validation: player={}, terminal={}, stage={}, ticks={}, moved={}",
                        job.player.getGameProfile().getName(), job.terminal.getBlockPos(), job.stage, job.ticks, job.moved);
                return;
            }

            int tickBudgetMs = resolveTickBudgetMs(event.getServer());
            TickBudget budget = new TickBudget(start, tickBudgetMs);
            boolean finished;
            try (ConsolidationScope ignored = new ConsolidationScope()) {
                finished = job.process(budget);
            }

            long elapsed = System.nanoTime() - start;
            job.ticks++;
            job.maxTickNanos = Math.max(job.maxTickNanos, elapsed);
            Storage_consolidator.LOGGER.debug(
                    "Storage consolidation tick: stage={}, budgetMs={}, ops={}, transfers={}, elapsedUs={}, finished={}",
                    job.stage, tickBudgetMs, budget.ops, budget.transfers, elapsed / 1000L, finished);

            if (finished) {
                if (job.moved > 0) {
                    access.storageConsolidator$markDirty();
                    Storage_consolidator.LOGGER.debug(
                            "Marked terminal dirty for immediate rescan/sync: terminal={}, moved={}",
                            job.terminal.getBlockPos(), job.moved);
                }
                Storage_consolidator.LOGGER.info(
                        "Storage consolidation finished: moved={}, sources={}, slots={}, groups={}, failedHandlers={}, ticks={}, elapsedMs={}, maxTickUs={}",
                        job.moved, job.sources.size(), job.scannedSlots, job.groups.size(), job.failedHandlers.size(),
                        job.ticks, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - job.started),
                        TimeUnit.NANOSECONDS.toMicros(job.maxTickNanos));
                job.player.displayClientMessage(Component.translatable("message.storage_consolidator.completed", job.moved), true);
                activeJob = null;
            }
        } catch (RuntimeException exception) {
            activeJob = null;
            Storage_consolidator.LOGGER.error("Storage consolidation cancelled after unexpected failure", exception);
            job.player.displayClientMessage(Component.translatable("message.storage_consolidator.cancelled"), true);
        }
    }

    /**
     * 服务端停止时释放任务持有的世界和玩家引用。
     */
    public static void onServerStopped(ServerStoppedEvent event) {
        if (activeJob != null) {
            Storage_consolidator.LOGGER.info("Storage consolidation released on server stop: ticks={}, moved={}",
                    activeJob.ticks, activeJob.moved);
        }
        activeJob = null;
    }

    /**
     * 结合服务端近期平均刻耗时计算本 tick 可用的整理时间预算，空闲提速、重载护服。
     */
    private static int resolveTickBudgetMs(MinecraftServer server) {
        int base = Math.max(1, Config.maxTickBudgetMs);
        if (!Config.adaptiveTickBudget || server == null) {
            return base;
        }
        int cap = Math.max(base, Config.adaptiveMaxTickBudgetMs);
        float avgTickMs = server.getAverageTickTime();
        if (avgTickMs <= 0.0f) {
            return base;
        }
        if (avgTickMs >= 36.0f) {
            return Math.max(1, Math.min(base, 2));
        }
        if (avgTickMs >= 28.0f) {
            return base;
        }
        int headroomBudget = Math.round(34.0f - avgTickMs);
        return Math.max(base, Math.min(cap, headroomBudget));
    }

    /**
     * 按毫秒控制每次服务端 tick 的整理耗时，并分批检查系统时钟以减少开销。
     */
    private static final class TickBudget {
        private static final int CHECK_MASK = 15;

        private final long deadline;
        private int ops;
        private int transfers;
        private boolean exhausted;

        private TickBudget(long start, int budgetMs) {
            this.deadline = start + TimeUnit.MILLISECONDS.toNanos(Math.max(1, budgetMs));
        }

        private boolean available() {
            if (exhausted) {
                return false;
            }
            if ((ops++ & CHECK_MASK) == 0 && System.nanoTime() >= deadline) {
                exhausted = true;
                return false;
            }
            return true;
        }

        private boolean checkNow() {
            if (exhausted || System.nanoTime() >= deadline) {
                exhausted = true;
                return false;
            }
            return true;
        }
    }

    /**
     * 预计算每个库存来源的解包结果、物理容器身份、常规容器标记及每 tick 存活/销毁升级缓存。
     */
    private static final class InventorySource {
        private final IItemHandler handler;
        private final IItemHandler unwrapped;
        private final SophisticatedInventoryAccess sophisticatedAccess;
        private final TomStorageSourceLocation location;
        private final BlockEntity expectedEntity;
        private final Object physicalOwner;
        private final int[] sidedSlots;
        private final boolean directVanillaStandard;
        private final boolean mayHaveHighCapacityEmpty;
        private final boolean needsVoidReflection;

        private int verifiedLiveTick = -1;
        private boolean liveCached = true;
        private int voidCheckedTick = -1;
        private boolean voidCached;

        private InventorySource(
                IItemHandler handler,
                IItemHandler unwrapped,
                TomStorageSourceLocation location,
                BlockEntity expectedEntity,
                Object physicalOwner,
                int[] sidedSlots,
                boolean directVanillaStandard,
                boolean mayHaveHighCapacityEmpty,
                boolean needsVoidReflection
        ) {
            this.handler = handler;
            this.unwrapped = unwrapped;
            this.sophisticatedAccess = unwrapped instanceof SophisticatedInventoryAccess access ? access : null;
            this.location = location;
            this.expectedEntity = expectedEntity;
            this.physicalOwner = physicalOwner;
            this.sidedSlots = sidedSlots;
            this.directVanillaStandard = directVanillaStandard;
            this.mayHaveHighCapacityEmpty = mayHaveHighCapacityEmpty;
            this.needsVoidReflection = needsVoidReflection;
        }

        private int physicalIndex(int slotIndex) {
            if (sidedSlots != null) {
                return (slotIndex >= 0 && slotIndex < sidedSlots.length) ? sidedSlots[slotIndex] : -1;
            }
            return slotIndex;
        }

        private boolean canSort(int slotIndex) {
            if (sophisticatedAccess == null) {
                return true;
            }
            try {
                return sophisticatedAccess.storageConsolidator$canSort(slotIndex);
            } catch (RuntimeException exception) {
                return false;
            }
        }
    }

    /**
     * 可分帧推进的整理任务：网络展开 -> 批量槽位扫描 -> 同组双指针合并 -> 只出槽补扫 -> 高容量空槽聚合。
     */
    private static final class ConsolidationJob {
        private static final int STAGE_COLLECT_SOURCES = 0;
        private static final int STAGE_SCAN_SLOTS = 1;
        private static final int STAGE_MERGE_GROUPS = 2;

        private final ServerPlayer player;
        private final StorageTerminalBlockEntity terminal;
        private final ServerLevel level;
        private final IItemHandler root;
        private final long started = System.nanoTime();
        private long maxTickNanos;
        private int ticks;
        private long moved;
        private int scannedSlots;
        private int slotOrder;

        private final Deque<Iterator<PendingHandler>> pending = new ArrayDeque<>();
        private final Set<IItemHandler> seenHandlers = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Object, BitSet> seenPhysicalSlots = new IdentityHashMap<>();
        private final Set<IItemHandler> failedHandlers = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<InventorySource> sources = new ArrayList<>();

        private final Map<ItemKey, ItemGroup> groupMap = new HashMap<>();
        private final ItemLookupKey lookupKey = new ItemLookupKey();
        private final List<ItemGroup> groups = new ArrayList<>();
        private final List<EmptySlotEntry> highCapacityEmptySlots = new ArrayList<>();

        private int stage = STAGE_COLLECT_SOURCES;
        private int sourceScan;
        private int slotScan;
        private int groupIndex;

        // 当前物品组的合并游标状态。
        private boolean groupPrepared;
        private int left;
        private int right;
        private final List<GroupSlot> extractOnlySources = new ArrayList<>();
        private boolean inExtractOnlyPhase;
        private int extractOnlySourceIndex;
        private int extractOnlyTargetIndex;
        private boolean inEmptyPhase;
        private int emptyCursor;
        private EmptySlotEntry activeEmptyEntry;
        private int activeEmptyLimit;
        private int emptySourceIndex;
        private boolean emptyTargetHasItems;

        private ConsolidationJob(ServerPlayer player, StorageTerminalBlockEntity terminal,
                                 ServerLevel level, IItemHandler root) {
            this.player = player;
            this.terminal = terminal;
            this.level = level;
            this.root = root;
            TomStorageSourceLocation rootLocation = root instanceof MultiItemHandler
                    ? null
                    : resolveTerminalTargetLocation(terminal, level);
            this.pending.push(List.of(new PendingHandler(root, rootLocation)).iterator());
        }

        private boolean process(TickBudget budget) {
            while (budget.available()) {
                if (stage == STAGE_COLLECT_SOURCES) {
                    stepCollectSources();
                } else if (stage == STAGE_SCAN_SLOTS) {
                    stepScanSlots(budget);
                } else if (stage == STAGE_MERGE_GROUPS) {
                    if (stepMergeGroups(budget)) {
                        return true;
                    }
                } else {
                    return true;
                }
            }
            return false;
        }

        /**
         * 第一阶段：展开 Tom's Storage 1.20.1 的 MultiItemHandler 树，预计算来源元信息并应用配置屏蔽规则。
         */
        private void stepCollectSources() {
            if (pending.isEmpty()) {
                stage = STAGE_SCAN_SLOTS;
                return;
            }
            Iterator<PendingHandler> iterator = pending.peek();
            if (!iterator.hasNext()) {
                pending.pop();
                return;
            }
            PendingHandler entry = iterator.next();
            IItemHandler handler = entry.handler();
            if (handler == null || !seenHandlers.add(handler)) {
                return;
            }

            if (handler instanceof MultiItemHandler multi) {
                TomStorageMultiItemHandlerAccess locationAccess = multi instanceof TomStorageMultiItemHandlerAccess access
                        ? access
                        : null;
                List<PendingHandler> snapshot = new ArrayList<>();
                for (LazyOptional<IItemHandler> optional : multi.getHandlers()) {
                    if (optional != null && optional.isPresent()) {
                        optional.ifPresent(child -> {
                            TomStorageSourceLocation childLocation = locationAccess != null
                                    ? locationAccess.storageConsolidator$getLocation(child)
                                    : null;
                            snapshot.add(new PendingHandler(child, childLocation));
                        });
                    }
                }
                pending.push(snapshot.iterator());
                return;
            }

            // 代理若直接包裹 MultiItemHandler，则继续展开其内部网络节点。
            if (handler instanceof IProxy proxy) {
                IItemHandler delegated = null;
                try {
                    delegated = proxy.get();
                } catch (RuntimeException ignored) {
                }
                if (delegated instanceof MultiItemHandler) {
                    pending.push(List.of(new PendingHandler(delegated, null)).iterator());
                    return;
                }
            }

            int slots;
            try {
                slots = handler.getSlots();
            } catch (RuntimeException exception) {
                Storage_consolidator.LOGGER.debug("Skipped inventory handler that threw on getSlots: {}",
                        handler.getClass().getName(), exception);
                return;
            }
            if (slots <= 0) {
                return;
            }

            IItemHandler inspected;
            try {
                inspected = unwrapForInspection(handler);
            } catch (RuntimeException exception) {
                return;
            }
            TomStorageSourceLocation location = entry.location();
            BlockEntity blockEntity = null;
            if (location == null) {
                blockEntity = findBlockEntity(inspected);
                if (blockEntity != null && blockEntity.getLevel() != null) {
                    location = new TomStorageSourceLocation(blockEntity.getLevel(), blockEntity.getBlockPos().immutable());
                }
            }

            if (location == null) {
                if (Config.skipUnknownSources) {
                    Storage_consolidator.LOGGER.debug(
                            "Skipped unknown consolidation source (skipUnknownSources=true): handler={}",
                            handler.getClass().getName());
                    return;
                }
                if (isBlockedByHandlerClass(handler, inspected)) {
                    return;
                }
            } else {
                Level sourceLevel = location.level();
                BlockPos position = location.pos();
                if (!sourceLevel.isLoaded(position)) {
                    return;
                }
                if (blockEntity == null) {
                    blockEntity = sourceLevel.getBlockEntity(position);
                }
                if (blockEntity != null && blockEntity.isRemoved()) {
                    return;
                }
                ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(sourceLevel.getBlockState(position).getBlock());
                if (blockId != null && Config.blockedSourceModIds.contains(blockId.getNamespace())) {
                    Storage_consolidator.LOGGER.debug(
                            "Skipped blocked consolidation source: blockId={}, pos={}",
                            blockId, position);
                    return;
                }
            }

            InventorySource source = buildSource(handler, inspected, location, blockEntity);
            if (source == null) {
                return;
            }
            sources.add(source);
            Storage_consolidator.LOGGER.debug("Discovered consolidation source: index={}, pos={}, handler={}, slots={}, directVanilla={}",
                    sources.size() - 1, location != null ? location.pos() : null, handler.getClass().getName(), slots, source.directVanillaStandard);
        }

        private InventorySource buildSource(
                IItemHandler handler,
                IItemHandler unwrapped,
                TomStorageSourceLocation location,
                BlockEntity blockEntity
        ) {
            Object physicalOwner;
            int[] sidedSlots = null;
            boolean directVanillaStandard = false;
            if (unwrapped instanceof SidedInvWrapper) {
                WorldlyContainer container = readSidedContainer(unwrapped);
                Direction side = readSidedDirection(unwrapped);
                if (container != null && side != null) {
                    physicalOwner = container;
                    try {
                        sidedSlots = container.getSlotsForFace(side);
                    } catch (RuntimeException exception) {
                        return null;
                    }
                } else {
                    physicalOwner = unwrapped;
                }
            } else if (unwrapped instanceof InvWrapper wrapper) {
                Container inv = wrapper.getInv();
                physicalOwner = inv;
                directVanillaStandard = (handler == unwrapped) && isStandardVanillaContainer(inv, blockEntity);
            } else {
                physicalOwner = unwrapped;
            }

            boolean mayHaveHighCapacityEmpty = !directVanillaStandard && !isStandardVanillaBlockEntity(blockEntity);
            boolean needsVoidReflection = !(unwrapped instanceof SophisticatedInventoryAccess)
                    && isSophisticatedInventoryClass(unwrapped.getClass());

            return new InventorySource(
                    handler,
                    unwrapped,
                    location,
                    blockEntity,
                    physicalOwner,
                    sidedSlots,
                    directVanillaStandard,
                    mayHaveHighCapacityEmpty,
                    needsVoidReflection
            );
        }

        /**
         * 第二阶段：按容器批量扫描槽位，BitSet 零分配去重，并跳过标准容器的空槽。
         */
        private void stepScanSlots(TickBudget budget) {
            if (sourceScan >= sources.size()) {
                highCapacityEmptySlots.sort(Comparator.comparingInt(EmptySlotEntry::probeLimit).reversed()
                        .thenComparingInt(entry -> entry.slot().order()));
                stage = STAGE_MERGE_GROUPS;
                return;
            }

            InventorySource source = sources.get(sourceScan);
            if (!isSourceLive(source) || failedHandlers.contains(source.handler)) {
                sourceScan++;
                slotScan = 0;
                return;
            }

            int totalSlots;
            try {
                totalSlots = source.handler.getSlots();
            } catch (RuntimeException exception) {
                failedHandlers.add(source.handler);
                sourceScan++;
                slotScan = 0;
                return;
            }
            if (slotScan >= totalSlots) {
                sourceScan++;
                slotScan = 0;
                return;
            }

            BitSet seenBits = seenPhysicalSlots.computeIfAbsent(source.physicalOwner, key -> new BitSet(totalSlots));
            boolean checkHighCapEmpty = source.mayHaveHighCapacityEmpty && !hasVoidUpgrade(source);
            int batchEnd = Math.min(totalSlots, slotScan + SCAN_BATCH_SIZE);

            while (slotScan < batchEnd) {
                int index = slotScan++;
                scannedSlots++;

                int physicalIndex = source.physicalIndex(index);
                if (physicalIndex < 0 || seenBits.get(physicalIndex)) {
                    continue;
                }
                seenBits.set(physicalIndex);

                if (!source.canSort(index)) {
                    continue;
                }

                ItemStack raw;
                try {
                    raw = source.handler.getStackInSlot(index);
                } catch (RuntimeException exception) {
                    markHandlerFailed(source.handler, "Slot read failed during scan", exception);
                    sourceScan++;
                    slotScan = 0;
                    return;
                }

                if (raw == null || raw.isEmpty()) {
                    if (checkHighCapEmpty) {
                        int probeLimit = probeEmptyCapacity(source, index);
                        if (probeLimit > STANDARD_STACK_LIMIT) {
                            SlotRef emptySlot = new SlotRef(source, index, physicalIndex, slotOrder++);
                            highCapacityEmptySlots.add(new EmptySlotEntry(emptySlot, probeLimit));
                        }
                    }
                    continue;
                }

                int limit = effectiveStackLimit(source, index, raw);
                if (limit <= 0) {
                    continue;
                }

                SlotRef slot = new SlotRef(source, index, physicalIndex, slotOrder++);
                lookupKey.bind(raw);
                ItemGroup group = groupMap.get(lookupKey);
                if (group == null) {
                    ItemKey key = new ItemKey(raw);
                    group = new ItemGroup(key.template);
                    groupMap.put(key, group);
                    groups.add(group);
                }
                group.slots.add(new GroupSlot(slot, raw.getCount(), limit));
                if (limit > group.maxSlotLimit) {
                    group.maxSlotLimit = limit;
                }
            }

            if (slotScan >= totalSlots) {
                sourceScan++;
                slotScan = 0;
            }
            budget.ops += SCAN_BATCH_SIZE;
            budget.checkNow();
        }

        /**
         * 第三阶段：逐组执行“尾到头双指针合并”、“只出槽补扫”和“高容量空槽聚合”。
         */
        private boolean stepMergeGroups(TickBudget budget) {
            if (groupIndex >= groups.size()) {
                return true;
            }

            ItemGroup group = groups.get(groupIndex);
            if (!groupPrepared) {
                if (group.slots.size() <= 1
                        || (group.template.getMaxStackSize() <= 1 && group.maxSlotLimit <= 1 && highCapacityEmptySlots.isEmpty())) {
                    advanceGroup();
                    return false;
                }
                // 目标优先级：容量大 > 已有数量多 > 扫描序号靠前。
                group.slots.sort(Comparator.comparingInt(GroupSlot::limit).reversed()
                        .thenComparing(Comparator.comparingInt(GroupSlot::initialCount).reversed())
                        .thenComparingInt(entry -> entry.slot().order()));
                left = 0;
                right = group.slots.size() - 1;
                extractOnlySources.clear();
                inExtractOnlyPhase = false;
                extractOnlySourceIndex = -1;
                extractOnlyTargetIndex = 0;
                inEmptyPhase = false;
                emptyCursor = 0;
                activeEmptyEntry = null;
                activeEmptyLimit = 0;
                emptySourceIndex = -1;
                emptyTargetHasItems = false;
                groupPrepared = true;
                return false;
            }

            if (!inExtractOnlyPhase && !inEmptyPhase) {
                stepPairwiseMerge(group, budget);
            } else if (inExtractOnlyPhase) {
                stepExtractOnlyMerge(group, budget);
            } else {
                stepHighCapacityEmptyMerge(group, budget);
            }
            return false;
        }

        /**
         * 阶段 2A：同组槽位尾到头双指针合并，严格幂等。
         */
        private void stepPairwiseMerge(ItemGroup group, TickBudget budget) {
            if (left >= right) {
                if (!extractOnlySources.isEmpty()) {
                    inExtractOnlyPhase = true;
                    extractOnlySourceIndex = extractOnlySources.size() - 1;
                    extractOnlyTargetIndex = left;
                } else {
                    enterEmptyOrAdvanceGroup();
                }
                return;
            }

            GroupSlot targetEntry = group.slots.get(left);
            GroupSlot sourceEntry = group.slots.get(right);

            if (failedHandlers.contains(sourceEntry.slot().handler())) {
                right--;
                return;
            }
            ItemStack sourceStack = readRawStack(sourceEntry.slot());
            if (sourceStack.isEmpty() || !ItemStack.isSameItemSameTags(sourceStack, group.template)) {
                right--;
                return;
            }

            if (failedHandlers.contains(targetEntry.slot().handler())) {
                left++;
                return;
            }
            ItemStack targetStack = readRawStack(targetEntry.slot());
            int targetLimit = effectiveStackLimit(targetEntry.slot().source(), targetEntry.slot().index(), group.template);
            if (targetStack.isEmpty()
                    || !ItemStack.isSameItemSameTags(targetStack, group.template)
                    || targetLimit <= 0
                    || targetStack.getCount() >= targetLimit) {
                left++;
                return;
            }
            if (hasVoidUpgrade(targetEntry.slot().source())) {
                extractOnlySources.add(targetEntry);
                left++;
                return;
            }

            TransferResult result = transferStep(
                    sourceEntry.slot(), targetEntry.slot(), sourceStack, targetStack, group.template, targetLimit, budget);
            moved += result.movedCount();
            if (result.targetFullOrRejected()) {
                if (result.movedCount() == 0 && !failedHandlers.contains(targetEntry.slot().handler())) {
                    ItemStack afterTarget = readRawStack(targetEntry.slot());
                    if (!afterTarget.isEmpty()
                            && ItemStack.isSameItemSameTags(afterTarget, group.template)
                            && afterTarget.getCount() < targetLimit) {
                        extractOnlySources.add(targetEntry);
                    }
                }
                left++;
            }
            if (result.sourceExhausted() || result.sourceRejected()) {
                right--;
            }
        }

        /**
         * 阶段 2A-补：将被左指针因拒收跳过的“只出不进”未满槽位，尝试合并到残留的可写入未满槽位。
         */
        private void stepExtractOnlyMerge(ItemGroup group, TickBudget budget) {
            if (extractOnlySourceIndex < 0 || extractOnlyTargetIndex >= group.slots.size()) {
                inExtractOnlyPhase = false;
                enterEmptyOrAdvanceGroup();
                return;
            }

            GroupSlot sourceEntry = extractOnlySources.get(extractOnlySourceIndex);
            GroupSlot targetEntry = group.slots.get(extractOnlyTargetIndex);

            if (failedHandlers.contains(sourceEntry.slot().handler())) {
                extractOnlySourceIndex--;
                return;
            }
            ItemStack sourceStack = readRawStack(sourceEntry.slot());
            if (sourceStack.isEmpty()
                    || !ItemStack.isSameItemSameTags(sourceStack, group.template)
                    || sourceStack.getCount() >= sourceEntry.limit()) {
                extractOnlySourceIndex--;
                return;
            }

            if (failedHandlers.contains(targetEntry.slot().handler())
                    || hasVoidUpgrade(targetEntry.slot().source())
                    || sourceEntry.slot().samePhysicalSlot(targetEntry.slot())) {
                extractOnlyTargetIndex++;
                return;
            }
            ItemStack targetStack = readRawStack(targetEntry.slot());
            int targetLimit = effectiveStackLimit(targetEntry.slot().source(), targetEntry.slot().index(), group.template);
            if (targetStack.isEmpty()
                    || !ItemStack.isSameItemSameTags(targetStack, group.template)
                    || targetLimit <= 0
                    || targetStack.getCount() >= targetLimit) {
                extractOnlyTargetIndex++;
                return;
            }

            TransferResult result = transferStep(
                    sourceEntry.slot(), targetEntry.slot(), sourceStack, targetStack, group.template, targetLimit, budget);
            moved += result.movedCount();
            if (result.targetFullOrRejected()) {
                extractOnlyTargetIndex++;
            }
            if (result.sourceExhausted() || result.sourceRejected()) {
                extractOnlySourceIndex--;
            }
        }

        private void enterEmptyOrAdvanceGroup() {
            if (!highCapacityEmptySlots.isEmpty()) {
                inEmptyPhase = true;
                emptyCursor = 0;
                activeEmptyEntry = null;
            } else {
                advanceGroup();
            }
        }

        /**
         * 阶段 2B：仅当高容量空槽能聚合至少 2 个更低容量且可抽取的槽位时才启用。
         */
        private void stepHighCapacityEmptyMerge(ItemGroup group, TickBudget budget) {
            if (activeEmptyEntry == null) {
                if (emptyCursor >= highCapacityEmptySlots.size()) {
                    advanceGroup();
                    return;
                }

                EmptySlotEntry candidate = highCapacityEmptySlots.get(emptyCursor++);
                if (group.template.getMaxStackSize() <= STANDARD_STACK_LIMIT
                        && group.slots.size() >= 2
                        && candidate.probeLimit() <= group.slots.get(group.slots.size() - 2).limit()) {
                    advanceGroup();
                    return;
                }
                SlotRef candidateSlot = candidate.slot();
                if (candidate.used || failedHandlers.contains(candidateSlot.handler())
                        || !isSourceLive(candidateSlot.source()) || !candidateSlot.source().canSort(candidateSlot.index())) {
                    return;
                }
                if (!readRawStack(candidateSlot).isEmpty()) {
                    candidate.used = true;
                    return;
                }
                if (hasVoidUpgrade(candidateSlot.source())
                        || !isValidTarget(candidateSlot, group.template)) {
                    return;
                }

                int emptyLimit = effectiveStackLimit(candidateSlot.source(), candidateSlot.index(), group.template);
                if (emptyLimit <= group.template.getMaxStackSize()) {
                    return;
                }

                if (countEligibleLowerCapacitySources(group, emptyLimit) < 2) {
                    return;
                }

                if (previewInsert(candidateSlot, group.template, 1) <= 0) {
                    return;
                }

                activeEmptyEntry = candidate;
                activeEmptyLimit = emptyLimit;
                emptySourceIndex = group.slots.size() - 1;
                emptyTargetHasItems = false;
                return;
            }

            if (emptySourceIndex < 0) {
                advanceGroup();
                return;
            }

            GroupSlot sourceEntry = group.slots.get(emptySourceIndex);
            if (sourceEntry.limit() >= activeEmptyLimit) {
                activeEmptyEntry = null;
                return;
            }

            if (!emptyTargetHasItems && countEligibleLowerCapacitySources(group, activeEmptyLimit) < 2) {
                activeEmptyEntry = null;
                return;
            }

            if (failedHandlers.contains(sourceEntry.slot().handler())) {
                emptySourceIndex--;
                return;
            }
            ItemStack sourceStack = readRawStack(sourceEntry.slot());
            if (sourceStack.isEmpty() || !ItemStack.isSameItemSameTags(sourceStack, group.template)) {
                emptySourceIndex--;
                return;
            }

            SlotRef activeEmptySlot = activeEmptyEntry.slot();
            if (failedHandlers.contains(activeEmptySlot.handler())
                    || hasVoidUpgrade(activeEmptySlot.source())) {
                activeEmptyEntry = null;
                return;
            }

            ItemStack targetStack = readRawStack(activeEmptySlot);
            if (!targetStack.isEmpty() && !ItemStack.isSameItemSameTags(targetStack, group.template)) {
                activeEmptyEntry.used = true;
                activeEmptyEntry = null;
                return;
            }
            if (targetStack.getCount() >= activeEmptyLimit) {
                activeEmptyEntry.used = true;
                activeEmptyEntry = null;
                return;
            }

            TransferResult result = transferStep(
                    sourceEntry.slot(), activeEmptySlot, sourceStack, targetStack, group.template, activeEmptyLimit, budget);
            if (result.movedCount() > 0) {
                moved += result.movedCount();
                activeEmptyEntry.used = true;
                emptyTargetHasItems = true;
            }
            if (result.sourceExhausted() || result.sourceRejected()) {
                emptySourceIndex--;
            }
            if (result.targetFullOrRejected()) {
                activeEmptyEntry = null;
            }
        }

        private int countEligibleLowerCapacitySources(ItemGroup group, int targetEmptyLimit) {
            int count = 0;
            for (int i = group.slots.size() - 1; i >= 0; i--) {
                GroupSlot entry = group.slots.get(i);
                if (entry.limit() >= targetEmptyLimit) {
                    break;
                }
                if (failedHandlers.contains(entry.slot().handler())) {
                    continue;
                }
                ItemStack stack = readRawStack(entry.slot());
                if (stack.isEmpty() || !ItemStack.isSameItemSameTags(stack, group.template)) {
                    continue;
                }
                if (!entry.slot().source().directVanillaStandard && !canExtractSample(entry.slot(), group.template)) {
                    continue;
                }
                if (++count >= 2) {
                    return count;
                }
            }
            return count;
        }

        private boolean canExtractSample(SlotRef slot, ItemStack template) {
            try {
                ItemStack preview = slot.handler().extractItem(slot.index(), 1, true);
                return !preview.isEmpty() && ItemStack.isSameItemSameTags(preview, template);
            } catch (RuntimeException exception) {
                markHandlerFailed(slot.handler(), "Simulated sample extract failed", exception);
                return false;
            }
        }

        private void advanceGroup() {
            groupIndex++;
            groupPrepared = false;
            activeEmptyEntry = null;
        }

        /**
         * 分批搬运物品并在异常或部分拒收时优先退回原槽位、放不下时退回玩家背包；标准原版容器跳过冗余模拟。
         */
        private TransferResult transferStep(
                SlotRef source,
                SlotRef target,
                ItemStack initialSourceStack,
                ItemStack initialTargetStack,
                ItemStack template,
                int targetLimit,
                TickBudget budget
        ) {
            if (source.samePhysicalSlot(target)) {
                return new TransferResult(0, false, false, true);
            }
            if (!isSourceLive(source.source())) {
                failedHandlers.add(source.handler());
                return new TransferResult(0, false, false, true);
            }
            if (!isSourceLive(target.source())) {
                failedHandlers.add(target.handler());
                return new TransferResult(0, false, true, false);
            }

            boolean fastDirectVanilla = source.source().directVanillaStandard && target.source().directVanillaStandard;
            int totalMoved = 0;
            int maxChunk = Math.max(1, template.getMaxStackSize());
            ItemStack sourceBefore = initialSourceStack;
            ItemStack targetBefore = initialTargetStack;

            for (int chunk = 0; chunk < MAX_CHUNKS_PER_STEP; chunk++) {
                if (chunk > 0) {
                    sourceBefore = readRawStack(source);
                    targetBefore = readRawStack(target);
                }
                if (sourceBefore.isEmpty() || !ItemStack.isSameItemSameTags(sourceBefore, template)) {
                    return new TransferResult(totalMoved, true, false, false);
                }

                int targetBeforeCount = targetBefore.isEmpty() ? 0 : targetBefore.getCount();
                if (!targetBefore.isEmpty() && !ItemStack.isSameItemSameTags(targetBefore, template)) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                int targetFree = targetLimit - targetBeforeCount;
                if (targetFree <= 0) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                int sourceBeforeCount = sourceBefore.getCount();
                int request = Math.min(Math.min(sourceBeforeCount, targetFree), maxChunk);
                int extractAmount;
                if (fastDirectVanilla) {
                    extractAmount = request;
                } else {
                    int possible = previewInsert(target, template, request);
                    if (possible <= 0) {
                        return new TransferResult(totalMoved, false, true, false);
                    }

                    ItemStack extractedPreview;
                    try {
                        extractedPreview = source.handler().extractItem(source.index(), possible, true);
                    } catch (RuntimeException exception) {
                        markHandlerFailed(source.handler(), "Simulated extract failed", exception);
                        return new TransferResult(totalMoved, false, false, true);
                    }
                    if (extractedPreview.isEmpty() || !ItemStack.isSameItemSameTags(extractedPreview, template)) {
                        return new TransferResult(totalMoved, false, false, true);
                    }
                    extractAmount = extractedPreview.getCount();
                }

                ItemStack extracted;
                try {
                    extracted = source.handler().extractItem(source.index(), extractAmount, false);
                } catch (RuntimeException exception) {
                    markHandlerFailed(source.handler(), "Actual extract failed", exception);
                    return new TransferResult(totalMoved, false, false, true);
                }
                if (extracted.isEmpty()) {
                    return new TransferResult(totalMoved, false, false, true);
                }

                ItemStack remainder;
                try {
                    remainder = target.handler().insertItem(target.index(), extracted.copy(), false);
                } catch (RuntimeException exception) {
                    markHandlerFailed(target.handler(), "Target insert threw after extraction", exception);
                    returnItemsSafely(source, extracted);
                    return new TransferResult(totalMoved, false, true, false);
                }

                int inserted = extracted.getCount() - remainder.getCount();
                if (!remainder.isEmpty()) {
                    Storage_consolidator.LOGGER.warn(
                            "Target inventory accepted only part of transfer; returning remainder to source/player: target={}, pos={}, slot={}, extracted={}, remainder={}",
                            target.handler().getClass().getName(), target.position(), target.index(),
                            extracted.getCount(), remainder.getCount());
                    returnItemsSafely(source, remainder);
                    failedHandlers.add(target.handler());
                    if (inserted > 0) {
                        totalMoved += inserted;
                        budget.transfers++;
                    }
                    return new TransferResult(totalMoved, false, true, false);
                }

                if (inserted <= 0) {
                    failedHandlers.add(target.handler());
                    return new TransferResult(totalMoved, false, true, false);
                }

                totalMoved += inserted;
                budget.transfers++;

                if (fastDirectVanilla) {
                    int remainingSource = sourceBeforeCount - inserted;
                    int newTargetCount = targetBeforeCount + inserted;
                    if (remainingSource <= 0) {
                        return new TransferResult(totalMoved, true, newTargetCount >= targetLimit, false);
                    }
                    if (newTargetCount >= targetLimit) {
                        return new TransferResult(totalMoved, false, true, false);
                    }
                    if (!budget.checkNow()) {
                        return new TransferResult(totalMoved, false, false, false);
                    }
                    continue;
                }

                ItemStack sourceAfter = readRawStack(source);
                int sourceAfterCount = sourceAfter.isEmpty() ? 0 : sourceAfter.getCount();
                if (sourceAfterCount >= sourceBeforeCount) {
                    Storage_consolidator.LOGGER.warn(
                            "Source inventory count did not decrease after extraction; blacklisting handler for current job: handler={}, pos={}, slot={}, before={}, after={}",
                            source.handler().getClass().getName(), source.position(), source.index(),
                            sourceBeforeCount, sourceAfterCount);
                    failedHandlers.add(source.handler());
                    return new TransferResult(totalMoved, false, false, true);
                }

                ItemStack targetAfter = readRawStack(target);
                int targetAfterCount = targetAfter.isEmpty() ? 0 : targetAfter.getCount();
                if (targetAfterCount < targetBeforeCount) {
                    Storage_consolidator.LOGGER.warn(
                            "Target inventory count decreased unexpectedly after insertion; blacklisting handler for current job: handler={}, pos={}, slot={}, before={}, after={}",
                            target.handler().getClass().getName(), target.position(), target.index(),
                            targetBeforeCount, targetAfterCount);
                    failedHandlers.add(target.handler());
                    return new TransferResult(totalMoved, false, true, false);
                }

                if (sourceAfter.isEmpty()) {
                    return new TransferResult(totalMoved, true, targetAfterCount >= targetLimit, false);
                }
                if (targetAfterCount >= targetLimit) {
                    return new TransferResult(totalMoved, false, true, false);
                }
                if (!budget.checkNow()) {
                    return new TransferResult(totalMoved, false, false, false);
                }
            }

            return new TransferResult(totalMoved, false, false, false);
        }

        /**
         * 优先将未成功插入的物品退回原槽位，放不下时再安全退回玩家背包。
         */
        private void returnItemsSafely(SlotRef source, ItemStack items) {
            if (items.isEmpty()) {
                return;
            }
            ItemStack leftover = items;
            if (isSourceLive(source.source()) && !failedHandlers.contains(source.handler())) {
                try {
                    leftover = source.handler().insertItem(source.index(), items.copy(), false);
                } catch (RuntimeException exception) {
                    Storage_consolidator.LOGGER.warn("Failed to return items back to original source slot; falling back to player inventory", exception);
                }
            }
            if (!leftover.isEmpty()) {
                player.getInventory().placeItemBackInInventory(leftover);
            }
        }

        private void markHandlerFailed(IItemHandler handler, String message, RuntimeException exception) {
            if (failedHandlers.add(handler)) {
                Storage_consolidator.LOGGER.warn("{}; skipping handler for current consolidation job: {}",
                        message, handler.getClass().getName(), exception);
            }
        }

        /**
         * 每个库存来源每 tick 仅校验一次所在维度的区块加载与方块实体身份，消除热路径重复查表。
         */
        private boolean isSourceLive(InventorySource source) {
            TomStorageSourceLocation location = source.location;
            if (location == null) {
                return true;
            }
            if (source.verifiedLiveTick == ticks) {
                return source.liveCached;
            }
            boolean live = location.level().isLoaded(location.pos())
                    && (source.expectedEntity == null || location.level().getBlockEntity(location.pos()) == source.expectedEntity);
            source.verifiedLiveTick = ticks;
            source.liveCached = live;
            return live;
        }

        private boolean hasVoidUpgrade(InventorySource source) {
            if (!source.needsVoidReflection) {
                return false;
            }
            if (source.voidCheckedTick == ticks) {
                return source.voidCached;
            }
            boolean hasVoid = detectVoidUpgradeByReflection(source.unwrapped);
            source.voidCheckedTick = ticks;
            source.voidCached = hasVoid;
            return hasVoid;
        }

        private ItemStack readRawStack(SlotRef slot) {
            InventorySource source = slot.source();
            if (!isSourceLive(source) || !source.canSort(slot.index())) {
                return ItemStack.EMPTY;
            }
            try {
                ItemStack stack = source.handler.getStackInSlot(slot.index());
                return stack == null ? ItemStack.EMPTY : stack;
            } catch (RuntimeException exception) {
                markHandlerFailed(source.handler, "Slot read failed", exception);
                return ItemStack.EMPTY;
            }
        }
    }

    private static boolean isStandardVanillaBlockEntity(BlockEntity entity) {
        if (entity == null) {
            return false;
        }
        Class<?> type = entity.getClass();
        return type == ChestBlockEntity.class
                || type == TrappedChestBlockEntity.class
                || type == BarrelBlockEntity.class
                || type == ShulkerBoxBlockEntity.class;
    }

    private static boolean isStandardVanillaContainer(Container container, BlockEntity blockEntity) {
        if (container == null) {
            return false;
        }
        Class<?> type = container.getClass();
        if (type == ChestBlockEntity.class
                || type == TrappedChestBlockEntity.class
                || type == BarrelBlockEntity.class) {
            return true;
        }
        return container instanceof CompoundContainer
                && blockEntity != null
                && (blockEntity.getClass() == ChestBlockEntity.class
                || blockEntity.getClass() == TrappedChestBlockEntity.class);
    }

    /**
     * 解析终端直接紧贴单个容器（或经由单级库存代理）时的目标方块坐标。
     */
    private static TomStorageSourceLocation resolveTerminalTargetLocation(
            StorageTerminalBlockEntity terminal,
            ServerLevel level
    ) {
        BlockState state = level.getBlockState(terminal.getBlockPos());
        if (!state.hasProperty(AbstractStorageTerminalBlock.FACING)) {
            return null;
        }
        Direction dir = state.getValue(AbstractStorageTerminalBlock.FACING);
        if (state.hasProperty(AbstractStorageTerminalBlock.TERMINAL_POS)) {
            AbstractStorageTerminalBlock.TerminalPos terminalPos = state.getValue(AbstractStorageTerminalBlock.TERMINAL_POS);
            if (terminalPos == AbstractStorageTerminalBlock.TerminalPos.UP) {
                dir = Direction.UP;
            } else if (terminalPos == AbstractStorageTerminalBlock.TerminalPos.DOWN) {
                dir = Direction.DOWN;
            }
        }
        BlockPos targetPos = terminal.getBlockPos().relative(dir);
        if (!level.isLoaded(targetPos)) {
            return null;
        }
        BlockEntity targetEntity = level.getBlockEntity(targetPos);
        if (targetEntity instanceof InventoryProxyBlockEntity) {
            BlockState proxyState = level.getBlockState(targetPos);
            if (proxyState.hasProperty(InventoryProxyBlock.FACING)) {
                BlockPos proxiedPos = targetPos.relative(proxyState.getValue(InventoryProxyBlock.FACING));
                if (level.isLoaded(proxiedPos)) {
                    return new TomStorageSourceLocation(level, proxiedPos.immutable());
                }
            }
        }
        return new TomStorageSourceLocation(level, targetPos.immutable());
    }

    /**
     * 检查无法获取方块实体的外部处理器是否属于配置屏蔽的模组（如 AE2 / Refined Storage）。
     */
    private static boolean isBlockedByHandlerClass(IItemHandler outer, IItemHandler inner) {
        if (Config.blockedSourceModIds.isEmpty()) {
            return false;
        }
        String outerName = outer.getClass().getName().toLowerCase(Locale.ROOT);
        String innerName = inner.getClass().getName().toLowerCase(Locale.ROOT);
        for (String modId : Config.blockedSourceModIds) {
            if ("ae2".equals(modId) && (outerName.startsWith("appeng.") || innerName.startsWith("appeng."))) {
                return true;
            }
            if ("refinedstorage".equals(modId)
                    && (outerName.contains("refinedstorage") || innerName.contains("refinedstorage"))) {
                return true;
            }
            if (outerName.contains("." + modId + ".") || innerName.contains("." + modId + ".")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从底层标准包装器尝试还原对应的方块实体，用于方块命名空间过滤与存活校验。
     */
    private static BlockEntity findBlockEntity(IItemHandler inspected) {
        if (inspected instanceof InvWrapper wrapper && wrapper.getInv() instanceof BlockEntity be) {
            return be;
        }
        if (inspected instanceof SidedInvWrapper) {
            WorldlyContainer container = readSidedContainer(inspected);
            if (container instanceof BlockEntity be) {
                return be;
            }
        }
        return null;
    }

    /**
     * 探测一个空槽对标准 64 堆叠物品的真实扩容容量；1.20.1 普通容器默认上限为 64。
     */
    private static int probeEmptyCapacity(InventorySource source, int index) {
        try {
            if (source.sophisticatedAccess != null) {
                return source.sophisticatedAccess.storageConsolidator$stackLimit(index, PROBE_STACK_64);
            }
            return source.handler.getSlotLimit(index);
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    private static boolean isSophisticatedInventoryClass(Class<?> type) {
        Class<?> currentType = type;
        while (currentType != null) {
            if (currentType.getName().equals("net.p3pp3rf1y.sophisticatedcore.inventory.InventoryHandler")) {
                return true;
            }
            currentType = currentType.getSuperclass();
        }
        return false;
    }

    private static boolean detectVoidUpgradeByReflection(IItemHandler inspectedHandler) {
        Class<?> currentType = inspectedHandler.getClass();
        while (currentType != null) {
            try {
                Method hasVoidUpgrade = currentType.getDeclaredMethod("hasVoidUpgrade");
                hasVoidUpgrade.setAccessible(true);
                return Boolean.TRUE.equals(hasVoidUpgrade.invoke(inspectedHandler));
            } catch (NoSuchMethodException ignored) {
                currentType = currentType.getSuperclass();
            } catch (ReflectiveOperationException | RuntimeException exception) {
                return true;
            }
        }
        return true;
    }

    /**
     * 穿透 Tom's Storage 过滤/代理包装及 Sophisticated Core 的缓存/过滤包装，仅供阶段 0 一次性识别底层真实库存。
     */
    private static IItemHandler unwrapForInspection(IItemHandler handler) {
        IItemHandler current = handler;
        int guard = 0;
        while (current != null && guard++ < 16) {
            if (current instanceof IProxy proxy) {
                IItemHandler next = proxy.get();
                if (next == null || next == current) {
                    return current;
                }
                current = next;
                continue;
            }
            if (current instanceof FilteredInventoryHandler && FILTERED_PARENT_FIELD != null) {
                IItemHandler next = readHandlerField(FILTERED_PARENT_FIELD, current);
                if (next == null || next == current) {
                    return current;
                }
                current = next;
                continue;
            }
            IItemHandler unwrapped = unwrapKnownModWrapper(current);
            if (unwrapped == null || unwrapped == current) {
                return current;
            }
            current = unwrapped;
        }
        return current;
    }

    /**
     * 透过缓存反射穿透 Sophisticated Core 的 CachedFailedInsertInventoryHandler 与 FilteredItemHandler。
     */
    private static IItemHandler unwrapKnownModWrapper(IItemHandler handler) {
        Class<?> clazz = handler.getClass();
        String name = clazz.getName();
        if (!name.startsWith("net.p3pp3rf1y.sophisticatedcore.inventory.")) {
            return null;
        }
        Optional<Field> fieldOpt = UNWRAP_FIELD_CACHE.computeIfAbsent(clazz, type -> {
            Field f = findField(type, "inventoryHandler");
            if (f == null) {
                f = findField(type, "wrappedHandler");
            }
            return Optional.ofNullable(f);
        });
        if (fieldOpt.isEmpty()) {
            return null;
        }
        try {
            Object value = fieldOpt.get().get(handler);
            if (value instanceof IItemHandler inner) {
                return inner;
            }
            if (value instanceof Supplier<?> supplier) {
                Object supplied = supplier.get();
                if (supplied instanceof IItemHandler inner) {
                    return inner;
                }
            }
        } catch (IllegalAccessException | RuntimeException ignored) {
        }
        return null;
    }

    private static Field findField(Class<?> type, String fieldName) {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            try {
                Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static IItemHandler readHandlerField(Field field, Object target) {
        try {
            Object value = field.get(target);
            return value instanceof IItemHandler handler ? handler : null;
        } catch (IllegalAccessException ignored) {
            return null;
        }
    }

    private static WorldlyContainer readSidedContainer(IItemHandler handler) {
        if (SIDED_INV_FIELD == null) {
            return null;
        }
        try {
            Object value = SIDED_INV_FIELD.get(handler);
            return value instanceof WorldlyContainer container ? container : null;
        } catch (IllegalAccessException ignored) {
            return null;
        }
    }

    private static Direction readSidedDirection(IItemHandler handler) {
        if (SIDED_SIDE_FIELD == null) {
            return null;
        }
        try {
            Object value = SIDED_SIDE_FIELD.get(handler);
            return value instanceof Direction side ? side : null;
        } catch (IllegalAccessException ignored) {
            return null;
        }
    }

    private static boolean isValidTarget(SlotRef target, ItemStack template) {
        try {
            return target.handler().isItemValid(target.index(), template);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static int previewInsert(SlotRef target, ItemStack template, int requested) {
        if (requested <= 0) {
            return 0;
        }
        try {
            ItemStack remainder = target.handler().insertItem(
                    target.index(),
                    template.copyWithCount(requested),
                    true
            );
            return Math.max(0, requested - remainder.getCount());
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    /**
     * 计算目标槽位对指定物品的真实容量上限，并修正普通容器对 16 堆叠/不可堆叠物品返回 64 的问题。
     */
    private static int effectiveStackLimit(InventorySource source, int index, ItemStack template) {
        if (source.directVanillaStandard) {
            return template.getMaxStackSize();
        }
        try {
            if (source.sophisticatedAccess != null) {
                return source.sophisticatedAccess.storageConsolidator$canSort(index)
                        ? source.sophisticatedAccess.storageConsolidator$stackLimit(index, template)
                        : 0;
            }
            int slotLimit = source.handler.getSlotLimit(index);
            if (slotLimit <= 0) {
                return 0;
            }
            if (slotLimit <= STANDARD_STACK_LIMIT) {
                return Math.min(slotLimit, template.getMaxStackSize());
            }
            return slotLimit;
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    /**
     * 不可变物品分组键，用于 HashMap O(1) 分组。
     */
    private static class ItemKey {
        protected ItemStack template;
        protected int hash;

        private ItemKey() {
        }

        private ItemKey(ItemStack stack) {
            this.template = stack.copyWithCount(1);
            this.hash = computeHash(this.template);
        }

        protected static int computeHash(ItemStack stack) {
            return 31 * System.identityHashCode(stack.getItem()) + Objects.hashCode(stack.getTag());
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ItemKey key
                    && template != null
                    && key.template != null
                    && ItemStack.isSameItemSameTags(template, key.template);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /**
     * 扫描期复用的临时查询键，避免命中已有分组时多余复制 ItemStack。
     */
    private static final class ItemLookupKey extends ItemKey {
        private void bind(ItemStack stack) {
            this.template = stack;
            this.hash = computeHash(stack);
        }
    }

    private record PendingHandler(IItemHandler handler, TomStorageSourceLocation location) {
    }

    private record SlotRef(InventorySource source, int index, int physicalIndex, int order) {
        private IItemHandler handler() {
            return source.handler;
        }

        private BlockPos position() {
            return source.location != null ? source.location.pos() : null;
        }

        private boolean samePhysicalSlot(SlotRef other) {
            return source.physicalOwner == other.source.physicalOwner && physicalIndex == other.physicalIndex;
        }
    }

    private record GroupSlot(SlotRef slot, int initialCount, int limit) {
    }

    private record TransferResult(int movedCount, boolean sourceExhausted, boolean targetFullOrRejected, boolean sourceRejected) {
    }

    private static final class EmptySlotEntry {
        private final SlotRef slot;
        private final int probeLimit;
        private boolean used;

        private EmptySlotEntry(SlotRef slot, int probeLimit) {
            this.slot = slot;
            this.probeLimit = probeLimit;
        }

        private SlotRef slot() {
            return slot;
        }

        private int probeLimit() {
            return probeLimit;
        }
    }

    private static final class ItemGroup {
        private final ItemStack template;
        private final List<GroupSlot> slots = new ArrayList<>();
        private int maxSlotLimit;

        private ItemGroup(ItemStack template) {
            this.template = template;
        }
    }
}
