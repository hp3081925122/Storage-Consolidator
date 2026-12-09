package org.hp.storage_consolidator.access;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraftforge.items.IItemHandler;

/** 允许线缆连接器将所指容器的真实坐标写入主库存连接器的 MultiItemHandler。 */
public interface TomStorageInventoryConnectorAccess {
    /** 将连接器网络内的外部库存处理器与其真实方块坐标绑定。 */
    void storageConsolidator$recordHandlerLocation(IItemHandler handler, Level level, BlockPos pos);
}
