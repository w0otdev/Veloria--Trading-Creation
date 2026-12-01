package com.vcoins;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;

/**
 * Connected 2.5D-hinged Fantasy Treasure Chest renderer and multi-stage Purchase / Unsealing
 * cinematics for Veloria Gift Chests.
 *
 * <p>When a chest opens, its lid pivots backward in 3D pitch (foreshortening vertically without
 * sideways roll) while remaining physically attached to the chest body via a hand-painted 3D
 * beveled perspective cavity — never detaching into mid-air.</p>
 */
public final class VeloriaGiftBoxVisuals {
    public static final int[] TIER_COLORS = {
            0x69B3C0, // Tier 1: Frost Rune Cyan
            0x70C06F, // Tier 2: Wayfarer Emerald
            0x648BF2, // Tier 3: Abyssal Sapphire
            0xC069F3, // Tier 4: End Citadel Amethyst
            0xF8BF48  // Tier 5: Imperial Royal Gold
    };

    public static final int[] QUALITY_COLORS = {
            0x8FBAD9, // 0: Basic
            0x62E689, // 1: Fine
            0xCF78FF, // 2: Rare / Great
            0xFFD447  // 3: JACKPOT
    };

    private static final Identifier[] CLOSED_CHESTS = new Identifier[5];
    private static final Identifier[] BODIES = new Identifier[5];
    private static final Identifier[] LIDS = new Identifier[5];
    private static final Identifier[] CAVITIES = new Identifier[5];

    static final Identifier SEAL_WHITE = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_seal_white.png");
    static final Identifier BURST_RAYS = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_burst_rays.png");
    static final Identifier SHOCKWAVE = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_shockwave.png");

    private static final Identifier[] REWARD_CARDS = {
            Identifier.fromNamespaceAndPath("vcoins", "textures/gui/card_front.png"),
            Identifier.fromNamespaceAndPath("vcoins", "textures/gui/card_legend_front.png"),
            Identifier.fromNamespaceAndPath("vcoins", "textures/gui/card_mythic_front.png")
    };

    static {
        for (int i = 0; i < 5; i++) {
            CLOSED_CHESTS[i] = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_chest_" + i + ".png");
            CAVITIES[i] = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_cavity_" + i + ".png");
            if (i < 4) {
                BODIES[i] = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_" + i + "_base.png");
                LIDS[i] = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_" + i + "_lid.png");
            } else {
                BODIES[4] = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_4_body_aligned.png");
                LIDS[4] = Identifier.fromNamespaceAndPath("vcoins", "textures/gui/gift_4_lid_aligned.png");
            }
        }
    }

    private VeloriaGiftBoxVisuals() {}

    /**
     * Renders a sealed Veloria Gift Chest inside a standard 16x16 inventory/shop slot,
     * replacing the vanilla Shulker Box sprite while preserving stack overlays & tooltips.
     */
    public static void renderSlotChest(GuiGraphicsExtractor g, int tier, int x, int y) {
        int clamped = Math.clamp(tier, 0, 4);
        boolean reduced = VCoinsPurchaseConfirm.isReducedMotion();
        double t = System.nanoTime() * 1e-9;
        float pulse = reduced ? 0.85f : 0.78f + 0.22f * (float) Math.sin(t * 2.6 + clamped * 0.9);
        float cx = x + 8f;
        float cy = y + 8f;
        VeloriaCardVfx.glow(g, cx, cy + 0.5f, 19f, 0.26f * pulse, TIER_COLORS[clamped]);
        drawHingedChest(g, clamped, cx, cy, 18.5f, 18.5f, 0f, 0f, 1.0f);
        if (clamped == 4 && !reduced) {
            float sp = 0.5f + 0.5f * (float) Math.sin(t * 4.2);
            VeloriaCardVfx.sparkle(g, cx + 4.5f, cy - 4.5f, 6.0f, (float) t, 0.55f * sp, 0xFFF6C2);
        }
    }

