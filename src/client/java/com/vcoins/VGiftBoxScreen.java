package com.vcoins;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

public final class VGiftBoxScreen extends VeloriaContainerScreen<VGiftBoxMenu> {
    private static final long PURCHASE_FX_MS = 960L;

    private final List<Button> actions = new ArrayList<>();
    private Button backButton;
    private Button openAnotherButton;
    private final float[] hoverLerp = new float[5];
    private long lastFrameNs = System.nanoTime();

    private final List<VeloriaGiftBoxVisuals.PurchaseBurst> purchaseBursts = new ArrayList<>();
    private final VeloriaGiftBoxVisuals.OpeningStage openingStage = new VeloriaGiftBoxVisuals.OpeningStage();

    private final long clockOrigin = System.nanoTime();
    private long animationMillis() {
        return (System.nanoTime() - clockOrigin) / 1_000_000L;
    }

    private int revision;
    private long sent;
    private boolean pending;

    public VGiftBoxScreen(VGiftBoxMenu menu, Inventory inventory, Component title) {
        super(menu, inventory, title, 358, 262);
        titleLabelX = inventoryLabelX = 1000;
    }

    public void handleGiftEvent(GiftBoxEventPayload payload) {
        long now = animationMillis();
        pending = false;
        if (!payload.opened()) {
            int tier = Math.clamp(payload.tier(), 0, 4);
            purchaseBursts.add(new VeloriaGiftBoxVisuals.PurchaseBurst(tier, now));
            if (purchaseBursts.size() > 8) {
                purchaseBursts.removeFirst();
            }
            if (minecraft != null && minecraft.getSoundManager() != null) {
                minecraft.getSoundManager().play(SimpleSoundInstance.forUI(
                        SoundEvents.AMETHYST_BLOCK_RESONATE, 1.05f + tier * 0.08f, 0.85f));
                minecraft.getSoundManager().play(SimpleSoundInstance.forUI(
                        SoundEvents.ANVIL_USE, 1.45f + tier * 0.05f, 0.35f));
                minecraft.getSoundManager().play(SimpleSoundInstance.forUI(
                        SoundEvents.CHISELED_BOOKSHELF_INSERT_ENCHANTED, 1.20f + tier * 0.06f, 0.80f));
            }
        } else {
            openingStage.start(payload, now);
        }
    }

    @Override
    protected void init() {
        super.init();
        actions.clear();
        revision = menu.value(5);

        backButton = addRenderableWidget(VeloriaButton.create(Component.translatable("fortuna.back"), b -> {
            if (openingStage.isActive()) {
                openingStage.close();
            } else {
                ClientPlayNetworking.send(new OpenShopPayload());
            }
        }).bounds(leftPos + 12, topPos + 10, 50, 18).build());

        for (int i = 0; i < 5; i++) {
            final int tier = i;
            int bx = leftPos + 12 + i * 68;
            actions.add(addRenderableWidget(VeloriaButton.create(Component.translatable("vcoins.gift.buy"), b -> send(tier))
                    .bounds(bx, topPos + 148, 62, 18)
                    .tooltip(Tooltip.create(Component.translatable("vcoins.gift.tier_odds", VGiftBox.odds(tier))
                            .append("\n").append(Component.translatable("vcoins.gift.pool_hint"))
                            .append("\n\n").append(Component.translatable("vcoins.gift.history." + tier + ".1"))
                            .append("\n").append(Component.translatable("vcoins.gift.history." + tier + ".2"))
                            .append("\n").append(Component.translatable("vcoins.gift.jackpot_item",
                                    new ItemStack(VGiftBox.jackpot(tier)).getHoverName()))))
                    .build()));
            actions.add(addRenderableWidget(VeloriaButton.create(Component.translatable("vcoins.gift.open"), b -> send(tier + 5))
                    .bounds(bx, topPos + 169, 62, 18).build()));
        }

        openAnotherButton = addRenderableWidget(VeloriaButton.create(
                Component.translatable("vcoins.gift.open_another", 0),
                b -> {
                    int t = openingStage.tier();
                    if (menu.value(t) > 0) {
                        send(t + 5);
                    }
                })
                .bounds(leftPos + imageWidth - 106, topPos + 196, 92, 18)
                .build());
        openAnotherButton.visible = false;
        lastFrameNs = System.nanoTime();
    }

