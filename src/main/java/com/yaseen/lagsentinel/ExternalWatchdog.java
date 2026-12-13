package com.yaseen.lagsentinel;

import java.nio.file.Path;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;

/**
 * The external watchdog: a layer OUTSIDE the supervised call graph, watching the whole logging system
 * from its own daemon thread on its own schedule. It is deliberately not registered with
 * {@code SelfSupervisor} (nothing supervises the supervisor from inside the same graph) and it is never
 * restarted by anything inside the mod.
 *
 * <p>What it watches, every {@code watchdogIntervalSeconds}:
 * <ul>
 *   <li>the logging pipeline: no active session while the server runs, a writer marked failed, a dead
 *       writer thread with pending records, or a writer that stopped making progress while records wait
 *       (all read from {@link DiagnosticsLog#watchdogHealth()});</li>
 *   <li>injected blocks that the supervisor sweep did not clear within one interval;</li>
 *   <li>the supervision sweep itself (evidence only: a dead tick loop cannot be restarted from inside
 *       the JVM, and the watchdog never restarts Minecraft, the server or the JVM).</li>
 * </ul>
 *
 * <p>Recovery is bounded to what the same JVM can honestly do: the log pipeline is rebuilt in place
 * (force-close the dead session, start a fresh one) and injected blocks are cleared. When the log
 * itself is dead, detections cannot be written - they go to stderr AND into a buffer that is flushed
 * into the NEW session on the first healthy tick, so the evidence of the outage survives in the log
 * the player sends.
 *
 * <p>Records (English): {@code WATCHDOG_DETECTED} (component, symptom, evidence, observed_at),
 * {@code WATCHDOG_RECOVERY} (component, action, result, detail) and {@code WATCHDOG_STATUS}
 * (periodic proof of life, config {@code watchdogStatusSeconds}).
 */
final class ExternalWatchdog {
    private static volatile boolean running;
    private static volatile Thread loopThread;
    private static volatile Path gameDirectory;
    private static volatile BooleanSupplier serverRunning = () -> false;
    private static final ConcurrentLinkedQueue<String> PENDING = new ConcurrentLinkedQueue<>();
    private static volatile long lastStatusNs;
    /** When the current server first looked up, so a never-swept state can be reported once (audit L20). */
    private static long serverUpSinceNs;
    private static boolean neverSweptReported;

    private ExternalWatchdog() {}

    static void configure(Path gameDirectory, BooleanSupplier serverRunning) {
        ExternalWatchdog.gameDirectory = gameDirectory;
        ExternalWatchdog.serverRunning = serverRunning;
    }

    static synchronized void start() {
        if (running) return;
        running = true;
        Thread thread = new Thread(ExternalWatchdog::loop, "LagSentinel-ExternalWatchdog");
        thread.setDaemon(true);
        loopThread = thread;
        thread.start();
    }

    /**
     * Stops the loop. In 1.19.1 this only takes effect while a test window is open: a stop request from a
     * normal session is refused and recorded, because the watchdog is one of the things an attacker would
     * silence first. The core guardian restarts the loop if the thread is gone anyway.
     */
    static void stop() {
        if (!OperatingMode.testMode()) {
            TamperGuard.allowWrite("external_watchdog", "stop", false);
            return;
        }
        running = false;
    }

    /** The JVM shutdown path: no policy question, the process is going down - but a foreign caller is refused and recorded (audit M10). */
    static void forceStop() {
        if (!OriginTrace.allowInternalHook("external_watchdog", "force_stop")) return;
        running = false;
    }

    static boolean isRunning() {
        Thread current = loopThread;
        return running && current != null && current.isAlive();
    }

    /** The guardian's repair entry: (re)starts the loop when it is gone. True when a restart happened. */
    static synchronized boolean ensureRunning() {
        if (isRunning()) return false;
        if (!DiagnosticsConfig.watchdogEnabled()) return false;
        running = true;
        Thread thread = new Thread(ExternalWatchdog::loop, "LagSentinel-ExternalWatchdog");
        thread.setDaemon(true);
        loopThread = thread;
        thread.start();
        DiagnosticsLog.log("WATCHDOG_REBUILT component=watchdog_thread action=start_loop result=recovered"
                + " note=the_previous_loop_was_gone_or_stopped_from_outside");
        return true;
    }

