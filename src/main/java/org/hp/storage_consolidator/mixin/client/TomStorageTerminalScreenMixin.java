package org.hp.storage_consolidator.mixin.client;

import com.tom.storagemod.gui.AbstractStorageTerminalScreen;
import com.tom.storagemod.gui.GuiButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.hp.storage_consolidator.Storage_consolidator;
import org.hp.storage_consolidator.access.TomStorageTerminalScreenAccess;
import org.hp.storage_consolidator.network.ConsolidateRequestPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = AbstractStorageTerminalScreen.class, remap = false)
public abstract class TomStorageTerminalScreenMixin extends Screen implements TomStorageTerminalScreenAccess {
    @Shadow
    protected GuiButton buttonSortingType;

    @Shadow
    protected GuiButton buttonTallMode;

    @Shadow
    protected boolean tallMode;

    @Unique
    private Button storageConsolidator$consolidateButton;

    protected TomStorageTerminalScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = {"init()V", "m_7856_()V"}, at = @At("TAIL"), require = 1, allow = 1)
    private void storageConsolidator$addConsolidateButton(CallbackInfo callbackInfo) {
        int buttonWidth = 16;
        int buttonHeight = 16;
        int buttonX = buttonTallMode.getX();
        int buttonY = buttonTallMode.getY() + 18;
        Component label = Component.translatable("button.storage_consolidator.consolidate");
        storageConsolidator$consolidateButton = addRenderableWidget(Button.builder(
                label,
                button -> ConsolidateRequestPayload.sendToServer()
        ).bounds(buttonX, buttonY, buttonWidth, buttonHeight).tooltip(Tooltip.create(label)).build());
        Storage_consolidator.LOGGER.debug(
                "Restored consolidate button after terminal init: screen={}, tallMode={}, tallModePos=({},{}), button=({},{}), size={}x{}",
                getClass().getName(), tallMode, buttonTallMode.getX(), buttonTallMode.getY(), buttonX, buttonY, buttonWidth, buttonHeight
        );
    }

    @Override
    public void storageConsolidator$updateConsolidateButtonPosition(int maxBottomY) {
        if (storageConsolidator$consolidateButton == null || buttonTallMode == null) {
            return;
        }
        int nextX = buttonTallMode.getX();
        int nextY = buttonTallMode.getY() + 18;
        if (nextY + 18 > maxBottomY) {
            nextY = buttonSortingType != null ? buttonSortingType.getY() : buttonTallMode.getY();
            nextX -= 18;
        }
        storageConsolidator$consolidateButton.setPosition(nextX, nextY);
        Storage_consolidator.LOGGER.debug(
                "Repositioned consolidate button: screen={}, tallMode={}, tallModePos=({},{}), button=({},{}), maxBottomY={}",
                getClass().getName(), tallMode, buttonTallMode.getX(), buttonTallMode.getY(), nextX, nextY, maxBottomY
        );
    }
}
