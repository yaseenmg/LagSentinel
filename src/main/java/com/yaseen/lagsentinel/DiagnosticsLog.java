package com.yaseen.lagsentinel;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asynchronous plain-text logger. Records are queued by the game threads (after {@link LogPolicy} has dropped, folded
 * and shortened them) and written by a dedicated daemon thread. One session = one file,
 * "latest_session-&lt;N&gt;.txt" (N is the session generation; the first session of a process is 1): a SESSION_START
 * line and a SESSION_SUMMARY line at the top, the records in time order,
 * and a detail appendix at the end of the same file. Overflow rotation and numbered part files do not exist.
 */
final class DiagnosticsLog {
    static final String FILE_PREFIX = "lagsentinel_";
    /** The journal file prefix for the current session: LagSentinel/latest_session-&lt;N&gt;.txt. */
    static final String LATEST_PREFIX = "latest_session-";
    private static final int SUMMARY_WIDTH = 330;
    static final String LOG_FOLDER = "LagSentinel";
    private static final String LEGACY_FOLDER = "Everything in this world";
    /** Folder and file prefix used before the mod was renamed to LagSentinel (1.8.0); their old logs are cleaned up once. */
    private static final String RENAMED_FROM_FOLDER = "Common " + "Bugfixes";
    private static final String RENAMED_FROM_PREFIX = "common" + "_bugfixes_";
    private static final LogItem STOP = new LogItem(null, null, true);

    private static volatile Session activeSession;
    /** The most recently created session, kept so the next start can retire its generation (audit H2). */
    private static volatile Session lastSession;
    private static volatile Path currentFile;
    /** Set by the JVM shutdown path: after this, no rebuild may reopen a session. */
    private static volatile boolean lockedForShutdown;
    /**
     * True once a session was opened in this process. Before that, "no session" is the normal startup
     * state, not a loss: the guardian only recovers when the previous process did not close cleanly.
     */
    private static volatile boolean sessionOpenedThisProcess;
    private static boolean startupCleanupDone;
    private static volatile long sessionSequence;
    static long sessionId() { return sessionSequence; }

    static synchronized boolean claimOnce(String key) {
        Session s = activeSession;
        return s != null && s.once.add(key);
    }

    static synchronized void serverStopped() {
        Session s = activeSession;
        if (s != null && s.hasClient) log("SESSION_DETACH source=server client_monitoring_continues=true");
        else stop("server_stopping");
    }

    private DiagnosticsLog() {}

