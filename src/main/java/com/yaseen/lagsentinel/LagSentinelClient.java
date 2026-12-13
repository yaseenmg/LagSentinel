package com.yaseen.lagsentinel;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Client-only registrations. It is referenced from LagSentinel's constructor only inside the
 * {@code Dist.CLIENT} branch, so a dedicated server never loads a client class.
 */
final class LagSentinelClient {
    private LagSentinelClient() {}

    static void register(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.register(new ClientDiagnostics());
        NeoForge.EVENT_BUS.register(new WelcomeScreenEvents());
        modEventBus.addListener(ClientKeys::register);
        modEventBus.addListener(ConflictClientEvents::register);
    }
}
