package com.yaseen.lagsentinel;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Protection for every supervised system, from the logger down to the smallest tracker (1.19.1).
 *
 * <p>Since 1.19.1 there is no chat path into this guard at all: the {@code fault} command, its permission
 * check, its reason text and its requester record were deleted. Stop requests are refused in every mode,
 * including TEST. What this class still does, and does
 * first, is discover the ORIGIN from the live call stack - never from what the caller claims - so the evidence
 * line names the mod, the class and the method that asked, or says plainly that it is unattributable.
 *
 * <p>Policy:
 * <ul>
 *   <li>all requests are refused in every operating mode;</li>
 *   <li>the live origin is still captured so each refused request identifies its source when possible;</li>
 *   <li>a repeat offender is locked down for the rest of the session after
 *       {@code protectionLockdownAttempts} requests inside {@code protectionLockdownWindowSeconds}, so no
 *       stop/restart cycle can be driven through this entry point;</li>
 *   <li>an ENABLE request is always written with the same evidence, and is only honoured in a test window.</li>
 * </ul>
 */
final class SubSystemGuard {
    private static final String SELF_PACKAGE = "com.yaseen.lagsentinel.";
    private static final String[] INFRA = {
        "java.", "javax.", "jdk.", "sun.", "net.minecraft.", "com.mojang.", "net.minecraftforge.", "net.fabricmc.",
        "cpw.mods.", "io.netty.", "org.lwjgl.", "org.spongepowered.", "org.objectweb.asm.", "org.jetbrains."
    };
    private static final String[] GUARD_CLASSES = {
        SubSystemGuard.class.getName(), FaultInjector.class.getName(), TamperGuard.class.getName(),
        OperatingMode.class.getName(), OriginTrace.class.getName(), Thread.class.getName()
    };

    private static final Map<String, Deque<Long>> ATTEMPTS = new ConcurrentHashMap<>();
    private static final Set<String> LOCKDOWN = ConcurrentHashMap.newKeySet();

    /** One inspected stop request. blocked=false means the caller may proceed. */
    record Decision(boolean blocked, String outcome, String reason) {
        static Decision allow(String reason) { return new Decision(false, "allowed", reason); }
        static Decision block(String outcome, String reason) { return new Decision(true, outcome, reason); }
    }

    private SubSystemGuard() {}

    /**
     * Inspects one stop request at the moment it is made, writes the evidence line, returns the decision.
     * Stop requests are never accepted. There is no gameplay command, TEST window, or caller-supplied flag
     * that can opt into a stop path.
     */
    static Decision inspectDisable(String targetSystem, long durationSeconds, String reason) {
        String target = DiagnosticsLog.clean(targetSystem);
        String cleanReason = DiagnosticsLog.clean(reason == null || reason.isBlank() ? "unspecified" : reason);
        Snapshot snapshot = capture();

        int attempts = attemptsInWindow(target);
        if (LOCKDOWN.contains(target)) {
            logRequest(target, durationSeconds, cleanReason, snapshot, "lockdown",
                    "target_locked_down_this_session", attempts, true, "blocked_at_entry");
            return Decision.block("lockdown", "target_locked_down_this_session");
        }

        Decision decision;
        String detectionMode = "blocked_at_entry";
        boolean lockdownBefore = LOCKDOWN.contains(target);
        decision = Decision.block("blocked", "all_stop_requests_refused");
        detectionMode = snapshot.foreignMod != null ? "foreign_origin_observed"
                : (snapshot.selfSeen ? "internal_origin_observed" : "unattributed_origin");

        recordAttempt(target);
        attempts = attemptsInWindow(target);
        int limit = Math.max(1, DiagnosticsConfig.protectionLockdownAttempts());
        if (!lockdownBefore && attempts >= limit && LOCKDOWN.add(target)) {
            decision = Decision.block("lockdown", "lockdown_attempt_limit_reached");
            DiagnosticsLog.logOrHold("PROTECTION_LOCKDOWN target_system=" + target
                    + " attempts_in_window=" + attempts
                    + " window_seconds=" + DiagnosticsConfig.protectionLockdownWindowSeconds()
                    + " observed_at=" + java.time.Instant.now().toString()
                    + " note=all_future_stop_requests_for_this_system_are_refused_until_session_end");
        }
        boolean locked = LOCKDOWN.contains(target);
        logRequest(target, durationSeconds, cleanReason, snapshot, decision.outcome(),
                decision.reason(), attempts, locked, detectionMode);
        return decision;
    }

    /** Inspects one ENABLE request; external and test callers cannot mutate the fault state. */
    static Decision inspectEnable(String targetSystem) {
        String target = DiagnosticsLog.clean(targetSystem);
        Snapshot snapshot = capture();
        String policyReason;
        Decision decision;
        policyReason = "all_control_requests_refused";
        decision = Decision.block("blocked", policyReason);
        logEnableRequest(target, snapshot, policyReason, decision.outcome());
        return decision;
    }

    /** The guard's own view of one request, discovered from the live stack. */
    private record Snapshot(String foreignMod, boolean selfSeen, boolean commandFramesSeen,
                            String originClass, String originMethod) {}

