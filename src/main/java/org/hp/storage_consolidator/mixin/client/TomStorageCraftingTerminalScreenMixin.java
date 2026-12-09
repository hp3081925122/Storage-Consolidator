package org.hp.storage_consolidator.mixin.client;

import com.tom.storagemod.screen.CraftingTerminalScreen;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import org.hp.storage_consolidator.access.TomStorageTerminalScreenAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@OnlyIn(Dist.CLIENT)
@Mixin(value = CraftingTerminalScreen.class, remap = false)
public abstract class TomStorageCraftingTerminalScreenMixin {
    @Unique
    private int storageConsolidator$buttonSpace;

    @ModifyVariable(method = "setButtonsPos", at = @At("STORE"), ordinal = 0)
    private int storageConsolidator$captureButtonSpace(int space) {
        storageConsolidator$buttonSpace = space;
        return space;
    }

    @Inject(method = "setButtonsPos", at = @At("TAIL"))
    private void storageConsolidator$repositionAfterCraftingLayout(CallbackInfo callbackInfo) {
        if ((Object) this instanceof TomStorageTerminalScreenAccess screenAccess) {
            screenAccess.storageConsolidator$updateConsolidateButtonPosition(storageConsolidator$buttonSpace);
        }
    }
}
