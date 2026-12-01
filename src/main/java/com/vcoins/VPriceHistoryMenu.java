package com.vcoins;

import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

public final class VPriceHistoryMenu extends AbstractContainerMenu {
    private final Player player;

    public VPriceHistoryMenu(int id, Inventory inventory) {
        super(VCoinsMod.VPRICE_HISTORY_MENU, id);
        this.player = inventory.player;
    }

    @Override
    public ItemStack quickMoveStack(Player player, int slot) {
        return ItemStack.EMPTY;
    }

    @Override
    public boolean stillValid(Player player) {
        return player == this.player && player.isAlive();
    }
}
