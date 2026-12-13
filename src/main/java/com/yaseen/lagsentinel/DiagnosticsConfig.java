package com.yaseen.lagsentinel;

import net.minecraftforge.common.ForgeConfigSpec;

/** Common config: single-journal settings and diagnostic budgets. */
final class DiagnosticsConfig {
    static final ForgeConfigSpec SPEC;
    private static final ForgeConfigSpec.BooleanValue CONFLICT_DETECTION;
    private static final ForgeConfigSpec.BooleanValue CONFLICT_RESOURCE_AUDIT;
    private static final ForgeConfigSpec.BooleanValue CONFLICT_RUNTIME_ERRORS;

    private static final int DEFAULT_MAX_PENDING = 200_000;

    private static final ForgeConfigSpec.IntValue MAX_PENDING;
    private static final ForgeConfigSpec.IntValue SLOW_TICK_MS;
    private static final ForgeConfigSpec.IntValue SLOW_TICK_FRAMES;
    private static final ForgeConfigSpec.IntValue MEMORY_WARN_PERCENT;
    private static final ForgeConfigSpec.IntValue HOTSPOT_THRESHOLD;
    private static final ForgeConfigSpec.BooleanValue ANALYZE_CRASHES;
    private static final ForgeConfigSpec.IntValue CRASH_LOG_LINES;
    private static final ForgeConfigSpec.IntValue SAMPLER_INTERVAL_MS;
    private static final ForgeConfigSpec.IntValue SETTLING_SECONDS;
    private static final ForgeConfigSpec.BooleanValue CAPACITY_ASSESSMENT;
    private static final ForgeConfigSpec.BooleanValue MEMORY_CHURN;
    private static final ForgeConfigSpec.BooleanValue MEMORY_TREND;
    private static final ForgeConfigSpec.IntValue LEAK_MB_PER_MIN;
    private static final ForgeConfigSpec.BooleanValue PERIODIC_CENSUS;
    private static final ForgeConfigSpec.BooleanValue CHUNK_TICKETS;
    private static final ForgeConfigSpec.BooleanValue ALLOCATION_PROFILING;
    private static final ForgeConfigSpec.BooleanValue LEAK_EVIDENCE;
    private static final ForgeConfigSpec.BooleanValue LOG_ENTITY_STATES;
    private static final ForgeConfigSpec.BooleanValue LOG_ENTITY_TICKS;
    private static final ForgeConfigSpec.BooleanValue LOG_ENTITY_JOIN_LEAVE;
    private static final ForgeConfigSpec.BooleanValue LOG_ENTITY_GONE;
    private static final ForgeConfigSpec.BooleanValue LOG_SOUNDS;
    private static final ForgeConfigSpec.BooleanValue VERBOSE_ENTITIES;
    private static final ForgeConfigSpec.BooleanValue LEGACY_HISTORY;
    private static final ForgeConfigSpec.IntValue ENTITY_MOVE_BLOCKS;
    private static final ForgeConfigSpec.BooleanValue COMPACT_LOG;
    private static final ForgeConfigSpec.BooleanValue DELTA_LOGGING;
    private static final ForgeConfigSpec.BooleanValue SELF_SUPERVISION;
    private static final ForgeConfigSpec.IntValue SELF_SUPERVISION_ROLLCALL_SECONDS;
    private static final ForgeConfigSpec.IntValue SELF_SUPERVISION_REPEAT_COOLDOWN_SECONDS;
    private static final ForgeConfigSpec.IntValue MAX_LINE_CHARS;
    private static final ForgeConfigSpec.IntValue HEARTBEAT_SAMPLE_SECONDS;
    private static final ForgeConfigSpec.BooleanValue WARNINGS_ENABLED;
    private static final ForgeConfigSpec.BooleanValue EARLY_WARNINGS;
    private static final ForgeConfigSpec.IntValue WARNING_COOLDOWN_SECONDS;
    private static final ForgeConfigSpec.IntValue ORANGE_COOLDOWN_SECONDS;
    private static final ForgeConfigSpec.IntValue RED_COOLDOWN_SECONDS;
    private static final ForgeConfigSpec.IntValue DIRECT_MEMORY_WARN_MB;
    private static final ForgeConfigSpec.IntValue DIRECT_MEMORY_HOLD_SECONDS;
    private static final ForgeConfigSpec.IntValue LOCK_WAIT_SCAN_MS;
    private static final ForgeConfigSpec.IntValue LOCK_WAIT_THRESHOLD_MS;
    private static final ForgeConfigSpec.IntValue SLOW_STREAK_SECONDS;
    private static final ForgeConfigSpec.IntValue DISK_IO_SCAN_MS;
    private static final ForgeConfigSpec.IntValue DISK_IO_PRESSURE_MIBPS;
    private static final ForgeConfigSpec.IntValue DISK_IO_WINDOW_MS;
    private static final ForgeConfigSpec.IntValue PROTECTION_LOCKDOWN_ATTEMPTS;
    private static final ForgeConfigSpec.IntValue PROTECTION_LOCKDOWN_WINDOW;
    private static final ForgeConfigSpec.BooleanValue WATCHDOG_ENABLED;
    private static final ForgeConfigSpec.IntValue WATCHDOG_INTERVAL;
    private static final ForgeConfigSpec.IntValue WATCHDOG_SILENCE;
    private static final ForgeConfigSpec.IntValue WATCHDOG_STATUS;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        builder.push("logging");
        MAX_PENDING = builder
                .comment("Maximum log records waiting in memory for the writer thread.",
                        "When the limit is reached new records are dropped and a LOG_RECORDS_DROPPED line is written.")
                .defineInRange("maxPendingRecords", DEFAULT_MAX_PENDING, 1_000, 5_000_000);
        LOG_ENTITY_STATES = builder
                .comment("Write ENTITY_STATE lines (meaningful state changes continuously; full keyframes only in verboseEntityLogging mode).")
                .define("logEntityStates", true);
        LOG_ENTITY_TICKS = builder
                .comment("Write ENTITY_TICK lines (aggregate unchanged-entity ticks every 30 seconds; per-entity lines only in verboseEntityLogging mode).",
                        "These are the largest part of the log. ENTITY_POPULATION still shows the entity counts without them.")
                .define("logEntityTicks", true);
        LOG_ENTITY_JOIN_LEAVE = builder
                .comment("Write ENTITY_JOIN and ENTITY_LEAVE lines.")
                .define("logEntityJoinLeave", true);
        LOG_ENTITY_GONE = builder
                .comment("Write ENTITY_NOT_IN_LOADED_SET lines (context-only notice after more than 10 consecutive missing scans; not a fault verdict).")
                .define("logEntityGone", false);
        LOG_SOUNDS = builder
                .comment("Write SOUND_PLAY lines for client sounds.")
                .define("logSounds", true);
        VERBOSE_ENTITIES = builder.comment("Compatibility mode: full keyframes and per-entity tick records. Default false uses one-second near-area records, two snapshots per lag incident, and aggregate tick summaries.")
                .define("verboseEntityLogging", false);
        LEGACY_HISTORY = builder.comment("Optional legacy five-sample incident context. Default false uses exactly START and END entity snapshots; enabling this adds extra history dumps.").define("legacyPreIncidentHistory", false);
        ENTITY_MOVE_BLOCKS = builder.comment("Movement from the last recorded position that triggers an entity state record.")
                .defineInRange("entityMovementBlocks", 2, 1, 64);
        COMPACT_LOG = builder.comment("One compact log per session: incident lines with verdicts, entity glitches only, details at the end of the file.",
                        "false restores the old record-for-everything output (very large files).")
                .define("compactLog", true);
        DELTA_LOGGING = builder
                .comment("Delta logging: an entity that was already described in an earlier record is referenced by",
                        "type/id/uuid and only the fields that changed are written (position, health, ...).",
                        "The full description is repeated every 60 s and whenever the entity is dead.")
                .define("deltaLogging", true);
        SELF_SUPERVISION = builder
                .comment("Supervise the mod's own subsystems while it runs: SELF_SYSTEM_STATUS at start, an immediate",
                         "SELF_SYSTEM_FAILURE/_STALLED/_RECOVERED line on any mid-session change, and a periodic SELF_SYSTEM_ROLLCALL.")
                .define("selfSupervisionEnabled", true);
        SELF_SUPERVISION_ROLLCALL_SECONDS = builder
                .comment("How often SELF_SYSTEM_ROLLCALL is written when nothing has changed.")
                .defineInRange("selfSupervisionRollcallSeconds", 300, 30, 3600);
        SELF_SUPERVISION_REPEAT_COOLDOWN_SECONDS = builder
                .comment("While a subsystem keeps failing, how often SELF_SYSTEM_FAILURE is re-affirmed (anti-spam).")
                .defineInRange("selfSupervisionRepeatCooldownSeconds", 60, 5, 3600);
        MAX_LINE_CHARS = builder.comment("Longest log line in characters; the full text of a longer line goes to the detail appendix at the end of the file.")
                .defineInRange("maxLineChars", 500, 200, 4000);
        HEARTBEAT_SAMPLE_SECONDS = builder.comment("In compact mode steady-state heartbeats are dropped; one is kept every this many seconds (0 = none) so the crash analysis still has a last heap/GC reading.",
                        "A heartbeat with fps below 20 or a tick above 100 ms in the steady phase is always kept (at most once per 5 s).",
                        "Default 10 s: a power cut can land anywhere, so the last proof of life must be at most 10 s old (session-11 report 1.1).")
                .defineInRange("heartbeatSampleSeconds", 10, 0, 3600);
        builder.pop();

