package org.hp.storage_consolidator.mixin;

import com.tom.storagemod.util.IProxy;
import com.tom.storagemod.util.MultiItemHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraftforge.items.IItemHandler;
import org.hp.storage_consolidator.access.TomStorageMultiItemHandlerAccess;
import org.hp.storage_consolidator.access.TomStorageSourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.IdentityHashMap;
import java.util.Map;

/** 在 MultiItemHandler 刷新周期内维护各子处理器对应的真实方块位置。 */
@Mixin(value = MultiItemHandler.class, remap = false)
public abstract class TomStorageMultiItemHandlerMixin implements TomStorageMultiItemHandlerAccess {
    @Unique
    private final Map<IItemHandler, TomStorageSourceLocation> storageConsolidator$locations = new IdentityHashMap<>();

    @Inject(method = "clear", at = @At("HEAD"))
    private void storageConsolidator$clearLocations(CallbackInfo ci) {
        storageConsolidator$locations.clear();
    }

    @Override
    public void storageConsolidator$recordLocation(IItemHandler handler, Level level, BlockPos pos) {
        if (handler == null || level == null || pos == null) {
            return;
        }
        TomStorageSourceLocation location = new TomStorageSourceLocation(level, pos.immutable());
        storageConsolidator$locations.put(handler, location);
        try {
            IItemHandler resolved = IProxy.resolve(handler);
            if (resolved != null && resolved != handler && !(resolved instanceof MultiItemHandler)) {
                storageConsolidator$locations.put(resolved, location);
            }
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public TomStorageSourceLocation storageConsolidator$getLocation(IItemHandler handler) {
        return handler == null ? null : storageConsolidator$locations.get(handler);
    }
}
