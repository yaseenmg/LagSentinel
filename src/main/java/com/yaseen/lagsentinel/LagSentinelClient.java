package com.yaseen.lagsentinel;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

/**
 * Client entry point: the same diagnostics as the common side plus the client-only pieces
 * (frame hitches, sounds, key bindings, the welcome notice and client resource reloads).
 */
public final class LagSentinelClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientKeys.register();
        ConflictClientEvents.register();
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            ClientDiagnostics.clientTick(mc);
            WelcomeScreenEvents.onClientTick(mc);
        });
        ClientEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            LagSentinel mod = LagSentinel.INSTANCE;
            if (mod != null) mod.entityJoin(entity, world);
        });
        ClientEntityEvents.ENTITY_UNLOAD.register((entity, world) -> {
            LagSentinel mod = LagSentinel.INSTANCE;
            if (mod != null) mod.entityLeave(entity, world);
        });
    }
}