    static synchronized void start(Path gameDirectory, String source) {
        if (lockedForShutdown) return;
        Session existing = activeSession;
        if (existing != null) {
            if ("client".equals(source)) existing.hasClient = true;
            log("SESSION_ATTACH source=" + clean(source) + " file=" + currentFile);
            return;
        }
        try {
            Path dir = gameDirectory.resolve(LOG_FOLDER);
            Files.createDirectories(dir);

            String cleanupSummary;
            if (!startupCleanupDone) {
                startupCleanupDone = true;
                Path legacyDir = gameDirectory.resolve(LEGACY_FOLDER).resolve("logs");
                Path legacyOldDir = gameDirectory.resolve("logs").resolve("warium-diagnostics");
                cleanupSummary = "OLD_LOG_CLEANUP startup_once=true "
                        + deletePreviousSessionLogs(dir, "current") + " "
                        + deletePreviousSessionLogs(dir.resolve("logs"), "layout_1_8") + " "
                        + removeOldLayout(dir) + " "
                        + deletePreviousSessionLogs(legacyDir, "legacy") + " "
                        + deletePreviousSessionLogs(legacyOldDir, "legacy_old") + " "
                        + deletePreviousSessionLogs(gameDirectory.resolve(RENAMED_FROM_FOLDER).resolve("logs"), "renamed")
                        + " " + removeRenamedFromFolder(gameDirectory)
                        + " " + removeOldBlackbox(dir)
                        + " current_dir=LagSentinel";
            } else {
                cleanupSummary = "OLD_LOG_CLEANUP skipped=already_run_this_process=true";
            }

            // Audit H2 follow-up: never reuse a generation number that is still on disk. The previous
            // process's latest_session-<N>.txt may survive cleanup (locked file, failed delete) and the
            // startup crash analysis may still be reading it - TRUNCATE_EXISTING on the same name would
            // destroy exactly the journal the "did the previous session close cleanly" decision needs.
            Path survivingGeneration = newestSessionGeneration(dir);
            if (survivingGeneration != null) sessionSequence = Math.max(sessionSequence, generationOf(survivingGeneration));
            sessionSequence++;
            // Retire the previous generation: if its writer is still blocked on disk I/O it must abort
            // instead of appending to, or rewriting the summary of, the file this session is about to use.
            Session previousGeneration = lastSession;
            if (previousGeneration != null) previousGeneration.superseded = true;
            String prefix = LATEST_PREFIX + sessionSequence;
            LogPolicy.configure(DiagnosticsConfig.compactLog(), DiagnosticsConfig.maxLineChars(), DiagnosticsConfig.heartbeatSampleSeconds());
            LogPolicy.reset();
            Session session = new Session(dir, prefix);
            lastSession = session;
            String reportedVersion = clean(VERSION_SOURCE.get());
            session.version = reportedVersion.isEmpty() || "unknown".equals(reportedVersion) ? BUILD_VERSION : reportedVersion;
            session.source = clean(source);
            session.hasClient = "client".equals(source);
            currentFile = session.journalPath();
            activeSession = session;
            sessionOpenedThisProcess = true;
            session.writerThread = new Thread(() -> writerLoop(session), "LagSentinel-LogWriter");
            session.writerThread.setDaemon(true);
            session.writerThread.start();
            ConflictDiagnostics.sessionOpenedAsync();

            log("LOG_STORAGE format=plain_log single_file_per_session=true rotation=disabled parts=none"
                    + " max_pending_records=" + DiagnosticsConfig.maxPendingRecords()
                    + " startup_cleanup=previous_session_logs_once_per_process=true async_writer=true");
            log(HostProfile.capture());
            log(OperatingMode.modeLine());
            log("LOG_DIRECTORY path=LagSentinel file=" + (currentFile == null ? "unknown" : currentFile.getFileName()) + " parts=none note=send_main_log_and_conflict_detector_report_for_conflict_investigation"
                    + " journal=main_diagnostics conflict_report=conflict_detector.txt code_evidence_in_both=true");
            log(cleanupSummary);
            String note = CrashAnalyzer.startupNote;
            if (note != null) {
                log(note);
                CrashAnalyzer.startupNote = null;
                // the previous session's file is gone now: its crash facts live on in this file.
                // 1.10.2: the carried line gets EXACTLY one marker, however many launches already added one
                for (String line : CrashAnalyzer.previousSessionLines) log(carriedLine(line));
                CrashAnalyzer.previousSessionLines = List.of();
            }
            log("FORMAT key=value; UTC ISO-8601 timestamps; one line per incident (max " + DiagnosticsConfig.maxLineChars()
                    + " chars) with verdict CONFIRMED|STRONG|WEAK|UNKNOWN; details at the end of this file after DETAIL_APPENDIX");
            log("LOG_GUIDE RENDER_INCIDENT / SERVER_INCIDENT / EXPLOSION_INCIDENT / ENTITY_GLITCH: verdict CONFIRMED = one mod dominated the stack samples "
                    + "(share>=70%, samples>=20, not a loading phase) or a lock owner agrees; STRONG = clear but weaker; WEAK = low share or few samples; "
                    + "UNKNOWN = vanilla/library code. Statistical evidence, not proof. MINOR_HITCHES folds weak hitches under 500 ms. "
                    + "Suppressed record counts are listed in POLICY_STATS in the appendix");
            log("LOG_GUIDE phase: client menu|world_loading|settling|steady, server starting|settling|steady. "
                    + "Hitches and stalls outside steady are usually loading work (recipes, class loading, chunk generation), not a faulty mod");
            log("LOG_GUIDE HITCH_ATTRIBUTION and *_ATTRIBUTION: stack samples taken during the hitch. top_mod is the mod whose code "
                    + "was running most often (top_mod=none means vanilla, Fabric/Forge or library code); all_stack_mods includes deeper mod frames, even at low shares; presence does not prove causality; top_frame is the innermost non-JDK frame; "
                    + "samples=0 means the hitch was shorter than the sample interval. Samples are statistical, not an exact profile");
            log("LOG_GUIDE *_LOCK and *_LOCK_OWNER: a blocked thread, the lock it waits for and the thread that holds it with its stack. "
                    + "The lock owner is an investigation lead, not proof of causality; timed waiting may be normal");
            log("LOG_GUIDE HITCH_CONTEXT entity counts are context only. diag_scan_ms in SERVER_HEARTBEAT is the time this mod's own "
                    + "entity scan took in the previous second");
            log("LOG_GUIDE ENTITY_LIFECYCLE_RETENTION: mod-agnostic entity retention evidence learned separately per entity type from completed KILLED/DISCARDED lifetimes; "
                    + "chunk unloads and dimension changes are excluded; no retention warning is issued before 8 completed lifetimes; "
                    + "expected_lifetime_ticks_p90 is the learned p90 baseline multiplied by 2.5 plus a 2-second grace; "
                    + "this is cohort evidence, not proof of a leak. ENTITY_GLITCH position_jump remains an independent spatial anomaly detector");
            log("LOG_GUIDE conflict_detector.txt: independent detailed report opened before the menu. Every discovered unique finding is retained; exact repeats update X in-place. "
                    + "Broken/dead-code candidates and observed code failures appear in both journals with available ownership/callsite evidence. "
                    + "Dead code is a static candidate, not proof; missing debug symbols/callers remain unknown. Risk and confidence are distinct. "
                    + "Scan budgets and omissions are explicitly reported; a partial scan is never complete.");
            log("LOG_GUIDE CONFLICT_STATIC_RUNTIME_LINK: a static overlap target (mixin/coremod/duplicate class/resource) that a LATER "
                    + "observed runtime error names again - the failing frame class, the missing symbol or the resource id. correlation_only=true: "
                    + "same-target evidence in two layers, never proof the overlap CAUSED the error; at most 8 link lines per observation, "
                    + "static_links_truncated=true says there were more. CONFLICT_MIRROR_LIMIT / CONFLICT_DEDUP_LIMIT: the journal mirror and the "
                    + "identical-observation dedup are capped (16384/8192/4096); beyond the cap the record exists in conflict_detector.txt only "
                    + "(dedup_capped_new_incident) and both caps are counted, so an error storm cannot grow memory without being reported.");
            log("LOG_GUIDE [YELLOW WARNING] / [ORANGE WARNING] / [RED WARNING]: the warning layer. All three levels are "
                    + "log records only (nothing is shown in chat, on the HUD or in the console). [RED WARNING] is written only for a "
                    + "confirmed incident that passes all five conditions: phase=steady, "
                    + "verdict=CONFIRMED, samples>=20, share>=70% and the same mod+frame seen >=3 times (explosion incidents carry their spawn "
                    + "evidence instead of the count). The red line reads: Confirmed lag from <mod>; repeats inside the 120 s "
                    + "cooldown update the (xN) counter — the log gets the first fold (repeats=N folded=true) and then at most one fold line per 10 s. "
                    + "One explosion = one incident = one red: a measured hitch is orange evidence and never opens an incident of its own");
            log("LOG_GUIDE delta=true records (LIVING_*, PROJECTILE_IMPACT, ITEM_USE_*): the entity was described in full earlier (same uuid); "
                    + "only the fields that changed since are written, unchanged=true means nothing changed, full_ms_ago is the age of that full "
                    + "description. LIVING_ATTACK_SUMMARY / LIVING_DAMAGE_SUMMARY: a burst of repeated damage folded into one line (repeats, "
                    + "accumulated_damage, window_ms)");
            log("LOG_GUIDE DIAG_SELF_COST and diag_*_ms in the heartbeats: this mod's own measured cost (tick and event handlers, log calls "
                    + "included). elapsed time is not CPU utilization; diag_share_pct covers handlers only, not all background work. diag_log_ms and diag_log_wait_ms overlap handlers; report I/O and growth-stack capture are separate inclusive diagnostics, never added to the share");
            log("LOG_GUIDE rule6 loading is not real lag: a hitch outside the steady phase is type=loading (log-only) with phase= loading= "
                    + "occurrence=first_time and note=loading_phase_freeze_expected_to_finish_will_not_repeat_during_play; it can never be red. "
                    + "A hitch in the steady phase is type=real_lag with stream=server_tick|client_render and occurrence=first_time|repeat_N|recurring_xN; "
                    + "an incident decided in a loading phase is capped at STRONG and never escalates to a red warning");
            log("LOG_GUIDE chunk_tracker_growing never names a mod: stack presence is not request evidence (a renderer was once blamed 617 times "
                    + "for chunks it only drew). top_mod is always none; observed chunk-frame owners appear in chunk_frame_candidates; render mods "
                    + "(embeddium/oculus/sodium) are excluded entirely; during world generation the note is world_generating_no_single_owner; a "
                    + "warning fires only when the count GREW past its threshold (a plateau never warns again)");
            log("LOG_GUIDE watchdog_died = a monitor thread caught an error and survived (try/catch guards); monitoring continues, the reason= field "
                    + "names the error. MANUAL_MARK time=... marks the second the player pressed the Manual Log Mark key in game");
            log("LOG_GUIDE [RED WARNING] type=multi_task_dominance: a mod that rotates its lag across many task classes never satisfies "
                    + "same mod+frame >= 3, so one mod can collect confirmed incidents frame after frame without a red. When ONE mod reaches 3+ "
                    + "confirmed hitches across 2+ different frames, a multi_task_dominance red fires with confirmed_hitches=, distinct_frames= and "
                    + "frames= (up to four). Per-frame reds keep priority; explosions keep one-blast-one-red and never feed the dominance counter");
            log("LOG_GUIDE CHUNK_CENSUS ticket_types= mod_tickets=: chunk tickets are the request itself. Owner-carrying mod tickets name their "
                    + "owner mod (direct evidence, note=mod_tickets_name_their_owner_...); Fabric's vanilla tickets have no mod owner, so mod_tickets stays empty there. "
                    + "ticket_types=player:N means view-distance streaming, not a mod. ticket_probe=unavailable_<reason> says the reflection found nothing; CHUNK_CENSUS still arrives every 30 s");
            log("LOG_GUIDE PROTECTION_STOP_REQUEST / PROTECTION_ENABLE_REQUEST / PROTECTION_LOCKDOWN: no gameplay command can stop or enable a protected system. DIAGNOSTIC always refuses stop requests; the separately armed TEST window accepts only a stack-attributed harness request. The supervisor reports recovery only after a later supervised execution succeeds; clearing a fault block alone is not recovery. Origin fields come from the live stack, and outcome=blocked means the target was unchanged");
            log("LOG_GUIDE SYSTEM_ROSTER: written wherever a log session starts. One line per supervised system, each with its state at that moment (ENABLED or DISABLED "
                    + "as configured, injected fault blocks included), plus the always-on protection_guard and external_watchdog. Mid-session state changes keep "
                    + "arriving as SELF_SYSTEM_STATUS / SELF_SYSTEM_FAILURE / SELF_SYSTEM_RECOVERED / SELF_SYSTEM_ROLLCALL");

            log("LOG_GUIDE DISK_IO: Windows uses Kernel32 process logical counters and OSHI physical-disk counters when available. Linux process storage counters remain supported. DISK_IO_ACTIVITY is observed high throughput, never proven saturation. DISK_IO_PRESSURE requires device service-time plus repeated queued-I/O observations and remains a system-wide candidate, not proof that Minecraft or a mod caused lag. DISK_IO_CAPABILITY names the actual available sources; startup PENDING is not ENABLED until a measurement succeeds.");
            log("LOG_GUIDE privacy: player snapshots, player actions, inventory, player identity and coordinates are not logged. A final redaction pass also removes "
                    + "identity, UUID, world/dimension and coordinate fields from live and held records before any policy, queue, stderr copy or file writer sees them. "
                    + "Entity and mod evidence remains only when it contains no such fields; earlier session files are not rewritten by this release");
            log("LOG_GUIDE noise gate: SOUND_PLAY, ENTITY_POPULATION and WORLD_SNAPSHOT are written ONLY when a hitch, stall or incident happened "
                    + "within the same second; otherwise they are dropped and counted in POLICY_STATS. The player records this guide used to cover were "
                    + "removed entirely (see the privacy guide)");
            log("LOG_GUIDE protection layer: LOG_MODE states the window a file was recorded in (DIAGNOSTIC = a normal session, TEST = a declared test window). CORE_TAMPER is one refused write into the mod's own state: component= names the structure (fault_registry, supervisor_registry), action= the write, origin_verdict/origin_mod/origin_class/origin_method where it came from, and outcome=refused means the structure is unchanged. CORE_GUARDIAN_* is the guardian above everything: it compares the live registry with its shadow copy, checks the log pipeline, the watchdog thread and the tick heartbeat every second, and writes CORE_GUARDIAN_DETECTED then CORE_GUARDIAN_RECOVERY with result=recovered or failed. SELF_SYSTEM_RECOVERY_ATTEMPT now carries stage=1 observe, stage=2 request clear, stage=3 force clear, plus blocked_for_ms= and remaining_ms=");            log("LOG_GUIDE OFF-HEAP: the heap watchdogs cannot see direct ByteBuffers or mapped files - gigabytes can sit outside the heap while heap_used_mb and the GC "
                    + "look perfectly normal. direct_used_mb= is added to every MEMORY_WARNING and MEMORY_LEAK_EVIDENCE, and RAM_PRESSURE_DIRECT fires when the direct pool stays above "
                    + "stall.directMemoryWarnMb (default 256) for directMemoryHoldSeconds (default 2 s). Direct buffers are NOT attributable from the pool - the record names the "
                    + "pressure and its growth rate, never a mod");
            log("LOG_GUIDE CLIENT_FREEZE / SERVER_SLOW_STREAK / LOCK_WAIT_STUCK: a render gap over 10 s with a live world is a freeze incident (the stall-watchdog slices "
                    + "inside the gap carry the attribution); slow tick after slow tick for slowStreakSeconds is ONE window incident with the accumulated attribution even when every "
                    + "tick was individually too small and unattributed (disk/I-O hogs); a thread seen in the SAME wait across scans for lockWaitThresholdMs writes LOCK_WAIT_STUCK with "
                    + "its stack - timed deadlocks (tryLock with a timeout, wait(timeout)) are invisible to findDeadlockedThreads. Idle worker parks are recognised by their stack shape "
                    + "and never reported");
            log("LOG_GUIDE old_object_*: jdk.OldObjectSample has NO per-object size field (no objectSize, no weight on JDK 17) - the earlier old_object_sampled_kb=0 was that "
                    + "missing field read from the wrong place. Sizes are now estimated from arrayElements for arrays; non-array objects count as one sample each (old_object_size_note= "
                    + "says which). old_object_static_owners= names the class each static-field path ends at (read from the java.lang.Class holder's description, then through the mod "
                    + "package index) with its mod candidate in old_object_referrer_mods=; old_object_self_retained= counts paths held by this mod's own classes");
            log("LOG_GUIDE completeness: CLIENT_FREEZE and SERVER_SLOW_STREAK are counted in the SESSION_SUMMARY (freezes= / slow_streaks=) and carry "
                    + "severity=SEVERE (10-30 s) or CRITICAL (over 30 s); render/server incidents at those durations carry the same severity. A 10 s+ attribution with NO stack "
                    + "samples still forms its incident with verdict=UNKNOWN instead of vanishing (I/O waits read as native). old_object_size_note now names every sampled_kb=0 "
                    + "cause (no array samples / unreadable fields, old_object_read_failures=) and old_object_heap_context_mb= is the JVM's SURVIVING HEAP at the GC that last saw "
                    + "the sample - heap-wide context, never an object size (probe-verified: byte[64] and byte[32] report the same value). ModPackageIndex indexes a relocated/"
                    + "shaded package only when the mod's own jar contains it AND the mod id is one of the package's segments (cpw.mods.mutil -> mutil), with relocation_indexed= "
                    + "and never_prefix_skipped= in the index summary; recovery attempts stop at the max and SELF_SYSTEM_PERMANENTLY_FAILED is written once (a later success "
                    + "still logs SELF_SYSTEM_RECOVERED and re-arms). DISK_IO_PRESSURE (Linux /proc/self/io, real storage bytes only) names sustained disk saturation - the "
                    + "2026-12-09 disk hog had only its tick symptoms in the log; diskIoScanMs=0 disables it, platforms without /proc get one honest disabled note");
            log("LOG_GUIDE WATCHDOG_*: an external daemon thread on its own schedule watches the logging pipeline, injected blocks and the "
                    + "supervision sweep. WATCHDOG_DETECTED says what it found, WATCHDOG_RECOVERY what it did (rebuilding the log session in place is "
                    + "its only restart capability; it never restarts Minecraft or the JVM), WATCHDOG_STATUS is its proof of life. Detections made while "
                    + "the log was dead are buffered on stderr and written into the rebuilt session");
            log("LOG_GUIDE MEMORY_CHURN alloc fields: while a churn episode is open the JVM's own allocation samples (JFR, "
                    + "jdk.ObjectAllocationSample) are recorded, and the closed episode reports alloc_mods=<mod:MB,...> alloc_classes= "
                    + "alloc_events= with measured bytes. verdict=churn_attributed means one mod holds >= 60% of sampled bytes with 50+ samples "
                    + "(alloc_mod= alloc_share=): the ALLOCATOR is named with direct evidence, but the sample does not show intent. "
                    + "alloc_profile=unavailable|too_few_samples degrades honestly to the stack_candidates correlation");
            log("LOG_GUIDE single journal and session-end system states: there is no separate black box file any more - "
                    + "CORE_TAMPER / CORE_GUARDIAN_* / PROTECTION_* / SELF_SYSTEM_* / LOG_MODE / WATCHDOG_* records are written to THIS "
                    + "session log only. A protection record made while the log was dead or fault-blocked is held in a bounded in-memory "
                    + "buffer (a copy goes to stderr) and replayed into the rebuilt session behind a LOG_RECOVERY_REPLAY marker line, so "
                    + "closing the log can no longer hide what happened while it was closed. At every session end a SYSTEMS_FINAL block "
                    + "writes one line per supervised system: final_status, failures= (how many times it stopped), recovers=, downtime_s=, "
                    + "last_stop_cause= (how it stopped: the exception, fault_block_by=<origin>, the stall reason or platform_unavailable) "
                    + "and recovered= (true when it came back up, false when it was still down when the session closed)");
            flushHeldRecords();
        } catch (Exception e) {
            activeSession = null;
            System.err.println("[LagSentinel] Could not create session log: " + e);
        }
    }

