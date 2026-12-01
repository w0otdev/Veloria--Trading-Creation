package com.vcoins.mixin;

import com.vcoins.VeloriaBoundItems;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.SmithingMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Bound items (Villager, Fortuna, Black Market, VNoTrade) keep their binding through anvils and smithing. */
@Mixin({AnvilMenu.class, SmithingMenu.class})
public abstract class VillagerTradeCombinerMixin {
    @Inject(method = "createResult", at = @At("RETURN"))
    private void vcoins$inheritVillagerTrade(CallbackInfo ci) {
        ItemCombinerMenuAccessor menu = (ItemCombinerMenuAccessor) (Object) this;
        VeloriaBoundItems.propagateCombiner(menu.vcoins$getInputSlots(), menu.vcoins$getResultSlots());
    }
}
