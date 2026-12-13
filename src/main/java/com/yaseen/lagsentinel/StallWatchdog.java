package com.yaseen.lagsentinel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Daemon monitor that reports when a watched thread has not made progress for too long.
 * When a stall is detected it logs the thread state and its full stack trace.
 *
 * <p>Audit M7: the monitor used to be unsupervised - a throwable in the loop (outside the one
 * {@code reportStall} call) killed it silently and the mod lost its core "is the game frozen" function for
 * the rest of the session. Every loop body is now guarded, each monitor is registered, and
 * {@link #ensureRunning()} lets {@link CoreIntegrity} restart a dead one.
 */
final class StallWatchdog {
    /** Set by the client each tick: the single-player game is paused, so the integrated server is not ticking. */
    static volatile boolean gamePaused;

    /** Everything needed to (re)start one monitor. */
    private record Spec(String monitorName, String label, AtomicBoolean running, LongSupplier lastProgressNanos,
                        Supplier<String> context, Supplier<Thread> watchedThread, long thresholdMs, int maxFrames) {}

    private static final Map<String, Spec> SPECS = new ConcurrentHashMap<>();
    private static final Map<String, Thread> THREADS = new ConcurrentHashMap<>();

    private StallWatchdog() {}

    static Thread start(String monitorName, AtomicBoolean running, LongSupplier lastProgressNanos,
                        Supplier<String> context, Supplier<Thread> watchedThread, long thresholdMs) {
        return start(monitorName, "THREAD_STALL", running, lastProgressNanos, context, watchedThread,
                thresholdMs, Integer.MAX_VALUE);
    }

    /** Same as above with a custom record label and a limit on the number of stack frames written. */
    static Thread start(String monitorName, String label, AtomicBoolean running, LongSupplier lastProgressNanos,
                        Supplier<String> context, Supplier<Thread> watchedThread, long thresholdMs, int maxFrames) {
        Spec spec = new Spec(monitorName, label, running, lastProgressNanos, context, watchedThread, thresholdMs, maxFrames);
        SPECS.put(monitorName, spec);
        return launch(spec);
    }

    /** Starts one monitor thread unless the registered one is still alive. */
    private static synchronized Thread launch(Spec spec) {
        Thread existing = THREADS.get(spec.monitorName());
        if (existing != null && existing.isAlive()) return existing;
        Thread monitor = new Thread(() -> loop(spec), "LagSentinel-Watch-" + spec.monitorName());
        monitor.setDaemon(true);
        monitor.setPriority(Thread.MIN_PRIORITY + 3);
        THREADS.put(spec.monitorName(), monitor);
        monitor.start();
        return monitor;
    }

    /** Core-guardian entry (audit M7): restarts a monitor whose thread died while its session is still running. */
    static boolean ensureRunning() {
        boolean restarted = false;
        for (Spec spec : SPECS.values()) {
            Thread thread = THREADS.get(spec.monitorName());
            if ((thread == null || !thread.isAlive()) && spec.running().get()) {
                launch(spec);
                restarted = true;
            }
        }
        return restarted;
    }

    private static void loop(Spec spec) {
        final String monitorName = spec.monitorName();
        final boolean serverMonitor = monitorName.startsWith("server");
        // poll often enough to catch a tick that is only a little longer than the threshold
        final long pollMs = Math.max(50L, Math.min(1000L, spec.thresholdMs() / 4L));
        long lastReportNanos = 0L;
        boolean resumeGrace = false;
        while (spec.running().get()) {
            try {
                Thread.sleep(pollMs);
                // a paused single-player server does not tick on purpose; skip it, plus a short grace period after resuming
                if (serverMonitor && gamePaused) {
                    resumeGrace = true;
                    continue;
                }
                if (serverMonitor && resumeGrace) {
                    resumeGrace = false;
                    Thread.sleep(Math.max(pollMs, 1000L));
                    continue;
                }
                long now = System.nanoTime();
                long last = spec.lastProgressNanos().getAsLong();
                long stalledMs = (now - last) / 1_000_000L;
                if (last <= 0L || stalledMs < spec.thresholdMs()) continue;
                // do not repeat the same stall report more often than every 5 seconds
                if (lastReportNanos != 0L && now - lastReportNanos < 5_000_000_000L) continue;
                lastReportNanos = now;
                reportStall(monitorName, spec.label(), serverMonitor, stalledMs, last, now, spec.maxFrames(),
                        spec.watchedThread(), spec.context());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable error) {
                // audit M7: the WHOLE body is guarded, not only reportStall. The monitor must survive and
                // say that it hit a problem; CoreIntegrity restarts it only if it ever really dies.
                try {
                    DiagnosticsLog.log("WATCHDOG_LOOP_ERROR monitor=" + DiagnosticsLog.clean(monitorName)
                            + " error=" + DiagnosticsLog.clean(error.toString())
                            + (error.getStackTrace().length == 0 ? "" : " at=" + error.getStackTrace()[0]));
                    WarningSystem.watchdogDied(monitorName, error);
                } catch (Throwable ignored) {
                    // a broken logger must not kill the monitor either
                }
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException e2) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** One stall report: the record, the stack, the attribution, the lock report and the player warning. */
    private static void reportStall(String monitorName, String label, boolean serverMonitor, long stalledMs,
                                    long last, long now, int maxFrames, Supplier<Thread> watchedThread,
                                    Supplier<String> context) {
        Thread target = watchedThread.get();
        DiagnosticsLog.log(label + " monitor=" + DiagnosticsLog.clean(monitorName)
                + " stalled_ms=" + stalledMs + " last_progress_ns=" + last + " detected_ns=" + now
                + " watched_thread=" + (target == null ? "unknown" : DiagnosticsLog.clean(target.getName()))
                + " thread_state=" + (target == null ? "unknown" : target.getState())
                + " context=" + DiagnosticsLog.clean(context.get())
                + " phase=" + PhaseTracker.forMonitor(monitorName)
                + " " + DiagnosticsLog.runtimeStats());
        AreaEntityMonitor.start(serverMonitor ? "server" : "client", last, now, label);
        if (target == null) return;
        StackTraceElement[] frames = target.getStackTrace();
        int boundedFrames = Math.min(maxFrames, 24);
        DiagnosticsLog.log(label + "_STACK_BEGIN monitor=" + DiagnosticsLog.clean(monitorName)
                + " frame_count=" + frames.length + " frames_written=" + Math.min(frames.length, boundedFrames)
                + " frame_cap=" + boundedFrames);
        for (int i = 0; i < frames.length && i < boundedFrames; i++) {
            DiagnosticsLog.log(label + "_STACK monitor=" + DiagnosticsLog.clean(monitorName)
                    + " frame=" + i + " at=" + frames[i]);
        }
        DiagnosticsLog.log(label + "_STACK_END monitor=" + DiagnosticsLog.clean(monitorName));
        // the samples taken while the thread was stalled show what it did over the whole stall
        String attribution = StackSampler.describeFor(monitorName, last, now);
        DiagnosticsLog.log(label + "_ATTRIBUTION monitor=" + DiagnosticsLog.clean(monitorName)
            + " stalled_ms=" + stalledMs + " last_progress_ns=" + last + " detected_ns=" + now + " phase=" + PhaseTracker.forMonitor(monitorName)
            // 1.0.4: the screen name comes from the side-agnostic holder - never a client class from common code
            + (serverMonitor ? "" : " screen=" + DiagnosticsLog.clean(ScreenContext.name()))
            + " " + attribution);
        LockReport.log(label, monitorName, target);
        // the freeze is happening right now: warn the player while it lasts (one warning per episode;
        // this watchdog repeats its report every 5 s and WarningSystem folds those into one episode)
        WarningSystem.stall(monitorName, stalledMs, last, now, attribution);
    }
}