    /**
     * True when the policy drops this label unconditionally and the drop has been counted (POLICY_STATS stays exact):
     * the caller then skips building the line at all. False means build and log normally (also when logging is
     * unavailable or the compact policy is off, so nothing visible changes).
     */
    static synchronized boolean dropped(String label) {
        Session session = activeSession;
        if (session == null || session.failed) return false;
        return LogPolicy.dropUnbuilt(label);
    }

    /**
     * Normalises one carried-over previous-session line: every earlier launch re-prefixed the same record, so
     * line 9 of the session log held {@code PREVIOUS_SESSION_CRASH [LINE-0001] PREVIOUS_SESSION_CRASH ...} five
     * times and the actual evidence (the stack, the mods) was pushed out of the 4000-char detail. Stripping the
     * stale markers before re-prefixing keeps one launch = one marker (1.10.2).
     */
    private static String carriedLine(String line) {
        String text = line == null ? "" : line;
        text = PREVIOUS_CRASH_PREFIX.matcher(text).replaceFirst("");
        text = PREVIOUS_CRASH_TRUNCATION.matcher(text).replaceFirst("");
        return "PREVIOUS_SESSION_CRASH " + text;
    }

    private static final java.util.regex.Pattern PREVIOUS_CRASH_PREFIX =
            java.util.regex.Pattern.compile("^(?:(?:PREVIOUS_SESSION_CRASH|PREVIOUS SESSION CRASH)\\s+|\\[LINE-\\d+\\]\\s*)*");
    private static final java.util.regex.Pattern PREVIOUS_CRASH_TRUNCATION =
            java.util.regex.Pattern.compile("\\.\\.\\.\\[truncated \\d+ chars, see LINE-\\d+\\]$");

