package org.hp.storage_consolidator.access;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraftforge.items.IItemHandler;

/** 暴露 Tom's Storage 1.20.1 MultiItemHandler 内部子处理器到真实方块坐标的映射。 */
public interface TomStorageMultiItemHandlerAccess {
    /** 记录指定子处理器对应的世界与方块坐标。 */
    void storageConsolidator$recordLocation(IItemHandler handler, Level level, BlockPos pos);

    /** 查询指定子处理器对应的世界与方块坐标，未知时返回 null。 */
    TomStorageSourceLocation storageConsolidator$getLocation(IItemHandler handler);

    /** 消费一次“已清空待同步直连坐标”的标记，避免在空闲 tick 重复扫描。 */
    boolean storageConsolidator$consumeLocationSyncNeeded();

    /** 在原版注入路径完成记录后清除待同步标记。 */
    void storageConsolidator$markLocationsSynced();
}
