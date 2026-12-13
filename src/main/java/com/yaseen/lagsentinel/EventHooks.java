package com.yaseen.lagsentinel;

/**
 * Idempotent guard for loader callback registration.
 *
 * <p>Fabric callbacks are registered into static event lists and cannot be unregistered like a
 * Forge event-bus listener. CoreIntegrity's repair pass may therefore call the registration method
 * again; this guard makes sure a repeated call is a harmless no-op instead of registering every
 * handler twice (which would duplicate every event record).
 */
final class EventHooks {
    private static boolean installed;

    private EventHooks() {}

    /** Returns true only for the first successful call. */
    static synchronized boolean install(LagSentinel mod) {
        if (installed) return false;
        installed = true;
        return true;
    }

    /** True once the loader callbacks are in place. */
    static synchronized boolean installed() {
        return installed;
    }
}