    private static Snapshot capture() {
        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        String foreignMod = null, originClass = "unknown", originMethod = "unknown";
        String unknownClass = "unknown", unknownMethod = "unknown";
        boolean selfSeen = false, commandFrames = false;
        for (StackTraceElement frame : stack) {
            String cls = frame.getClassName();
            if (cls == null) continue;
            boolean guardFrame = false;
            for (String guard : GUARD_CLASSES) if (cls.equals(guard)) { guardFrame = true; break; }
            if (guardFrame) continue;
            if (cls.startsWith("net.minecraft.commands.") || cls.startsWith("com.mojang.brigadier.")) {
                commandFrames = true;
                continue;
            }
            if (isInfra(cls)) continue;
            if (cls.startsWith(SELF_PACKAGE)) {
                // audit M3: the package name is not proof - verify where the bytecode came from, exactly
                // like OriginTrace does, so a package squatter is logged as forged instead of SELF.
                boolean genuine;
                try {
                    genuine = OriginTrace.isGenuinelyOurs(Class.forName(cls, false, Thread.currentThread().getContextClassLoader()));
                } catch (Throwable notConfirmable) {
                    genuine = false;
                }
                if (!genuine) {
                    foreignMod = "unknown_package_squatter";
                    originClass = cls;
                    originMethod = frame.getMethodName();
                    break;
                }
                selfSeen = true;
                originClass = cls;
                originMethod = frame.getMethodName();
                continue;
            }
            String mod = ModPackageIndex.modOfClassName(cls);
            if ("lagsentinel".equals(mod)) { // indexed to our own jar through a relocated package
                selfSeen = true;
                originClass = cls;
                originMethod = frame.getMethodName();
                continue;
            }
            // the first non-self frame decides (audit M3): never keep searching for a friendlier one
            foreignMod = mod == null ? "unknown" : mod;
            originClass = cls;
            originMethod = frame.getMethodName();
            break;
        }
        if (foreignMod != null) return new Snapshot(foreignMod, selfSeen, commandFrames, originClass, originMethod);
        if (selfSeen) return new Snapshot(null, true, commandFrames, originClass, originMethod);
        return new Snapshot(null, false, commandFrames, unknownClass, unknownMethod);
    }

    private static boolean isInfra(String cls) {
        for (String prefix : INFRA) if (cls.startsWith(prefix)) return true;
        return false;
    }

    private static void recordAttempt(String target) {
        long now = System.nanoTime();
        long windowNs = Math.max(10, DiagnosticsConfig.protectionLockdownWindowSeconds()) * 1_000_000_000L;
        Deque<Long> times = ATTEMPTS.computeIfAbsent(target, k -> new ArrayDeque<>());
        synchronized (times) {
            Deque<Long> fresh = new ArrayDeque<>();
            for (Long t : times) if (now - t <= windowNs) fresh.addLast(t);
            fresh.addLast(now);
            ATTEMPTS.put(target, fresh);
        }
    }

    private static int attemptsInWindow(String target) {
        Deque<Long> times = ATTEMPTS.get(target);
        if (times == null) return 0;
        long now = System.nanoTime();
        long windowNs = Math.max(10, DiagnosticsConfig.protectionLockdownWindowSeconds()) * 1_000_000_000L;
        synchronized (times) {
            int count = 0;
            for (Long t : times) if (now - t <= windowNs) count++;
            return count;
        }
    }

    private static void logRequest(String target, long durationSeconds, String reason,
                                   Snapshot s, String outcome, String policyReason, int attempts,
                                   boolean lockdown, String detectionMode) {
        String verdict = s.foreignMod != null ? "SUSPECTED" : (s.selfSeen ? "SELF" : "UNKNOWN");
        String evidence = s.foreignMod != null ? "direct_stack_frame"
                : (s.selfSeen ? (s.commandFramesSeen ? "command_execution_path" : "internal_frame") : "unattributed");
        DiagnosticsLog.logOrHold("PROTECTION_STOP_REQUEST target_system=" + target
                + " duration_s=" + durationSeconds
                + " reason=" + reason
                + " channel=internal"
                + " observed_at=" + java.time.Instant.now().toString()
                + " origin_verdict=" + verdict
                + " origin_mod=" + (s.foreignMod != null ? s.foreignMod : "none")
                + " origin_class=" + DiagnosticsLog.clean(s.originClass)
                + " origin_method=" + DiagnosticsLog.clean(s.originMethod)
                + " evidence=" + evidence
                + " outcome=" + outcome
                + " attempts_in_window=" + attempts
                + " lockdown=" + lockdown
                + " detection_mode=" + detectionMode
                + " policy=" + policyReason
                + " mode=" + OperatingMode.label());
    }

    private static void logEnableRequest(String target, Snapshot s, String policyReason, String outcome) {
        String verdict = s.foreignMod != null ? "SUSPECTED" : (s.selfSeen ? "SELF" : "UNKNOWN");
        String evidence = s.foreignMod != null ? "direct_stack_frame"
                : (s.selfSeen ? (s.commandFramesSeen ? "command_execution_path" : "internal_frame") : "unattributed");
        DiagnosticsLog.logOrHold("PROTECTION_ENABLE_REQUEST target_system=" + target
                + " channel=internal"
                + " observed_at=" + java.time.Instant.now().toString()
                + " origin_verdict=" + verdict
                + " origin_mod=" + (s.foreignMod != null ? s.foreignMod : "none")
                + " origin_class=" + DiagnosticsLog.clean(s.originClass)
                + " origin_method=" + DiagnosticsLog.clean(s.originMethod)
                + " evidence=" + evidence
                + " outcome=" + outcome
                + " policy=" + policyReason
                + " mode=" + OperatingMode.label());
    }

    /** Test/replay support: drops all counters and lockdown state. Gated and recorded (audit M10). */
    static void reset() {
        if (!OriginTrace.allowInternalHook("protection_guard", "reset")) return;
        ATTEMPTS.clear();
        LOCKDOWN.clear();
    }
}
