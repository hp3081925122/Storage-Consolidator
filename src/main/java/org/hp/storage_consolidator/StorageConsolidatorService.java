package org.hp.storage_consolidator;

import com.tom.storagemod.block.entity.StorageTerminalBlockEntity;
import com.tom.storagemod.inventory.IInventoryAccess;
import com.tom.storagemod.inventory.MultiInventoryAccess;
import com.tom.storagemod.inventory.PlatformFilteredInventoryAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import org.hp.storage_consolidator.access.CachedInventoryAccess;
import org.hp.storage_consolidator.access.FilteredInventoryAccess;
import org.hp.storage_consolidator.access.SidedInventoryAccess;
import org.hp.storage_consolidator.access.SophisticatedInventoryAccess;
import org.hp.storage_consolidator.access.TomStorageBlockPositionAccess;
import org.hp.storage_consolidator.access.TomStorageProxyAccess;
import org.hp.storage_consolidator.access.TomStorageTerminalAccess;
import org.hp.storage_consolidator.access.TomStorageTerminalMenuAccess;
import org.hp.storage_consolidator.compat.ConsolidationScope;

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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 在服务端执行 Tom's Storage 26.1.2 的物理槽位堆叠合并与高容量聚合整理。
 */
public final class StorageConsolidatorService {
    private static final int STANDARD_STACK_LIMIT = 64;
    private static final int VANILLA_CONTAINER_SLOT_LIMIT = Item.ABSOLUTE_MAX_STACK_SIZE;
    private static final int MAX_CHUNKS_PER_STEP = 16;
    private static final int SCAN_BATCH_SIZE = 32;
    private static final ItemStack PROBE_STACK_64 = new ItemStack(Items.STONE, 1);
    private static final ItemResource PROBE_RESOURCE_64 = ItemResource.of(Items.STONE);

    private static ConsolidationJob activeJob;

    private StorageConsolidatorService() {
    }

    /**
     * 验证当前终端并提交分帧整理任务。
     */
    public static void consolidate(ServerPlayer player) {
        Storage_consolidator.LOGGER.debug("Storage consolidation request: player={}, menu={}",
                player.getGameProfile().name(), player.containerMenu.getClass().getName());
        if (!(player.containerMenu instanceof TomStorageTerminalMenuAccess menuAccess)) {
            Storage_consolidator.LOGGER.debug("Storage consolidation request rejected: reason=not_terminal_menu");
            return;
        }

        StorageTerminalBlockEntity terminal = menuAccess.storageConsolidator$getTerminal();
        if (terminal == null || !(terminal instanceof TomStorageTerminalAccess terminalAccess)) {
            return;
        }
        if (!(terminal.getLevel() instanceof ServerLevel level)) {
            return;
        }
        if (!terminal.canInteractWith(player, true)) {
            Storage_consolidator.LOGGER.debug("Storage consolidation request rejected: reason=cannot_interact");
            return;
        }

        IInventoryAccess networkAccess = terminalAccess.storageConsolidator$getInventoryAccess();
        if (networkAccess == null) {
            player.sendSystemMessage(Component.translatable("message.storage_consolidator.no_network"), true);
            return;
        }

        // 全服务器同时仅执行一个整理任务，避免多玩家并发叠加每 tick 预算。
        if (activeJob != null) {
            Storage_consolidator.LOGGER.debug("Storage consolidation request rejected: reason=busy, stage={}, ticks={}, moved={}",
                    activeJob.stage, activeJob.ticks, activeJob.moved);
            player.sendSystemMessage(Component.translatable("message.storage_consolidator.busy"), true);
            return;
        }

        activeJob = new ConsolidationJob(player, terminal, level, networkAccess);
        Storage_consolidator.LOGGER.info(
                "Storage consolidation started: player={}, terminal={}, baseTickBudgetMs={}, adaptive={}, adaptiveMaxTickBudgetMs={}",
                player.getGameProfile().name(), terminal.getBlockPos(),
                Config.maxTickBudgetMs, Config.adaptiveTickBudget, Config.adaptiveMaxTickBudgetMs);
        player.sendSystemMessage(Component.translatable("message.storage_consolidator.started"), true);
    }