        builder.push("detection");
        SLOW_TICK_MS = builder
                .comment("When one server tick takes longer than this (ms), write the server thread's stack trace (SLOW_TICK).",
                        "It shows which code made the tick slow.")
                .defineInRange("slowTickMs", 500, 100, 10_000);
        SLOW_TICK_FRAMES = builder
                .comment("How many stack frames to write for each SLOW_TICK report.")
                .defineInRange("slowTickStackFrames", 25, 5, 200);
        MEMORY_WARN_PERCENT = builder
                .comment("Write a MEMORY_WARNING when heap use stays at or above this percent for 10 seconds,",
                        "or when the garbage collector uses at least 25% of the time.")
                .defineInRange("memoryWarnPercent", 95, 50, 99);
        HOTSPOT_THRESHOLD = builder
                .comment("Write an ENTITY_HOTSPOT line when one chunk holds at least this many entities.")
                .defineInRange("entityHotspotThreshold", 100, 10, 5000);
        SAMPLER_INTERVAL_MS = builder
                .comment("Stack sampler interval in milliseconds (0 = off). The sampler records the server and client thread",
                        "stack and, when a hitch ends, writes HITCH_ATTRIBUTION with the mod whose code was running most often.",
                        "Sampling pauses the sampled thread for a moment at each sample; 50 ms is a light load.")
                .defineInRange("samplerIntervalMs", 50, 0, 1000);
        SETTLING_SECONDS = builder
                .comment("Seconds after entering a world (client) or after the server is ready (server) that are reported as",
                        "phase=settling. Hitches in the phases menu, world_loading, starting and settling are usually loading work.")
                .defineInRange("settlingSeconds", 30, 0, 600);
        CAPACITY_ASSESSMENT = builder
                .comment("Capacity verdicts: after every measured hitch a HITCH_VERDICT record judges whether the lag looks",
                        "like a weak machine (heavy scene, degraded steady baseline, GC pressure) or like one mod",
                        "(dominant stack attribution). Hitch warning lines carry the same verdict as capacity_verdict=.",
                        "The verdict is statistical evidence, not proof.")
                .define("capacityAssessment", true);
        MEMORY_CHURN = builder
                .comment("Memory churn tracking: heap rises are correlated with workload growth (entities, chunk loads).",
                        "A rise that real workload growth explains is logged as justified; a rise-and-release cycle with",
                        "no workload growth is logged as unexplained churn; a heap pinned near full is a leak suspicion.",
                        "Replaces the bare retention flag of older versions with a named reason for every rise.")
                .define("memoryChurnTracking", true);
        MEMORY_TREND = builder
                .comment("Retention trend: only used-heap samples observed after a GC enter the retained-floor series.",
                        "A separate last_post_gc value is reported; ordinary between-GC reads never overwrite it.",
                        "The trend fits a robust slope over up to 80 minutes, correlates entity/chunk workload, and",
                        "starts a bounded rolling JFR capture when an early persistent rise appears, before the final",
                        "leak threshold. MEMORY_LEAK_TREND reports the floor; MEMORY_LEAK_SUSPECTED requires evidence.",
                        "Allocator samples and long-lived-object samples are not proof of which mod retains references.")
                .define("memoryTrendTracking", true);
        LEAK_MB_PER_MIN = builder
                .comment("Unexplained post-GC growth (MB per minute) that may support a leak suspicion.",
                        "Lower catches slower leaks but needs a longer window before it is confident. With the default 1,",
                        "a leak of 4 MB/min is named after about 12 minutes, 10 MB/min after about 6, and a very slow",
                        "1 MB/min leak after roughly 50 minutes; 2 is more conservative.")
                .defineInRange("leakMbPerMinute", 1, 1, 64);
        PERIODIC_CENSUS = builder
                .comment("Every 30 seconds write ENTITY_CENSUS (entities by owning mod namespace, top types, growth) and,",
                        "on a server, CHUNK_CENSUS (loaded chunks per dimension with chunk-load event candidates).",
                        "Feeds the capacity verdicts and the memory churn correlation.")
                .define("periodicCensus", true);
        CHUNK_TICKETS = builder
                .comment("Chunk ticket probe (server): once per second read each level's chunk ticket sets and count owners.",
                        "Forge-owned tickets can name the requesting mod; player tickets mean view-distance streaming.",
                        "Owner presence age means that the owner had tickets across scans, not that one ticket survived.",
                        "CHUNK_CENSUS also tracks observed Load/Unload event residence times and recent anomalies.",
                        "Ticket counts are capped and dimension-scoped; truncated or unsupported scans are marked.",
                        "Pure reflection by class shape: unexpected internals degrade to ticket_probe=unavailable.")
                .define("chunkTicketProbe", true);
        ALLOCATION_PROFILING = builder
                .comment("Allocation profiling: churn episodes use a bounded 32 MB JFR recording. In parallel, an early",
                        "retention rise starts a rolling pre-trigger capture capped at 16 MB / 3 minutes (max duration 15 min),",
                        "which is snapshotted when a post-GC retention suspicion fires. Only at that point does it ask HotSpot",
                        "for an optional GC-root reference path (potentially expensive); unsupported JVMs fall back to a normal dump.",
                        "Mod-owned holder classes are reported as path candidates, not proof of a mod bug or sole retainer.",
                        "All JFR work is async, bounded and rate-limited.")
                .define("memoryAllocationProfiling", true);
        LEAK_EVIDENCE = builder
                .comment("After a leak suspicion, take two live-object class histograms about 90 s apart (each forces one full GC,",
                        "so expect one short pause per snapshot, at most 6 runs per session, 10 min apart) and scan static collections",
                        "of mod classes. A mod is named only when both sources agree; otherwise the log says leak_owner=unknown.")
                .define("leakEvidence", true);
        builder.pop();