    /**
     * Draws a connected 2.5D-hinged Treasure Chest centered at {@code (cx, cy)}.
     *
     * @param openProgress {@code 0.0} = sealed shut, {@code 1.0} = hinged wide open with 3D beveled interior
     */
    public static void drawHingedChest(GuiGraphicsExtractor g, int tier, float cx, float cy,
                                       float width, float height, float openProgress, float rockAngle, float alpha) {
        if (alpha <= 0.01f || width <= 1f || height <= 1f) return;
        int t = Math.clamp(tier, 0, 4);
        float open = Math.clamp(openProgress, 0f, 1.12f);

        if (open <= 0.005f) {
            VeloriaCardVfx.layer(g, CLOSED_CHESTS[t], cx, cy, width, height, rockAngle, alpha, 256);
            return;
        }

        int argb = VeloriaCardVfx.tint(alpha, 0xFFFFFF);
        float seamY = 135f;
        float mouthH = open * 36f;
        float hingeY = seamY - mouthH;

        g.pose().pushMatrix();
        g.pose().translate(cx, cy);
        if (rockAngle != 0f) g.pose().rotate(rockAngle);
        g.pose().scale(width / 256f, height / 256f);
        g.pose().translate(-128f, -128f);

        // 1. Hand-painted 3D beveled chest cavity (opaque side walls + glowing starry core connecting body & lid!)
        float cavScaleX = (t < 4) ? 1.04f : 1.07f;
        float cw = 256f * cavScaleX;
        float cavX = (256f - cw) * 0.5f;
        float cavY = hingeY - 1.5f;
        float cavH = mouthH + 5.0f;
        g.pose().pushMatrix();
        g.pose().translate(cavX, cavY);
        g.pose().scale(cw / 256f, cavH / 48f);
        g.blit(RenderPipelines.GUI_TEXTURED, CAVITIES[t], 0, 0,
                0f, 0f, 256, 48, 256, 48, 256, 64, argb);
        g.pose().popMatrix();

        // 2. Hinged Lid: anchored at its bottom edge to hingeY, foreshortened vertically in 3D pitch!
        float lidScaleY = 1.0f - 0.35f * open;
        float lidScaleX = 1.0f - 0.06f * open;
        float dstLidW = 256f * lidScaleX;
        float dstLidH = 137f * lidScaleY;
        float dstLidX = (256f - dstLidW) * 0.5f;
        float dstLidY = hingeY + 2.5f - dstLidH;
        g.pose().pushMatrix();
        g.pose().translate(dstLidX, dstLidY);
        g.pose().scale(lidScaleX, lidScaleY);
        g.blit(RenderPipelines.GUI_TEXTURED, LIDS[t], 0, 0,
                0f, 0f, 256, 137, 256, 137, 256, 256, argb);
        g.pose().popMatrix();

        // 3. Foreground Chest Body (sits cleanly in front from seamY down to the feet)
        g.blit(RenderPipelines.GUI_TEXTURED, BODIES[t], 0, 0,
                0f, 0f, 256, 256, 256, 256, 256, 256, argb);

        g.pose().popMatrix();
    }

    /** Active purchase ("Arcane Forging & Sealing") burst per bought chest. */
    public record PurchaseBurst(int tier, long startMs) {}

    /**
     * Reusable 4-stage "Grand 5-Treasure Unsealing" cinematic controller used both inside
     * {@link VGiftBoxScreen} and in standalone world right-click {@link VGiftBoxRevealScreen}.
     */
    public static final class OpeningStage {
        private static final long CHARGE_MS = 780L;
        private static final long ORB_START_MS = 960L;
        private static final long ORB_STAGGER_MS = 140L;
        private static final long ORB_FLIGHT_MS = 450L;
        private static final long FULL_SHOWCASE_MS = ORB_START_MS + 4 * ORB_STAGGER_MS + ORB_FLIGHT_MS;

        private boolean active;
        private int tier;
        private int quality;
        private List<ItemStack> rewards = List.of();
        private long totalValue;
        private long startMs;
        private boolean skippedToShowcase;
        private boolean burstSoundPlayed;
        private int chargeTicksPlayed;
        private int orbSoundsPlayed;

