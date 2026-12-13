package com.yaseen.lagsentinel.mixin;

import com.yaseen.lagsentinel.LagSentinel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The Fabric equivalent of Forge's ExplosionEvent.Detonate: the blast with its affected sets. */
@Mixin(Explosion.class)
public abstract class ExplosionMixin {
    @Shadow @Final private Level level;
    @Shadow @Final private Entity source;
    @Shadow @Final private double x;
    @Shadow @Final private double y;
    @Shadow @Final private double z;

    @Inject(method = "finalizeExplosion", at = @At("HEAD"))
    private void lagsentinel$explosion(boolean spawnParticles, CallbackInfo ci) {
        Explosion self = (Explosion) (Object) this;
        // Vanilla exposes the affected blocks and only the hit-player map; the entity count is
        // therefore a lower bound on Fabric, not the full Forge-style affected-entity list.
        LagSentinel.explosion(this.level, this.x, this.y, this.z, this.source,
                self.getToBlow().size(), self.getHitPlayers().size());
    }
}
