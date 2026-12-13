package com.yaseen.lagsentinel;

import java.util.concurrent.atomic.AtomicLong;

/**
 * One place that decides whether a write into the mod's own state may happen, and writes down the attempt
 * either way (1.19.1).
 *
 * <p>Why it exists: the previous version trusted the call path. Anything that reached the fault map - a
 * command, a stray internal call, a reflection write from another mod - took effect. The map is now a guarded
 * map: the primary write methods ask here first. Every write is refused in every operating mode and written down
 * as {@code CORE_TAMPER}; test mode does not create an exception.
 *
 * <p>What is recorded is what the stack says: the first frame outside this mod and outside the JDK/library
 * layer, plus the thread that made the call. Since 1.19.4 the line goes into the main session log only
 * (no separate black box file): while that log is dead or fault-blocked the record is held in a bounded
 * in-memory buffer and replayed into the rebuilt session, so an attempt to blind the mod by closing the
 * log cannot hide the attempt itself.
 */
final class TamperGuard {
    private static final AtomicLong REFUSED = new AtomicLong();

    private TamperGuard() {}

    static long refused() {
        return REFUSED.get();
    }

    /**
     * @param component the guarded structure's name ({@code fault_registry}, {@code supervisor_registry}, ...)
     * @param action    what was attempted ({@code put}, {@code remove}, {@code clear}, ...)
     * @param allowInTestMode retained for binary/source compatibility; it is deliberately ignored
     * @return always false; guarded state is changed only by private recovery/reset code
     */
    static boolean allowWrite(String component, String action, boolean allowInTestMode) {
        String origin = OriginTrace.originFields();
        boolean allowed = false;
        String outcome = "refused";
        REFUSED.incrementAndGet();
        String line = "CORE_TAMPER component=" + DiagnosticsLog.clean(component)
                + " action=" + DiagnosticsLog.clean(action)
                + " outcome=" + outcome
                + " mode=" + OperatingMode.label()
                + " refused_total=" + REFUSED.get()
                + " " + origin
                + " observed_at=" + java.time.Instant.now()
                + " note=the_write_was_dropped_and_the_structure_is_unchanged";
        DiagnosticsLog.logOrHold(line);
        return allowed;
    }
}