        public void start(GiftBoxEventPayload payload, long nowMs) {
            this.active = true;
            this.tier = Math.clamp(payload.tier(), 0, 4);
            this.quality = Math.clamp(payload.quality(), 0, 3);
            this.rewards = new ArrayList<>(payload.rewards());
            this.totalValue = payload.totalValue();
            this.startMs = nowMs;
            this.skippedToShowcase = VCoinsPurchaseConfirm.isReducedMotion();
            this.burstSoundPlayed = false;
            this.chargeTicksPlayed = 0;
            this.orbSoundsPlayed = 0;

            var mc = Minecraft.getInstance();
            if (mc.getSoundManager() != null) {
                mc.getSoundManager().play(SimpleSoundInstance.forUI(
                        SoundEvents.ENCHANTMENT_TABLE_USE, 0.92f + this.tier * 0.06f, 0.85f));
                mc.getSoundManager().play(SimpleSoundInstance.forUI(
                        SoundEvents.RESPAWN_ANCHOR_CHARGE, 0.80f + this.tier * 0.08f, 0.55f));
            }
        }

        public boolean isActive() {
            return active;
        }

        public int tier() {
            return tier;
        }

        public void close() {
            this.active = false;
        }

        public boolean isShowcaseReady(long nowMs) {
            return skippedToShowcase || (nowMs - startMs) >= FULL_SHOWCASE_MS;
        }

