package com.yaseen.lagsentinel.mixin;

import com.yaseen.lagsentinel.ClientDiagnostics;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Frame boundary: the Fabric equivalent of Forge's RenderTickEvent at the end of a frame. */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "runTick", at = @At("TAIL"))
    private void lagsentinel$frameEnd(boolean advanceGameTime, CallbackInfo ci) {
        ClientDiagnostics.renderFrame();
    }
}
