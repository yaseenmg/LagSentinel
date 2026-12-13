package com.yaseen.lagsentinel.mixin;

import com.yaseen.lagsentinel.LagSentinel;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The Fabric equivalent of Forge's ProjectileImpactEvent: one hook for entity and block hits. */
@Mixin(Projectile.class)
public abstract class ProjectileMixin {
    @Inject(method = "onHit", at = @At("HEAD"))
    private void lagsentinel$onHit(HitResult result, CallbackInfo ci) {
        LagSentinel.projectileImpact((Projectile) (Object) this, result);
    }
}
