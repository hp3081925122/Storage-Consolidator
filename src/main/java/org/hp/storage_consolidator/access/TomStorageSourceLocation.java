package org.hp.storage_consolidator.access;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/** 记录 1.20.1 Tom's Storage 库存来源对应的世界与方块坐标。 */
public record TomStorageSourceLocation(Level level, BlockPos pos) {
}
