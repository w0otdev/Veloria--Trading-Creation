package com.vcoins.mixin;

import com.vcoins.VGiftBox;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockItem.class)
public abstract class GiftBoxPlaceMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void veloria$blockGiftBoxPlacement(BlockPlaceContext context, CallbackInfoReturnable<InteractionResult> cir) {
        if (context != null && VGiftBox.isGiftBox(context.getItemInHand())) {
            cir.setReturnValue(InteractionResult.FAIL);
        }
    }
}