        builder.push("crashAnalysis");
        ANALYZE_CRASHES = builder
                .comment("At startup, analyse a crash report / JVM crash file of the previous run and write the result to the top of",
                        "the newest 'LagSentinel/latest_session-N.txt'. Crashes during a run are also logged live (CRASH_MOMENT).")
                .define("analyzeCrashes", true);
        CRASH_LOG_LINES = builder
                .comment("How many lines from the end of the previous session log to add to a crash analysis (0 = none).")
                .defineInRange("logLinesInAnalysis", 150, 0, 2000);
        builder.pop();

        builder.push("warnings");
        WARNINGS_ENABLED = builder
                .comment("Master switch for the warning system. Warnings are log records only: nothing is shown in chat, on the HUD or in the console.")
                .define("warningsEnabled", true);
        EARLY_WARNINGS = builder
                .comment("Yellow early warnings before a lag (log records): entities rising, heap rising, learned entity lifecycle retention,",
                        "chunk trackers, growing mod archives, slowing ticks, broken entities.")
                .define("earlyWarnings", true);
        WARNING_COOLDOWN_SECONDS = builder
                .comment("Seconds between two yellow early warnings for the same cause (anti-spam).",
                        "150 entities for a whole minute means two warnings, not sixty.")
                .defineInRange("warningCooldownSeconds", 30, 1, 3600);
        ORANGE_COOLDOWN_SECONDS = builder
                .comment("Seconds between two orange strong warnings for the same cause (anti-spam).")
                .defineInRange("orangeCooldownSeconds", 60, 1, 3600);
        RED_COOLDOWN_SECONDS = builder
                .comment("Seconds between two red warnings for the same cause (same type + mod). The log",
                        "records every red regardless (repeats=N folded=true).")
                .defineInRange("redCooldownSeconds", 120, 0, 3600);
        builder.pop();
        builder.push("protection");
        PROTECTION_LOCKDOWN_ATTEMPTS = builder
                .comment("Stop requests for ONE system within protectionLockdownWindowSeconds (allowed or blocked)",
                         "after which the system is locked down for the rest of the session and every further",
                         "request for it is refused (PROTECTION_LOCKDOWN).")
                .defineInRange("protectionLockdownAttempts", 3, 1, 100);
        PROTECTION_LOCKDOWN_WINDOW = builder
                .defineInRange("protectionLockdownWindowSeconds", 60, 10, 3600);
        builder.pop();
        builder.push("watchdog");
        WATCHDOG_ENABLED = builder
                .comment("ExternalWatchdog: an independent daemon thread (own schedule, never supervised by",
                         "SelfSupervisor and never restarted by it) that watches the logging pipeline, the",
                         "injected blocks and the supervision sweep. Records WATCHDOG_DETECTED,",
                         "WATCHDOG_RECOVERY and WATCHDOG_STATUS. It can rebuild the log session in place;",
                         "it never restarts Minecraft, the server or the JVM.")
                .define("watchdogEnabled", true);
        WATCHDOG_INTERVAL = builder
                .defineInRange("watchdogIntervalSeconds", 15, 5, 600);
        WATCHDOG_SILENCE = builder
                .comment("A log writer with pending records and no progress for this long is considered stuck",
                         "and the watchdog rebuilds the pipeline (new session file, buffered evidence carried over).")
                .defineInRange("watchdogSilenceSeconds", 60, 10, 3600);
        WATCHDOG_STATUS = builder
                .comment("WATCHDOG_STATUS proof-of-life line every N seconds (0 = off).")
                .defineInRange("watchdogStatusSeconds", 60, 0, 3600);
        builder.pop();
        builder.push("offheap");
        DIRECT_MEMORY_WARN_MB = builder
                .comment("Off-heap visibility: the heap watchdogs cannot see direct ByteBuffers or mapped files -",
                        "gigabytes can sit outside the heap while heap_used_mb and the GC look perfectly normal.",
                        "When the direct pool stays above this many MB for the hold time, RAM_PRESSURE_DIRECT is",
                        "written with the pool totals and the growth rate. Default 256 MB.")
                .defineInRange("directMemoryWarnMb", 256, 32, 65_536);
        DIRECT_MEMORY_HOLD_SECONDS = builder
                .comment("How long (seconds) the direct pool must stay above the threshold before the record is",
                        "written, so one short allocation spike does not warn. Default 2 s.")
                .defineInRange("directMemoryHoldSeconds", 2, 1, 600);
        builder.pop();

