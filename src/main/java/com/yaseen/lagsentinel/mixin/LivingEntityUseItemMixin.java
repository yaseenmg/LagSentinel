package com.yaseen.lagsentinel.mixin;

import com.yaseen.lagsentinel.LagSentinel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The Fabric equivalent of Forge's LivingEntityUseItemEvent Start/Stop/Finish. */
@Mixin(LivingEntity.class)
public abstract class LivingEntityUseItemMixin {
    @Shadow public abstract ItemStack getUseItem();
    @Shadow public abstract int getUseItemRemainingTicks();

    @Inject(method = "startUsingItem", at = @At("HEAD"))
    private void lagsentinel$start(InteractionHand hand, CallbackInfo ci) {
        LagSentinel.itemUseStart((LivingEntity) (Object) this, getUseItem(), getUseItemRemainingTicks());
    }

    @Inject(method = "releaseUsingItem", at = @At("HEAD"))
    private void lagsentinel$stop(CallbackInfo ci) {
        LagSentinel.itemUseStop((LivingEntity) (Object) this, getUseItem(), getUseItemRemainingTicks());
    }

    @Inject(method = "completeUsingItem", at = @At("HEAD"))
    private void lagsentinel$finish(CallbackInfo ci) {
        LagSentinel.itemUseFinish((LivingEntity) (Object) this, getUseItem());
    }
}
