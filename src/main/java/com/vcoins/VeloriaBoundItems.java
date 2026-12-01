package com.vcoins;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;

/**
 * Shared provenance helpers ensuring bound/discounted items (Fortuna, Black Market,
 * Villager trades, and VNoTrade relics) can never be laundered into sellable or
 * duplicatable items via crafting, 2x2 repair, grindstones, anvils, or smithing tables.
 */
public final class VeloriaBoundItems {
    private VeloriaBoundItems() {}

    public static boolean isRelic(ItemStack stack) {
        return !stack.isEmpty() && (VBlackMarket.isRomanGodItem(stack) || VBlackMarket.isMythicItem(stack));
    }

    public static boolean isBound(ItemStack stack) {
        if (stack.isEmpty()) return false;
        if (!VCoinsPricing.isTradeable(stack)) return true;
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && data.copyTag().contains("VBlackMarketPaidUnit");
    }

    public static ItemStack bindOutput(ItemStack stack) {
        if (stack.isEmpty()) return stack;
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> {
            tag.putBoolean("VNoTrade", true);
            tag.remove("VGiftRewardId");
        });
        return stack;
    }

    public static ItemStack propagateCrafting(net.minecraft.world.item.crafting.CraftingInput input,
                                              ItemStack result,
                                              boolean isRepair) {
        if (result.isEmpty()) return result;
        boolean anyVillager = false;
        boolean anyBound = false;
        for (int i = 0; i < input.size(); i++) {
            ItemStack in = input.getItem(i);
            if (in.isEmpty()) continue;
            if (isRepair && isRelic(in)) {
                return ItemStack.EMPTY;
            }
            if (VVillagerTrades.isVillagerTrade(in)) anyVillager = true;
            if (isBound(in)) anyBound = true;
        }
        if (anyVillager) {
            return VVillagerTrades.mark(result.copy());
        }
        if (anyBound) {
            return bindOutput(result.copy());
        }
        return result;
    }

    public static ItemStack propagateGrindstone(ItemStack first, ItemStack second, ItemStack out) {
        if (out.isEmpty()) return out;
        if (isRelic(first) || isRelic(second)) {
            return ItemStack.EMPTY;
        }
        if (VVillagerTrades.isVillagerTrade(first) || VVillagerTrades.isVillagerTrade(second)) {
            return VVillagerTrades.mark(out.copy());
        }
        if (isBound(first) || isBound(second)) {
            return bindOutput(out.copy());
        }
        return out;
    }

    public static void propagateCombiner(Container inputs, Container results) {
        ItemStack result = results.getItem(0);
        if (result.isEmpty()) return;
        boolean anyVillager = false;
        boolean anyBound = false;
        for (int slot = 0; slot < inputs.getContainerSize(); slot++) {
            ItemStack in = inputs.getItem(slot);
            if (in.isEmpty()) continue;
            if (VVillagerTrades.isVillagerTrade(in)) anyVillager = true;
            if (isBound(in)) anyBound = true;
        }
        if (anyVillager && !VVillagerTrades.isVillagerTrade(result)) {
            results.setItem(0, VVillagerTrades.mark(result.copy()));
        } else if (anyBound && VCoinsPricing.isTradeable(result)) {
            results.setItem(0, bindOutput(result.copy()));
        }
    }
}