    /**
     * 在服务端 tick 末尾按自适应时间预算推进整理，界面关闭不会取消已提交任务。
     */
    public static void onServerTick(ServerTickEvent.Post event) {
        ConsolidationJob job = activeJob;
        if (job == null) {
            return;
        }
        long start = System.nanoTime();
        try {
            TomStorageTerminalAccess terminalAccess = (TomStorageTerminalAccess) job.terminal;
            if (event.getServer().getPlayerList().getPlayer(job.player.getUUID()) != job.player
                    || !job.level.isLoaded(job.terminal.getBlockPos())
                    || job.terminal.isRemoved()
                    || (job.ticks % 20 == 0
                    && terminalAccess.storageConsolidator$getInventoryAccess() != job.root)) {
                if (job.moved > 0 && job.level.isLoaded(job.terminal.getBlockPos()) && !job.terminal.isRemoved()) {
                    terminalAccess.storageConsolidator$markDirty();
                }
                job.player.sendSystemMessage(Component.translatable("message.storage_consolidator.cancelled"), true);
                activeJob = null;
                Storage_consolidator.LOGGER.info(
                        "Storage consolidation cancelled by validation: player={}, terminal={}, stage={}, ticks={}, moved={}",
                        job.player.getGameProfile().name(), job.terminal.getBlockPos(), job.stage, job.ticks, job.moved);
                return;
            }

            job.tickStamp++;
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
                    terminalAccess.storageConsolidator$markDirty();
                    Storage_consolidator.LOGGER.debug(
                            "Marked terminal dirty for immediate rescan/sync: terminal={}, moved={}",
                            job.terminal.getBlockPos(), job.moved);
                }
                Storage_consolidator.LOGGER.info(
                        "Storage consolidation finished: moved={}, sources={}, slots={}, groups={}, failedHandlers={}, ticks={}, elapsedMs={}, maxTickUs={}",
                        job.moved, job.sources.size(), job.slotOrder, job.groups.size(), job.failedHandlers.size(),
                        job.ticks, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - job.started),
                        TimeUnit.NANOSECONDS.toMicros(job.maxTickNanos));
                job.player.sendSystemMessage(Component.translatable("message.storage_consolidator.completed", job.moved), true);
                activeJob = null;
            }
        } catch (RuntimeException exception) {
            activeJob = null;
            Storage_consolidator.LOGGER.error("Storage consolidation cancelled after unexpected failure", exception);
            job.player.sendSystemMessage(Component.translatable("message.storage_consolidator.cancelled"), true);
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
     * 按服务端平滑 MSPT 计算本刻预算：空闲时最高放宽至 adaptiveMaxTickBudgetMs，高负载时自动收紧保护 20 TPS。
     */
    private static int resolveTickBudgetMs(MinecraftServer server) {
        int base = Math.max(1, Config.maxTickBudgetMs);
        if (!Config.adaptiveTickBudget || server == null) {
            return base;
        }
        int cap = Math.max(base, Config.adaptiveMaxTickBudgetMs);
        float avgTickMs = server.getCurrentSmoothedTickTime();
        if (avgTickMs <= 0.0f) {
            return base;
        }
        if (avgTickMs >= 36.0f) {
            return Math.max(1, Math.min(base, 2));
        }
        if (avgTickMs >= 28.0f) {
            return base;
        }
        int dynamicBudget = Math.round(34.0f - avgTickMs);
        return Math.max(base, Math.min(cap, dynamicBudget));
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
     * 可分帧推进的整理任务：网络展开 -> 槽位批量扫描 -> 同组双指针合并 -> 只出槽补扫 -> 高容量空槽聚合。
     */
    private static final class ConsolidationJob {
        private static final int STAGE_COLLECT_SOURCES = 0;
        private static final int STAGE_SCAN_SLOTS = 1;
        private static final int STAGE_MERGE_GROUPS = 2;

        private final ServerPlayer player;
        private final StorageTerminalBlockEntity terminal;
        private final ServerLevel level;
        private final IInventoryAccess root;
        private final long started = System.nanoTime();
        private long maxTickNanos;
        private int ticks;
        private int tickStamp;
        private long moved;
        private int slotOrder;

        private final Deque<Iterator<IInventoryAccess>> pending = new ArrayDeque<>();
        private final Set<IInventoryAccess> seenAccess = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<ResourceHandler<ItemResource>> seenHandlers = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Object, BitSet> seenPhysicalSlots = new IdentityHashMap<>();
        private final Set<ResourceHandler<ItemResource>> failedHandlers = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<InventorySource> sources = new ArrayList<>();

        private final Map<ItemResource, ItemGroup> groupMap = new HashMap<>();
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
                                 ServerLevel level, IInventoryAccess root) {
            this.player = player;
            this.terminal = terminal;
            this.level = level;
            this.root = root;
            this.pending.push(List.of(root).iterator());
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
         * 第一阶段：逐个展开 Tom's Storage 的访问器树，预计算每个库存来源的解包与物理槽位元数据。
         */
        private void stepCollectSources() {
            if (pending.isEmpty()) {
                stage = STAGE_SCAN_SLOTS;
                return;
            }
            Iterator<IInventoryAccess> iterator = pending.peek();
            if (!iterator.hasNext()) {
                pending.pop();
                return;
            }
            IInventoryAccess access = iterator.next();
            if (access == null || !seenAccess.add(access)) {
                return;
            }
            if (access instanceof MultiInventoryAccess multi) {
                List<IInventoryAccess> snapshot = new ArrayList<>(multi.getConnected());
                pending.push(snapshot.iterator());
                return;
            }

            ResourceHandler<ItemResource> handler;
            try {
                handler = access.getPlatformHandler();
            } catch (RuntimeException exception) {
                Storage_consolidator.LOGGER.debug("Skipped inventory access that threw on getPlatformHandler: {}",
                        access.getClass().getName(), exception);
                return;
            }
            if (handler == null || handler.size() <= 0 || !seenHandlers.add(handler)) {
                return;
            }

            BlockPos position = findPosition(access);
            if (position == null && Config.skipUnknownSources) {
                return;
            }
            BlockEntity expectedEntity = null;
            if (position != null) {
                if (!level.isLoaded(position)) {
                    return;
                }
                Identifier blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(position).getBlock());
                if (blockId != null && Config.blockedSourceModIds.contains(blockId.getNamespace())) {
                    return;
                }
                expectedEntity = level.getBlockEntity(position);
            }

            InventorySource source = createInventorySource(handler, position, expectedEntity);
            sources.add(source);
            Storage_consolidator.LOGGER.debug(
                    "Discovered consolidation source: index={}, pos={}, handler={}, slots={}, mayHaveHighCapEmpty={}",
                    sources.size() - 1, position, handler.getClass().getName(), handler.size(),
                    source.mayHaveHighCapacityEmpty);
        }

        /**
         * 第二阶段：按批扫描槽位，零分配完成物理槽位去重并跳过标准普通容器的空槽。
         */
        private void stepScanSlots(TickBudget budget) {
            if (sourceScan >= sources.size()) {
                highCapacityEmptySlots.sort(Comparator.comparingInt(EmptySlotEntry::probeLimit).reversed()
                        .thenComparingInt(entry -> entry.slot.order));
                stage = STAGE_MERGE_GROUPS;
                return;
            }
            InventorySource inventory = sources.get(sourceScan);
            if (failedHandlers.contains(inventory.handler) || !isSourceLive(inventory)) {
                sourceScan++;
                slotScan = 0;
                return;
            }
            int totalSlots;
            try {
                totalSlots = inventory.handler.size();
            } catch (RuntimeException exception) {
                markHandlerFailed(inventory.handler, "Handler size query failed", exception);
                sourceScan++;
                slotScan = 0;
                return;
            }
            if (slotScan >= totalSlots) {
                sourceScan++;
                slotScan = 0;
                return;
            }

            int batchEnd = Math.min(totalSlots, slotScan + SCAN_BATCH_SIZE);
            while (slotScan < batchEnd) {
                int index = slotScan++;
                int order = slotOrder++;
                if (!canSortSlot(inventory, index)) {
                    continue;
                }
                if (!markPhysicalSlotSeen(inventory, index)) {
                    continue;
                }

                ItemResource resource;
                long amount;
                try {
                    resource = inventory.handler.getResource(index);
                    amount = inventory.handler.getAmountAsLong(index);
                } catch (RuntimeException exception) {
                    markHandlerFailed(inventory.handler, "Slot read failed during scan", exception);
                    sourceScan++;
                    slotScan = 0;
                    return;
                }

                if (resource == null || resource.isEmpty() || amount <= 0) {
                    // 标准原版箱子/木桶/潜影盒不会有超过 64 的高容量空槽，直接跳过零分配。
                    if (inventory.mayHaveHighCapacityEmpty && !hasVoidUpgrade(inventory, tickStamp)) {
                        int probeLimit = probeEmptyCapacity(inventory, index);
                        if (probeLimit > STANDARD_STACK_LIMIT) {
                            highCapacityEmptySlots.add(new EmptySlotEntry(new SlotRef(inventory, index, order), probeLimit));
                        }
                    }
                    continue;
                }

                ItemGroup group = groupMap.get(resource);
                if (group == null) {
                    group = new ItemGroup(resource, resource.toStack(1));
                    groupMap.put(resource, group);
                    groups.add(group);
                }
                int limit = effectiveStackLimit(inventory, index, group.resource, group.template);
                if (limit <= 0) {
                    continue;
                }
                SlotRef slot = new SlotRef(inventory, index, order);
                group.slots.add(new GroupSlot(slot, (int) Math.min(Integer.MAX_VALUE, amount), limit));
                if (limit > group.maxSlotLimit) {
                    group.maxSlotLimit = limit;
                }
            }

            if (slotScan >= totalSlots) {
                sourceScan++;
                slotScan = 0;
            }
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
                        .thenComparingInt(entry -> entry.slot.order));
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

            if (failedHandlers.contains(sourceEntry.slot.source.handler)) {
                right--;
                return;
            }
            SlotState sourceState = readSlotState(sourceEntry.slot);
            if (sourceState.isEmpty() || !sourceState.resource.equals(group.resource)) {
                right--;
                return;
            }

            if (failedHandlers.contains(targetEntry.slot.source.handler)) {
                left++;
                return;
            }
            SlotState targetState = readSlotState(targetEntry.slot);
            int targetLimit = effectiveStackLimit(targetEntry.slot.source, targetEntry.slot.index, group.resource, group.template);
            if (targetState.isEmpty()
                    || !targetState.resource.equals(group.resource)
                    || targetLimit <= 0
                    || targetState.count >= targetLimit) {
                left++;
                return;
            }
            if (hasVoidUpgrade(targetEntry.slot.source, tickStamp)) {
                extractOnlySources.add(targetEntry);
                left++;
                return;
            }

            TransferResult result = transferStep(
                    sourceEntry.slot, targetEntry.slot, sourceState, targetState, group.resource, targetLimit, budget);
            moved += result.movedCount;
            if (result.targetFullOrRejected) {
                if (result.movedCount == 0 && !failedHandlers.contains(targetEntry.slot.source.handler)) {
                    SlotState afterTarget = readSlotState(targetEntry.slot);
                    if (!afterTarget.isEmpty()
                            && afterTarget.resource.equals(group.resource)
                            && afterTarget.count < targetLimit) {
                        extractOnlySources.add(targetEntry);
                    }
                }
                left++;
            }
            if (result.sourceExhausted || result.sourceRejected) {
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

            if (failedHandlers.contains(sourceEntry.slot.source.handler)) {
                extractOnlySourceIndex--;
                return;
            }
            SlotState sourceState = readSlotState(sourceEntry.slot);
            if (sourceState.isEmpty()
                    || !sourceState.resource.equals(group.resource)
                    || sourceState.count >= sourceEntry.limit) {
                extractOnlySourceIndex--;
                return;
            }

            if (failedHandlers.contains(targetEntry.slot.source.handler)
                    || hasVoidUpgrade(targetEntry.slot.source, tickStamp)
                    || sameSlot(sourceEntry.slot, targetEntry.slot)) {
                extractOnlyTargetIndex++;
                return;
            }
            SlotState targetState = readSlotState(targetEntry.slot);
            int targetLimit = effectiveStackLimit(targetEntry.slot.source, targetEntry.slot.index, group.resource, group.template);
            if (targetState.isEmpty()
                    || !targetState.resource.equals(group.resource)
                    || targetLimit <= 0
                    || targetState.count >= targetLimit) {
                extractOnlyTargetIndex++;
                return;
            }

            TransferResult result = transferStep(
                    sourceEntry.slot, targetEntry.slot, sourceState, targetState, group.resource, targetLimit, budget);
            moved += result.movedCount;
            if (result.targetFullOrRejected) {
                extractOnlyTargetIndex++;
            }
            if (result.sourceExhausted || result.sourceRejected) {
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
                        && candidate.probeLimit <= group.slots.get(group.slots.size() - 2).limit) {
                    advanceGroup();
                    return;
                }
                if (candidate.used || failedHandlers.contains(candidate.slot.source.handler)
                        || !isSourceLive(candidate.slot.source) || !canSortSlot(candidate.slot.source, candidate.slot.index)) {
                    return;
                }
                if (!readSlotStateFast(candidate.slot).isEmpty()) {
                    candidate.used = true;
                    return;
                }
                if (hasVoidUpgrade(candidate.slot.source, tickStamp)
                        || !isValidTarget(candidate.slot, group.resource)) {
                    return;
                }

                int emptyLimit = effectiveStackLimit(candidate.slot.source, candidate.slot.index, group.resource, group.template);
                if (emptyLimit <= group.template.getMaxStackSize()) {
                    return;
                }

                if (countEligibleLowerCapacitySources(group, emptyLimit) < 2) {
                    return;
                }

                if (previewInsert(candidate.slot, group.resource, 1) <= 0) {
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
            if (sourceEntry.limit >= activeEmptyLimit) {
                activeEmptyEntry = null;
                return;
            }

            if (!emptyTargetHasItems && countEligibleLowerCapacitySources(group, activeEmptyLimit) < 2) {
                activeEmptyEntry = null;
                return;
            }

            if (failedHandlers.contains(sourceEntry.slot.source.handler)) {
                emptySourceIndex--;
                return;
            }
            SlotState sourceState = readSlotState(sourceEntry.slot);
            if (sourceState.isEmpty() || !sourceState.resource.equals(group.resource)) {
                emptySourceIndex--;
                return;
            }

            if (failedHandlers.contains(activeEmptyEntry.slot.source.handler)
                    || hasVoidUpgrade(activeEmptyEntry.slot.source, tickStamp)) {
                activeEmptyEntry = null;
                return;
            }

            SlotState targetState = readSlotState(activeEmptyEntry.slot);
            if (!targetState.isEmpty() && !targetState.resource.equals(group.resource)) {
                activeEmptyEntry.used = true;
                activeEmptyEntry = null;
                return;
            }
            if (targetState.count >= activeEmptyLimit) {
                activeEmptyEntry.used = true;
                activeEmptyEntry = null;
                return;
            }

            TransferResult result = transferStep(
                    sourceEntry.slot, activeEmptyEntry.slot, sourceState, targetState, group.resource, activeEmptyLimit, budget);
            if (result.movedCount > 0) {
                moved += result.movedCount;
                activeEmptyEntry.used = true;
                emptyTargetHasItems = true;
            }
            if (result.sourceExhausted || result.sourceRejected) {
                emptySourceIndex--;
            }
            if (result.targetFullOrRejected) {
                activeEmptyEntry = null;
            }
        }

        private int countEligibleLowerCapacitySources(ItemGroup group, int targetEmptyLimit) {
            int count = 0;
            for (int i = group.slots.size() - 1; i >= 0; i--) {
                GroupSlot entry = group.slots.get(i);
                if (entry.limit >= targetEmptyLimit) {
                    break;
                }
                if (failedHandlers.contains(entry.slot.source.handler)) {
                    continue;
                }
                SlotState state = readSlotState(entry.slot);
                if (state.isEmpty() || !state.resource.equals(group.resource)) {
                    continue;
                }
                if (!canExtractSample(entry.slot, group.resource)) {
                    continue;
                }
                if (++count >= 2) {
                    return count;
                }
            }
            return count;
        }

        private boolean canExtractSample(SlotRef slot, ItemResource resource) {
            try {
                try (Transaction tx = Transaction.openRoot()) {
                    return slot.source.handler.extract(slot.index, resource, 1, tx) > 0;
                }
            } catch (RuntimeException exception) {
                markHandlerFailed(slot.source.handler, "Simulated sample extract failed", exception);
                return false;
            }
        }

        private void advanceGroup() {
            groupIndex++;
            groupPrepared = false;
            activeEmptyEntry = null;
        }

        /**
         * 利用 NeoForge 26 的 Transaction 原子性直接执行整堆搬运：省略额外预演事务并取消 64 上限切块，
         * 未完整插入时自动回滚并按精确可插入量提交，保证零物品丢失。
         */
        private TransferResult transferStep(
                SlotRef source, SlotRef target,
                SlotState initialSourceState, SlotState initialTargetState,
                ItemResource resource, int targetLimit, TickBudget budget) {
            if (sameSlot(source, target)) {
                return new TransferResult(0, false, false, true);
            }
            if (!isSourceLive(source.source)) {
                failedHandlers.add(source.source.handler);
                return new TransferResult(0, false, false, true);
            }
            if (!isSourceLive(target.source)) {
                failedHandlers.add(target.source.handler);
                return new TransferResult(0, false, true, false);
            }

            int totalMoved = 0;
            SlotState sourceBefore = initialSourceState;
            SlotState targetBefore = initialTargetState;

            for (int chunk = 0; chunk < MAX_CHUNKS_PER_STEP; chunk++) {
                if (sourceBefore.isEmpty() || !sourceBefore.resource.equals(resource)) {
                    return new TransferResult(totalMoved, true, false, false);
                }
                if (!targetBefore.isEmpty() && !targetBefore.resource.equals(resource)) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                int targetFree = targetLimit - targetBefore.count;
                if (targetFree <= 0) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                int request = Math.min(sourceBefore.count, targetFree);
                int committed = 0;
                int partialAccepted = 0;
                boolean inTargetPhase = false;
                try {
                    try (Transaction tx = Transaction.openRoot()) {
                        int extracted = source.source.handler.extract(source.index, resource, request, tx);
                        if (extracted <= 0) {
                            return new TransferResult(totalMoved, false, false, true);
                        }
                        inTargetPhase = true;
                        int inserted = target.source.handler.insert(target.index, resource, extracted, tx);
                        if (inserted == extracted) {
                            tx.commit();
                            committed = inserted;
                        } else if (inserted > 0) {
                            // 仅接受部分数量时不提交，退出作用域自动回滚，随后再按精确可接收量提交。
                            partialAccepted = inserted;
                        } else {
                            return new TransferResult(totalMoved, false, true, false);
                        }
                    }

                    if (committed == 0 && partialAccepted > 0) {
                        inTargetPhase = false;
                        try (Transaction retryTx = Transaction.openRoot()) {
                            int extracted = source.source.handler.extract(source.index, resource, partialAccepted, retryTx);
                            if (extracted <= 0) {
                                return new TransferResult(totalMoved, false, false, true);
                            }
                            inTargetPhase = true;
                            int inserted = target.source.handler.insert(target.index, resource, extracted, retryTx);
                            if (inserted == extracted) {
                                retryTx.commit();
                                committed = inserted;
                            } else {
                                Storage_consolidator.LOGGER.warn(
                                        "Target inventory failed atomic partial retry; rolled back safely: target={}, pos={}, slot={}",
                                        target.source.handler.getClass().getName(), target.source.position, target.index);
                                failedHandlers.add(target.source.handler);
                                return new TransferResult(totalMoved, false, true, false);
                            }
                        }
                    }
                } catch (RuntimeException exception) {
                    if (inTargetPhase) {
                        markHandlerFailed(target.source.handler, "Atomic transaction insert threw; rolled back safely", exception);
                        return new TransferResult(totalMoved, false, true, false);
                    }
                    markHandlerFailed(source.source.handler, "Atomic transaction extract threw; rolled back safely", exception);
                    return new TransferResult(totalMoved, false, false, true);
                }

                if (committed <= 0) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                totalMoved += committed;
                budget.transfers++;

                SlotState sourceAfter = readSlotStateFast(source);
                if (sourceAfter.count >= sourceBefore.count) {
                    Storage_consolidator.LOGGER.warn(
                            "Source inventory count did not decrease after committed transfer; blacklisting handler: handler={}, pos={}, slot={}, before={}, after={}",
                            source.source.handler.getClass().getName(), source.source.position, source.index,
                            sourceBefore.count, sourceAfter.count);
                    failedHandlers.add(source.source.handler);
                    return new TransferResult(totalMoved, false, false, true);
                }

                SlotState targetAfter = readSlotStateFast(target);
                if (targetAfter.count < targetBefore.count) {
                    Storage_consolidator.LOGGER.warn(
                            "Target inventory count decreased unexpectedly after committed transfer; blacklisting handler: handler={}, pos={}, slot={}, before={}, after={}",
                            target.source.handler.getClass().getName(), target.source.position, target.index,
                            targetBefore.count, targetAfter.count);
                    failedHandlers.add(target.source.handler);
                    return new TransferResult(totalMoved, false, true, false);
                }

                boolean sourceDone = sourceAfter.isEmpty() || !sourceAfter.resource.equals(resource);
                boolean targetFull = targetAfter.count >= targetLimit || partialAccepted > 0;
                if (sourceDone || targetFull) {
                    return new TransferResult(totalMoved, sourceDone, targetFull, false);
                }
                if (!budget.checkNow()) {
                    return new TransferResult(totalMoved, false, false, false);
                }
                sourceBefore = sourceAfter;
                targetBefore = targetAfter;
            }

            return new TransferResult(totalMoved, false, false, false);
        }

        private void markHandlerFailed(ResourceHandler<ItemResource> handler, String message, RuntimeException exception) {
            if (failedHandlers.add(handler)) {
                Storage_consolidator.LOGGER.warn("{}; skipping handler for current consolidation job: {}",
                        message, handler.getClass().getName(), exception);
            }
        }

        private boolean markPhysicalSlotSeen(InventorySource source, int slotIndex) {
            int physicalIndex = source.physicalSlotIndex(slotIndex);
            if (physicalIndex < 0) {
                return false;
            }
            BitSet seen = seenPhysicalSlots.get(source.physicalOwner);
            if (seen == null) {
                seen = new BitSet(Math.max(64, physicalIndex + 1));
                seenPhysicalSlots.put(source.physicalOwner, seen);
            } else if (seen.get(physicalIndex)) {
                return false;
            }
            seen.set(physicalIndex);
            return true;
        }

        /**
         * 每个容器在单个 tick 内仅检查一次区块加载与 BlockEntity 存活状态，避免热路径重复查询区块表。
         */
        private boolean isSourceLive(InventorySource source) {
            if (source.position == null) {
                return true;
            }
            if (source.liveStamp == tickStamp) {
                return source.liveCached;
            }
            boolean live = level.isLoaded(source.position)
                    && (source.expectedEntity == null || level.getBlockEntity(source.position) == source.expectedEntity);
            source.liveStamp = tickStamp;
            source.liveCached = live;
            return live;
        }

        private SlotState readSlotState(SlotRef slot) {
            if (!isSourceLive(slot.source) || !canSortSlot(slot.source, slot.index)) {
                return SlotState.EMPTY;
            }
            return readSlotStateFast(slot);
        }

        private SlotState readSlotStateFast(SlotRef slot) {
            try {
                ItemResource resource = slot.source.handler.getResource(slot.index);
                long amount = slot.source.handler.getAmountAsLong(slot.index);
                if (resource == null || resource.isEmpty() || amount <= 0) {
                    return SlotState.EMPTY;
                }
                return new SlotState(resource, (int) Math.min(Integer.MAX_VALUE, amount));
            } catch (RuntimeException exception) {
                markHandlerFailed(slot.source.handler, "Slot read failed", exception);
                return SlotState.EMPTY;
            }
        }
    }

    /**
     * 预计算库存来源的解包结果、物理槽位归属和快速路径标记，避免在扫描与搬运循环中重复展开代理层。
     */
    private static InventorySource createInventorySource(
            ResourceHandler<ItemResource> handler, BlockPos position, BlockEntity expectedEntity) {
        ResourceHandler<ItemResource> unwrapped = null;
        boolean unwrapFailed = false;
        try {
            unwrapped = unwrapFilteredHandler(handler);
        } catch (RuntimeException exception) {
            unwrapFailed = true;
        }
        ResourceHandler<ItemResource> resolvedUnwrapped = unwrapped != null ? unwrapped : handler;
        SophisticatedInventoryAccess sophisticated =
                resolvedUnwrapped instanceof SophisticatedInventoryAccess access ? access : null;
        boolean isSided = resolvedUnwrapped instanceof SidedInventoryAccess;
        Object physicalOwner = resolvedUnwrapped;
        int[] sidedSlots = null;
        if (resolvedUnwrapped instanceof SidedInventoryAccess sided) {
            physicalOwner = sided.storageConsolidator$getContainer();
            try {
                sidedSlots = sided.storageConsolidator$getContainer()
                        .getSlotsForFace(sided.storageConsolidator$getSide());
            } catch (RuntimeException ignored) {
                sidedSlots = null;
            }
        }
        boolean standardVanilla = !unwrapFailed && sophisticated == null && isStandardVanillaBlockEntity(expectedEntity);
        boolean needsVoidReflection = unwrapFailed || (sophisticated == null && isSophisticatedHandlerType(resolvedUnwrapped));
        return new InventorySource(
                handler, resolvedUnwrapped, sophisticated, position, expectedEntity,
                physicalOwner, isSided, sidedSlots, !standardVanilla, needsVoidReflection);
    }

    private static boolean isStandardVanillaBlockEntity(BlockEntity blockEntity) {
        if (blockEntity == null) {
            return false;
        }
        Class<?> type = blockEntity.getClass();
        return type == ChestBlockEntity.class
                || type == TrappedChestBlockEntity.class
                || type == BarrelBlockEntity.class
                || type == ShulkerBoxBlockEntity.class;
    }

    private static boolean isSophisticatedHandlerType(ResourceHandler<ItemResource> handler) {
        Class<?> currentType = handler.getClass();
        while (currentType != null) {
            if (currentType.getName().equals("net.p3pp3rf1y.sophisticatedcore.inventory.InventoryHandler")) {
                return true;
            }
            currentType = currentType.getSuperclass();
        }
        return false;
    }

    private static boolean canSortSlot(InventorySource source, int slotIndex) {
        if (source.sophisticated == null) {
            return true;
        }
        try {
            return source.sophisticated.storageConsolidator$canSort(slotIndex);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    /**
     * 探测空槽对标准 64 堆叠物品的真实扩容容量；普通容器（上限 <= 99）按标准 64 计，不视为高容量空槽。
     */
    private static int probeEmptyCapacity(InventorySource source, int slotIndex) {
        try {
            if (source.sophisticated != null) {
                return source.sophisticated.storageConsolidator$canSort(slotIndex)
                        ? source.sophisticated.storageConsolidator$stackLimit(slotIndex, PROBE_STACK_64)
                        : 0;
            }
            long capacity = source.handler.getCapacityAsLong(slotIndex, PROBE_RESOURCE_64);
            int cap = (int) Math.min(Integer.MAX_VALUE, capacity);
            if (cap <= VANILLA_CONTAINER_SLOT_LIMIT) {
                return Math.min(cap, STANDARD_STACK_LIMIT);
            }
            return cap;
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    private static BlockPos findPosition(IInventoryAccess access) {
        Set<IInventoryAccess> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return findPosition(access, seen);
    }

    private static BlockPos findPosition(IInventoryAccess access, Set<IInventoryAccess> seen) {
        if (access == null || !seen.add(access)) {
            return null;
        }
        if (access instanceof TomStorageBlockPositionAccess positionAccess) {
            return positionAccess.storageConsolidator$getPosition();
        }
        if (access instanceof PlatformFilteredInventoryAccess filteredAccess) {
            return findPosition(filteredAccess.getActualInventory(), seen);
        }
        if (access instanceof TomStorageProxyAccess proxyAccess) {
            return findPosition(proxyAccess.storageConsolidator$getWrappedAccess(), seen);
        }
        return null;
    }

    private static boolean hasVoidUpgrade(InventorySource source, int tickStamp) {
        if (!source.needsVoidReflection) {
            return false;
        }
        if (source.voidStamp == tickStamp) {
            return source.voidCached;
        }
        boolean result = detectVoidUpgradeReflective(source.unwrapped);
        source.voidStamp = tickStamp;
        source.voidCached = result;
        return result;
    }

    private static boolean detectVoidUpgradeReflective(ResourceHandler<ItemResource> inspectedHandler) {
        if (inspectedHandler == null) {
            return true;
        }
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

    private static ResourceHandler<ItemResource> unwrapFilteredHandler(ResourceHandler<ItemResource> handler) {
        ResourceHandler<ItemResource> current = handler;
        Set<ResourceHandler<ItemResource>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (current != null && visited.add(current)) {
            if (current instanceof FilteredInventoryAccess filtered) {
                ResourceHandler<ItemResource> actual = filtered.storageConsolidator$getInventoryHandler();
                if (actual == null || actual == current) {
                    return current;
                }
                current = actual;
                continue;
            }
            if (current instanceof CachedInventoryAccess cached) {
                ResourceHandler<ItemResource> actual = cached.storageConsolidator$getWrappedHandler().get();
                if (actual == null || actual == current) {
                    return current;
                }
                current = actual;
                continue;
            }
            if (!(current instanceof PlatformFilteredInventoryAccess filteredAccess)) {
                return current;
            }
            Object actual = filteredAccess.getActualInventory().getPlatformHandler();
            if (!(actual instanceof ResourceHandler<?> actualHandler) || actualHandler == current) {
                return current;
            }
            @SuppressWarnings("unchecked")
            ResourceHandler<ItemResource> typedHandler = (ResourceHandler<ItemResource>) actualHandler;
            current = typedHandler;
        }
        return current;
    }

    private static boolean isValidTarget(SlotRef target, ItemResource resource) {
        try {
            return target.source.handler.isValid(target.index, resource);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static int previewInsert(SlotRef target, ItemResource resource, int requested) {
        if (requested <= 0) {
            return 0;
        }
        try {
            try (Transaction tx = Transaction.openRoot()) {
                return Math.max(0, target.source.handler.insert(target.index, resource, requested, tx));
            }
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    private static int effectiveStackLimit(InventorySource source, int slotIndex, ItemResource resource, ItemStack template) {
        try {
            if (source.sophisticated != null) {
                return source.sophisticated.storageConsolidator$canSort(slotIndex)
                        ? source.sophisticated.storageConsolidator$stackLimit(slotIndex, template)
                        : 0;
            }
            long capacity = source.handler.getCapacityAsLong(slotIndex, resource);
            int slotLimit = (int) Math.min(Integer.MAX_VALUE, capacity);
            if (slotLimit <= 0) {
                return 0;
            }
            if (slotLimit <= VANILLA_CONTAINER_SLOT_LIMIT) {
                return Math.min(slotLimit, template.getMaxStackSize());
            }
            return slotLimit;
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    private static boolean sameSlot(SlotRef first, SlotRef second) {
        if (first.source.physicalOwner != second.source.physicalOwner) {
            return false;
        }
        int firstPhysical = first.source.physicalSlotIndex(first.index);
        int secondPhysical = second.source.physicalSlotIndex(second.index);
        return firstPhysical >= 0 && firstPhysical == secondPhysical;
    }

    private record SlotState(ItemResource resource, int count) {
        private static final SlotState EMPTY = new SlotState(ItemResource.EMPTY, 0);

        private boolean isEmpty() {
            return count <= 0 || resource == null || resource.isEmpty();
        }
    }

    private static final class InventorySource {
        private final ResourceHandler<ItemResource> handler;
        private final ResourceHandler<ItemResource> unwrapped;
        private final SophisticatedInventoryAccess sophisticated;
        private final BlockPos position;
        private final BlockEntity expectedEntity;
        private final Object physicalOwner;
        private final boolean isSided;
        private final int[] sidedSlots;
        private final boolean mayHaveHighCapacityEmpty;
        private final boolean needsVoidReflection;
        private int liveStamp = -1;
        private boolean liveCached;
        private int voidStamp = -1;
        private boolean voidCached;

        private InventorySource(
                ResourceHandler<ItemResource> handler,
                ResourceHandler<ItemResource> unwrapped,
                SophisticatedInventoryAccess sophisticated,
                BlockPos position,
                BlockEntity expectedEntity,
                Object physicalOwner,
                boolean isSided,
                int[] sidedSlots,
                boolean mayHaveHighCapacityEmpty,
                boolean needsVoidReflection) {
            this.handler = handler;
            this.unwrapped = unwrapped;
            this.sophisticated = sophisticated;
            this.position = position;
            this.expectedEntity = expectedEntity;
            this.physicalOwner = physicalOwner;
            this.isSided = isSided;
            this.sidedSlots = sidedSlots;
            this.mayHaveHighCapacityEmpty = mayHaveHighCapacityEmpty;
            this.needsVoidReflection = needsVoidReflection;
        }

        private int physicalSlotIndex(int slotIndex) {
            if (!isSided) {
                return slotIndex;
            }
            if (sidedSlots == null || slotIndex < 0 || slotIndex >= sidedSlots.length) {
                return -1;
            }
            return sidedSlots[slotIndex];
        }
    }

    private record SlotRef(InventorySource source, int index, int order) {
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

        private int probeLimit() {
            return probeLimit;
        }
    }

    private static final class ItemGroup {
        private final ItemResource resource;
        private final ItemStack template;
        private final List<GroupSlot> slots = new ArrayList<>();
        private int maxSlotLimit;

        private ItemGroup(ItemResource resource, ItemStack template) {
            this.resource = resource;
            this.template = template;
        }
    }
}
