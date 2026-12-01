package com.vcoins.mixin;

import com.vcoins.VGiftBox;
import net.minecraft.core.dispenser.BlockSource;
import net.minecraft.core.dispenser.OptionalDispenseItemBehavior;
import net.minecraft.core.dispenser.ShulkerBoxDispenseBehavior;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ShulkerBoxDispenseBehavior.class)
public abstract class GiftBoxDispenseMixin extends OptionalDispenseItemBehavior {
    @Inject(method = "execute", at = @At("HEAD"), cancellable = true)
    private void veloria$blockGiftBoxDispense(BlockSource source, ItemStack stack, CallbackInfoReturnable<ItemStack> cir) {
        if (VGiftBox.isGiftBox(stack)) {
            this.setSuccess(false);
            cir.setReturnValue(stack);
        }
    }
}
