package org.hp.storage_consolidator;

import com.tom.storagemod.block.entity.StorageTerminalBlockEntity;
import com.tom.storagemod.inventory.IInventoryAccess;
import com.tom.storagemod.inventory.MultiInventoryAccess;
import com.tom.storagemod.inventory.PlatformFilteredInventoryAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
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
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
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
        Storage_consolidator.LOGGER.info("Storage consolidation started: player={}, terminal={}, tickBudgetMs={}",
                player.getGameProfile().name(), terminal.getBlockPos(), Config.maxTickBudgetMs);
        player.sendSystemMessage(Component.translatable("message.storage_consolidator.started"), true);
    }

    /**
     * 在服务端 tick 末尾按时间预算推进整理，界面关闭不会取消已提交任务。
     */
    public static void onServerTick(ServerTickEvent.Post event) {
        ConsolidationJob job = activeJob;
        if (job == null) {
            return;
        }
        long start = System.nanoTime();
        try {
            if (event.getServer().getPlayerList().getPlayer(job.player.getUUID()) != job.player
                    || !job.level.isLoaded(job.terminal.getBlockPos())
                    || job.terminal.isRemoved()
                    || (job.ticks % 20 == 0
                    && ((TomStorageTerminalAccess) job.terminal).storageConsolidator$getInventoryAccess() != job.root)) {
                job.player.sendSystemMessage(Component.translatable("message.storage_consolidator.cancelled"), true);
                activeJob = null;
                Storage_consolidator.LOGGER.info(
                        "Storage consolidation cancelled by validation: player={}, terminal={}, stage={}, ticks={}, moved={}",
                        job.player.getGameProfile().name(), job.terminal.getBlockPos(), job.stage, job.ticks, job.moved);
                return;
            }

            // 每 tick 刷新一次 void 升级缓存，既避免热路径重复反射，也能响应中途升级变动。
            job.voidCache.clear();
            TickBudget budget = new TickBudget(start, Config.maxTickBudgetMs);
            boolean finished;
            try (ConsolidationScope ignored = new ConsolidationScope()) {
                finished = job.process(budget);
            }

            long elapsed = System.nanoTime() - start;
            job.ticks++;
            job.maxTickNanos = Math.max(job.maxTickNanos, elapsed);
            Storage_consolidator.LOGGER.debug(
                    "Storage consolidation tick: stage={}, ops={}, transfers={}, elapsedUs={}, finished={}",
                    job.stage, budget.ops, budget.transfers, elapsed / 1000L, finished);

            if (finished) {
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
     * 可分帧推进的整理任务：网络展开 -> 槽位扫描 -> 同组双指针合并 -> 只出槽补扫 -> 高容量空槽聚合。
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
        private long moved;
        private int slotOrder;

        private final Deque<Iterator<IInventoryAccess>> pending = new ArrayDeque<>();
        private final Set<IInventoryAccess> seenAccess = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<ResourceHandler<ItemResource>> seenHandlers = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<PhysicalSlot> seenPhysicalSlots = new HashSet<>();
        private final Set<ResourceHandler<ItemResource>> failedHandlers = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<ResourceHandler<ItemResource>, Boolean> voidCache = new IdentityHashMap<>();
        private final List<InventorySource> sources = new ArrayList<>();
        private final Map<BlockPos, BlockEntity> sourceEntities = new HashMap<>();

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
                    stepScanSlots();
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
         * 第一阶段：逐个展开 Tom's Storage 的访问器树，记录有效且未屏蔽的库存来源。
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
            if (position != null) {
                if (!level.isLoaded(position)) {
                    return;
                }
                Identifier blockId = BuiltInRegistries.BLOCK.getKey(level.getBlockState(position).getBlock());
                if (blockId != null && Config.blockedSourceModIds.contains(blockId.getNamespace())) {
                    return;
                }
                BlockEntity blockEntity = level.getBlockEntity(position);
                if (blockEntity != null) {
                    sourceEntities.put(position, blockEntity);
                }
            }

            sources.add(new InventorySource(handler, position));
            Storage_consolidator.LOGGER.debug("Discovered consolidation source: index={}, pos={}, handler={}, slots={}",
                    sources.size() - 1, position, handler.getClass().getName(), handler.size());
        }

        /**
         * 第二阶段：逐槽扫描物品，按真实物理槽位去重并直接以不可变 ItemResource 建立分组。
         */
        private void stepScanSlots() {
            if (sourceScan >= sources.size()) {
                highCapacityEmptySlots.sort(Comparator.comparingInt(EmptySlotEntry::probeLimit).reversed()
                        .thenComparingInt(entry -> entry.slot().order()));
                stage = STAGE_MERGE_GROUPS;
                return;
            }
            InventorySource inventory = sources.get(sourceScan);
            int totalSlots;
            try {
                totalSlots = inventory.handler().size();
            } catch (RuntimeException exception) {
                failedHandlers.add(inventory.handler());
                sourceScan++;
                slotScan = 0;
                return;
            }
            if (slotScan >= totalSlots) {
                sourceScan++;
                slotScan = 0;
                return;
            }

            SlotRef slot = new SlotRef(inventory.handler(), inventory.position(), slotScan++, slotOrder++);
            if (!isLive(slot) || failedHandlers.contains(slot.handler())) {
                return;
            }
            if (!canSortSlot(slot)) {
                return;
            }

            PhysicalSlot physical = safePhysicalSlot(slot);
            if (physical == null || !seenPhysicalSlots.add(physical)) {
                return;
            }

            SlotState state = readSlotState(slot);
            if (state.isEmpty()) {
                // 仅登记真实扩容后的高容量空槽，过滤普通容器。
                if (!hasVoidUpgrade(slot.handler(), voidCache)) {
                    int probeLimit = probeEmptyCapacity(slot);
                    if (probeLimit > STANDARD_STACK_LIMIT) {
                        highCapacityEmptySlots.add(new EmptySlotEntry(slot, probeLimit));
                    }
                }
                return;
            }

            ItemGroup group = groupMap.get(state.resource());
            if (group == null) {
                group = new ItemGroup(state.resource(), state.resource().toStack(1));
                groupMap.put(state.resource(), group);
                groups.add(group);
            }
            int limit = effectiveStackLimit(slot, group.resource, group.template);
            if (limit <= 0) {
                return;
            }
            group.slots.add(new GroupSlot(slot, state.count(), limit));
            if (limit > group.maxSlotLimit) {
                group.maxSlotLimit = limit;
            }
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
            SlotState sourceState = readSlotState(sourceEntry.slot());
            if (sourceState.isEmpty() || !sourceState.resource().equals(group.resource)) {
                right--;
                return;
            }

            if (failedHandlers.contains(targetEntry.slot().handler())) {
                left++;
                return;
            }
            SlotState targetState = readSlotState(targetEntry.slot());
            int targetLimit = effectiveStackLimit(targetEntry.slot(), group.resource, group.template);
            if (targetState.isEmpty()
                    || !targetState.resource().equals(group.resource)
                    || targetLimit <= 0
                    || targetState.count() >= targetLimit) {
                left++;
                return;
            }
            if (hasVoidUpgrade(targetEntry.slot().handler(), voidCache)) {
                extractOnlySources.add(targetEntry);
                left++;
                return;
            }

            TransferResult result = transferStep(sourceEntry.slot(), targetEntry.slot(), group.resource, group.template, targetLimit, budget);
            moved += result.movedCount();
            if (result.targetFullOrRejected()) {
                if (result.movedCount() == 0 && !failedHandlers.contains(targetEntry.slot().handler())) {
                    SlotState afterTarget = readSlotState(targetEntry.slot());
                    if (!afterTarget.isEmpty()
                            && afterTarget.resource().equals(group.resource)
                            && afterTarget.count() < targetLimit) {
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
            SlotState sourceState = readSlotState(sourceEntry.slot());
            if (sourceState.isEmpty()
                    || !sourceState.resource().equals(group.resource)
                    || sourceState.count() >= sourceEntry.limit()) {
                extractOnlySourceIndex--;
                return;
            }

            if (failedHandlers.contains(targetEntry.slot().handler())
                    || hasVoidUpgrade(targetEntry.slot().handler(), voidCache)
                    || sameSlot(sourceEntry.slot(), targetEntry.slot())) {
                extractOnlyTargetIndex++;
                return;
            }
            SlotState targetState = readSlotState(targetEntry.slot());
            int targetLimit = effectiveStackLimit(targetEntry.slot(), group.resource, group.template);
            if (targetState.isEmpty()
                    || !targetState.resource().equals(group.resource)
                    || targetLimit <= 0
                    || targetState.count() >= targetLimit) {
                extractOnlyTargetIndex++;
                return;
            }

            TransferResult result = transferStep(sourceEntry.slot(), targetEntry.slot(), group.resource, group.template, targetLimit, budget);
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
                if (candidate.used || failedHandlers.contains(candidate.slot().handler())
                        || !isLive(candidate.slot()) || !canSortSlot(candidate.slot())) {
                    return;
                }
                if (!readSlotState(candidate.slot()).isEmpty()) {
                    candidate.used = true;
                    return;
                }
                if (hasVoidUpgrade(candidate.slot().handler(), voidCache)
                        || !isValidTarget(candidate.slot(), group.resource)) {
                    return;
                }

                int emptyLimit = effectiveStackLimit(candidate.slot(), group.resource, group.template);
                if (emptyLimit <= group.template.getMaxStackSize()) {
                    return;
                }

                if (countEligibleLowerCapacitySources(group, emptyLimit) < 2) {
                    return;
                }

                if (previewInsert(candidate.slot(), group.resource, 1) <= 0) {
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
            SlotState sourceState = readSlotState(sourceEntry.slot());
            if (sourceState.isEmpty() || !sourceState.resource().equals(group.resource)) {
                emptySourceIndex--;
                return;
            }

            if (failedHandlers.contains(activeEmptyEntry.slot().handler())
                    || hasVoidUpgrade(activeEmptyEntry.slot().handler(), voidCache)) {
                activeEmptyEntry = null;
                return;
            }

            SlotState targetState = readSlotState(activeEmptyEntry.slot());
            if (!targetState.isEmpty() && !targetState.resource().equals(group.resource)) {
                activeEmptyEntry.used = true;
                activeEmptyEntry = null;
                return;
            }
            if (targetState.count() >= activeEmptyLimit) {
                activeEmptyEntry.used = true;
                activeEmptyEntry = null;
                return;
            }

            TransferResult result = transferStep(
                    sourceEntry.slot(), activeEmptyEntry.slot(), group.resource, group.template, activeEmptyLimit, budget);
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
                SlotState state = readSlotState(entry.slot());
                if (state.isEmpty() || !state.resource().equals(group.resource)) {
                    continue;
                }
                if (!canExtractSample(entry.slot(), group.resource)) {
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
                    return slot.handler().extract(slot.index(), resource, 1, tx) > 0;
                }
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
         * 利用 NeoForge 26 的 Transaction 原子性执行分批搬运；未完整插入时自动回滚并按精确可插入量提交，零物品丢失。
         */
        private TransferResult transferStep(
                SlotRef source, SlotRef target, ItemResource resource, ItemStack template, int targetLimit, TickBudget budget) {
            if (sameSlot(source, target)) {
                return new TransferResult(0, false, false, true);
            }
            if (!isLive(source)) {
                failedHandlers.add(source.handler());
                return new TransferResult(0, false, false, true);
            }
            if (!isLive(target)) {
                failedHandlers.add(target.handler());
                return new TransferResult(0, false, true, false);
            }

            int totalMoved = 0;
            int maxChunk = Math.max(1, template.getMaxStackSize());

            for (int chunk = 0; chunk < MAX_CHUNKS_PER_STEP; chunk++) {
                SlotState sourceBefore = readSlotState(source);
                if (sourceBefore.isEmpty() || !sourceBefore.resource().equals(resource)) {
                    return new TransferResult(totalMoved, true, false, false);
                }

                SlotState targetBefore = readSlotState(target);
                if (!targetBefore.isEmpty() && !targetBefore.resource().equals(resource)) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                int targetFree = targetLimit - targetBefore.count();
                if (targetFree <= 0) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                int request = Math.min(Math.min(sourceBefore.count(), targetFree), maxChunk);
                int acceptedPreview = previewInsert(target, resource, request);
                if (acceptedPreview <= 0) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                int committed = 0;
                int partialAccepted = 0;
                try {
                    try (Transaction tx = Transaction.openRoot()) {
                        int extracted = source.handler().extract(source.index(), resource, acceptedPreview, tx);
                        if (extracted <= 0) {
                            return new TransferResult(totalMoved, false, false, true);
                        }
                        int inserted = target.handler().insert(target.index(), resource, extracted, tx);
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
                        try (Transaction retryTx = Transaction.openRoot()) {
                            int extracted = source.handler().extract(source.index(), resource, partialAccepted, retryTx);
                            if (extracted <= 0) {
                                return new TransferResult(totalMoved, false, false, true);
                            }
                            int inserted = target.handler().insert(target.index(), resource, extracted, retryTx);
                            if (inserted == extracted) {
                                retryTx.commit();
                                committed = inserted;
                            } else {
                                Storage_consolidator.LOGGER.warn(
                                        "Target inventory failed atomic partial retry; rolled back safely: target={}, pos={}, slot={}",
                                        target.handler().getClass().getName(), target.position(), target.index());
                                failedHandlers.add(target.handler());
                                return new TransferResult(totalMoved, false, true, false);
                            }
                        }
                    }
                } catch (RuntimeException exception) {
                    markHandlerFailed(target.handler(), "Atomic transaction transfer threw; rolled back safely", exception);
                    return new TransferResult(totalMoved, false, true, false);
                }

                if (committed <= 0) {
                    return new TransferResult(totalMoved, false, true, false);
                }

                totalMoved += committed;
                budget.transfers++;

                SlotState sourceAfter = readSlotState(source);
                if (sourceAfter.count() >= sourceBefore.count()) {
                    Storage_consolidator.LOGGER.warn(
                            "Source inventory count did not decrease after committed transfer; blacklisting handler: handler={}, pos={}, slot={}, before={}, after={}",
                            source.handler().getClass().getName(), source.position(), source.index(),
                            sourceBefore.count(), sourceAfter.count());
                    failedHandlers.add(source.handler());
                    return new TransferResult(totalMoved, false, false, true);
                }

                SlotState targetAfter = readSlotState(target);
                if (targetAfter.count() < targetBefore.count()) {
                    Storage_consolidator.LOGGER.warn(
                            "Target inventory count decreased unexpectedly after committed transfer; blacklisting handler: handler={}, pos={}, slot={}, before={}, after={}",
                            target.handler().getClass().getName(), target.position(), target.index(),
                            targetBefore.count(), targetAfter.count());
                    failedHandlers.add(target.handler());
                    return new TransferResult(totalMoved, false, true, false);
                }

                if (sourceAfter.isEmpty()) {
                    return new TransferResult(totalMoved, true, targetAfter.count() >= targetLimit, false);
                }
                if (targetAfter.count() >= targetLimit) {
                    return new TransferResult(totalMoved, false, true, false);
                }
                if (!budget.checkNow()) {
                    return new TransferResult(totalMoved, false, false, false);
                }
            }

            return new TransferResult(totalMoved, false, false, false);
        }

        private void markHandlerFailed(ResourceHandler<ItemResource> handler, String message, RuntimeException exception) {
            if (failedHandlers.add(handler)) {
                Storage_consolidator.LOGGER.warn("{}; skipping handler for current consolidation job: {}",
                        message, handler.getClass().getName(), exception);
            }
        }

        private boolean isLive(SlotRef slot) {
            if (slot.position() == null) {
                return true;
            }
            if (!level.isLoaded(slot.position())) {
                return false;
            }
            BlockEntity expected = sourceEntities.get(slot.position());
            return expected == null || level.getBlockEntity(slot.position()) == expected;
        }

        private SlotState readSlotState(SlotRef slot) {
            if (!isLive(slot) || !canSortSlot(slot)) {
                return SlotState.EMPTY;
            }
            try {
                ItemResource resource = slot.handler().getResource(slot.index());
                long amount = slot.handler().getAmountAsLong(slot.index());
                if (resource == null || resource.isEmpty() || amount <= 0) {
                    return SlotState.EMPTY;
                }
                return new SlotState(resource, (int) Math.min(Integer.MAX_VALUE, amount));
            } catch (RuntimeException exception) {
                markHandlerFailed(slot.handler(), "Slot read failed", exception);
                return SlotState.EMPTY;
            }
        }
    }

    private static boolean canSortSlot(SlotRef slot) {
        try {
            ResourceHandler<ItemResource> inner = unwrapFilteredHandler(slot.handler());
            return !(inner instanceof SophisticatedInventoryAccess access) || access.storageConsolidator$canSort(slot.index());
        } catch (RuntimeException exception) {
            return false;
        }
    }

    /**
     * 探测空槽对标准 64 堆叠物品的真实扩容容量；普通容器（上限 <= 99）按标准 64 计，不视为高容量空槽。
     */
    private static int probeEmptyCapacity(SlotRef slot) {
        try {
            ResourceHandler<ItemResource> inner = unwrapFilteredHandler(slot.handler());
            if (inner instanceof SophisticatedInventoryAccess access) {
                return access.storageConsolidator$canSort(slot.index())
                        ? access.storageConsolidator$stackLimit(slot.index(), PROBE_STACK_64)
                        : 0;
            }
            long capacity = slot.handler().getCapacityAsLong(slot.index(), PROBE_RESOURCE_64);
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

    private static boolean hasVoidUpgrade(
            ResourceHandler<ItemResource> handler, Map<ResourceHandler<ItemResource>, Boolean> cache) {
        return cache.computeIfAbsent(handler, StorageConsolidatorService::detectVoidUpgrade);
    }

    private static boolean detectVoidUpgrade(ResourceHandler<ItemResource> handler) {
        ResourceHandler<ItemResource> inspectedHandler;
        try {
            inspectedHandler = unwrapFilteredHandler(handler);
        } catch (RuntimeException exception) {
            return true;
        }
        if (inspectedHandler instanceof SophisticatedInventoryAccess) {
            return false;
        }

        Class<?> currentType = inspectedHandler.getClass();
        boolean isSophisticatedHandler = false;
        while (currentType != null) {
            if (currentType.getName().equals("net.p3pp3rf1y.sophisticatedcore.inventory.InventoryHandler")) {
                isSophisticatedHandler = true;
                break;
            }
            currentType = currentType.getSuperclass();
        }
        if (!isSophisticatedHandler) {
            return false;
        }

        currentType = inspectedHandler.getClass();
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
            return target.handler().isValid(target.index(), resource);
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
                return Math.max(0, target.handler().insert(target.index(), resource, requested, tx));
            }
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    private static int effectiveStackLimit(SlotRef target, ItemResource resource, ItemStack template) {
        try {
            ResourceHandler<ItemResource> inner = unwrapFilteredHandler(target.handler());
            if (inner instanceof SophisticatedInventoryAccess access) {
                return access.storageConsolidator$canSort(target.index())
                        ? access.storageConsolidator$stackLimit(target.index(), template)
                        : 0;
            }
            long capacity = target.handler().getCapacityAsLong(target.index(), resource);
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
        PhysicalSlot a = safePhysicalSlot(first);
        PhysicalSlot b = safePhysicalSlot(second);
        return a != null && a.equals(b);
    }

    private static PhysicalSlot safePhysicalSlot(SlotRef slot) {
        try {
            ResourceHandler<ItemResource> handler = unwrapFilteredHandler(slot.handler());
            if (handler instanceof SidedInventoryAccess sided) {
                int[] slots = sided.storageConsolidator$getContainer()
                        .getSlotsForFace(sided.storageConsolidator$getSide());
                if (slot.index() < 0 || slot.index() >= slots.length) {
                    return null;
                }
                int index = slots[slot.index()];
                if (index < 0) {
                    return null;
                }
                return new PhysicalSlot(sided.storageConsolidator$getContainer(), index);
            }
            return new PhysicalSlot(handler, slot.index());
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private record SlotState(ItemResource resource, int count) {
        private static final SlotState EMPTY = new SlotState(ItemResource.EMPTY, 0);

        private boolean isEmpty() {
            return count <= 0 || resource == null || resource.isEmpty();
        }
    }

    private record PhysicalSlot(Object inventory, int index) {
        @Override
        public boolean equals(Object other) {
            return other instanceof PhysicalSlot slot && inventory == slot.inventory && index == slot.index;
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(inventory) + index;
        }
    }

    private record InventorySource(ResourceHandler<ItemResource> handler, BlockPos position) {
    }

    private record SlotRef(ResourceHandler<ItemResource> handler, BlockPos position, int index, int order) {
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
