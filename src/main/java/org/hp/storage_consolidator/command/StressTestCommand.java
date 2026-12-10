package org.hp.storage_consolidator.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.tom.storagemod.block.AbstractStorageTerminalBlock;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import org.hp.storage_consolidator.Storage_consolidator;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 生成包含多种容器的整理压力测试场景（使用单个连接器与紧凑立体阵列，避免多连接器引发的网络重建开销）。
 */
public final class StressTestCommand {
    private static final int DEFAULT_SLOTS_PER_CONTAINER = 128;
    private static final int DEFAULT_COPIES_PER_TYPE = 32;
    private static final int MAX_COPIES_PER_TYPE = 64;
    private static final int GRID_WIDTH = 8;
    private static final int GRID_DEPTH = 8;

    private static volatile boolean starOptimizedDirtyLookupDone;
    private static volatile Method starOptimizedMarkDirtyAtMethod;

    private static final List<ResourceLocation> TEST_ITEMS = List.of(
            ResourceLocation.fromNamespaceAndPath("minecraft", "dirt"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "cobblestone"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "stone"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "oak_log"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "iron_ingot"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "gold_ingot"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "redstone"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "lapis_lazuli"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "coal"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "quartz"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "amethyst_shard"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "paper"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "glass"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "sand"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "gravel"),
            ResourceLocation.fromNamespaceAndPath("minecraft", "netherrack")
    );

    // 不包含主动向连接器漏物品的漏斗，避免测试时持续向网络注入碎片并拖慢服务端。
    private static final List<ContainerDefinition> CONTAINER_DEFINITIONS = List.of(
            new ContainerDefinition("Vanilla Chest", ResourceLocation.fromNamespaceAndPath("minecraft", "chest")),
            new ContainerDefinition("Vanilla Barrel", ResourceLocation.fromNamespaceAndPath("minecraft", "barrel")),
            new ContainerDefinition("Vanilla Shulker Box", ResourceLocation.fromNamespaceAndPath("minecraft", "shulker_box")),
            new ContainerDefinition("Sophisticated Chest", ResourceLocation.fromNamespaceAndPath("sophisticatedstorage", "chest")),
            new ContainerDefinition("Sophisticated Barrel", ResourceLocation.fromNamespaceAndPath("sophisticatedstorage", "barrel")),
            new ContainerDefinition("Sophisticated Diamond Chest", ResourceLocation.fromNamespaceAndPath("sophisticatedstorage", "diamond_chest")),
            new ContainerDefinition("Lootr Chest", ResourceLocation.fromNamespaceAndPath("lootr", "lootr_chest")),
            new ContainerDefinition("Tom's Filing Cabinet", ResourceLocation.fromNamespaceAndPath("toms_storage", "filing_cabinet"))
    );

    private StressTestCommand() {
    }

