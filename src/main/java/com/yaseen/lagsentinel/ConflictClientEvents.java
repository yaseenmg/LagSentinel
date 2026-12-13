package com.yaseen.lagsentinel;

import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.client.event.AddClientReloadListenersEvent;

/** Kept in a client-only hook so the dedicated server never loads client classes. */
public final class ConflictClientEvents {
    private ConflictClientEvents() {}
    public static void register(AddClientReloadListenersEvent event) {
        event.addListener(Identifier.fromNamespaceAndPath(LagSentinel.MODID, "conflict_reload_client"), new ConflictReloadListener(true));
    }
}
