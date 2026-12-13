package com.yaseen.lagsentinel.mixin;

import com.yaseen.lagsentinel.LagSentinel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The Fabric equivalent of Forge's LivingDamageEvent: observe damage after health was updated. */
@Mixin(LivingEntity.class)
public abstract class LivingEntityHurtMixin {
    @Inject(method = "actuallyHurt", at = @At("TAIL"))
    private void lagsentinel$afterHurt(ServerLevel level, DamageSource source, float amount, CallbackInfo ci) {
        LagSentinel mod = LagSentinel.INSTANCE;
        if (mod != null) mod.damage((LivingEntity) (Object) this, source, amount);
    }
}