    private void send(int action) {
        if (pending || minecraft == null || minecraft.gameMode == null) return;
        pending = true;
        sent = animationMillis();
        minecraft.gameMode.handleInventoryButtonClick(menu.containerId, action);
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        long now = animationMillis();
        if (menu.value(5) != revision) {
            revision = menu.value(5);
            pending = false;
        }
        if (pending && now - sent > 3000) pending = false;

        boolean stageActive = openingStage.isActive();
        long balance = minecraft.player == null ? 0 : VCoinsState.getClientCoins(minecraft.player.getUUID());
        for (int i = 0; i < 5; i++) {
            Button buyBtn = actions.get(i * 2);
            Button openBtn = actions.get(i * 2 + 1);
            buyBtn.visible = !stageActive;
            openBtn.visible = !stageActive;
            buyBtn.active = !stageActive && !pending && balance >= VGiftBox.PRICES[i];
            openBtn.active = !stageActive && !pending && menu.value(i) > 0;
        }

        if (openAnotherButton != null) {
            int remaining = stageActive ? menu.value(openingStage.tier()) : 0;
            boolean showOpenNext = stageActive && openingStage.isShowcaseReady(now) && remaining > 0;
            openAnotherButton.visible = showOpenNext;
            openAnotherButton.active = showOpenNext && !pending;
            if (showOpenNext) {
                openAnotherButton.setMessage(Component.translatable("vcoins.gift.open_another", remaining));
            }
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
        super.extractBackground(g, mx, my, delta);
        long nowNs = System.nanoTime();
        float dt = Math.clamp((nowNs - lastFrameNs) * 1e-9f, 0f, 0.1f);
        lastFrameNs = nowNs;
        long nowMs = animationMillis();
        boolean reduced = VCoinsPurchaseConfirm.isReducedMotion();

        // 1. Royal Obsidian & Gold Atelier frame
        InventoryTextures.panel(g, leftPos, topPos, imageWidth, imageHeight);
        g.fill(leftPos + 8, topPos + 34, leftPos + imageWidth - 8, topPos + 35, 0x44E5C278);

        g.centeredText(font, Component.translatable("vcoins.gift.atelier_title"), leftPos + imageWidth / 2, topPos + 10, 0xFFF4DFAC);
        long balance = minecraft.player == null ? 0 : VCoinsState.getClientCoins(minecraft.player.getUUID());
        int balanceX = leftPos + imageWidth / 2;
        int balanceY = topPos + 22;
        g.centeredText(font, Component.translatable("vcoins.balance", String.format(Locale.ROOT, "%,d", balance)),
                balanceX, balanceY, 0xFFE8B829);

        if (openingStage.isActive()) {
            return;
        }

        // Aggregate active purchase hinged-seal & forge bounce animations
        float[] purchaseScaleX = {1f, 1f, 1f, 1f, 1f};
        float[] purchaseScaleY = {1f, 1f, 1f, 1f, 1f};
        float[] purchaseHingeOpen = new float[5];
        float[] purchaseBadgeFlash = new float[5];
        Iterator<VeloriaGiftBoxVisuals.PurchaseBurst> it = purchaseBursts.iterator();
        while (it.hasNext()) {
            var burst = it.next();
            long age = nowMs - burst.startMs();
            if (age > PURCHASE_FX_MS) {
                it.remove();
                continue;
            }
            int t = burst.tier();
            if (!reduced) {
                // Chest opens slightly on hinges (0..200ms) to receive arcing coin energy, then snaps shut (200..420ms)!
                if (age < 200L) {
                    purchaseHingeOpen[t] = Math.max(purchaseHingeOpen[t], VeloriaMenuEffects.easeOut(age / 200f) * 0.42f);
                } else if (age <= 430L) {
                    float closeP = (age - 200f) / 230f;
                    purchaseHingeOpen[t] = Math.max(purchaseHingeOpen[t], (1f - VeloriaMenuEffects.easeOut(closeP)) * 0.42f);
                }
                if (age >= 360L && age <= 760L) {
                    float p = (age - 360f) / 400f;
                    float wave = (float) (Math.sin(p * Math.PI * 2.0) * (1.0 - p));
                    purchaseScaleX[t] += 0.14f * wave;
                    purchaseScaleY[t] -= 0.12f * wave;
                }
            }
            if (age >= 240L) {
                float bp = 1f - (age - 240f) / (PURCHASE_FX_MS - 240f);
                purchaseBadgeFlash[t] = Math.max(purchaseBadgeFlash[t], Math.clamp(bp, 0f, 1f));
            }
        }

        // 2. Render 5 Connected 2.5D-Hinged Treasure Chest Pedestals
        for (int i = 0; i < 5; i++) {
            int cardX = leftPos + 12 + i * 68;
            int cardY = topPos + 40;
            int cardW = 62;
            int cardH = 104;
            int cx = cardX + cardW / 2;
            int cy = cardY + 46;
            int color = VeloriaGiftBoxVisuals.TIER_COLORS[i];
            int owned = menu.value(i);

            boolean cardHovered = mx >= cardX && mx < cardX + cardW && my >= cardY && my < cardY + cardH;
            boolean openBtnHovered = i * 2 + 1 < actions.size() && actions.get(i * 2 + 1).isHovered() && owned > 0;
            float targetHover = (cardHovered || openBtnHovered) ? 1f : 0f;
            hoverLerp[i] += (targetHover - hoverLerp[i]) * Math.min(1f, dt * 11f);
            float h = reduced ? (targetHover > 0.5f ? 1f : 0f) : hoverLerp[i];

            int bg = cardHovered ? 0xCC1C1833 : 0xB8131024;
            g.fill(cardX, cardY, cardX + cardW, cardY + cardH, bg);
            int border = h > 0.08f
                    ? VeloriaCardVfx.tint(0.65f + 0.35f * h, color)
                    : (owned > 0 ? VeloriaCardVfx.tint(0.60f, color) : 0xFF3E3852);
            InventoryTextures.frame(g, cardX, cardY, cardW, cardH, border);
            g.fill(cardX + 2, cardY + 2, cardX + cardW - 2, cardY + 4, VeloriaCardVfx.tint(0.75f, color));

            g.centeredText(font, Component.translatable("vcoins.gift.tier_label", i + 1), cx, cardY + 7, 0xFF000000 | color);

            // Pure-tinted rotating arcane seal on hover or Tier 5
            if (!reduced && (h > 0.02f || i == 4 || purchaseBadgeFlash[i] > 0.05f)) {
                float sealAlpha = Math.max(i == 4 ? 0.16f : 0f, Math.max(h * 0.42f, purchaseBadgeFlash[i] * 0.65f));
                float sealSpin = nowMs * (i == 4 ? 0.0006f : 0.0010f);
                VeloriaCardVfx.layer(g, VeloriaGiftBoxVisuals.SEAL_WHITE, cx, cy,
                        54f + h * 7f, 54f + h * 7f, sealSpin, sealAlpha, color, 256);
            }

            // Connected hinged peek on hover (35% open on hinges — never detached!) + anticipation rock
            float idleBob = reduced ? 0f : (float) Math.sin(nowMs * 0.0028 + i * 0.9) * 1.4f;
            float liftY = idleBob + h * 2.2f;
            float rockAngle = (!reduced && openBtnHovered)
                    ? (float) Math.sin(nowMs * 0.032) * 0.055f
                    : 0f;
            float hingeOpen = Math.max(h * 0.35f, purchaseHingeOpen[i]);
            float baseSize = 51f * (1f + h * 0.07f);

            VeloriaCardVfx.glow(g, cx, cy + 2f - liftY, 54f + h * 14f,
                    0.24f + h * 0.26f + purchaseBadgeFlash[i] * 0.35f, color);
            VeloriaGiftBoxVisuals.drawHingedChest(g, i, cx, cy - liftY,
                    baseSize * purchaseScaleX[i], baseSize * purchaseScaleY[i], hingeOpen, rockAngle, 1.0f);

            // Star glint on center lock jewel when hovered
            if (!reduced && h > 0.08f) {
                float glint = 0.65f + 0.35f * (float) Math.sin(nowMs * 0.007 + i);
                VeloriaCardVfx.sparkle(g, cx, cy + 2f - liftY, 15f * h, nowMs * 0.002f, h * glint * 0.85f, 0xFFFFFF);
            }

            // Rising stardust motes when hovered or owned
            if (!reduced && (h > 0.05f || owned > 0)) {
                int motes = h > 0.05f ? 4 : 2;
                float moteStrength = h > 0.05f ? h : 0.35f;
                for (int m = 0; m < motes; m++) {
                    float phase = ((nowMs * 0.00085f) + m * 0.27f + i * 0.13f) % 1f;
                    float mxOff = (float) Math.sin(phase * 5.0 + m * 2.1) * 16f;
                    float myOff = 12f - phase * 34f;
                    float ma = (float) Math.sin(phase * Math.PI) * moteStrength;
                    VeloriaCardVfx.sparkle(g, cx + mxOff, cy + myOff, 8f, phase * 3f, ma * 0.85f,
                            m % 2 == 0 ? 0xFFFFFF : color);
                }
            }

            g.centeredText(font, Component.literal(compactPrice(VGiftBox.PRICES[i])), cx, cardY + 76, 0xFFF2DFB0);

            int pillY = cardY + 88;
            int pillBg = purchaseBadgeFlash[i] > 0.02f
                    ? VeloriaCardVfx.tint(0.35f + 0.45f * purchaseBadgeFlash[i], color)
                    : (owned > 0 ? 0x55294032 : 0x441B1829);
            g.fill(cardX + 5, pillY - 2, cardX + cardW - 5, pillY + 10, pillBg);
            int ownedColor = owned > 0 ? 0xFF8FF2A8 : 0xFF9E97B0;
            g.centeredText(font, Component.translatable("vcoins.gift.owned", owned), cx, pillY, ownedColor);
        }

        // 3. Purchase Forging VFX Overlay
        renderPurchaseEffects(g, balanceX, balanceY + 4, nowMs, reduced);

        // 4. Footer value bands & guidance
        g.fill(leftPos + 12, topPos + 194, leftPos + imageWidth - 12, topPos + 252, 0x660B0917);
        InventoryTextures.frame(g, leftPos + 12, topPos + 194, imageWidth - 24, 58, 0x448A7045);
        g.centeredText(font, Component.translatable("vcoins.gift.value_bands"), leftPos + imageWidth / 2, topPos + 201, 0xFFE5D4A4);
        g.centeredText(font, Component.translatable("vcoins.gift.tradeable"), leftPos + imageWidth / 2, topPos + 216, 0xFF8FE0A6);
        g.centeredText(font, Component.translatable("vcoins.gift.menu_hint"), leftPos + imageWidth / 2, topPos + 234, 0xFFB9B2CB);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        if (openingStage.isActive()) {
            long nowMs = animationMillis();
            int remaining = menu.value(openingStage.tier());
            boolean showOpenNext = openingStage.isShowcaseReady(nowMs) && remaining > 0;
            if (openAnotherButton != null) {
                openAnotherButton.visible = showOpenNext;
                openAnotherButton.active = showOpenNext && !pending;
                if (showOpenNext) {
                    openAnotherButton.setMessage(Component.translatable("vcoins.gift.open_another", remaining));
                }
            }
        } else if (openAnotherButton != null) {
            openAnotherButton.visible = false;
        }

        super.extractRenderState(g, mouseX, mouseY, delta);

        if (openingStage.isActive()) {
            long nowMs = animationMillis();
            openingStage.render(g, font, leftPos + 6, topPos + 36, imageWidth - 12, imageHeight - 42,
                    mouseX, mouseY, nowMs);
            if (openAnotherButton != null && openAnotherButton.visible) {
                openAnotherButton.extractRenderState(g, mouseX, mouseY, delta);
            }
        }
    }

    private void renderPurchaseEffects(GuiGraphicsExtractor g, float coinSrcX, float coinSrcY,
                                       long nowMs, boolean reduced) {
        for (var burst : purchaseBursts) {
            long age = nowMs - burst.startMs();
            if (age < 0 || age > PURCHASE_FX_MS) continue;
            int t = burst.tier();
            int color = VeloriaGiftBoxVisuals.TIER_COLORS[t];
            float targetX = leftPos + 12 + t * 68 + 31f;
            float targetY = topPos + 86f;

            if (!reduced) {
                for (int c = 0; c < 5; c++) {
                    float cp = (age - c * 28f) / 220f;
                    if (cp <= 0f || cp >= 1f) continue;
                    float ease = VeloriaMenuEffects.easeOut(cp);
                    float x = coinSrcX + (targetX - coinSrcX) * ease;
                    float y = coinSrcY + (targetY - coinSrcY) * ease - (float) Math.sin(cp * Math.PI) * 24f;
                    VeloriaCardVfx.glow(g, x, y, 16f, 0.75f, 0xFFD700);
                    VeloriaCardVfx.sparkle(g, x, y, 11f, cp * 5f, 0.95f, 0xFFF8CC);
                }

                if (age >= 200L && age <= 660L) {
                    float wp = (age - 200f) / 460f;
                    float wSize = 26f + (float) Math.sqrt(wp) * 76f;
                    VeloriaCardVfx.layer(g, VeloriaGiftBoxVisuals.SHOCKWAVE, targetX, targetY,
                            wSize, wSize, 0f, (1f - wp) * 0.85f, color, 256);
                    if (wp < 0.55f) {
                        VeloriaCardVfx.coreStar(g, targetX, targetY + 2f, 32f, wp * 2f,
                                (1f - wp / 0.55f) * 0.90f, 0xFFFFFF, t == 4);
                    }
                }
            }

            if (age >= 240L) {
                float fp = (age - 240f) / (PURCHASE_FX_MS - 240f);
                float rise = reduced ? 10f : VeloriaMenuEffects.easeOut(Math.min(1f, fp * 1.4f)) * 18f;
                float alpha = fp < 0.65f ? 1f : (1f - (fp - 0.65f) / 0.35f);
                int textArgb = VeloriaCardVfx.tint(Math.clamp(alpha, 0f, 1f), 0x8FF2A8);
                if ((textArgb >>> 24) > 8) {
                    g.centeredText(font, Component.literal("✦ +1"), Math.round(targetX),
                            Math.round(topPos + 124f - rise), textArgb);
                }
            }
        }
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent click, boolean doubled) {
        if (openingStage.isActive()) {
            double mx = click.x();
            double my = click.y();
            if (backButton != null && backButton.isMouseOver(mx, my)) {
                return super.mouseClicked(click, doubled);
            }
            if (openAnotherButton != null && openAnotherButton.visible && openAnotherButton.isMouseOver(mx, my)) {
                return super.mouseClicked(click, doubled);
            }
            if (openingStage.handleAdvanceOrClose(animationMillis())) {
                containerTick();
                return true;
            }
        }
        return super.mouseClicked(click, doubled);
    }

    @Override
    public boolean keyPressed(KeyEvent keyInput) {
        if (openingStage.isActive()) {
            if (keyInput.isEscape()) {
                openingStage.close();
                containerTick();
                return true;
            }
            if (keyInput.key() == InputConstants.KEY_SPACE
                    || keyInput.key() == InputConstants.KEY_RETURN
                    || keyInput.key() == InputConstants.KEY_NUMPADENTER) {
                openingStage.handleAdvanceOrClose(animationMillis());
                containerTick();
                return true;
            }
        }
        return super.keyPressed(keyInput);
    }

    private static String compactPrice(long v) {
        if (v >= 1_000_000L && v % 1_000_000L == 0L) {
            return (v / 1_000_000L) + "M";
        }
        if (v >= 1_000L && v % 1_000L == 0L) {
            return (v / 1_000L) + "K";
        }
        return String.format(Locale.ROOT, "%,d", v);
    }
}
