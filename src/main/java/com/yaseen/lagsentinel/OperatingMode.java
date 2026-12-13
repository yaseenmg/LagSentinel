package com.yaseen.lagsentinel;

/**
 * Which mode this session runs in (1.19.1).
 *
 * <p>There are exactly two modes and no third way to stop a supervised system:
 * <ul>
 *   <li>{@link Mode#DIAGNOSTIC} (default, what a player's game runs) - observation only. Nothing outside
 *       this mod's own recovery path can stop, clear or re-arm a supervised system: every such request is
 *       refused at the fault registry and written down as a tamper attempt.</li>
 *   <li>{@link Mode#TEST} - a deliberate, recorded test window. Only here can a stop request reach the
 *       registry (the rehearsal harness needs it to prove that recovery works). Arming writes
 *       {@code LOG_MODE} into this session's log with the caller's origin, so a test session is never
 *       mistaken for a normal one (1.19.4: no second file - while the log is dead the line is held and
 *       replayed into the rebuilt session).</li>
 * </ul>
 *
 * <p>The old chat-based stop path was deleted from the root in 1.19.1: there is no command, no permission
 * level and no argument that can stop a system. Test mode is armed by code, never by chat text.
 */
final class OperatingMode {
    enum Mode { DIAGNOSTIC, TEST }

    private static volatile Mode mode = Mode.DIAGNOSTIC;
    private static volatile String armedBy = "none";
    private static volatile String armedReason = "none";
    private static volatile long armedAtMs;
    private static volatile String lastChangeBy = "startup";

    private OperatingMode() {}

    static Mode current() {
        return mode;
    }

    static boolean testMode() {
        return mode == Mode.TEST;
    }

    static String label() {
        return mode.name();
    }

    static long armedAtMs() {
        return armedAtMs;
    }

    /** Optional owner-controlled launch switch; deliberately no config reload or gameplay-command path exists.
     *  Audit L26: a mod can set a system property, but it cannot change the JVM launch arguments - so the
     *  property only arms TEST when it is actually present on the command line that started this process. */
    static synchronized String armFromLaunchProperty() {
        if (!Boolean.parseBoolean(System.getProperty("lagsentinel.testMode", "false"))) return "not_requested";
        boolean onCommandLine;
        try {
            onCommandLine = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                    .anyMatch(argument -> argument.equals("-Dlagsentinel.testMode=true"));
        } catch (Throwable unreadableArguments) {
            onCommandLine = false;
        }
        if (!onCommandLine) {
            DiagnosticsLog.logOrHold("CORE_TAMPER component=operating_mode action=arm_test outcome=refused"
                    + " reason=test_mode_property_not_on_the_jvm_command_line"
                    + " note=a_mod_can_set_a_system_property_but_cannot_change_the_launch_arguments"
                    + " observed_at=" + java.time.Instant.now());
            return "refused_property_not_on_command_line";
        }
        return armTest("jvm_launch_property", "explicit_test_mode_launch_flag");
    }

    /**
     * Arms test mode. Called by a test harness (never by gameplay code), and every arming is written into
     * this session's log with the origin discovered from the live stack. If the log pipeline is dead or
     * fault-blocked at that moment the line is held in memory and replayed into the rebuilt session, so a
     * test window can never hide by waiting for the log to be closed.
     */
    static synchronized String armTest(String by, String reason) {
        String who = by == null || by.isBlank() ? "unnamed_caller" : by.trim();
        String why = reason == null || reason.isBlank() ? "unspecified" : reason.trim();
        if (mode == Mode.TEST) {
            return "already_armed";
        }
        String origin = OriginTrace.originFields();
        if (!origin.contains("origin_verdict=SELF")) {
            // Package names are not sealed: a hostile mod can declare a class literally named
            // com.yaseen.lagsentinel.* to call this method with no reflection at all. OriginTrace now checks
            // where the calling class's bytecode actually came from, so a name match from a foreign jar reads
            // as origin_verdict=FORGED_PACKAGE here, not SELF - and arming is refused, not merely logged.
            DiagnosticsLog.logOrHold("CORE_TAMPER component=operating_mode action=arm_test outcome=refused"
                    + " reason=caller_not_genuinely_internal " + origin
                    + " observed_at=" + java.time.Instant.now()
                    + " note=requested_by=" + DiagnosticsLog.clean(who) + " mode_unchanged=" + mode.name());
            return "refused_not_genuinely_internal";
        }
        mode = Mode.TEST;
        armedBy = who;
        armedReason = why;
        armedAtMs = System.currentTimeMillis();
        lastChangeBy = who;
        String line = "LOG_MODE mode=TEST armed_by=" + DiagnosticsLog.clean(who)
                + " reason=" + DiagnosticsLog.clean(why)
                + " observed_at=" + java.time.Instant.now()
                + " " + origin
                + " note=this_test_window_is_recorded_stop_requests_are_still_refused_and_recovery_is_observed_not_forced";
        DiagnosticsLog.logOrHold(line);
        return "armed";
    }

    /** Returns to observation-only mode. Also recorded, never silent. */
    static synchronized String disarm(String by) {
        String who = by == null || by.isBlank() ? "unnamed_caller" : by.trim();
        if (mode == Mode.DIAGNOSTIC) return "already_diagnostic";
        mode = Mode.DIAGNOSTIC;
        lastChangeBy = who;
        String line = "LOG_MODE mode=DIAGNOSTIC disarmed_by=" + DiagnosticsLog.clean(who)
                + " observed_at=" + java.time.Instant.now()
                + " note=observation_only_again_no_request_can_stop_a_supervised_system";
        DiagnosticsLog.logOrHold(line);
        return "disarmed";
    }

    /** Written wherever a log session starts, so every file states the mode it was recorded in. */
    static String modeLine() {
        if (mode == Mode.TEST) {
            return "LOG_MODE mode=TEST armed_by=" + DiagnosticsLog.clean(armedBy)
                    + " reason=" + DiagnosticsLog.clean(armedReason)
                    + " armed_at_ms=" + armedAtMs
                    + " note=test_window_is_recorded_stop_requests_are_still_refused_and_recovery_is_observed_not_forced";
        }
        return "LOG_MODE mode=DIAGNOSTIC note=observation_only_no_command_or_permission_can_stop_a_supervised_system"
                + " last_change_by=" + DiagnosticsLog.clean(lastChangeBy);
    }

    /** Test support: back to the default without logging a mode change. Gated and recorded (audit M10). */
    static synchronized void resetForTest() {
        if (!OriginTrace.allowInternalHook("operating_mode", "reset_for_test")) return;
        mode = Mode.DIAGNOSTIC;
        armedBy = "none";
        armedReason = "none";
        armedAtMs = 0L;
        lastChangeBy = "startup";
    }
}
