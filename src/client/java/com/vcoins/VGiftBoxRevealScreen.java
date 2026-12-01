package com.vcoins;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * Lightweight non-pausing overlay shown when a player unseals a physical Veloria Gift Chest
 * directly in the world (right-click in hand or {@code /giftbox open}).
 */
public final class VGiftBoxRevealScreen extends Screen {
    private static final int STAGE_W = 346;
    private static final int STAGE_H = 222;

    private final GiftBoxEventPayload initialPayload;
    private final VeloriaGiftBoxVisuals.OpeningStage stage = new VeloriaGiftBoxVisuals.OpeningStage();
    private final long clockOrigin = System.nanoTime();
    private boolean started;

    public VGiftBoxRevealScreen(GiftBoxEventPayload payload) {
        super(Component.translatable("vcoins.gift.atelier_title"));
        this.initialPayload = payload;
    }

    private long animationMillis() {
        return (System.nanoTime() - clockOrigin) / 1_000_000L;
    }

    @Override
    protected void init() {
        super.init();
        if (!started) {
            started = true;
            stage.start(initialPayload, animationMillis());
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        g.fill(0, 0, this.width, this.height, 0x8805040B);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        super.extractRenderState(g, mouseX, mouseY, delta);
        if (!stage.isActive()) {
            onClose();
            return;
        }
        int x = (this.width - STAGE_W) / 2;
        int y = (this.height - STAGE_H) / 2;
        stage.render(g, this.font, x, y, STAGE_W, STAGE_H, mouseX, mouseY, animationMillis());
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        if (stage.handleAdvanceOrClose(animationMillis())) {
            if (!stage.isActive()) {
                onClose();
            }
            return true;
        }
        return super.mouseClicked(click, doubled);
    }

    @Override
    public boolean keyPressed(KeyEvent keyInput) {
        if (keyInput.isEscape()) {
            stage.close();
            onClose();
            return true;
        }
        if (keyInput.key() == InputConstants.KEY_SPACE
                || keyInput.key() == InputConstants.KEY_RETURN
                || keyInput.key() == InputConstants.KEY_NUMPADENTER) {
            stage.handleAdvanceOrClose(animationMillis());
            if (!stage.isActive()) {
                onClose();
            }
            return true;
        }
        return super.keyPressed(keyInput);
    }
}
