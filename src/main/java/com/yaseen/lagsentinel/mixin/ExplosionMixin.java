package com.yaseen.lagsentinel.mixin;

import com.yaseen.lagsentinel.LagSentinel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The Fabric equivalent of Forge's ExplosionEvent.Detonate: the blast with its affected sets. */
@Mixin(ServerExplosion.class)
public abstract class ExplosionMixin {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Entity source;
    @Shadow @Final private Vec3 center;

    @Inject(method = "explode", at = @At("RETURN"))
    private void lagsentinel$explosion(CallbackInfoReturnable<Integer> cir) {
        ServerExplosion self = (ServerExplosion) (Object) this;
        // Vanilla exposes the affected blocks and only the hit-player map; the entity count is
        // therefore a lower bound on Fabric, not the full Forge-style affected-entity list.
        LagSentinel.explosion(this.level, this.center.x, this.center.y, this.center.z, this.source,
                cir.getReturnValue(), self.getHitPlayers().size());
    }
}