    static void log(String message) {
        if (FaultInjector.isDisabled("diagnostics_log")) return;
        final long selfCostStart = SelfCost.begin();
        try {
            boolean reenabled = FaultInjector.consumeReenabled("diagnostics_log");
            if (reenabled) {
                logLocked("SELF_SYSTEM_RECOVERED id=diagnostics_log kind=logger status=enabled was=error recovery_detection=first_write_after_silence");
            }
            logLocked(message);
            // the first write after the logger itself was unblocked is also the moment the records held
            // while it was silent can finally be written (1.19.4)
            if (reenabled) flushHeldRecords();
        } finally { SelfCost.end(SelfCost.LOG, selfCostStart); }
    }

    private static void logLocked(String message) {
        String safe = PrivacyRedactor.redact(message == null ? "null" : message.replace('\n', ' ').replace('\r', ' '));
        long waitStart = System.nanoTime();
        synchronized (DiagnosticsLog.class) {
        SelfCost.end(SelfCost.LOG_WAIT, waitStart);
        lastAcceptedNs = System.nanoTime();
        Session session = activeSession;
        if (session == null) return;
        if (session.failed) {
            session.failedRecords++;
            if (!session.warnedFailed) {
                session.warnedFailed = true;
                System.err.println("[LagSentinel] Logging is unavailable; records are not being saved. Check disk space/permissions. session=" + session.prefix);
            }
            return;
        }
        // The privacy filter runs before grouping, retention, taps or the async writer can retain the line.
        // The warning layer is fed AFTER process() returned (LogPolicy.drainTaps), avoiding a reentrant group mutation.
        for (String line : LogPolicy.process(safe, CLOCK.getAsLong())) enqueue(session, line);
        for (String error : LogPolicy.drainTaps()) enqueue(session, error);
        // Direct logger execution bypasses SelfSupervisor.get(): publish real success without recursion.
        SelfSupervisor.markSuccessful("diagnostics_log");
        }
    }

    /** Millisecond wall clock; replays inject the captured session time. Production runs on the real clock. */
    static volatile java.util.function.LongSupplier CLOCK = System::currentTimeMillis;

    /** Test hook: replays run on the captured session clock. Pass null to restore the real clock. */
    static void setClock(java.util.function.LongSupplier clock) {
        CLOCK = clock == null ? (java.util.function.LongSupplier) System::currentTimeMillis : clock;
    }

    private static void enqueue(Session session, String line) {
        if (session.queue.size() >= DiagnosticsConfig.maxPendingRecords()) {
            session.dropped.incrementAndGet();
            return;
        }
        session.queue.offer(new LogItem(Instant.ofEpochMilli(CLOCK.getAsLong()), line, false));
    }

    static synchronized void stop(String reason) {
        ConflictDiagnostics.flushCodeRepetitions();
        SoundDeduplicator.flush(System.nanoTime(), true);
        Session session = activeSession;
        if (session == null) return;
        SelfSupervisor.logFinalStates();
        for (String line : LogPolicy.flush(CLOCK.getAsLong())) enqueue(session, line);
        for (String error : LogPolicy.drainTaps()) enqueue(session, error);
        log("SESSION_END reason=" + clean(reason));
        session.finalSummary = LogPolicy.summaryLine();
        session.finalDetails = LogPolicy.details();
        activeSession = null;
        session.queue.offer(STOP);
    }

