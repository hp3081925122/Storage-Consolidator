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
import org.hp.storage_consolidator.compat.StarOptimizedCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在 Tom's Storage 1.20.1 连接器扫描相邻容器时记录每个库存处理器的真实方块坐标，并兼容 Star Optimized 的 updateServer 覆写。 */
@Mixin(value = InventoryConnectorBlockEntity.class, priority = 1100, remap = false)
public abstract class TomStorageInventoryConnectorMixin implements TomStorageInventoryConnectorAccess {
    @Shadow
    private MultiItemHandler handlers;

    @Unique
    private BlockPos storageConsolidator$pendingDirectPos;

    @Unique
    private boolean storageConsolidator$directRecordedThisTick;

    @Inject(method = "updateServer", at = @At("HEAD"))
    private void storageConsolidator$beforeUpdateServer(CallbackInfo ci) {
        storageConsolidator$pendingDirectPos = null;
        storageConsolidator$directRecordedThisTick = false;
    }

    @ModifyArg(
            method = "updateServer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;",
                    remap = true
            ),
            index = 0,
            require = 0,
            expect = 0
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
            index = 0,
            require = 0,
            expect = 0
    )
    private LazyOptional<IItemHandler> storageConsolidator$recordDirectHandler(LazyOptional<IItemHandler> optional) {
        storageConsolidator$directRecordedThisTick = true;
        BlockPos pos = storageConsolidator$pendingDirectPos;
        storageConsolidator$pendingDirectPos = null;
        Level level = ((BlockEntity) (Object) this).getLevel();
        if (pos != null && level != null && optional != null) {
            optional.ifPresent(handler -> storageConsolidator$recordHandlerLocation(handler, level, pos));
        }
        return optional;
    }

    @Inject(method = "updateServer", at = @At("TAIL"))
    private void storageConsolidator$afterUpdateServer(CallbackInfo ci) {
        if (!(handlers instanceof TomStorageMultiItemHandlerAccess access)) {
            return;
        }
        if (storageConsolidator$directRecordedThisTick) {
            access.storageConsolidator$markLocationsSynced();
            return;
        }
        if (!access.storageConsolidator$consumeLocationSyncNeeded()) {
            return;
        }
        BlockEntity connector = (BlockEntity) (Object) this;
        Level level = connector.getLevel();
        if (level == null || level.isClientSide) {
            return;
        }
        // 原版直连注入未触发时，尝试从 Star Optimized 的 tsso$cachedInvs 缓存补录直连容器坐标。
        StarOptimizedCompat.syncConnectorDirectLocations(connector, level, access);
    }

    @Override
    public void storageConsolidator$recordHandlerLocation(IItemHandler handler, Level level, BlockPos pos) {
        if (handlers instanceof TomStorageMultiItemHandlerAccess access) {
            access.storageConsolidator$recordLocation(handler, level, pos);
        }
    }
}
