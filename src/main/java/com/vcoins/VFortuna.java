package com.vcoins;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.item.*;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.storage.LevelResource;
import java.nio.file.*;
import java.util.*;

public final class VFortuna {
    public static final int REDEEM = 80;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<UUID, FortunaRun> RUNS = new HashMap<>();
    private static final java.util.Random RANDOM = new java.security.SecureRandom();
    /*
     * Reward table priced from the market reference price (VCoinsPricing), entry fee 200k.
     * Every tier's three variants are worth roughly the same, and each tier is worth more
     * than the previous one:
     *   tier 0 ~140k · tier 1 ~190k · tier 2 ~300k · tier 3 ~555k · tier 4 ~2.1M · tier 5 ~28M
     * With the advertised odds an optimal player gets back ~85-95% of the fee in market value,
     * so the pact is a fair gamble rather than a jackpot or a scam. FortunaTest enforces this.
     */
    private static final Item[][] POOL = {
        {Items.DIAMOND, Items.EXPERIENCE_BOTTLE, Items.GOLDEN_CARROT},
        {Items.TOTEM_OF_UNDYING, Items.DIAMOND_BLOCK, Items.GOLDEN_APPLE},
        {Items.DIAMOND_BLOCK, Items.SHULKER_SHELL, Items.EXPERIENCE_BOTTLE},
        {Items.DIAMOND_BLOCK, Items.SHULKER_SHELL, Items.GOLDEN_APPLE},
        {Items.DIAMOND_PICKAXE, Items.DIAMOND_SWORD, Items.DIAMOND_CHESTPLATE},
        {Items.NETHERITE_SWORD, Items.NETHERITE_CHESTPLATE, Items.NETHERITE_PICKAXE}
    };
    private static final int[][] COUNTS = {
        // Golden carrots/apples follow their gold + crop ingredients and shulker shells are
        // no longer an AFK-farm jackpot, so those stacks are larger to keep variants equal.
        {14, 14, 64},
        {1, 2, 11},
        {3, 21, 28},
        {6, 37, 33},
        {1, 1, 1},
        {1, 1, 1}
    };
    public static FortunaRun run(UUID id) { return RUNS.computeIfAbsent(id, ignored -> new FortunaRun()); }
    public static boolean isReward(ItemStack stack) {
        return stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().getBooleanOr("fortuna", false);
    }
    /** Market value of a whole reward stack, using the same reference price as the shop. */
    public static long marketValue(ItemStack stack) {
        long unit = VCoinsPricing.getBlackMarketReferencePrice(stack);
        return unit <= 0 ? 0L : unit * stack.getCount();
    }
    public static ItemStack reward(FortunaRun run, int tier, net.minecraft.core.HolderLookup.Provider registries) {
        int variant = run.choices[tier];
        ItemStack stack = new ItemStack(POOL[tier][variant], COUNTS[tier][variant]);
        CompoundTag tag = new CompoundTag(); tag.putBoolean("fortuna", true);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        stack.set(DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(List.of(
                Component.translatable("fortuna.bound").withStyle(net.minecraft.ChatFormatting.DARK_PURPLE))));
        var enchants = registries.lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
        java.util.function.BiConsumer<net.minecraft.resources.ResourceKey<net.minecraft.world.item.enchantment.Enchantment>, Integer> enchant =
                (key, level) -> stack.enchant(enchants.getOrThrow(key), level);
        if (tier == 4) {
            enchant.accept(switch (variant) {
                case 0 -> net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY;
                case 1 -> net.minecraft.world.item.enchantment.Enchantments.SHARPNESS;
                default -> net.minecraft.world.item.enchantment.Enchantments.PROTECTION;
            }, 4);
            enchant.accept(net.minecraft.world.item.enchantment.Enchantments.UNBREAKING, 3);
        }
        if (tier == 5) {
            if (variant == 0) { // Netherite sword, max enchant
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.SHARPNESS, 5);
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.LOOTING, 3);
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.FIRE_ASPECT, 2);
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.SWEEPING_EDGE, 3);
            } else if (variant == 1) { // Netherite chestplate
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.PROTECTION, 4);
                // Keeps parity with the sword now that netherite gear follows its smithing cost.
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.THORNS, 3);
            } else { // Netherite pickaxe
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY, 5);
                enchant.accept(net.minecraft.world.item.enchantment.Enchantments.FORTUNE, 3);
            }
            enchant.accept(net.minecraft.world.item.enchantment.Enchantments.UNBREAKING, 3);
            enchant.accept(net.minecraft.world.item.enchantment.Enchantments.MENDING, 1);
        }
        if (tier >= 3) {
            stack.set(DataComponents.CUSTOM_NAME, Component.translatable("fortuna.relic." + tier, stack.getHoverName()));
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        return stack;
    }

    /** 200k reference baseline fee for the Fortuna Pact. */
    public static long entryPrice(net.minecraft.core.HolderLookup.Provider registries) {
        return 200_000L;
    }

    /**
     * Live server entry quote: never drops below the 200k reference floor, and scales up
     * when early-gate commodities (Diamonds, Shulker Shells, Golden Apples, Totems) surge.
     */
    public static long liveEntryPrice(net.minecraft.core.HolderLookup.Provider registries) {
        long base = entryPrice(registries);
        double maxSurge = 1.0;
        for (int tier = 0; tier <= 3; tier++) {
            for (Item item : POOL[tier]) {
                String id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).toString();
                maxSurge = Math.max(maxSurge, VMarketEngine.getMultiplier(id));
            }
        }
        long raw = Math.round(base * maxSurge);
        return Math.max(base, ((raw + 999L) / 1_000L) * 1_000L);
    }

    public static void open(ServerPlayer player) {
        if (!player.isAlive() || player.isRemoved() || player.isCreative() || player.isSpectator()) {
            player.sendOverlayMessage(Component.translatable("vcoins.message.cannot_trade").withStyle(net.minecraft.ChatFormatting.RED));
            return;
        }
        player.openMenu(new SimpleMenuProvider((id, inv, p) -> new VFortunaMenu(id, inv), Component.translatable("fortuna.title")));
        VCoinsMod.syncCoins(player);
    }
    private static void give(ServerPlayer player, ItemStack stack) {
        player.getInventory().placeItemBackInInventory(stack, net.minecraft.util.Prediction.SERVER_ONLY);
    }
    public static void action(ServerPlayer player, int action, long entry) {
        if (!player.isAlive() || player.isRemoved() || player.isCreative() || player.isSpectator() || entry < 200_000L) return;
        FortunaRun r = run(player.getUUID());
        long now = System.nanoTime();
        if (now < r.nextAction) return;
        r.nextAction = now + 500_000_000L;
        if (action >= 0 && action <= 2 && !r.active) {
            if (VCoinsState.getCoins(player.getUUID()) < entry) {
                player.sendOverlayMessage(Component.translatable("fortuna.insufficient", String.format(Locale.ROOT, "%,d", entry))); return;
            }
            VCoinsState.removeCoins(player.getUUID(), entry); r.start(action, RANDOM);
        } else if (action == 3 && r.active && r.tier < 5) {
            if (r.anchor >= 0 && player.getInventory().getFreeSlot() < 0) {
                player.sendOverlayMessage(Component.translatable("vcoins.gift.open_failed").withStyle(net.minecraft.ChatFormatting.RED)); return;
            }
            // anchor >= 0 only exists in pacts saved before the Anchor charm was retired.
            if (!r.risk(RANDOM.nextInt(100)) && r.anchor >= 0) give(player, reward(r, r.anchor, player.registryAccess()));
        } else if (action == 4 && r.active) {
            if (player.getInventory().getFreeSlot() < 0) {
                player.sendOverlayMessage(Component.translatable("vcoins.gift.open_failed").withStyle(net.minecraft.ChatFormatting.RED)); return;
            }
            r.claim(); give(player, reward(r, r.tier, player.registryAccess()));
        } else if (action == 5 && r.useCharm(RANDOM)) {
            // Reroll applied server-side; nothing else to hand out.
        } else if (action >= 6 && action <= 8 && !r.active && r.fragments >= REDEEM) {
            if (player.getInventory().getFreeSlot() < 0) {
                player.sendOverlayMessage(Component.translatable("vcoins.gift.open_failed").withStyle(net.minecraft.ChatFormatting.RED)); return;
            }
            r.redeem(REDEEM);
            FortunaRun redemption = new FortunaRun(); redemption.choices[3] = action - 6;
            give(player, reward(redemption, 3, player.registryAccess()));
        } else return;
        VCoinsState.checkpoint(player); VCoinsMod.syncCoins(player);
    }
    public static void register() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            RUNS.clear(); Path path = server.getWorldPath(LevelResource.ROOT).resolve("fortuna.json");
            if (Files.exists(path)) try (var reader = Files.newBufferedReader(path)) {
                Map<UUID, FortunaRun> loaded = GSON.fromJson(reader, new TypeToken<Map<UUID, FortunaRun>>(){}.getType());
                if (loaded != null) loaded.forEach((id, saved) -> RUNS.put(id, validateSavedRun(saved)));
            } catch (Exception e) { throw new IllegalStateException("Cannot load Fortuna saves", e); }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> RUNS.clear());
    }

    public static void readPlayerState(UUID id, net.minecraft.world.level.storage.ValueInput input) {
        input.getString("veloria:fortuna").ifPresent(json -> {
            FortunaRun saved = validateSavedRun(GSON.fromJson(json, FortunaRun.class));
            RUNS.put(id, saved);
        });
    }

    private static FortunaRun validateSavedRun(FortunaRun saved) {
        // Older Fortuna saves had five tiers. Keep every existing outcome and
        // add a deterministic final-tier choice, never reroll a paid pact.
        if (saved != null && saved.choices != null && saved.choices.length == 5)
            saved.choices = Arrays.copyOf(saved.choices, 6);
        if (saved == null || saved.choices == null || saved.choices.length != 6
                    || saved.tier < 0 || saved.tier > 5 || saved.charm < 0 || saved.charm > 2
                    || saved.anchor < -1 || saved.anchor > 5 || saved.fragments < 0 || saved.fragments > 30000
                    || Arrays.stream(saved.choices).anyMatch(choice -> choice < 0 || choice > 2))
                throw new IllegalStateException("Invalid Fortuna player save");
        return saved;
    }

    public static void writePlayerState(UUID id, net.minecraft.world.level.storage.ValueOutput output) {
        // Payment, active pact, redeemed fragments and rewards share one player save.
        output.putString("veloria:fortuna", GSON.toJson(run(id)));
    }
}
