package org.hp.storage_consolidator.mixin;

import com.tom.storagemod.tile.InventoryConnectorBlockEntity;
import com.tom.storagemod.util.MultiItemHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.items.IItemHandler;
import org.hp.storage_consolidator.access.TomStorageInventoryConnectorAccess;
import org.hp.storage_consolidator.access.TomStorageMultiItemHandlerAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** 在 Tom's Storage 1.20.1 连接器扫描相邻容器时记录每个库存处理器的真实方块坐标。 */
@Mixin(value = InventoryConnectorBlockEntity.class, remap = false)
public abstract class TomStorageInventoryConnectorMixin implements TomStorageInventoryConnectorAccess {
    @Shadow
    private MultiItemHandler handlers;

    @Unique
    private BlockPos storageConsolidator$pendingDirectPos;

    @ModifyArg(
            method = "updateServer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;",
                    remap = true
            ),
            index = 0
    )
    private BlockPos storageConsolidator$captureDirectPos(BlockPos pos) {
        storageConsolidator$pendingDirectPos = pos;
        return pos;
    }

    @ModifyArg(
            method = "updateServer",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/tom/storagemod/util/MultiItemHandler;add(Lnet/minecraftforge/common/util/LazyOptional;)V",
                    ordinal = 3
            ),
            index = 0
    )
    private LazyOptional<IItemHandler> storageConsolidator$recordDirectHandler(LazyOptional<IItemHandler> optional) {
        BlockPos pos = storageConsolidator$pendingDirectPos;
        storageConsolidator$pendingDirectPos = null;
        Level level = ((BlockEntity) (Object) this).getLevel();
        if (pos != null && level != null && optional != null) {
            optional.ifPresent(handler -> storageConsolidator$recordHandlerLocation(handler, level, pos));
        }
        return optional;
    }

    @Override
    public void storageConsolidator$recordHandlerLocation(IItemHandler handler, Level level, BlockPos pos) {
        if (handlers instanceof TomStorageMultiItemHandlerAccess access) {
            access.storageConsolidator$recordLocation(handler, level, pos);
        }
    }
}
