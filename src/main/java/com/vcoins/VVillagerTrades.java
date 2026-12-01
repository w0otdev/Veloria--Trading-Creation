package com.vcoins;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;

/**
 * Anti coin-farm provenance for villager / wandering trader purchases.
 *
 * <p>Villagers sell goods for a handful of emeralds (and almost everything for a single
 * emerald once cured or with Hero of the Village), while the shop values those goods in
 * thousands or millions of coins. Everything a merchant hands out (except the emeralds
 * it pays for commodities) is therefore stamped and can never be sold to the shop or
 * duplicated. The stamp survives anvils and smithing tables, so a villager Mending book
 * cannot be laundered onto other gear either.</p>
 */
public final class VVillagerTrades {
    public static final String TAG = "VVillagerTrade";
    public static final String LORE_KEY = "vcoins.villager_trade.lore";

    private VVillagerTrades() {
    }

    public static boolean isVillagerTrade(ItemStack stack) {
        if (stack.isEmpty()) return false;
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && data.copyTag().getBooleanOr(TAG, false);
    }

    /** Emeralds earned by selling commodities to villagers stay ordinary currency. */
    public static boolean isExempt(ItemStack stack) {
        return stack.isEmpty() || stack.is(Items.EMERALD) || stack.is(Items.EMERALD_BLOCK);
    }

    /** Returns {@code stack} stamped as a merchant purchase (mutates and returns the same stack). */
    public static ItemStack mark(ItemStack stack) {
        if (isExempt(stack) || isVillagerTrade(stack)) return stack;
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.putBoolean(TAG, true));
        ItemLore lore = stack.getOrDefault(DataComponents.LORE, ItemLore.EMPTY);
        List<Component> lines = new ArrayList<>(lore.lines());
        lines.add(Component.translatable(LORE_KEY).withStyle(ChatFormatting.DARK_GRAY, ChatFormatting.ITALIC));
        stack.set(DataComponents.LORE, new ItemLore(lines));
        return stack;
    }

    /** Anvil / smithing results inherit the stamp from any merchant-bought input. */
    public static void propagate(net.minecraft.world.Container inputs, net.minecraft.world.Container results) {
        ItemStack result = results.getItem(0);
        if (result.isEmpty() || isVillagerTrade(result)) return;
        for (int slot = 0; slot < inputs.getContainerSize(); slot++) {
            if (isVillagerTrade(inputs.getItem(slot))) {
                results.setItem(0, mark(result.copy()));
                return;
            }
        }
    }
}