    /** Stops the log and waits briefly for the writer thread, so the end of the log is on disk. Used by the JVM shutdown hook. */
    static void shutdown(String reason, long waitMs) {
        EntitySnapshotTracker.awaitContext(Math.min(500L, Math.max(0L, waitMs)));
        Session session = activeSession;
        stop(reason);
        if (session != null && session.writerThread != null) {
            try {
                session.writerThread.join(waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Writes an exception and its causes as separate lines (message plus up to 40 frames each). */
    static void logThrowable(String label, Throwable error) {
        Throwable t = error;
        for (int depth = 0; t != null && depth < 6; depth++, t = t.getCause()) {
            log(label + " exception=" + clean(t.getClass().getName()) + " message=" + clean(String.valueOf(t.getMessage()))
                    + (depth == 0 ? "" : " caused_by_level=" + depth));
            StackTraceElement[] frames = t.getStackTrace();
            for (int i = 0; i < frames.length && i < 40; i++) {
                log(label + " level=" + depth + " frame=" + i + " at=" + frames[i]);
            }
        }
    }

    private static final class MemoryCheckState {
        long lastMemoryCheckNs;
        long lastMemoryWarnNs;
        long highHeapSinceNs;
        final long[] gcHistory = new long[10];
        final long[] gcTimesNs = new long[10];
        int gcHistoryIndex;
        int gcHistoryFilled;
        long lastGcCount = -1L;
        long lastGcHeapUsed = -1L;
        int retainedAfterGcSamples;
    }

    /** Separate per logical side so the client check is not starved by the server's one-second check. */
    private static final java.util.Map<String, MemoryCheckState> MEMORY_CHECKS = new java.util.HashMap<>();
    private static long memoryChecksSession = -1L;
    /** Guards only {@link #MEMORY_CHECKS} and its session marker. Never held while the session log is entered. */
    private static final Object MEMORY_LOCK = new Object();

    /** Called about once per second per side: warns when memory is nearly full or the GC works too much,
     *  and feeds the churn/retention trackers. The JVM heap is shared in integrated play, but each side
     *  keeps its own sampling cadence and workload correlation instead of suppressing the second caller.
     *
     *  <p>Lock order (audit C1): the per-side state is updated under {@link #MEMORY_LOCK}, and every
     *  record is written only after that block (and after the calls into WarningSystem / MemoryChurnTracker /
     *  RetentionTrend / AdaptiveSensitivity / DirectMemoryProbe) returned. The old method held
     *  {@code DiagnosticsLog.class} for all of it, which closed a lock cycle with WorkloadCensus. */
    static void checkMemory(String side) {
        long now = System.nanoTime();
        String key = side == null ? "unknown" : side;
        java.util.List<String> pending = new java.util.ArrayList<>(2);
        long heapUsed, heapMax, gcDelta, windowMs, gcCount, gcCountDelta;
        double percent;
        int warnPercent;
        long heapHoldNs;
        boolean warn;
        String warnReason = null;
        long heapAfterGc, retainedSamples;
        synchronized (MEMORY_LOCK) {
            long session = sessionId();
            if (memoryChecksSession != session) {
                memoryChecksSession = session;
                MEMORY_CHECKS.clear();
            }
            MemoryCheckState state = MEMORY_CHECKS.computeIfAbsent(key, ignored -> new MemoryCheckState());
            if (state.lastMemoryCheckNs != 0L && now - state.lastMemoryCheckNs < 900_000_000L) return;
            state.lastMemoryCheckNs = now;

            MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            long gcTime = 0L;
            long gcCountNow = 0L;
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                if (gc.getCollectionTime() > 0) gcTime += gc.getCollectionTime();
                if (gc.getCollectionCount() > 0) gcCountNow += gc.getCollectionCount();
            }
            long gcTenSecondsAgo = state.gcHistoryFilled >= state.gcHistory.length
                    ? state.gcHistory[state.gcHistoryIndex] : -1L;
            long oldestNs = state.gcHistoryFilled >= state.gcHistory.length ? state.gcTimesNs[state.gcHistoryIndex] : now;
            windowMs = Math.max(1L, (now - oldestNs) / 1_000_000L);
            state.gcHistory[state.gcHistoryIndex] = gcTime;
            state.gcTimesNs[state.gcHistoryIndex] = now;
            state.gcHistoryIndex = (state.gcHistoryIndex + 1) % state.gcHistory.length;
            if (state.gcHistoryFilled < state.gcHistory.length) state.gcHistoryFilled++;

            gcCountDelta = state.lastGcCount < 0L ? 0L : Math.max(0L, gcCountNow - state.lastGcCount);
            if (gcCountDelta > 0L && state.lastGcHeapUsed > 0L) {
                if (heap.getUsed() >= state.lastGcHeapUsed * 0.90) state.retainedAfterGcSamples++;
                else state.retainedAfterGcSamples = 0;
            }
            if (gcCountDelta > 0L) state.lastGcHeapUsed = heap.getUsed();
            state.lastGcCount = gcCountNow;

            heapUsed = heap.getUsed();
            heapMax = heap.getMax();
            heapAfterGc = state.lastGcHeapUsed;
            retainedSamples = state.retainedAfterGcSamples;
            gcCount = gcCountNow;
            percent = heapMax > 0 ? heapUsed * 100.0 / heapMax : 0.0;
            gcDelta = gcTenSecondsAgo < 0 ? 0L : gcTime - gcTenSecondsAgo;
            warnPercent = Math.max(50, DiagnosticsConfig.memoryWarnPercent() - AdaptiveSensitivity.warnPercentRelief());
            heapHoldNs = (long) (10_000_000_000L * AdaptiveSensitivity.warnHoldFactor());
            if (percent >= warnPercent) {
                if (state.highHeapSinceNs == 0L) state.highHeapSinceNs = now;
            } else state.highHeapSinceNs = 0L;
            boolean heapProblem = state.highHeapSinceNs != 0L && now - state.highHeapSinceNs >= heapHoldNs;
            boolean gcProblem = gcTenSecondsAgo >= 0 && gcDelta >= windowMs * 0.25;
            warn = (heapProblem || gcProblem) && (state.lastMemoryWarnNs == 0L || now - state.lastMemoryWarnNs >= 60_000_000_000L);
            if (warn) {
                state.lastMemoryWarnNs = now;
                warnReason = heapProblem ? "heap_nearly_full" : "gc_overhead";
            }
        }

        // Everything below runs OUTSIDE MEMORY_LOCK, and the session log is entered only at the very end.
        DirectMemoryProbe.observe(key, System.currentTimeMillis());
        WarningSystem.observeHeap(heapUsed, now);
        if (DiagnosticsConfig.memoryChurnTracking()) {
            for (String line : MemoryChurnTracker.observe(key, heapUsed, heapMax, gcCountDelta, now)) pending.add(line);
        } else if (DiagnosticsConfig.memoryTrendTracking()) {
            for (String line : RetentionTrend.observe(key, heapUsed, heapMax, gcCountDelta, now)) pending.add(line);
        }
        String adaptiveLine = AdaptiveSensitivity.observePressure(key, percent);
        if (adaptiveLine != null) pending.add(adaptiveLine);
        if (warn) {
            pending.add("MEMORY_WARNING side=" + key
                    + " reason=" + warnReason
                    + " heap_used_mb=" + heapUsed / 1048576L
                    + " heap_max_mb=" + (heapMax < 0 ? -1L : heapMax / 1048576L)
                    + " heap_percent=" + String.format(java.util.Locale.ROOT, "%.1f", percent)
                    + " gc_time_window_ms=" + gcDelta + " window_elapsed_ms=" + windowMs
                    + " gc_count_total=" + gcCount + " gc_count_delta=" + gcCountDelta
                    + " heap_after_gc_mb=" + (heapAfterGc < 0L ? -1L : heapAfterGc / 1048576L)
                    + " retained_after_gc_samples=" + retainedSamples
                    + " retention_verdict=" + (retainedSamples >= 3 ? "retention_signal" : "unknown")
                    + " gc_wall_share_percent=" + String.format(java.util.Locale.ROOT, "%.1f", gcDelta * 100.0 / windowMs)
                    + " heap_warn_percent=" + warnPercent
                    + " heap_warn_hold_ms=" + (heapHoldNs / 1_000_000L)
                    + ' ' + RetentionTrend.summary(key)
                    + ' ' + AdaptiveSensitivity.evidence()
                    + DirectMemoryProbe.fields()
                    + " advice=increase_xmx_or_reduce_load");
        }
        for (String line : pending) log(line);
    }

    static boolean isOpen() {
        return activeSession != null;
    }

    // ------------------------------------------------------------------ external watchdog support

    /** One external-watchdog reading of the logging pipeline's health. Ages are seconds, -1 = never. */
    record LogHealth(boolean sessionOpen, boolean writerAlive, boolean failed, int pending,
                     long progressAgeS, long acceptAgeS) {}

    private static volatile long lastAcceptedNs;

    /** The mod version compiled into this jar; used whenever loader metadata is not available. */
    static final String BUILD_VERSION = "1.0.3";
    /** The mod version written into SESSION_START; LagSentinel supplies it at setup (loader-free tests stub it). */
    private static volatile java.util.function.Supplier<String> VERSION_SOURCE = () -> BUILD_VERSION;

    static void setVersionSource(java.util.function.Supplier<String> source) {
        if (source != null) VERSION_SOURCE = source;
    }

    /** A health snapshot for ExternalWatchdog; never throws, never mutates anything. */
    static LogHealth watchdogHealth() {
        Session s = activeSession;
        long now = System.nanoTime();
        if (s == null) return new LogHealth(false, false, false, 0, -1L, -1L);
        long progressAge = s.lastProgressNs == 0L ? -1L : (now - s.lastProgressNs) / 1_000_000_000L;
        long acceptAge = lastAcceptedNs == 0L ? -1L : (now - lastAcceptedNs) / 1_000_000_000L;
        Thread writer = s.writerThread;
        return new LogHealth(true, writer != null && writer.isAlive(), s.failed,
                s.queue.size(), progressAge, acceptAge);
    }

    /**
     * The core guardian's repair entry: rebuild the pipeline when the session, the writer or the file is gone.
     * Unlike the watchdog's path this is called every second, so it returns true when nothing needed doing.
     */
    static synchronized boolean ensureAlive(Path gameDirectory) {
        if (lockedForShutdown) return false;
        Session s = activeSession;
        Thread writer = s == null ? null : s.writerThread;
        if (s != null && !s.failed && writer != null && writer.isAlive()) return true;
        if (gameDirectory == null) return false;
        return restart(gameDirectory, "core_guardian_recovery");
    }

    /** Called from the JVM shutdown hook before the final close: after this the session stays closed. */
    static void lockForShutdown() {
        lockedForShutdown = true;
    }

    /**
     * ExternalWatchdog recovery: force-closes a dead or stuck session (whatever was still in the queue is
     * re-held, not lost - audit H5) and starts a fresh session in the same folder. This is
     * the ONLY restart capability the watchdog has: it rebuilds the log inside the same JVM and never
     * restarts Minecraft or the JVM itself. Returns true when a new session is open afterwards.
     *
     * <p>Audit H2: the old writer may still be blocked on disk I/O when the join times out. The new session
     * therefore opens its OWN file name ({@code latest_session-<sequence>.txt}) and the old writer aborts
     * before writing anything once it is no longer the active session - it can never truncate or overwrite
     * the new session's file or summary.
     */
    static synchronized boolean restart(Path gameDirectory, String reason) {
        Session s = activeSession;
        if (s != null) {
            s.finalSummary = LogPolicy.summaryLine();
            s.finalDetails = LogPolicy.details();
            // hold what the old writer never got to, so protection evidence survives the restart
            LogItem queued;
            int reheld = 0, abandoned = 0;
            while ((queued = s.queue.poll()) != null) {
                if (queued.stop) continue;
                if (holdQuiet(queued.line)) reheld++; else abandoned++;
            }
            if (reheld + abandoned > 0)
                System.err.println("[LagSentinel] restart re-held " + reheld + " queued records, dropped " + abandoned
                        + " (held buffer full)");
            s.queue.offer(STOP);
            Thread writer = s.writerThread;
            if (writer != null && writer.isAlive()) {
                writer.interrupt(); // a writer blocked on disk IO must not hold the old file forever
                try {
                    writer.join(5_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            activeSession = null;
        }
        try {
            start(gameDirectory, reason);
        } catch (Throwable t) {
            System.err.println("[LagSentinel] Watchdog restart failed: " + t);
            return false;
        }
        LogHealth after = watchdogHealth();
        return after.sessionOpen();
    }

    static Path currentFile() {
        return currentFile;
    }

    // ------------------------------------------------------------------ previous-session end state

    /** What the previous process's final journal says about how it ended. NONE = no journal to judge. */
    enum PreviousSessionEnd { NONE, CLEAN, UNCLEAN }

    /**
     * The final journal of the previous process: the highest {@code latest_session-<N>.txt} generation,
     * never simply the newest file by modification time (audit H2). A session that was superseded by a
     * guardian rebuild keeps its own file with the {@code pending=true} placeholder summary; the last
     * generation is the one whose end marker describes how the process actually ended. Modification time
     * is only a tie-breaker, because a writer blocked on disk I/O can flush an older generation after
     * the newer one was closed.
     */
    static Path newestSessionGeneration(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) return null;
        Path best = null;
        long bestGeneration = Long.MIN_VALUE;
        long bestModified = Long.MIN_VALUE;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, LATEST_PREFIX + "*.txt")) {
            for (Path file : files) {
                if (!Files.isRegularFile(file)) continue;
                long generation = generationOf(file);
                if (generation < 0L) continue;
                long modified = lastModified(file);
                if (generation > bestGeneration || (generation == bestGeneration && modified > bestModified)) {
                    best = file;
                    bestGeneration = generation;
                    bestModified = modified;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return best;
    }

    /** The generation number of a {@code latest_session-<N>.txt} file, or -1 when the name is not one. */
    private static long generationOf(Path file) {
        String name = file.getFileName().toString();
        if (!name.startsWith(LATEST_PREFIX) || !name.endsWith(".txt")) return -1L;
        String number = name.substring(LATEST_PREFIX.length(), name.length() - ".txt".length());
        try {
            return Long.parseLong(number);
        } catch (NumberFormatException notAGeneration) {
            return -1L;
        }
    }

    private static long lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * True only when the journal's LAST complete line is the confirmed end marker. The marker is written
     * after the final summary (see {@link PlainTextJournalWriter#close()}), so it certifies the file is
     * complete - not merely that the text appears somewhere. A torn final line (hard kill during a write)
     * is never trusted, because a half-written SESSION_END must not read as a clean close.
     */
    static boolean hasCleanEnd(Path journal) {
        if (journal == null) return false;
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(journal.toFile(), "r")) {
            long length = file.length();
            if (length <= 0L) return false;
            int window = (int) Math.min(length, 256L * 1024L);
            byte[] bytes = new byte[window];
            file.seek(length - window);
            file.readFully(bytes);
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (!text.endsWith("\n") && !text.endsWith("\r")) return false; // torn last line
            String[] lines = text.split("\\R");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].strip();
                if (line.isEmpty()) continue;
                return line.contains(" | SESSION_END_CONFIRMED");
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The "previous session closed cleanly?" decision used at startup. It reads the final generation of
     * the previous process, so a superseded generation (pending summary, no end marker) can never make a
     * cleanly closed session look unclean.
     */
    static PreviousSessionEnd previousSessionEnd(Path gameDirectory) {
        if (gameDirectory == null) return PreviousSessionEnd.NONE;
        Path journal = newestSessionGeneration(gameDirectory.resolve(LOG_FOLDER));
        if (journal == null) return PreviousSessionEnd.NONE;
        return hasCleanEnd(journal) ? PreviousSessionEnd.CLEAN : PreviousSessionEnd.UNCLEAN;
    }

    /**
     * The core guardian's startup gate: before any session has opened in this process, a previous
     * journal that ended with the confirmed marker needs no rebuild - the normal client/server start
     * opens the session. Anything else (unclean end, no journal) keeps the guardian's existing
     * recovery behaviour exactly.
     */
    static boolean startupRecoveryNotNeeded(Path gameDirectory) {
        return !sessionOpenedThisProcess && previousSessionEnd(gameDirectory) == PreviousSessionEnd.CLEAN;
    }

    // ------------------------------------------------------------------ held protection records (1.19.4)

    /** Records made while the log was dead or fault-blocked, waiting for a healthy log to be replayed into. */
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> HELD_WHILE_DEAD =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger HELD_DROPPED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final int MAX_HELD = 2048;

    /** How many protection records are currently held because the log was dead or blocked. */
    static int heldRecords() {
        return HELD_WHILE_DEAD.size();
    }

    /**
     * The protection layer's write path (1.19.4): the session log is the only journal. When it is alive this
     * behaves exactly like {@link #log}; when the session is closed, the writer is dead, the file failed or
     * the logger itself is fault-blocked, the record is kept in a bounded in-memory buffer (with a copy on
     * stderr) instead of being dropped. The next healthy session - or the first write after the logger is
     * unblocked - replays everything behind a LOG_RECOVERY_REPLAY marker, so evidence made while the log was
     * dead reaches the file the player sends.
     *
     * <p>1.0.1 audit H5: "healthy" uses the same predicate as the external watchdog - an open session, a
     * live writer thread and no failure - not merely "a session object exists". A dead writer would
     * otherwise swallow the protection records that matter most.
     */
    static void logOrHold(String message) {
        if (!FaultInjector.isDisabled("diagnostics_log")) {
            Session session = activeSession;
            if (session != null && !session.failed && writerHealthy(session)) {
                log(message);
                return;
            }
        }
        hold(message);
    }

    /** True when the session's writer thread exists and is alive (the watchdog's own health predicate). */
    private static boolean writerHealthy(Session session) {
        Thread writer = session.writerThread;
        return writer != null && writer.isAlive();
    }

    private static void hold(String message) {
        String safe = PrivacyRedactor.redact(message == null ? "null" : message.replace('\n', ' ').replace('\r', ' '));
        if (HELD_WHILE_DEAD.size() < MAX_HELD) HELD_WHILE_DEAD.add(safe);
        else HELD_DROPPED.incrementAndGet();
        System.err.println("[LagSentinel] (held while the log is dead or blocked) " + safe);
    }

    /** Holds a record without the per-record stderr copy (used when a whole abandoned queue is re-held). */
    private static boolean holdQuiet(String message) {
        String safe = PrivacyRedactor.redact(message == null ? "null" : message.replace('\n', ' ').replace('\r', ' '));
        if (HELD_WHILE_DEAD.size() < MAX_HELD) { HELD_WHILE_DEAD.add(safe); return true; }
        HELD_DROPPED.incrementAndGet();
        return false;
    }

    /**
     * Writes the held records into the now-healthy session, behind one marker line that says how many there
     * were and whether the buffer overflowed while the log was dead. Called when a new session opens and
     * when the logger first writes after being unblocked. Never throws: a failure here cannot stop logging.
     */
    static synchronized void flushHeldRecords() {
        int held = HELD_WHILE_DEAD.size();
        int dropped = HELD_DROPPED.getAndSet(0);
        if (held == 0 && dropped == 0) return;
        Session session = activeSession;
        if (session == null || session.failed) return; // still dead: keep holding, try again next time
        try {
            log("LOG_RECOVERY_REPLAY held=" + held + " dropped_overflow=" + dropped
                    + " note=these_records_were_made_while_the_log_was_dead_or_fault_blocked_and_are_replayed_here");
            String line;
            while ((line = HELD_WHILE_DEAD.poll()) != null) log(line);
        } catch (Throwable t) {
            System.err.println("[LagSentinel] Could not replay held records: " + t);
        }
    }

    static int pendingCount() {
        Session session = activeSession;
        return session == null ? 0 : session.queue.size();
    }

    /** Deletes old "session-*" log files left by previous runs; returns a summary for the log. */
    private static String deletePreviousSessionLogs(Path directory, String label) {
        int deleted = 0;
        int failures = 0;
        if (!Files.isDirectory(directory)) {
            return label + "_deleted=0 " + label + "_failed=0";
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                boolean sessionLog = (name.startsWith("session-") || name.startsWith(LATEST_PREFIX) || name.startsWith(FILE_PREFIX) || name.startsWith(RENAMED_FROM_PREFIX))
                        && (name.endsWith(".log") || name.endsWith(".log.gz") || name.endsWith(".txt"));
                boolean evidenceJournal = (name.startsWith("last-session-evidence-session-")
                        || name.startsWith("last-session-evidence-" + FILE_PREFIX)
                        || name.startsWith("last-session-evidence-" + RENAMED_FROM_PREFIX))
                        && (name.endsWith(".txt") || name.endsWith(".tmp"));
                if ((!sessionLog && !evidenceJournal) || !Files.isRegularFile(file)) continue;
                try {
                    if (Files.deleteIfExists(file)) deleted++;
                } catch (IOException e) {
                    failures++;
                    System.err.println("[LagSentinel] Could not delete previous log " + file + ": " + e);
                }
            }
        } catch (IOException e) {
            failures++;
            System.err.println("[LagSentinel] Could not inspect previous logs in " + directory + ": " + e);
        }
        return label + "_deleted=" + deleted + " " + label + "_failed=" + failures;
    }

    /**
     * Deletes the black box file that versions before 1.19.4 wrote next to the session log. Since 1.19.4 the
     * session log is the only journal and nothing ever writes that file again, so a leftover from an earlier
     * version is removed once at startup instead of staying in the folder forever (a player who still sees it
     * might keep sending it instead of the session file). Runs once per process, with the rest of the startup
     * cleanup, and reports its counts in the OLD_LOG_CLEANUP line.
     */
    private static String removeOldBlackbox(Path logDirectory) {
        int removed = 0;
        int failed = 0;
        Path file = logDirectory.resolve("blackbox.txt");
        try {
            if (Files.deleteIfExists(file)) removed++;
        } catch (IOException e) {
            failed++;
            System.err.println("[LagSentinel] Could not delete the old black box file " + file + ": " + e);
        }
        return "blackbox_removed=" + removed + " blackbox_failed=" + failed;
    }

    /** Removes the 1.8 folder layout (LagSentinel/logs, LagSentinel/crash-analysis) once its files are gone. */
    private static String removeOldLayout(Path root) {
        int removed = 0;
        for (String name : new String[] {"crash-analysis", "logs"}) {
            Path folder = root.resolve(name);
            if (!Files.isDirectory(folder)) continue;
            try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
                for (Path file : files) {
                    String n = file.getFileName().toString();
                    if (Files.isRegularFile(file) && (n.startsWith("analysis-") || n.startsWith("unclean-exit-")
                            || n.startsWith("last-session-evidence"))) {
                        try { if (Files.deleteIfExists(file)) removed++; } catch (IOException ignored) { }
                    }
                }
                Files.deleteIfExists(folder); // only succeeds when empty: unknown files are never touched
            } catch (IOException ignored) {
                // best effort
            }
        }
        return "old_layout_files_removed=" + removed;
    }

    /** Removes the renamed-from folder ("Common Bugfixes") once: old session logs, journals and analyses. */
    private static String removeRenamedFromFolder(Path gameDirectory) {
        int removed = 0;
        Path root = gameDirectory.resolve(RENAMED_FROM_FOLDER);
        if (!Files.isDirectory(root)) return "renamed_folder_files_removed=0";
        try (Stream<Path> walk = Files.walk(root, 3)) {
            for (Path file : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                String n = file.getFileName().toString();
                if (Files.isRegularFile(file) && (n.startsWith("session-") || n.startsWith(LATEST_PREFIX)
                        || n.startsWith(FILE_PREFIX) || n.startsWith(RENAMED_FROM_PREFIX)
                        || n.startsWith("analysis-") || n.startsWith("unclean-exit-")
                        || n.startsWith("last-session-evidence"))) {
                    try { if (Files.deleteIfExists(file)) removed++; } catch (IOException ignored) { }
                }
            }
        } catch (IOException ignored) {
            // best effort
        }
        deleteIfEmpty(root.resolve("logs"));
        deleteIfEmpty(root.resolve("crash-analysis"));
        deleteIfEmpty(root);
        return "renamed_folder_files_removed=" + removed;
    }

    /** Deletes a folder only when it is empty; unknown files are never touched. */
    private static void deleteIfEmpty(Path folder) {
        try {
            if (!Files.isDirectory(folder)) return;
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
                if (entries.iterator().hasNext()) return;
            }
            Files.deleteIfExists(folder);
        } catch (IOException ignored) {
            // best effort
        }
    }

    /** The newest important records of this session (heartbeats, hitches, stalls, warnings), newest last. */
    static List<String> recentEvidence(int max) {
        Session session = activeSession;
        if (session == null) return List.of();
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                List<String> copy = new java.util.ArrayList<>(session.evidence);
                return copy.subList(Math.max(0, copy.size() - max), copy.size());
            } catch (RuntimeException concurrent) {
                // the writer thread appends while we copy: retry
            }
        }
        return List.of();
    }

    private static void writerLoop(Session session) {
        try (PlainTextJournalWriter writer = new PlainTextJournalWriter(session)) {
            boolean stopping = false;
            while (!stopping) {
                session.lastProgressNs = System.nanoTime(); // proof of life for the external watchdog
                if (session.superseded) break; // a newer generation owns the log now: write nothing more
                LogItem item;
                try {
                    item = session.queue.poll(1, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    // 1.19.1: an interrupt while simply waiting for work is not a writer failure. The old code
                    // marked the whole session failed here, so one stray interrupt (the harness interrupts this
                    // thread by name) turned into a silent log for the rest of the session.
                    if (Thread.currentThread().isInterrupted() && !session.queue.isEmpty()) continue;
                    continue;
                }
                if (item != null) {
                    if (item.stop) stopping = true;
                    else if (!session.superseded) writer.writeLine(item.text());
                }
                for (int drained = 0; !stopping && drained < 8192; drained++) {
                    if (session.superseded) { stopping = true; break; }
                    item = session.queue.poll();
                    if (item == null) break;
                    if (item.stop) stopping = true;
                    else writer.writeLine(item.text());
                }
                long droppedNow = session.dropped.getAndSet(0L);
                if (droppedNow > 0L && !session.superseded) {
                    writer.writeLine(Instant.now() + " | LOG_RECORDS_DROPPED count=" + droppedNow + " reason=queue_full");
                }
                writer.flush();
                // 1.9.0 removed the separate evidence journal: the log itself is flushed every second and
                // carries CRASH_* records, so a hard kill leaves the evidence in the (flushed) log file
            }
            if (!session.superseded) {
                LogItem item;
                while ((item = session.queue.poll()) != null) {
                    if (!item.stop) writer.writeLine(item.text());
                }
                writer.finish(session.finalSummary, session.finalDetails);
                writer.flush();
            }
        } catch (IOException e) {
            session.failed = true;
            System.err.println("[LagSentinel] Log writer failed for " + session.prefix
                    + "; queued_records=" + session.queue.size()
                    + "; error=" + e
                    + "; subsequent_events_will_not_be_saved=true");
        }
    }

    private static boolean evidenceLine(String line) {
        return line.contains("HEARTBEAT ") || line.contains("HITCH ") || line.contains("ATTRIBUTION ")
                || line.contains("THREAD_STALL") || line.contains("SLOW_TICK") || line.contains("MEMORY_WARNING")
                || line.contains("UNCAUGHT_EXCEPTION") || line.contains("LOG_RECORDS_DROPPED")
                || line.contains("_LOCK") || line.contains("SESSION_END") || line.contains("SESSION_START")
                || line.contains("_INCIDENT ") || line.contains("INCIDENT_ONGOING") || line.contains("ENTITY_GLITCH ")
                || line.contains("MINOR_HITCHES ") || line.contains("LOG_POLICY_ERROR")
                || line.contains("[YELLOW WARNING]") || line.contains("[ORANGE WARNING]")
                || line.contains("[RED WARNING]");
    }

    /** Heap / GC / thread / pending-queue figures appended to periodic heartbeat lines. */
    static String runtimeStats() {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long gcCount = 0L;
        long gcTime = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc.getCollectionCount() > 0) gcCount += gc.getCollectionCount();
            if (gc.getCollectionTime() > 0) gcTime += gc.getCollectionTime();
        }
        return "heap_used_mb=" + heap.getUsed() / 1048576L
                + " heap_committed_mb=" + heap.getCommitted() / 1048576L
                + " heap_max_mb=" + (heap.getMax() < 0 ? -1L : heap.getMax() / 1048576L)
                + " gc_count=" + gcCount
                + " gc_time_ms=" + gcTime
                + " jvm_threads=" + ManagementFactory.getThreadMXBean().getThreadCount()
                + " pending_log_records=" + pendingCount();
    }

    static String clean(String s) {
        if (s == null) return "unknown";
        return s.replace(' ', '_').replace('\n', '_').replace('\r', '_');
    }

    /**
     * Sanitiser for a fragment that is already a sequence of key=value fields (1.20.2). Unlike
     * {@link #clean(String)} it keeps the blanks between fields - it only folds line breaks, tabs and
     * runs of blanks. clean() turns "rise_mb=900 recovered=true window_ms=33396" into
     * "rise_mb=900_recovered=true_window_ms=33396", which reads as one glued field and defeats any
     * key=value parser; this one keeps the record parseable.
     */
    static String cleanFields(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').replaceAll(" {2,}", " ").trim();
    }

    private static final class Session {
        private final Path directory;
        private final String prefix;
        private final BlockingQueue<LogItem> queue = new LinkedBlockingQueue<>();
        private Thread writerThread;
        private volatile boolean failed;
        /** Set by the next session start: this generation must not write anything any more (audit H2). */
        private volatile boolean superseded;
        private volatile long lastProgressNs;
        private boolean warnedFailed;
        private long failedRecords;
        private final AtomicLong dropped = new AtomicLong();
        private final java.util.Set<String> once = new java.util.HashSet<>();
        private boolean hasClient;
        private String version = "unknown", source = "unknown";
        private volatile String finalSummary;
        private volatile List<String> finalDetails = List.of();
        private final java.util.ArrayDeque<String> evidence = new java.util.ArrayDeque<>();
        private int evidenceChars;
        private final long id = sessionSequence;
        private volatile Path journalFile;
        private void remember(String line) {
            if (!evidenceLine(line)) return;
            evidence.addLast(line); evidenceChars += line.length();
            while (evidence.size() > 512 || evidenceChars > 524288) evidenceChars -= evidence.removeFirst().length();
        }

        private Session(Path directory, String prefix) {
            this.directory = directory;
            this.prefix = prefix;
        }

        private Path journalPath() {
            // One file per SESSION GENERATION, never a shared name: a writer that is still blocked on a slow
            // disk can never truncate or overwrite the file of the session that replaced it (audit H2).
            return directory.resolve(LATEST_PREFIX + id + ".txt");
        }
    }

    private static final class LogItem {
        private final Instant at;
        private final String line;
        private final boolean stop;

        /** The timestamp text is built by the writer thread: formatting an Instant is not game-thread work. */
        String text() { return at == null ? line : at + " | " + line; }

        private LogItem(Instant at, String line, boolean stop) {
            this.at = at;
            this.line = line;
            this.stop = stop;
        }
    }

    private static final class PlainTextJournalWriter implements AutoCloseable {
        private final Session session;
        private BufferedWriter writer;
        private long uncompressedBytes;
        private String summaryPrefix = "";
        private long summaryOffset;
        private String pendingSummary;
        private int pendingAppendixLines;

        private PlainTextJournalWriter(Session session) throws IOException {
            this.session = session;
            openJournal();
            session.journalFile = session.journalPath();
            String start = Instant.now() + " | SESSION_START version=" + session.version + " source=" + session.source
                    + " file=" + currentFile.getFileName();
            session.remember(start);
            writeRaw(start);
            summaryPrefix = Instant.now() + " | ";
            summaryOffset = uncompressedBytes;
            writeRaw(summaryPrefix + pad("SESSION_SUMMARY pending=true reason=session_not_closed_cleanly"));
        }

        private static String pad(String text) {
            StringBuilder b = new StringBuilder(text.length() > SUMMARY_WIDTH ? text.substring(0, SUMMARY_WIDTH) : text);
            while (b.length() < SUMMARY_WIDTH) b.append(' ');
            return b.toString();
        }

        /**
         * Appendix and final summary; called once, on a clean end, after the last record. The confirmed
         * end marker is NOT written here: it is written by {@link #close()} only after the summary line
         * has been replaced, so its presence always means "the journal is complete", never "the journal
         * was about to be completed".
         */
        private void finish(String summary, List<String> details) throws IOException {
            if (summary == null) return;
            writeRaw("--- DETAIL_APPENDIX ---");
            for (String line : details) writeRaw(line);
            pendingAppendixLines = details.size();
            pendingSummary = pad(summary);
        }

        private void openJournal() throws IOException {
            Path path = session.journalPath();
            writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            currentFile = path;
        }

        private void writeLine(String line) throws IOException {
            session.remember(line);
            writeRaw(line);
        }

        private void writeRaw(String line) throws IOException {
            writer.write(line);
            writer.newLine();
            uncompressedBytes += line.getBytes(StandardCharsets.UTF_8).length
                    + System.lineSeparator().getBytes(StandardCharsets.UTF_8).length;
        }

        private void flush() throws IOException {
            writer.flush();
        }

        @Override
        public void close() throws IOException {
            if (writer != null) {
                writer.flush();
                writer.close();
                writer = null;
            }
            if (pendingSummary == null) return;
            if (session.superseded) { pendingSummary = null; return; } // a newer session owns the log: abort silently
            String summary = pendingSummary;
            pendingSummary = null;
            try {
                writeSummaryInPlace(summary);
            } catch (IOException e) {
                // No end marker without a final summary: the journal stays "unclean" on disk, which is
                // the truth - startup must recover instead of trusting a half-finished close.
                System.err.println("[LagSentinel] Could not write the session summary: " + e);
                return;
            }
            appendEndMarker();
        }

        /** Overwrites the reserved second line in place; same byte length, so nothing after it shifts. */
        private void writeSummaryInPlace(String summary) throws IOException {
            try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(session.journalFile.toFile(), "rw")) {
                file.seek(summaryOffset);
                // 1.19.1: the replaced line carries the END time. The old code wrote the START timestamp
                // here, so a summary describing the whole session looked like it was written before the
                // session began. Same byte length, so nothing after it shifts.
                String endPrefix = Instant.now() + " | ";
                String replacement = endPrefix + summary;
                int expected = summaryPrefix.length() + summary.length();
                if (replacement.length() < expected) {
                    StringBuilder padded = new StringBuilder(replacement);
                    while (padded.length() < expected) padded.append(' ');
                    replacement = padded.toString();
                } else if (replacement.length() > expected) {
                    replacement = replacement.substring(0, expected);
                }
                file.write(replacement.getBytes(StandardCharsets.UTF_8));
            }
        }

        /**
         * The durable clean-close marker: appended AFTER the final summary and synced to the device, so
         * the next startup can trust it. It is the last line of a cleanly closed journal and the only
         * line {@link #hasCleanEnd(Path)} accepts.
         */
        private void appendEndMarker() {
            String line = Instant.now() + " | SESSION_END_CONFIRMED appendix_lines=" + pendingAppendixLines;
            try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(session.journalFile.toFile(), "rw")) {
                file.seek(file.length());
                file.write((line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
                file.getFD().sync();
            } catch (IOException e) {
                System.err.println("[LagSentinel] Could not write the session end marker: " + e);
            }
        }
    }
}