    private static void loop() {
        while (running) {
            long intervalMs = Math.max(5, DiagnosticsConfig.watchdogIntervalSeconds()) * 1000L;
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                if (!running) return;
            }
            try {
                tick();
            } catch (Throwable watchdogError) {
                // the watchdog must outlive anything it looks at, including its own bugs
                System.err.println("[LagSentinel-ExternalWatchdog] tick failed: " + watchdogError);
            }
        }
    }

    /** One watchdog pass; package-private so the loader-free harness can drive it on demand. */
    static void tick() {
        if (!DiagnosticsConfig.watchdogEnabled()) return;
        flushPendingDetections();
        boolean serverUp = serverRunning.getAsBoolean();
        long silenceS = Math.max(10, DiagnosticsConfig.watchdogSilenceSeconds());
        DiagnosticsLog.LogHealth health = DiagnosticsLog.watchdogHealth();

        if (serverUp) {
            if (!health.sessionOpen()) {
                detected("log_session", "no_active_session_while_the_server_is_running",
                        "session_open=false", true);
            } else if (health.failed()) {
                detected("log_writer", "writer_marked_failed_records_are_not_being_saved",
                        "failed=true pending_records=" + health.pending(), true);
            } else if (!health.writerAlive() && health.pending() > 0) {
                detected("log_writer", "writer_thread_dead_with_records_waiting",
                        "writer_alive=false pending_records=" + health.pending(), true);
            } else if (health.progressAgeS() >= silenceS && health.pending() > 0) {
                detected("log_writer", "writer_not_progressing_while_records_wait",
                        "progress_age_s=" + health.progressAgeS() + " pending_records=" + health.pending(), true);
            }
        }

        // 1.19.1: the watchdog no longer erases injected blocks behind the supervisor's back. Doing so made a
        // recovery look like it never happened (the block vanished before the supervisor could see it), and it
        // also hid tampering. Blocked systems are now the supervisor's staged recovery, and the watchdog only
        // reports what it sees.
        int blocked = FaultInjector.snapshot().size();
        if (blocked > 0) {
            logOrBuffer("WATCHDOG_STATUS blocked_systems=" + blocked
                    + " detail=supervisor_staged_recovery_is_responsible_not_the_watchdog"
                    + " " + FaultInjector.evidenceFields(), health);
        }

        long sweepAgeNs = SelfSupervisor.sweepAgeNs();
        long sweepAgeS = sweepAgeNs / 1_000_000_000L;
        long nowNs = System.nanoTime();
        if (!serverUp) { serverUpSinceNs = 0L; neverSweptReported = false; }
        else if (serverUpSinceNs == 0L) serverUpSinceNs = nowNs;
        long sweepWindowS = Math.max(silenceS, 60L);
        if (serverUp && sweepAgeNs < 0L) {
            // audit L20: "never swept" is not "healthy". Report it once a server has been up for the window.
            if (!neverSweptReported && nowNs - serverUpSinceNs > sweepWindowS * 1_000_000_000L) {
                neverSweptReported = true;
                detected("self_supervision_sweep", "the_supervised_sweep_has_never_run",
                        "sweep_age_s=never server_up_for_s=" + (nowNs - serverUpSinceNs) / 1_000_000_000L
                        + " note=a_sweep_that_never_ran_looks_healthy_if_its_age_is_reported_as_zero",
                        false);
            }
        } else if (serverUp && sweepAgeS > sweepWindowS) {
            detected("self_supervision_sweep", "the_supervised_sweep_has_not_run_recently",
                    "sweep_age_s=" + sweepAgeS
                    + " note=the_tick_loop_cannot_be_restarted_from_inside_the_jvm_no_jvm_restart_will_be_attempted",
                    false);
        }

        long statusS = DiagnosticsConfig.watchdogStatusSeconds();
        if (statusS > 0) {
            long now = System.nanoTime();
            if (lastStatusNs == 0L) {
                lastStatusNs = now;
            } else if (now - lastStatusNs >= statusS * 1_000_000_000L) {
                lastStatusNs = now;
                logOrBuffer("WATCHDOG_STATUS session_open=" + health.sessionOpen()
                        + " writer_alive=" + health.writerAlive()
                        + " failed=" + health.failed()
                        + " pending_records=" + health.pending()
                        + " progress_age_s=" + health.progressAgeS()
                        + " injected_blocks=" + FaultInjector.snapshot().size()
                        + " " + FaultInjector.evidenceFields()
                        + " sweep_age_s=" + sweepAgeS
                        + " buffered_detections=" + PENDING.size()
                        + " note=external_watchdog_loop_alive_on_its_own_thread_rebuilds_log_session_only_never_restarts_the_jvm", health);
            }
        }
    }

    /**
     * One detection. When the log is alive the record goes straight into the session; when the log is
     * dead (the usual case for a watchdog worth having) it goes to stderr and into the buffer that the
     * first healthy tick flushes into the rebuilt session.
     */
    private static void detected(String component, String symptom, String evidence, boolean restartable) {
        String line = "WATCHDOG_DETECTED component=" + component + " symptom=" + symptom
                + " evidence=" + evidence
                + " observed_at=" + java.time.Instant.now().toString();
        DiagnosticsLog.LogHealth health = DiagnosticsLog.watchdogHealth();
        boolean logUsable = health.sessionOpen() && !health.failed() && health.writerAlive();
        if (logUsable) DiagnosticsLog.log(line);
        else {
            System.err.println("[LagSentinel-ExternalWatchdog] " + line);
            PENDING.add(line);
        }
        if (restartable && gameDirectory != null) {
            boolean rebuilt;
            try {
                rebuilt = DiagnosticsLog.restart(gameDirectory, "external_watchdog_recovery");
            } catch (Throwable restartError) {
                recovery(component, "restart_log_pipeline", "failed",
                        "error=" + DiagnosticsLog.clean(String.valueOf(restartError)), logUsable);
                return;
            }
            recovery(component, "restart_log_pipeline",
                    rebuilt ? "recovered" : "failed",
                    rebuilt ? "new_log_session_open=true buffered_detections_will_be_written_into_it"
                            : "the_pipeline_could_not_be_rebuilt_from_inside_the_jvm",
                    logUsable);
        }
    }

    private static void recovery(String component, String action, String result, String detail, boolean logUsable) {
        logOrBuffer("WATCHDOG_RECOVERY component=" + component + " action=" + action
                + " result=" + result + " detail=" + detail, null);
    }

    /** Writes to the log when it works; otherwise stderr plus the buffer (evidence survives the outage). */
    private static void logOrBuffer(String line, DiagnosticsLog.LogHealth known) {
        DiagnosticsLog.LogHealth health = known != null ? known : DiagnosticsLog.watchdogHealth();
        boolean logUsable = health.sessionOpen() && !health.failed() && health.writerAlive();
        if (logUsable) DiagnosticsLog.log(line);
        else {
            System.err.println("[LagSentinel-ExternalWatchdog] " + line);
            PENDING.add(line);
        }
    }

    /** Detections buffered while the log was dead, flushed into the rebuilt session. */
    private static void flushPendingDetections() {
        DiagnosticsLog.LogHealth health = DiagnosticsLog.watchdogHealth();
        if (!health.sessionOpen() || health.failed() || !health.writerAlive()) return;
        String line;
        while ((line = PENDING.poll()) != null) DiagnosticsLog.log(line);
        if (PENDING.isEmpty()) return;
    }

    /** Test support: clears the buffered detections. */
    static void resetForTest() {
        PENDING.clear();
        lastStatusNs = 0L;
    }
}
