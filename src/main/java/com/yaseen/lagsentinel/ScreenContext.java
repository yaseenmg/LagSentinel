package com.yaseen.lagsentinel;

/**
 * Side-agnostic holder for the current client screen class name (1.0.4).
 *
 * The client tick thread pushes the value; common code (the stall watchdog) only reads it.
 * That way no common class ever resolves a {@code net.minecraft.client} class to report a
 * screen name, so the common report path is safe on a dedicated server. The field is
 * volatile because the watchdog reads it from its own monitor thread - this replaces a
 * cross-thread read of a non-volatile field.
 */
final class ScreenContext {
    private static volatile String screenName = "none";

    private ScreenContext() {}

    /** Called from the client tick with the screen class name, or null when no screen is open. */
    static void set(String name) {
        screenName = name == null || name.isEmpty() ? "none" : name;
    }

    /** The last screen the client tick saw; "none" before the first tick or on a dedicated server. */
    static String name() {
        return screenName;
    }
}
