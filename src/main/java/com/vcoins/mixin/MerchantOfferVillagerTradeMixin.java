package com.vcoins.mixin;

import com.vcoins.VVillagerTrades;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.MerchantOffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Stamps every merchant result (both sides, so the trade screen preview matches). */
@Mixin(MerchantOffer.class)
public abstract class MerchantOfferVillagerTradeMixin {
    @Inject(method = "assemble", at = @At("RETURN"), cancellable = true)
    private void vcoins$stampVillagerTrade(CallbackInfoReturnable<ItemStack> cir) {
        cir.setReturnValue(VVillagerTrades.mark(cir.getReturnValue()));
    }
}
