package com.yaseen.lagsentinel;

import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;

/** Kept in a client-only hook so the dedicated server never loads client classes. */
public final class ConflictClientEvents {
    private ConflictClientEvents() {}
    public static void register(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener(new ConflictReloadListener(true));
    }
}