        public boolean handleAdvanceOrClose(long nowMs) {
            if (!active) return false;
            long elapsed = nowMs - startMs;
            if (elapsed < 180L) return true;
            if (!isShowcaseReady(nowMs)) {
                skippedToShowcase = true;
                playBurstSoundIfNeeded();
                orbSoundsPlayed = rewards.size();
                var mc = Minecraft.getInstance();
                if (mc.getSoundManager() != null) {
                    mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.AMETHYST_BLOCK_CHIME, 1.35f, 0.7f));
                }
                return true;
            }
            active = false;
            var mc = Minecraft.getInstance();
            if (mc.getSoundManager() != null) {
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), 1.0f));
            }
            return true;
        }

        public void tickSounds(long nowMs) {
            if (!active) return;
            long elapsed = skippedToShowcase ? FULL_SHOWCASE_MS + 200L : (nowMs - startMs);
            var mc = Minecraft.getInstance();
            if (mc.getSoundManager() == null) return;

            if (!skippedToShowcase && elapsed < CHARGE_MS) {
                int targetTick = (int) (elapsed / 175L) + 1;
                while (chargeTicksPlayed < targetTick && chargeTicksPlayed < 4) {
                    chargeTicksPlayed++;
                    mc.getSoundManager().play(SimpleSoundInstance.forUI(
                            SoundEvents.NOTE_BLOCK_BELL.value(), 0.78f + chargeTicksPlayed * 0.16f, 0.55f));
                }
            }

            if (elapsed >= CHARGE_MS) {
                playBurstSoundIfNeeded();
            }

            int count = Math.min(5, rewards.size());
            for (int i = orbSoundsPlayed; i < count; i++) {
                long landAt = ORB_START_MS + i * ORB_STAGGER_MS + ORB_FLIGHT_MS * 3 / 4;
                if (elapsed >= landAt) {
                    orbSoundsPlayed = i + 1;
                    boolean jackpotSlot = !rewards.get(i).isEmpty() && rewards.get(i).is(VGiftBox.jackpot(tier));
                    if (jackpotSlot) {
                        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.TOTEM_USE, 1.05f, 0.75f));
                        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1.25f, 0.90f));
                    } else {
                        mc.getSoundManager().play(SimpleSoundInstance.forUI(
                                SoundEvents.AMETHYST_BLOCK_CHIME, 0.95f + i * 0.13f, 0.75f));
                        mc.getSoundManager().play(SimpleSoundInstance.forUI(
                                SoundEvents.EXPERIENCE_ORB_PICKUP, 0.90f + i * 0.10f, 0.50f));
                    }
                }
            }
        }

        private void playBurstSoundIfNeeded() {
            if (burstSoundPlayed) return;
            burstSoundPlayed = true;
            var mc = Minecraft.getInstance();
            if (mc.getSoundManager() == null) return;
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.CHEST_OPEN, 0.96f, 0.90f));
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.AMETHYST_CLUSTER_BREAK, 1.15f, 0.75f));
            if (quality >= 3) {
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 0.90f));
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.BEACON_ACTIVATE, 1.10f, 0.85f));
            } else if (quality == 2) {
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1.10f, 0.85f));
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.BELL_RESONATE, 1.20f, 0.70f));
            } else if (quality == 1) {
                mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.AMETHYST_BLOCK_RESONATE, 1.15f, 0.80f));
            }
        }

        public void render(GuiGraphicsExtractor g, Font font, int boxX, int boxY, int boxW, int boxH,
                           int mx, int my, long nowMs) {
            if (!active) return;
            tickSounds(nowMs);

            boolean reduced = VCoinsPurchaseConfirm.isReducedMotion();
            long rawElapsed = nowMs - startMs;
            long elapsed = skippedToShowcase ? Math.max(rawElapsed, FULL_SHOWCASE_MS + 350L) : rawElapsed;

            float cx = boxX + boxW / 2f;
            int tierColor = TIER_COLORS[tier];
            int qualColor = QUALITY_COLORS[quality];
            boolean jackpot = quality >= 3;

            // 1. Velvet stage backdrop + ornate border
            float backdropIn = reduced ? 1f : Math.clamp(rawElapsed / 200f, 0f, 1f);
            g.fill(boxX, boxY, boxX + boxW, boxY + boxH, VeloriaCardVfx.tint(0.95f * backdropIn, 0x0B0817));
            InventoryTextures.frame(g, boxX, boxY, boxW, boxH, VeloriaCardVfx.tint(backdropIn, jackpot ? 0xFFD447 : tierColor));
            InventoryTextures.frame(g, boxX + 2, boxY + 2, boxW - 4, boxH - 4, VeloriaCardVfx.tint(backdropIn * 0.55f, 0x463B5C));

            float chargeP = Math.clamp(elapsed / (float) CHARGE_MS, 0f, 1f);
            float burstAge = elapsed - CHARGE_MS;

            // Smooth chest settle: starts larger near center during charge, glides onto lower pedestal
            // so the hinged-open chest sits cleanly below the 5 filigree reward cards with zero collision!
            float settleP = reduced
                    ? (elapsed >= CHARGE_MS ? 1f : 0f)
                    : VeloriaMenuEffects.easeOut(Math.clamp((elapsed - CHARGE_MS) / 520f, 0f, 1f));
            float chestCy = (boxY + boxH * 0.54f) + settleP * 40f;
            float baseChestSize = 96f - settleP * 22f; // 96px during charge -> 74px open on pedestal

            // Hinged lid opening progress with subtle spring overshoot (stays 100% attached!)
            float openP = 0f;
            if (elapsed >= CHARGE_MS) {
                if (reduced || burstAge >= 420f) {
                    openP = 1.0f;
                } else {
                    float op = burstAge / 420f;
                    openP = VeloriaMenuEffects.easeOut(op) + 0.08f * (float) Math.sin(op * Math.PI);
                }
            }

            // 2. Pure-color Arcane Seal & Shockwave / Burst Rays behind the chest
            if (!reduced) {
                float sealSpin = elapsed < CHARGE_MS
                        ? (chargeP * chargeP * 2.8f)
                        : 2.8f + burstAge * 0.0007f;
                float sealSize = elapsed < CHARGE_MS
                        ? 68f + VeloriaMenuEffects.easeOut(chargeP) * 70f
                        : 138f - settleP * 32f;
                float sealAlpha = elapsed < CHARGE_MS
                        ? 0.25f + 0.65f * chargeP
                        : Math.max(0.22f, 0.78f - burstAge / 2200f);
                VeloriaCardVfx.layer(g, SEAL_WHITE, cx, chestCy, sealSize, sealSize,
                        sealSpin, sealAlpha * backdropIn, elapsed >= CHARGE_MS ? qualColor : tierColor, 256);

                if (elapsed < CHARGE_MS) {
                    for (int i = 0; i < 14; i++) {
                        double a = i * 0.4488 + chargeP * 4.4;
                        float dist = (1f - chargeP) * (62f + (i % 3) * 15f) + 6f;
                        float sx = cx + (float) Math.cos(a) * dist;
                        float sy = chestCy + (float) Math.sin(a) * dist * 0.72f;
                        VeloriaCardVfx.sparkle(g, sx, sy, 9.5f, (float) a, chargeP * 0.88f, tierColor);
                    }
                }

                if (burstAge >= 0) {
                    float waveP = Math.clamp(burstAge / 650f, 0f, 1f);
                    if (waveP < 1f) {
                        float waveSize = 40f + (float) Math.sqrt(waveP) * 230f;
                        VeloriaCardVfx.layer(g, SHOCKWAVE, cx, chestCy - 6f, waveSize, waveSize,
                                0f, (1f - waveP) * 0.90f, qualColor, 256);
                    }
                    if (quality >= 2 && burstAge >= 120f) {
                        float wave2P = Math.clamp((burstAge - 120f) / 700f, 0f, 1f);
                        if (wave2P < 1f) {
                            float wave2Size = 36f + (float) Math.sqrt(wave2P) * 255f;
                            VeloriaCardVfx.layer(g, SHOCKWAVE, cx, chestCy - 6f, wave2Size, wave2Size,
                                    0f, (1f - wave2P) * 0.72f, 0xFFFFFF, 256);
                        }
                    }

                    // Radiant rays shining upward from behind the hinged open chest
                    float rayAlpha = Math.max(0.16f, 0.62f - burstAge / 2600f);
                    VeloriaCardVfx.layer(g, BURST_RAYS, cx, chestCy - 8f, 150f, 150f,
                            burstAge * 0.0006f, rayAlpha, qualColor, 256);
                    VeloriaCardVfx.ascension(g, cx, chestCy - 8f, jackpot ? 0.82f : 0.64f,
                            700L + (long) burstAge, quality >= 2 ? 0.80f : 0.50f, jackpot);

                    float sparkWindow = Math.clamp(burstAge / 1150f, 0f, 1f);
                    if (sparkWindow < 1f) {
                        int count = 20 + quality * 10;
                        for (int i = 0; i < count; i++) {
                            double a = i * 2.399963;
                            float speed = 44f + (i % 6) * 18f;
                            float r = (float) Math.pow(sparkWindow, 0.58) * speed;
                            float px = cx + (float) Math.cos(a) * r * 1.25f;
                            float py = (chestCy - 8f) + (float) Math.sin(a) * r * 0.82f - sparkWindow * 18f;
                            VeloriaCardVfx.spark(g, px, py, 6f + quality * 1.5f, (float) a,
                                    (1f - sparkWindow) * 0.90f, i % 3 == 0 ? 0xFFFFFF : qualColor, jackpot);
                        }
                    }
                }
            }

            // 3. Connected 2.5D-Hinged Chest: rocks & coils during charge, then swings hinged lid open!
            float scaleX = 1.0f;
            float scaleY = 1.0f;
            float rockAngle = 0f;
            float shakeX = 0f;
            if (!reduced) {
                if (elapsed < CHARGE_MS) {
                    rockAngle = (float) Math.sin(elapsed * 0.036) * (0.08f * chargeP * chargeP);
                    shakeX = (float) Math.sin(elapsed * 0.075) * (2.8f * chargeP * chargeP);
                    float coil = Math.clamp((chargeP - 0.65f) / 0.35f, 0f, 1f);
                    scaleX = 1.0f + 0.12f * coil * coil;
                    scaleY = 1.0f - 0.10f * coil * coil;
                } else if (burstAge < 300f) {
                    float bp = burstAge / 300f;
                    float pop = (float) Math.sin(bp * Math.PI);
                    scaleX = 1.0f - 0.06f * pop;
                    scaleY = 1.0f + 0.10f * pop;
                }
            }

            VeloriaCardVfx.glow(g, cx + shakeX, chestCy + 2f, baseChestSize * 1.32f,
                    0.32f + openP * 0.28f, elapsed >= CHARGE_MS ? qualColor : tierColor);
            drawHingedChest(g, tier, cx + shakeX, chestCy,
                    baseChestSize * scaleX, baseChestSize * scaleY, openP, rockAngle, backdropIn);

            // 4. Stage Header Banner
            if (elapsed < CHARGE_MS) {
                g.centeredText(font, Component.translatable("vcoins.gift.opening"),
                        (int) cx, boxY + 10, 0xFFF0DDAA);
            } else {
                String stars = switch (quality) {
                    case 3 -> "★ ";
                    case 2 -> "✦ ";
                    case 1 -> "◆ ";
                    default -> "• ";
                };
                String endStars = switch (quality) {
                    case 3 -> " ★";
                    case 2 -> " ✦";
                    case 1 -> " ◆";
                    default -> " •";
                };
                Component banner = Component.literal(stars)
                        .append(Component.translatable("vcoins.gift.tier_label", tier + 1))
                        .append(Component.literal(" — "))
                        .append(Component.translatable("vcoins.gift.quality." + quality))
                        .append(Component.literal(endStars));
                g.centeredText(font, banner, (int) cx, boxY + 9, 0xFF000000 | qualColor);
                g.centeredText(font, Component.translatable("vcoins.gift.total_value",
                        String.format(Locale.ROOT, "%,d", totalValue)),
                        (int) cx, boxY + 21, 0xFFEAD9B0);
            }

            // 5. 5 Ornate Veloria Filigree Reward Cards arcing cleanly out of the chest's open mouth!
            ItemStack hoveredReward = ItemStack.EMPTY;
            int count = Math.min(5, rewards.size());
            int cardW = 54;
            int cardH = 68;
            int spacing = 62;
            float startCardX = cx - (count - 1) * spacing / 2f;
            float baseCardCy = boxY + 74f; // spans y=[boxY+40 .. boxY+113], well above open chest at y=[boxY+128..188]!
            float mouthOriginY = chestCy - baseChestSize * 0.06f;

            for (int i = 0; i < count; i++) {
                long orbElapsed = elapsed - (ORB_START_MS + i * ORB_STAGGER_MS);
                if (orbElapsed < 0) continue;

                ItemStack stack = rewards.get(i);
                boolean isJackpotItem = !stack.isEmpty() && stack.is(VGiftBox.jackpot(tier));
                float archOffset = Math.abs(i - (count - 1) / 2f) * 3.0f;
                float targetX = startCardX + i * spacing;
                float targetY = baseCardCy + archOffset;

                float flight = reduced ? 1f : Math.clamp(orbElapsed / (float) ORB_FLIGHT_MS, 0f, 1f);
                if (flight < 1f) {
                    float ease = VeloriaMenuEffects.easeOut(flight);
                    float ox = cx + (targetX - cx) * ease;
                    float oy = mouthOriginY + (targetY - mouthOriginY) * ease
                            - (float) Math.sin(flight * Math.PI) * 26f;
                    int orbColor = isJackpotItem ? 0xFFD700 : qualColor;
                    VeloriaCardVfx.glow(g, ox, oy, 32f, 0.88f, orbColor);
                    VeloriaCardVfx.coreStar(g, ox, oy, 24f, flight * 4f, 0.95f, 0xFFFFFF, isJackpotItem);
                    for (int tail = 1; tail <= 4; tail++) {
                        float tf = Math.max(0f, flight - tail * 0.055f);
                        float te = VeloriaMenuEffects.easeOut(tf);
                        float tx = cx + (targetX - cx) * te;
                        float ty = mouthOriginY + (targetY - mouthOriginY) * te
                                - (float) Math.sin(tf * Math.PI) * 26f;
                        VeloriaCardVfx.glow(g, tx, ty, 18f * (1f - tail * 0.18f), 0.45f * (1f - tail * 0.2f), orbColor);
                    }
                    continue;
                }

                float landAge = orbElapsed - ORB_FLIGHT_MS;
                float popScale = (!reduced && landAge < 220f)
                        ? 1.0f + 0.16f * (float) Math.sin((landAge / 220f) * Math.PI)
                        : 1.0f;

                int left = Math.round(targetX - cardW / 2f);
                int top = Math.round(targetY - cardH / 2f);
                boolean cardHovered = mx >= left && mx < left + cardW && my >= top && my < top + cardH;
                if (cardHovered) {
                    hoveredReward = stack;
                    popScale *= 1.07f;
                }

                int cardSkin = isJackpotItem ? 2 : (quality >= 2 ? 1 : 0);
                int auraRgb = isJackpotItem ? 0xFFD700 : (cardHovered ? 0xFFF2C8 : qualColor);
                VeloriaCardVfx.glow(g, targetX, targetY, isJackpotItem ? 78f : 58f,
                        isJackpotItem ? 0.55f : (cardHovered ? 0.45f : 0.26f), auraRgb);

                if (isJackpotItem && !reduced) {
                    double sec = nowMs * 0.001;
                    VeloriaCardVfx.comet(g, targetX, targetY, 28f, 35f, sec * 2.1, 0, 1, 0.85f, 0xFFD700, 1.0f, true);
                }

                g.pose().pushMatrix();
                g.pose().scaleAround(popScale, popScale, targetX, targetY);

                g.blit(RenderPipelines.GUI_TEXTURED, REWARD_CARDS[cardSkin], left, top,
                        0f, 0f, cardW, cardH, 320, 400, 320, 400);
                VeloriaCardVfx.glow(g, targetX, top + 24f, 26f, 0.30f, auraRgb);

                g.pose().pushMatrix();
                g.pose().translate(targetX, top + 24f);
                g.pose().scale(1.5f, 1.5f);
                g.item(stack, -8, -8);
                g.pose().popMatrix();

                String qtyText = "×" + stack.getCount();
                g.centeredText(font, Component.literal(qtyText).withStyle(
                        isJackpotItem ? ChatFormatting.GOLD : ChatFormatting.WHITE, ChatFormatting.BOLD),
                        Math.round(targetX), top + 42, 0xFFFFFFFF);

                long itemVal = VCoinsPricing.getReferencePrice(stack) * stack.getCount();
                g.centeredText(font, Component.literal(compactCoins(itemVal)),
                        Math.round(targetX), top + 53, isJackpotItem ? 0xFFFFD700 : 0xFFD5CEE6);

                g.pose().popMatrix();

                if (!reduced && landAge >= 0 && landAge < 260f) {
                    float fp = 1f - landAge / 260f;
                    VeloriaCardVfx.sparkle(g, targetX, top + 24f, 42f, landAge * 0.01f, fp * 0.9f, 0xFFFFFF);
                }
            }

            // 6. Footer Hint
            Component hint = isShowcaseReady(nowMs)
                    ? Component.translatable("vcoins.gift.continue_hint")
                    : Component.translatable("vcoins.gift.skip_hint");
            g.centeredText(font, hint, (int) cx, boxY + boxH - 13, 0xFFB9B2CB);

            if (!hoveredReward.isEmpty()) {
                g.setTooltipForNextFrame(font, hoveredReward, mx, my);
            }
        }

        private static String compactCoins(long v) {
            if (v >= 1_000_000_000L) return String.format(Locale.ROOT, "%.1fB", v / 1_000_000_000.0);
            if (v >= 1_000_000L) return String.format(Locale.ROOT, "%.1fM", v / 1_000_000.0);
            if (v >= 1_000L) return String.format(Locale.ROOT, "%.0fK", v / 1_000.0);
            return Long.toString(v);
        }
    }
}
