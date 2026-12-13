package com.yaseen.lagsentinel.mixin;

import com.yaseen.lagsentinel.ClientDiagnostics;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The Fabric equivalent of Forge's PlaySoundEvent: observe a sound before it is played. */
@Mixin(SoundEngine.class)
public abstract class SoundEngineMixin {
    @Inject(method = "play", at = @At("HEAD"))
    private void lagsentinel$play(SoundInstance sound, CallbackInfoReturnable<SoundEngine.PlayResult> cir) {
        ClientDiagnostics.sound(sound);
    }
}
