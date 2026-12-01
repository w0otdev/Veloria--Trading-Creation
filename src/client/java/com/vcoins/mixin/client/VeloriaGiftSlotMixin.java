package com.vcoins.mixin.client;

import com.vcoins.VGiftBox;
import com.vcoins.VeloriaGiftBoxVisuals;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiGraphicsExtractor.class)
public abstract class VeloriaGiftSlotMixin {
    @Inject(
            method = "item(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;III)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void veloria$renderGiftChestIcon(LivingEntity entity, Level level, ItemStack stack,
                                             int x, int y, int seed, CallbackInfo ci) {
        int tier = VGiftBox.boxTier(stack);
        if (tier >= 0) {
            VeloriaGiftBoxVisuals.renderSlotChest((GuiGraphicsExtractor) (Object) this, tier, x, y);
            ci.cancel();
        }
    }
}