        builder.push("stall");
        LOCK_WAIT_SCAN_MS = builder
                .comment("LockWaitProbe scans the thread dump every this many ms for threads stuck waiting on the",
                        "SAME lock across scans: timed deadlocks (tryLock with a timeout, wait(timeout)) are",
                        "invisible to findDeadlockedThreads. Idle worker parks are recognised and ignored.",
                        "Default 600 ms; 0 disables the probe.")
                .defineInRange("lockWaitScanMs", 600, 0, 5_000);
        LOCK_WAIT_THRESHOLD_MS = builder
                .comment("A thread must be seen in the SAME wait across scans for at least this long before",
                        "LOCK_WAIT_STUCK (+ its stack once) is written. Default 1000 ms.")
                .defineInRange("lockWaitThresholdMs", 1_000, 200, 60_000);
        SLOW_STREAK_SECONDS = builder
                .comment("Window incident: when the server spends at least this many seconds taking slow tick after",
                        "slow tick - each one too small to be a real hitch on its own - SERVER_SLOW_STREAK names the",
                        "whole window with the accumulated attribution. Default 8 s.")
                .defineInRange("slowStreakSeconds", 8, 2, 3_600);
        DISK_IO_SCAN_MS = builder
                .comment("Background I/O probe interval. Linux: /proc/self/io process storage bytes.",
                        "Windows: Kernel32 process logical I/O plus OSHI system-wide physical disk counters when available.",
                        "High byte rate means DISK_IO_ACTIVITY, not proven saturation or mod guilt.",
                        "Device service time and repeated queue evidence may emit DISK_IO_PRESSURE as a candidate.",
                        "Default 5000 ms; 0 disables. Missing capabilities are reported explicitly and retried.")
                .defineInRange("diskIoScanMs", 5_000, 0, 60_000);
        DISK_IO_PRESSURE_MIBPS = builder
                .comment("I/O activity threshold in MiB/s. Not a disk-saturation threshold. Default 25.")
                .defineInRange("diskIoPressureMiBps", 25, 1, 10_000);
        DISK_IO_WINDOW_MS = builder
                .comment("Window for averaged throughput and repeated device queue observations.",
                        "Default 10 000 ms - the same floor as a freeze incident.")
                .defineInRange("diskIoPressureWindowMs", 10_000, 1_000, 3_600_000);
        builder.pop();
        builder.push("conflicts");
        CONFLICT_DETECTION = builder.comment("Read-only hybrid conflict evidence in the existing session journal. Risk is not guilt.")
                .define("enabled", true);
        CONFLICT_RESOURCE_AUDIT = builder.comment("Inspect effective models/textures/data during resource reload, never per tick.")
                .define("resourceReloadAudit", true);
        CONFLICT_RUNTIME_ERRORS = builder.comment("Copy observed loader/linkage/texture failures without changing the original logging.")
                .define("observedLoaderErrors", true);
        builder.pop();
        SPEC = builder.build();
    }

    private DiagnosticsConfig() {}
    static boolean conflictDetection() { try { return CONFLICT_DETECTION.get(); } catch (RuntimeException e) { return true; } }
    static boolean conflictResourceAudit() { try { return CONFLICT_RESOURCE_AUDIT.get(); } catch (RuntimeException e) { return true; } }
    static boolean conflictRuntimeErrors() { try { return CONFLICT_RUNTIME_ERRORS.get(); } catch (RuntimeException e) { return true; } }

    static int maxPendingRecords() {
        return read(MAX_PENDING, DEFAULT_MAX_PENDING);
    }

    static long slowTickMs() {
        return read(SLOW_TICK_MS, 500);
    }

    static int slowTickFrames() {
        return read(SLOW_TICK_FRAMES, 25);
    }

    static int memoryWarnPercent() {
        return read(MEMORY_WARN_PERCENT, 95);
    }

    static int hotspotThreshold() {
        return read(HOTSPOT_THRESHOLD, 100);
    }

    static int samplerIntervalMs() {
        return read(SAMPLER_INTERVAL_MS, 50);
    }

    static int settlingSeconds() {
        return read(SETTLING_SECONDS, 30);
    }

    static boolean capacityAssessment() {
        return readBoolean(CAPACITY_ASSESSMENT);
    }

    static boolean memoryChurnTracking() {
        return readBoolean(MEMORY_CHURN);
    }

    static boolean memoryTrendTracking() {
        return readBoolean(MEMORY_TREND);
    }

    static int leakMbPerMinute() {
        return read(LEAK_MB_PER_MIN, 1);
    }

    static boolean periodicCensus() {
        return readBoolean(PERIODIC_CENSUS);
    }

    static boolean chunkTicketProbe() {
        return readBoolean(CHUNK_TICKETS);
    }

    static boolean leakEvidence() {
        return readBoolean(LEAK_EVIDENCE);
    }

    static boolean memoryAllocationProfiling() {
        return readBoolean(ALLOCATION_PROFILING);
    }

    static boolean legacyPreIncidentHistory() { return readBoolean(LEGACY_HISTORY); }

    static boolean logEntityStates() {
        return readBoolean(LOG_ENTITY_STATES);
    }

    static boolean logEntityTicks() {
        return readBoolean(LOG_ENTITY_TICKS);
    }

    static boolean logEntityJoinLeave() {
        return readBoolean(LOG_ENTITY_JOIN_LEAVE);
    }

    static boolean logEntityGone() {
        return readBoolean(LOG_ENTITY_GONE);
    }

    static boolean verboseEntities() {
        try { return VERBOSE_ENTITIES.get(); } catch (RuntimeException e) { return false; }
    }

    static boolean compactLog() { return readBoolean(COMPACT_LOG); }

    static int maxLineChars() { return read(MAX_LINE_CHARS, 500); }

    static int heartbeatSampleSeconds() { return read(HEARTBEAT_SAMPLE_SECONDS, 10); }

    static int entityMovementBlocks() { return read(ENTITY_MOVE_BLOCKS, 2); }

    static boolean logSounds() {
        return readBoolean(LOG_SOUNDS);
    }

    static boolean analyzeCrashes() {
        try {
            return ANALYZE_CRASHES.get();
        } catch (RuntimeException notLoadedYet) {
            return true;
        }
    }

    static int crashLogLines() {
        return read(CRASH_LOG_LINES, 150);
    }

    // ---------------------------------------------------------------- warnings

    static boolean warningsEnabled() {
        return readBoolean(WARNINGS_ENABLED);
    }

    static boolean earlyWarnings() {
        return readBoolean(EARLY_WARNINGS);
    }

    static int warningCooldownSeconds() {
        return read(WARNING_COOLDOWN_SECONDS, 30);
    }

    static int orangeCooldownSeconds() {
        return read(ORANGE_COOLDOWN_SECONDS, 60);
    }

    static int redCooldownSeconds() {
        return read(RED_COOLDOWN_SECONDS, 120);
    }

    static int directMemoryWarnMb() { return read(DIRECT_MEMORY_WARN_MB, 256); }

    static int directMemoryHoldSeconds() { return read(DIRECT_MEMORY_HOLD_SECONDS, 2); }

    static int lockWaitScanMs() { return read(LOCK_WAIT_SCAN_MS, 600); }

    static int lockWaitThresholdMs() { return read(LOCK_WAIT_THRESHOLD_MS, 1_000); }

    static int slowStreakSeconds() { return read(SLOW_STREAK_SECONDS, 8); }

    static int diskIoScanMs() { return read(DISK_IO_SCAN_MS, 5_000); }

    static int diskIoPressureMiBps() { return read(DISK_IO_PRESSURE_MIBPS, 25); }

    static int diskIoPressureWindowMs() { return read(DISK_IO_WINDOW_MS, 10_000); }

    static int protectionLockdownAttempts() { return read(PROTECTION_LOCKDOWN_ATTEMPTS, 3); }

    static int protectionLockdownWindowSeconds() { return read(PROTECTION_LOCKDOWN_WINDOW, 60); }

    static boolean watchdogEnabled() { return readBoolean(WATCHDOG_ENABLED); }

    static int watchdogIntervalSeconds() { return read(WATCHDOG_INTERVAL, 15); }

    static int watchdogSilenceSeconds() { return read(WATCHDOG_SILENCE, 60); }

    static int watchdogStatusSeconds() { return read(WATCHDOG_STATUS, 60); }

    static boolean deltaLogging() { return readBoolean(DELTA_LOGGING); }

    static boolean selfSupervisionEnabled() { return readBoolean(SELF_SUPERVISION); }

    static int selfSupervisionRollcallSeconds() { return read(SELF_SUPERVISION_ROLLCALL_SECONDS, 300); }

    static int selfSupervisionRepeatCooldownSeconds() { return read(SELF_SUPERVISION_REPEAT_COOLDOWN_SECONDS, 60); }

    /** Switches default to true (write everything) until the config file is loaded. */
    private static boolean readBoolean(ForgeConfigSpec.BooleanValue value) {
        try {
            return value.get();
        } catch (RuntimeException notLoadedYet) {
            return true;
        }
    }

    /** The value is not readable until Forge has loaded the config file; fall back to the default until then. */
    private static int read(ForgeConfigSpec.IntValue value, int fallback) {
        try {
            return value.get();
        } catch (RuntimeException notLoadedYet) {
            return fallback;
        }
    }
}
