package org.hp.storage_consolidator.mixin;

import com.tom.storagemod.tile.AbstractInventoryCableConnectorBlockEntity;
import com.tom.storagemod.tile.InventoryConnectorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.items.IItemHandler;
import org.hp.storage_consolidator.access.TomStorageInventoryConnectorAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 记录线缆连接器与过滤线缆连接器所指容器的真实方块坐标，并同步到主连接器。 */
@Mixin(value = AbstractInventoryCableConnectorBlockEntity.class, remap = false)
public abstract class TomStorageCableConnectorMixin {
    @Shadow
    protected InventoryConnectorBlockEntity master;

    @Unique
    private BlockPos storageConsolidator$pointedPos;

    @Inject(
            method = "updateServer",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/tom/storagemod/tile/AbstractInventoryCableConnectorBlockEntity;getPointedAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Lnet/minecraftforge/common/util/LazyOptional;"
            )
    )
    private void storageConsolidator$resetPointedPos(CallbackInfo ci) {
        storageConsolidator$pointedPos = null;
    }

    @Inject(method = "getPointedAt", at = @At("HEAD"))
    private void storageConsolidator$capturePointedPos(
            BlockPos pos,
            Direction side,
            CallbackInfoReturnable<LazyOptional<IItemHandler>> cir
    ) {
        storageConsolidator$pointedPos = pos != null ? pos.immutable() : null;
    }

    @Inject(method = "getPointedAtHandler", at = @At("RETURN"))
    private void storageConsolidator$recordLinkedHandlerLocation(CallbackInfoReturnable<LazyOptional<IItemHandler>> cir) {
        BlockPos pos = storageConsolidator$pointedPos;
        Level level = ((BlockEntity) (Object) this).getLevel();
        if (pos != null && level != null && master instanceof TomStorageInventoryConnectorAccess connectorAccess) {
            LazyOptional<IItemHandler> result = cir.getReturnValue();
            if (result != null) {
                result.ifPresent(handler -> connectorAccess.storageConsolidator$recordHandlerLocation(handler, level, pos));
            }
        }
    }
}