    /**
     * 注册管理员使用的压力测试命令，参数表示每个容器的槽位数和每类容器的复制数量。
     */
    public static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("storage_consolidator")
                        .then(Commands.literal("stress")
                                .requires(source -> source.hasPermission(2))
                                .executes(context -> execute(
                                        context,
                                        DEFAULT_SLOTS_PER_CONTAINER,
                                        DEFAULT_COPIES_PER_TYPE
                                ))
                                .then(Commands.argument("slotsPerContainer", IntegerArgumentType.integer(1, 2048))
                                        .executes(context -> execute(
                                                context,
                                                IntegerArgumentType.getInteger(context, "slotsPerContainer"),
                                                DEFAULT_COPIES_PER_TYPE
                                        ))
                                        .then(Commands.argument(
                                                        "copiesPerType",
                                                        IntegerArgumentType.integer(1, MAX_COPIES_PER_TYPE)
                                                )
                                                .executes(context -> execute(
                                                        context,
                                                        IntegerArgumentType.getInteger(context, "slotsPerContainer"),
                                                        IntegerArgumentType.getInteger(context, "copiesPerType")
                                                )))))
        );
    }

    /**
     * 在玩家前方放置单个 Tom's Storage 连接器、对齐朝向的终端与紧凑容器阵列，并写入大量可堆叠物品。
     */
    private static int execute(
            CommandContext<CommandSourceStack> context,
            int slotsPerContainer,
            int copiesPerType
    )
            throws CommandSyntaxException {
        CommandSourceStack source = context.getSource();
        ServerPlayer player = source.getPlayerOrException();
        ServerLevel level = player.serverLevel();
        Block terminalBlock = getBlock(ResourceLocation.fromNamespaceAndPath("toms_storage", "storage_terminal"));
        Block connectorBlock = getBlock(ResourceLocation.fromNamespaceAndPath("toms_storage", "inventory_connector"));
        if (terminalBlock == null || connectorBlock == null) {
            source.sendFailure(Component.translatable("message.storage_consolidator.stress.no_terminal"));
            return 0;
        }

        List<ContainerDefinition> availableContainers = CONTAINER_DEFINITIONS.stream()
                .filter(definition -> getBlock(definition.blockId()) != null)
                .toList();
        if (availableContainers.isEmpty()) {
            source.sendFailure(Component.translatable("message.storage_consolidator.stress.no_containers"));
            return 0;
        }

        Direction forward = player.getDirection();
        Direction side = forward.getClockWise();
        BlockPos terminalPos = player.blockPosition().relative(forward, 5);
        BlockPos connectorPos = terminalPos.relative(forward);
        int totalContainers = availableContainers.size() * copiesPerType;
        List<PlacedContainer> placedContainers = new ArrayList<>(totalContainers);

        // 先铺设支撑方块并放置唯一连接器与紧贴其正面的终端（FACING 指向连接器所在方向）。
        placeBlock(level, terminalPos.below(), Blocks.STONE.defaultBlockState());
        placeBlock(level, connectorPos.below(), Blocks.STONE.defaultBlockState());
        placeBlock(level, connectorPos, connectorBlock.defaultBlockState());
        BlockState terminalState = terminalBlock.defaultBlockState();
        if (terminalState.hasProperty(AbstractStorageTerminalBlock.FACING)) {
            terminalState = terminalState.setValue(AbstractStorageTerminalBlock.FACING, forward);
        }
        placeBlock(level, terminalPos, terminalState);

        // 将所有容器以 8x8xH 紧凑阵列紧贴在唯一连接器后方，确保全部处于连接器默认 16 格扫描半径内。
        int layerSize = GRID_WIDTH * GRID_DEPTH;
        for (int index = 0; index < totalContainers; index++) {
            int layer = index / layerSize;
            int inLayer = index % layerSize;
            int row = inLayer / GRID_WIDTH;
            int column = inLayer % GRID_WIDTH;
            // 按三维坐标错位选取容器类型，尽量减少同类普通箱子相邻自动合并。
            int typeIndex = (column + row * 3 + layer * 5) % availableContainers.size();
            ContainerDefinition definition = availableContainers.get(typeIndex);
            BlockPos containerPos = connectorPos
                    .relative(forward, row + 1)
                    .relative(side, column)
                    .above(layer);
            if (layer == 0) {
                placeBlock(level, containerPos.below(), Blocks.STONE.defaultBlockState());
            }
            placeBlock(level, containerPos, getBlock(definition.blockId()).defaultBlockState());
            placedContainers.add(new PlacedContainer(containerPos, definition));
        }

        int actualStacks = 0;
        for (int index = 0; index < placedContainers.size(); index++) {
            actualStacks += fillContainer(level, placedContainers.get(index).position(), slotsPerContainer, index);
        }
        notifyStarOptimizedConnectorDirty(level.getBlockEntity(connectorPos), connectorPos);
        int generatedStacks = actualStacks;
        source.sendSuccess(
                () -> Component.translatable(
                        "message.storage_consolidator.stress.created",
                        generatedStacks,
                        placedContainers.size(),
                        copiesPerType,
                        terminalPos.getX() + " " + terminalPos.getY() + " " + terminalPos.getZ()
                ),
                true
        );
        Storage_consolidator.LOGGER.debug(
                "Created storage consolidation stress scene for {}: containers={}, stacks={}",
                player.getGameProfile().getName(), placedContainers.size(), generatedStacks
        );
        return generatedStacks;
    }

    /**
     * 从当前注册表解析方块，模组未安装时返回空值而不是硬依赖该模组。
     */
    private static Block getBlock(ResourceLocation id) {
        return BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
    }

    /**
     * 放置一个测试方块并刷新其邻居状态。
     */
    private static void placeBlock(ServerLevel level, BlockPos position, BlockState state) {
        level.setBlock(position, state, Block.UPDATE_ALL);
    }

    /**
     * 通过 NeoForge 物品能力向容器的每个槽位写入不同数量的可堆叠物品。
     */
    private static int fillContainer(ServerLevel level, BlockPos position, int slotsPerContainer, int containerIndex) {
        BlockState state = level.getBlockState(position);
        BlockEntity blockEntity = level.getBlockEntity(position);
        IItemHandler handler = level.getCapability(
                Capabilities.ItemHandler.BLOCK,
                position,
                state,
                blockEntity,
                null
        );
        if (handler == null) {
            return 0;
        }

        int slots = Math.min(slotsPerContainer, handler.getSlots());
        int written = 0;
        for (int slot = 0; slot < slots; slot++) {
            Item item = BuiltInRegistries.ITEM.get(TEST_ITEMS.get((slot + containerIndex * 3) % TEST_ITEMS.size()));
            int requested = 8 + ((slot * 13 + containerIndex * 7) % 49);
            int limit = Math.min(handler.getSlotLimit(slot), item.getDefaultMaxStackSize());
            int amount = Math.min(requested, limit);
            if (amount <= 0) {
                continue;
            }

            ItemStack stack = new ItemStack(item, amount);
            if (handler instanceof IItemHandlerModifiable modifiable) {
                modifiable.setStackInSlot(slot, stack);
                written++;
                continue;
            }

            ItemStack remainder = handler.insertItem(slot, stack, false);
            if (remainder.getCount() < stack.getCount()) {
                written++;
            }
        }
        return written;
    }

    /**
     * 若安装了 Toms Storage Star Optimized，主动通知连接器缓存脏，避免 setBlock 建测试场后等待 200 刻定时重扫。
     */
    private static void notifyStarOptimizedConnectorDirty(BlockEntity connector, BlockPos originPos) {
        if (connector == null || originPos == null) {
            return;
        }
        Method method = starOptimizedMarkDirtyAtMethod;
        if (!starOptimizedDirtyLookupDone) {
            try {
                method = connector.getClass().getMethod("tsso$markDirtyAt", BlockPos.class, boolean.class);
                method.setAccessible(true);
            } catch (ReflectiveOperationException ignored) {
                method = null;
            }
            starOptimizedMarkDirtyAtMethod = method;
            starOptimizedDirtyLookupDone = true;
        }
        if (method == null) {
            return;
        }
        try {
            method.invoke(connector, originPos, Boolean.TRUE);
            Storage_consolidator.LOGGER.debug("Notified Star Optimized connector cache dirty at {}", originPos);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            Storage_consolidator.LOGGER.debug("Failed to notify Star Optimized connector cache dirty at {}", originPos, exception);
        }
    }

    private record ContainerDefinition(String name, ResourceLocation blockId) {
    }

    private record PlacedContainer(BlockPos position, ContainerDefinition definition) {
    }
}
