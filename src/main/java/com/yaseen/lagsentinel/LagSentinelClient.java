package com.yaseen.lagsentinel;

import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.common.MinecraftForge;

/**
 * Client-only registrations. It is referenced from LagSentinel's constructor only inside the
 * {@code Dist.CLIENT} branch, so a dedicated server never loads a client class.
 */
final class LagSentinelClient {
    private LagSentinelClient() {}

    static void register() {
        MinecraftForge.EVENT_BUS.register(new ClientDiagnostics());
        net.minecraftforge.client.event.ScreenEvent.Opening.BUS.addListener(new WelcomeScreenEvents()::onScreenOpening);
        RegisterKeyMappingsEvent.BUS.addListener(ClientKeys::register);
        RegisterClientReloadListenersEvent.BUS.addListener(ConflictClientEvents::register);
    }
}
