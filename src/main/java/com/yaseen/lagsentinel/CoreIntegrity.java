package com.yaseen.lagsentinel;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The core guardian (1.19.1): the protection layer that sits ABOVE the supervisor, the watchdog and the
 * logger, and the only thing in the mod that repairs them.
 *
 * <p>Everything that made the earlier design fragile had the same shape: one object was both the thing being
 * protected and the thing doing the protecting. The supervisor held the registry that an attacker cleared; the
 * logger owned the writer an attacker could stop; the watchdog was a thread an attacker could interrupt.
 * This class is written so that none of those losses is fatal:
 * <ul>
 *   <li>it keeps a SHADOW copy of every registration (id, kind, cadence), taken at registration time and
 *       never handed out, so a cleared registry is rebuilt in one second with the original cadences;</li>
 *   <li>it holds the last known good state of the logging pipeline (open / writer alive) and rebuilds the
 *       session in place when that state is lost, without needing the log to announce its own death;</li>
 *   <li>it holds the watchdog's thread and restarts the loop when the thread is gone;</li>
 *   <li>it watches the tick heartbeat of both sides; a gap longer than {@link #HANDLER_GAP_MS} while the
 *       process is alive means the event handlers were detached, and it re-registers them;</li>
 *   <li>its findings go into the main session log (1.19.4): records made while that log is dead or
 *       fault-blocked are held in memory and replayed into the rebuilt session.</li>
 * </ul>
 *
 * <p>It runs on its own daemon thread every second, reads only volatile state, and never touches game state
 * from that thread - the repairs it performs are: registry restore, log session rebuild, watchdog restart and
 * event-bus registration. It does not restart Minecraft, the server or the JVM.
 *
 * <p>Where its records go (1.19.4): the main session log only - there is no separate black box file any more.
 * A record made while that log is dead or fault-blocked is held in a bounded in-memory buffer (with a copy on
 * stderr) and replayed into the rebuilt session, so a destroyed log can no longer hide the fact that it was
 * destroyed.
 */
final class CoreIntegrity {
    private static final long TICK_MS = 1_000L;
    private static final long STATUS_MS = 30_000L;
    private static final long HANDLER_GAP_MS = 90_000L;
    /** While the same log symptom persists, the DETECTED/RECOVERY pair is re-recorded at most this often. */
    private static final long LOG_ALARM_REPEAT_MS = 10_000L;

    private static volatile boolean running;
    private static volatile Thread thread;
    private static volatile Path gameDirectory;
    private static volatile Runnable handlerRepair = () -> { };
    /** 1.0.3 audit fix: the old permanent {@code handlersRepaired} latch made the FIRST successful repair
     *  the LAST one - a second detach later in the same process was never detected or repaired again.
     * Detection now re-arms itself whenever ticks resume, and repeats exactly like the log-pipeline check. */
    private static volatile String lastHandlerSymptom = "";
    private static volatile long lastHandlerAlarmNs;
    private static final AtomicLong lastServerTickNs = new AtomicLong();
    private static final AtomicLong lastClientTickNs = new AtomicLong();
    private static volatile boolean tickedBefore;
    private static volatile long lastStatusNs;
    private static volatile long startedAtMs;
    private static volatile int restores;
    private static volatile String lastLogSymptom = "";
    private static volatile long lastLogAlarmNs;

    private CoreIntegrity() {}

    /** Starts the guardian. Idempotent: a second call never creates a second thread. */
    static synchronized void start(Path directory, Runnable repairHandlers) {
        if (directory != null) gameDirectory = directory;
        if (repairHandlers != null) handlerRepair = repairHandlers;
        if (running) return;
        running = true;
        startedAtMs = System.currentTimeMillis();
        String begin = "CORE_GUARDIAN_START components=supervisor_registry,log_pipeline,watchdog_thread,event_handlers"
                + " interval_ms=" + TICK_MS + " mode=" + OperatingMode.label()
                + " note=this_layer_is_outside_everything_it_protects";
        DiagnosticsLog.logOrHold(begin);
        thread = new Thread(CoreIntegrity::loop, "LagSentinel-CoreGuardian");
        thread.setDaemon(true);
        thread.start();
    }

    /** Proof of life from the game threads: a gap means the handlers are gone, not that the game is idle. */
    static void noteTick(long nowNs) {
        lastServerTickNs.set(nowNs);
        tickedBefore = true;
    }

    /** Same for the client side (integrated play). */
    static void noteClientTick(long nowNs) {
        lastClientTickNs.set(nowNs);
        tickedBefore = true;
    }

    static boolean isRunning() {
        return running;
    }

    static int restores() {
        return restores;
    }

    /**
     * Stops the guardian. Gated (audit M10): a same-package class from a foreign jar cannot silently switch
     * the protection layer off. Audit L21: the old thread is joined before a restart may create a new one,
     * so stop() followed quickly by start() can never leave two guardian threads running.
     */
    static synchronized void stop() {
        if (!OriginTrace.allowInternalHook("core_integrity", "stop")) return;
        running = false;
        Thread current = thread;
        thread = null;
        if (current != null) {
            current.interrupt();
            try {
                current.join(2_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void loop() {
        while (running) {
            try {
                Thread.sleep(TICK_MS);
            } catch (InterruptedException e) {
                if (!running) return;
            }
            try {
                pass();
            } catch (Throwable t) {
                // the guardian must outlive the thing that broke
                DiagnosticsLog.logOrHold("CORE_GUARDIAN_ERROR error=" + DiagnosticsLog.clean(String.valueOf(t))
                        + " note=this_pass_failed_the_next_one_runs_normally");
            }
        }
    }

    private static void pass() {
        boolean restoredSomething = false;
        restoredSomething |= checkRegistry();
        restoredSomething |= checkLog();
        restoredSomething |= checkWatchdog();
        restoredSomething |= checkHandlers();
        restoredSomething |= checkConflictCapture();
        restoredSomething |= checkSamplers();
        restoredSomething |= checkStallMonitors();
        if (restoredSomething) restores++;
        status(restoredSomething);
    }

    // ------------------------------------------------------------------ supervisor registry

    private static boolean checkRegistry() {
        List<String> shadow = SelfSupervisor.shadowIds();
        if (shadow.isEmpty()) return false; // nothing registered yet (very early startup)
        // audit L22: compare the ID SETS, not only the size - a removed entry plus an added one kept the
        // same size and was never restored.
        java.util.Set<String> expected = new java.util.TreeSet<>(shadow);
        java.util.Set<String> live = new java.util.TreeSet<>(SelfSupervisor.ids());
        if (live.equals(expected)) return false;
        boolean restored = false;
        if (!live.containsAll(expected)) {
            int before = live.size();
            int after = SelfSupervisor.restoreFromShadow();
            if (after > before) {
                record("CORE_GUARDIAN_RECOVERY component=supervisor_registry action=restore_from_shadow"
                        + " result=recovered detail=systems_before=" + before + " systems_after=" + after
                        + " expected=" + expected.size()
                        + " note=the_shadow_copy_is_never_handed_out_to_callers");
                restored = true;
            }
        }
        java.util.Set<String> unexpected = new java.util.TreeSet<>(live);
        unexpected.removeAll(expected);
        if (!unexpected.isEmpty()) {
            record("CORE_GUARDIAN_DETECTED component=supervisor_registry symptom=unexpected_entries"
                    + " ids=" + String.join(",", unexpected)
                    + " count=" + unexpected.size()
                    + " note=these_ids_were_never_registered_by_this_mod_the_shadow_copy_is_authoritative");
        }
        return restored;
    }

    // ------------------------------------------------------------------ logging pipeline

    private static boolean checkLog() {
        Path directory = gameDirectory;
        if (directory == null) return false;
        DiagnosticsLog.LogHealth health = DiagnosticsLog.watchdogHealth();
        if (health.sessionOpen() && health.writerAlive() && !health.failed()) {
            lastLogSymptom = "";
            return false;
        }
        // Startup is not a loss. Before the first session of this process exists, the previous
        // process's final journal decides: a confirmed clean end means there is nothing to rebuild
        // (the normal client/server start opens the session), while an unclean end keeps the exact
        // recovery below. Without this gate every launch looked like a destroyed log.
        if (!health.sessionOpen() && DiagnosticsLog.startupRecoveryNotNeeded(directory)) {
            lastLogSymptom = "";
            return false;
        }
        // The decision above reads the previous journal from disk; a normal client/server start may
        // have opened the session in the meantime. That is not a recovery.
        DiagnosticsLog.LogHealth current = DiagnosticsLog.watchdogHealth();
        if (current.sessionOpen() && current.writerAlive() && !current.failed()) {
            lastLogSymptom = "";
            return false;
        }
        String symptom = !health.sessionOpen() ? "session_closed"
                : (health.failed() ? "writer_failed" : "writer_thread_gone");
        // 1.19.4: while the same symptom persists, the DETECTED/RECOVERY pair is re-recorded at most every
        // LOG_ALARM_REPEAT_MS (the repair itself is still attempted on EVERY pass). The old code wrote the
        // pair once per second into a dead log, which could fill the held-records buffer with repeats.
        long now = System.nanoTime();
        boolean alarmDue = !symptom.equals(lastLogSymptom)
                || lastLogAlarmNs == 0L || now - lastLogAlarmNs >= LOG_ALARM_REPEAT_MS * 1_000_000L;
        if (alarmDue) {
            lastLogSymptom = symptom;
            lastLogAlarmNs = now;
            record("CORE_GUARDIAN_DETECTED component=log_pipeline symptom=" + symptom
                    + " evidence=pending_records=" + health.pending()
                    + " writer_alive=" + health.writerAlive()
                    + " failed=" + health.failed());
        }
        boolean rebuilt;
        try {
            rebuilt = DiagnosticsLog.ensureAlive(directory);
        } catch (Throwable t) {
            rebuilt = false;
        }
        if (alarmDue) {
            record("CORE_GUARDIAN_RECOVERY component=log_pipeline action=rebuild_session_in_place"
                    + " result=" + (rebuilt ? "recovered" : "failed")
                    + " detail=new_session_open=" + rebuilt);
        }
        return rebuilt;
    }

    // ------------------------------------------------------------------ watchdog thread

    private static boolean checkWatchdog() {
        if (!DiagnosticsConfig.watchdogEnabled()) return false;
        if (ExternalWatchdog.ensureRunning()) {
            record("CORE_GUARDIAN_RECOVERY component=watchdog_thread action=restart_loop"
                    + " result=recovered detail=the_previous_loop_was_gone_or_stopped");
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ event handlers

    private static boolean checkHandlers() {
        if (!tickedBefore) return false; // nothing has ticked yet: a menu or a starting server is not a detach
        long now = System.nanoTime();
        long last = Math.max(lastServerTickNs.get(), lastClientTickNs.get());
        if (last == 0L) return false;
        long gapMs = (now - last) / 1_000_000L;
        if (gapMs < HANDLER_GAP_MS) {
            // ticks are flowing again: whatever outage was repaired is over, and the detection is re-armed
            // so a LATER detach is detected and repaired exactly like the first one.
            lastHandlerSymptom = "";
            return false;
        }
        // same repeat policy as the log pipeline: the repair itself runs on EVERY pass while the gap
        // persists; the DETECTED/RECOVERY pair is re-recorded at most every LOG_ALARM_REPEAT_MS.
        boolean alarmDue = !"handler_gap".equals(lastHandlerSymptom)
                || lastHandlerAlarmNs == 0L || now - lastHandlerAlarmNs >= LOG_ALARM_REPEAT_MS * 1_000_000L;
        if (alarmDue) {
            lastHandlerSymptom = "handler_gap";
            lastHandlerAlarmNs = now;
            record("CORE_GUARDIAN_DETECTED component=event_handlers symptom=no_tick_for_too_long"
                    + " evidence=gap_ms=" + gapMs
                    + " note=detection_repeats_each_time_the_handlers_stop_not_only_the_first");
        }
        boolean repaired;
        try {
            handlerRepair.run();
            repaired = true;
        } catch (Throwable t) {
            repaired = false;
        }
        if (alarmDue) {
            record("CORE_GUARDIAN_RECOVERY component=event_handlers action=re_register_handlers"
                    + " result=" + (repaired ? "recovered" : "failed")
                    + " detail=gap_ms=" + gapMs
                    + " note=the_previous_registration_was_lost_or_detached_repair_repeats_on_every_detach");
        }
        return repaired;
    }

    // ------------------------------------------------------------------ conflict runtime capture thread

    private static boolean checkConflictCapture() {
        if (!DiagnosticsConfig.conflictDetection()) return false;
        boolean restarted = false;
        if (ConflictLogObserver.ensureRunning()) {
            record("CORE_GUARDIAN_RECOVERY component=conflict_runtime_capture action=restart_thread"
                    + " result=recovered detail=the_previous_capture_thread_was_gone_or_stopped");
            restarted = true;
        }
        // audit M9: a scan worker that died is retried (bounded inside ConflictDiagnostics)
        if (ConflictDiagnostics.ensureRunning()) {
            record("CORE_GUARDIAN_RECOVERY component=conflict_detector action=retry_scan"
                    + " result=recovered detail=the_previous_scan_worker_died_and_its_latch_was_released");
            restarted = true;
        }
        return restarted;
    }

    // ------------------------------------------------------------------ samplers and stall monitors (audit M6/M7)

    private static boolean checkSamplers() {
        if (StackSampler.ensureRunning()) {
            record("CORE_GUARDIAN_RECOVERY component=stack_sampler action=restart_thread"
                    + " result=recovered detail=the_previous_sampler_thread_was_gone");
            return true;
        }
        return false;
    }

    private static boolean checkStallMonitors() {
        if (StallWatchdog.ensureRunning()) {
            record("CORE_GUARDIAN_RECOVERY component=stall_watchdog action=restart_thread"
                    + " result=recovered detail=the_previous_monitor_thread_was_gone");
            return true;
        }
        return false;
    }

    private static void status(boolean restoredSomething) {
        long now = System.nanoTime();
        if (lastStatusNs != 0L && now - lastStatusNs < STATUS_MS * 1_000_000L) return;
        lastStatusNs = now;
        DiagnosticsLog.LogHealth health = DiagnosticsLog.watchdogHealth();
        String line = "CORE_GUARDIAN_STATUS systems=" + SelfSupervisor.size()
                + " expected=" + SelfSupervisor.shadowIds().size()
                + " session_open=" + health.sessionOpen()
                + " writer_alive=" + health.writerAlive()
                + " watchdog_running=" + ExternalWatchdog.isRunning()
                + " log_held=" + DiagnosticsLog.heldRecords()
                + " restores=" + restores
                + " restored_this_pass=" + restoredSomething
                + " mode=" + OperatingMode.label()
                + " uptime_s=" + (System.currentTimeMillis() - startedAtMs) / 1000L;
        DiagnosticsLog.logOrHold(line);
    }

    /** One guardian record: the session log is the only journal (1.19.4); a record made while that log is
     * dead or fault-blocked is held in memory and replayed into the rebuilt session. */
    private static void record(String line) {
        DiagnosticsLog.logOrHold(line);
    }
}
