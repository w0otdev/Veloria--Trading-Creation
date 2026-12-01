package com.vcoins.mixin;

import com.vcoins.VVillagerTrades;
import com.vcoins.VeloriaBoundItems;
import net.minecraft.world.inventory.GrindstoneMenu;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GrindstoneMenu.class)
public abstract class BoundGrindstoneMixin {
    @Inject(method = "computeResult", at = @At("RETURN"), cancellable = true)
    private void veloria$preserveBoundOnGrindstone(ItemStack first, ItemStack second, CallbackInfoReturnable<ItemStack> cir) {
        ItemStack out = cir.getReturnValue();
        if (out.isEmpty()) return;
        ItemStack updated = VeloriaBoundItems.propagateGrindstone(first, second, out);
        if (updated != out) {
            cir.setReturnValue(updated);
        }
    }
}
