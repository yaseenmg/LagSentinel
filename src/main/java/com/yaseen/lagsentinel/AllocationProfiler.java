package com.yaseen.lagsentinel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

import java.lang.management.ManagementFactory;
import javax.management.MBeanServer;
import javax.management.ObjectName;

import jdk.jfr.Recording;
import jdk.jfr.RecordingState;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedObject;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

/**
 * Bounded JVM allocation and long-lived-object sampling. JFR identifies sampled allocators; it does NOT
 * provide a general proof of which mod keeps an object reachable. Leak-triggered ring snapshots therefore
 * request HotSpot's optional path-to-GC-roots data. Mod-owned classes found on that path are reported as
 * retention-path candidates, never as a proven bug owner: shared libraries, game-owned collections and
 * third-party holders can all appear between an object and its root.
 */
final class AllocationProfiler {
    static final long MAX_SIZE_BYTES = 32L * 1024L * 1024L;
    static final long ROLLING_MAX_SIZE_BYTES = 16L * 1024L * 1024L;
    static final Duration ROLLING_MAX_AGE = Duration.ofMinutes(3);
    static final Duration ROLLING_MAX_DURATION = Duration.ofMinutes(15);
    static final long ROLLING_SNAPSHOT_COOLDOWN_NS = 300_000_000_000L;
    static final String EVENT = "jdk.ObjectAllocationSample";
    static final String OLD_OBJECT_EVENT = "jdk.OldObjectSample";
    static final double ATTRIBUTION_SHARE = 60.0;
    static final long MIN_EVENTS = 50;

    /**
     * sampledBytes is the total JFR allocation weight, including samples that cannot be mapped to a mod.
     * oldObject* values describe still-live samples and are not a retaining-path attribution.
     */
    record Profile(long windowMs, long events, long noStack, long noModFrame, long byObjectClass,
                   long sampledBytes, long attributedBytes, long oldObjectSamples, long oldObjectBytes,
                   long oldObjectPathSamples, long oldObjectPathTruncatedSamples,
                   long oldObjectPathSkippedLinks, boolean gcRootPathRequested,
                   Map<String, Long> modBytes, Map<String, Long> classBytes, Map<String, Long> loaderBytes,
                   Map<String, Long> oldObjectModBytes, Map<String, Long> oldObjectClassBytes,
                   Map<String, Long> oldObjectRootSystems, Map<String, Long> oldObjectReferrerModSamples,
                   Map<String, Long> oldObjectReferrerClassSamples, Map<String, Long> oldObjectStaticOwners,
                   long oldObjectSelfRetained, long oldObjectArrays, long oldObjectNonArrays,
                   long oldObjectFieldReadFailures, long oldObjectHeapContextBytes, String error) {
        boolean usable() { return error == null && events >= MIN_EVENTS; }
        boolean stacksMissing() { return events > 0L && noStack >= events; }
        boolean hasOldObjectEvidence() { return error == null && oldObjectSamples > 0L; }

        String topMod() {
            if (modBytes.isEmpty()) return null;
            return modBytes.keySet().iterator().next();
        }

        /** Share of ALL sampled allocation bytes, not merely the subset already attributed to mods. */
        int topModShare() {
            if (modBytes.isEmpty() || sampledBytes <= 0L) return 0;
            long top = modBytes.values().iterator().next();
            return (int) Math.min(100.0, Math.floor(100.0 * top / sampledBytes));
        }

        int attributionCoverage() {
            return sampledBytes <= 0L ? 0 : (int) Math.min(100.0, Math.floor(100.0 * attributedBytes / sampledBytes));
        }
    }

    private static final Map<String, Recording> RUNNING = new LinkedHashMap<>();
    private static final Map<String, Long> STARTED_NS = new LinkedHashMap<>();
    private static final Map<String, Recording> ROLLING = new LinkedHashMap<>();
    private static final Map<String, Long> ROLLING_STARTED_NS = new LinkedHashMap<>();
    private static final Map<String, Long> LAST_ROLLING_SNAPSHOT_NS = new LinkedHashMap<>();
    private static volatile String startFailure;

    /** One low-priority daemon serializes all JFR start/stop/dump/parse operations off game threads.
     *  Replaceable (audit M8): a task stuck inside a JFR dump must not block every later start/stop forever. */
    private static volatile java.util.concurrent.ExecutorService WORKER = newWorker();

    private static java.util.concurrent.ExecutorService newWorker() {
        return java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "LagSentinel-AllocProfiler");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY + 1);
            return thread;
        });
    }

    /** Start time of the task currently on the worker, 0 when idle; read by the timeout watchdog. */
    private static volatile long workerTaskStartNs;
    private static volatile String workerTaskName = "";
    private static final long WORKER_TASK_LIMIT_NS = 180_000_000_000L;

    static {
        Thread watchdog = new Thread(() -> {
            while (true) {
                try { Thread.sleep(30_000L); } catch (InterruptedException stop) { return; }
                try { checkWorkerTimeout(); } catch (Throwable ignored) { }
            }
        }, "LagSentinel-AllocProfilerWatchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /** If one JFR operation has been running far too long, record the limit, reset the shared state and
     *  move later work to a fresh worker. The stuck daemon thread is abandoned, never waited for. */
    private static void checkWorkerTimeout() {
        long started = workerTaskStartNs;
        if (started == 0L || System.nanoTime() - started < WORKER_TASK_LIMIT_NS) return;
        String task = workerTaskName;
        java.util.concurrent.ExecutorService oldWorker;
        synchronized (AllocationProfiler.class) {
            if (workerTaskStartNs != started) return; // it finished meanwhile
            workerTaskStartNs = System.nanoTime(); // re-arm: one limit line per limit window, not per check
            RUNNING.clear(); STARTED_NS.clear();
            ROLLING.clear(); ROLLING_STARTED_NS.clear(); LAST_ROLLING_SNAPSHOT_NS.clear();
            oldWorker = WORKER;
            WORKER = newWorker();
        }
        DiagnosticsLog.logOrHold("MEMORY_PROFILE_LIMIT worker=allocation_profiler reason=task_exceeded_limit "
                + "limit_s=" + (WORKER_TASK_LIMIT_NS / 1_000_000_000L) + " task=" + DiagnosticsLog.clean(task)
                + " action=state_reset_later_work_moves_to_a_new_worker note=the_stuck_task_is_abandoned_not_waited_for");
        try { oldWorker.shutdownNow(); } catch (Throwable ignored) { }
    }

    /** Runs one task on the worker with the timeout bookkeeping above. */
    private static void submit(String label, Runnable task) {
        WORKER.execute(() -> {
            workerTaskStartNs = System.nanoTime();
            workerTaskName = label;
            try { task.run(); }
            finally { workerTaskStartNs = 0L; workerTaskName = ""; }
        });
    }

    static final Profile PENDING = emptyProfile("pending_async");
    static final Profile SKIPPED_LOADING = emptyProfile("skipped_loading_phase");

    private AllocationProfiler() {}

    private static Profile emptyProfile(String reason) {
        return new Profile(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, false,
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), 0L, 0L, 0L, 0L, 0L, reason);
    }

    /** Starts a short per-episode recording; start runs on the profiler worker, never a game thread. */
    static void start(String side) {
        if (!DiagnosticsConfig.memoryAllocationProfiling()) return;
        submit("start side=" + side, () -> {
            try { startNow(side); } catch (Throwable ignored) { /* failure is recorded by startNow */ }
        });
    }

    /** Test hook: opens the recording on the calling thread, so a test can start and stop in one method. */
    static synchronized void startSync(String side) { startNow(side); }

    /** Test hook for the rolling window. */
    static synchronized void startRollingSync(String side) { startRollingNow(side); }

    /** Test hook: dumps and parses the current ring without stopping the live recording. */
    static Profile snapshotRollingForTest(String side) {
        Recording live;
        long started;
        synchronized (AllocationProfiler.class) {
            live = ROLLING.get(side);
            if (live == null || live.getState() != RecordingState.RUNNING) return emptyProfile("rolling_capture_not_running");
            started = ROLLING_STARTED_NS.getOrDefault(side, System.nanoTime());
        }
        return snapshotRollingRecording(live, Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
    }

    /** Test hook to close a rolling recorder synchronously. */
    static synchronized void stopRollingForTest(String side) {
        Recording recording = ROLLING.remove(side);
        ROLLING_STARTED_NS.remove(side);
        LAST_ROLLING_SNAPSHOT_NS.remove(side);
        if (recording != null) {
            try { recording.stop(); } catch (Throwable ignored) {}
            try { recording.close(); } catch (Throwable ignored) {}
        }
    }

    private static synchronized void startNow(String side) {
        if (!DiagnosticsConfig.memoryAllocationProfiling() || running(RUNNING, side)) return;
        Recording previous = RUNNING.remove(side);
        STARTED_NS.remove(side);
        if (previous != null) try { previous.close(); } catch (Throwable ignored) {}
        try {
            Recording recording = new Recording();
            configureAllocationEvents(recording, "20 ms", false);
            recording.setToDisk(true);
            recording.setMaxSize(MAX_SIZE_BYTES);
            recording.start();
            RUNNING.put(side, recording);
            STARTED_NS.put(side, System.nanoTime());
            startFailure = null;
        } catch (Throwable t) {
            startFailure = "jfr_unavailable_" + shortReason(t);
        }
    }

    /** Start a bounded rolling capture before the retention verdict crosses the suspicion threshold. */
    static void startRollingAsync(String side) {
        if (!DiagnosticsConfig.memoryAllocationProfiling()) return;
        submit("start_rolling side=" + side, () -> {
            try { startRollingNow(side); } catch (Throwable ignored) { /* best-effort background capture */ }
        });
    }

    private static synchronized void startRollingNow(String side) {
        if (!DiagnosticsConfig.memoryAllocationProfiling() || running(ROLLING, side)) return;
        Recording previous = ROLLING.remove(side);
        ROLLING_STARTED_NS.remove(side);
        if (previous != null) try { previous.close(); } catch (Throwable ignored) {}
        try {
            Recording recording = new Recording();
            recording.setName("LagSentinel-Retention-" + safeRecordingSide(side));
            configureAllocationEvents(recording, "40 ms", true);
            recording.setToDisk(true);
            recording.setMaxSize(ROLLING_MAX_SIZE_BYTES);
            recording.setMaxAge(ROLLING_MAX_AGE);
            recording.setDuration(ROLLING_MAX_DURATION);
            recording.start();
            ROLLING.put(side, recording);
            ROLLING_STARTED_NS.put(side, System.nanoTime());
        } catch (Throwable t) {
            startFailure = "rolling_jfr_unavailable_" + shortReason(t);
        }
    }

    private static void configureAllocationEvents(Recording recording, String period, boolean includeOldObjects) {
        try {
            recording.enable(EVENT).with("period", period).with("stackTrace", "true");
        } catch (Throwable noCombinedSettings) {
            try { recording.enable(EVENT).with("stackTrace", "true"); }
            catch (Throwable noStackSetting) {
                try { recording.enable(EVENT).with("period", period); }
                catch (Throwable noPeriodSetting) { recording.enable(EVENT); }
            }
        }
        // OldObjectSample is only needed for the pre-trigger retention capture. Keep it out of ordinary
        // churn episodes to avoid paying for old-object sampling when the question is short-lived allocation.
        // It is supplementary evidence, not a complete heap walk or a retaining-mod verdict.
        if (includeOldObjects) {
            try { recording.enable(OLD_OBJECT_EVENT).with("stackTrace", "true").with("cutoff", "0 ns"); }
            catch (Throwable ignored) { /* unsupported/locked-down JFR: allocation profiling still works */ }
        }
    }

    private static boolean running(Map<String, Recording> recordings, String side) {
        Recording existing = recordings.get(side);
        return existing != null && existing.getState() == RecordingState.RUNNING;
    }

    static synchronized boolean running(String side) { return running(RUNNING, side); }
    static synchronized boolean rollingRunning(String side) { return running(ROLLING, side); }

    /** Snapshot the bounded rolling window on the worker, keeping the live ring running. */
    static void snapshotRollingAsync(String side, String context) {
        if (!DiagnosticsConfig.memoryAllocationProfiling()) return;
        submit("snapshot_rolling side=" + side, () -> {
            Profile profile = emptyProfile("rolling_snapshot_unavailable");
            long now = System.nanoTime();
            try {
                Recording live;
                long started;
                synchronized (AllocationProfiler.class) {
                    Long last = LAST_ROLLING_SNAPSHOT_NS.get(side);
                    if (last != null && now - last < ROLLING_SNAPSHOT_COOLDOWN_NS) return;
                    live = ROLLING.get(side);
                    if (live == null || live.getState() != RecordingState.RUNNING) {
                        profile = emptyProfile("rolling_capture_not_running");
                        live = null;
                        started = now;
                    } else {
                        started = ROLLING_STARTED_NS.getOrDefault(side, now);
                        LAST_ROLLING_SNAPSHOT_NS.put(side, now);
                    }
                }
                if (live != null)
                    profile = snapshotRollingRecording(live, Math.max(0L, (now - started) / 1_000_000L));
            } catch (Throwable t) {
                profile = emptyProfile("rolling_snapshot_failed_" + shortReason(t));
            }
            if (DiagnosticsLog.isOpen()) {
                DiagnosticsLog.log("MEMORY_RETENTION_ALLOC side=" + side
                        + (context == null || context.isEmpty() ? "" : " " + DiagnosticsLog.cleanFields(context))
                        + profileFields(profile)
                        + " retention_owner=" + (profile.oldObjectStaticOwners().isEmpty() ? "unknown"
                                : DiagnosticsLog.clean(profile.oldObjectStaticOwners().keySet().iterator().next()))
                        + (profile.oldObjectStaticOwners().isEmpty() ? "" : " owner_evidence=static_field_path")
                        + " retention_note=retention_path_mods_are_candidates_not_proof_of_a_mod_bug");
            }
        });
    }

    /** Stops and releases a rolling recorder after the trend has returned to a stable state. */
    static void stopRollingAsync(String side, String reason) {
        submit("stop_rolling side=" + side, () -> {
            Recording recording;
            synchronized (AllocationProfiler.class) {
                recording = ROLLING.remove(side);
                ROLLING_STARTED_NS.remove(side);
                LAST_ROLLING_SNAPSHOT_NS.remove(side);
            }
            if (recording != null) {
                try { recording.stop(); } catch (Throwable ignored) {}
                try { recording.close(); } catch (Throwable ignored) {}
                if (DiagnosticsLog.isOpen()) DiagnosticsLog.log("MEMORY_RETENTION_CAPTURE_STOP side=" + side
                        + " reason=" + DiagnosticsLog.clean(reason));
            }
        });
    }

    /** Closes one episode recording without parsing it (config turned off, session reset). */
    private static void closeRecording(String side) {
        Recording recording;
        synchronized (AllocationProfiler.class) {
            recording = RUNNING.remove(side);
            STARTED_NS.remove(side);
        }
        if (recording != null) {
            try { recording.stop(); } catch (Throwable ignored) {}
            try { recording.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Closes every recording of the old session on the worker (audit M1). A recording left RUNNING made
     * {@link #startNow} refuse forever after a session change, and kept writing to disk.
     */
    static void resetSessionAsync() {
        submit("session_reset", () -> {
            Map<String, Recording> episodes, rings;
            synchronized (AllocationProfiler.class) {
                episodes = new LinkedHashMap<>(RUNNING); RUNNING.clear(); STARTED_NS.clear();
                rings = new LinkedHashMap<>(ROLLING); ROLLING.clear(); ROLLING_STARTED_NS.clear(); LAST_ROLLING_SNAPSHOT_NS.clear();
            }
            for (Recording recording : episodes.values()) {
                try { recording.stop(); } catch (Throwable ignored) {}
                try { recording.close(); } catch (Throwable ignored) {}
            }
            for (Recording recording : rings.values()) {
                try { recording.stop(); } catch (Throwable ignored) {}
                try { recording.close(); } catch (Throwable ignored) {}
            }
        });
    }

    /** Stops and parses the side's episode recording on the worker thread. */
    static void stopAndParseAsync(String side, String context) {
        submit("stop_and_parse side=" + side, () -> {
            if (!DiagnosticsConfig.memoryAllocationProfiling()) {
                // audit M1: the recording must be closed even when the config was switched off meanwhile;
                // only the parse is skipped, and the skip is on the record instead of a silent latch.
                closeRecording(side);
                if (DiagnosticsLog.isOpen()) DiagnosticsLog.log("MEMORY_CHURN_ALLOC side=" + side
                        + (context == null || context.isEmpty() ? "" : " " + DiagnosticsLog.cleanFields(context))
                        + " alloc_profile=disabled_by_config reason=recording_closed_without_parse");
                return;
            }
            Profile profile;
            try { profile = stopAndParse(side); }
            catch (Throwable broken) { profile = emptyProfile("parse_failed_" + shortReason(broken)); }
            if (!DiagnosticsLog.isOpen()) return;
            DiagnosticsLog.log("MEMORY_CHURN_ALLOC side=" + side
                    + (context == null || context.isEmpty() ? "" : " " + DiagnosticsLog.cleanFields(context))
                    + profileFields(profile)
                    + " retention_owner=" + (profile.oldObjectStaticOwners().isEmpty() ? "unknown"
                            : DiagnosticsLog.clean(profile.oldObjectStaticOwners().keySet().iterator().next()))
                    + (profile.oldObjectStaticOwners().isEmpty() ? "" : " owner_evidence=static_field_path")
                    + " retention_note=allocation_samples_name_the_allocator_not_the_object_retainer");
        });
    }

    /** Stops the episode recording and parses it. Primarily a test hook; production uses stopAndParseAsync. */
    static Profile stopAndParse(String side) {
        Recording recording;
        Long started;
        synchronized (AllocationProfiler.class) {
            recording = RUNNING.remove(side);
            started = STARTED_NS.remove(side);
        }
        if (recording == null)
            return emptyProfile(startFailure == null ? "not_running" : startFailure);
        long windowMs = started == null ? 0L : (System.nanoTime() - started) / 1_000_000L;
        return parseRecording(recording, windowMs);
    }

    private static Profile parseRecording(Recording recording, long windowMs) {
        Path dump = null;
        try {
            if (recording.getState() == RecordingState.RUNNING) recording.stop();
            dump = Files.createTempFile("lagsentinel-alloc-", ".jfr");
            recording.dump(dump);
            return parseDump(dump, windowMs, false);
        } catch (Throwable t) {
            return emptyProfile("parse_failed_" + shortReason(t));
        } finally {
            try { recording.close(); } catch (Throwable ignored) {}
            if (dump != null) try { Files.deleteIfExists(dump); } catch (Throwable ignored) {}
        }
    }

    /**
     * A leak-triggered dump asks HotSpot to build GC-root paths only at the moment of suspicion. This is
     * deliberately not enabled continuously because path construction can require an expensive heap walk.
     * If the HotSpot diagnostic command is unavailable, fall back to a normal bounded ring snapshot.
     */
    private static Profile snapshotRollingRecording(Recording live, long windowMs) {
        Path dump = null;
        try {
            dump = Files.createTempFile("lagsentinel-retention-", ".jfr");
            if (dumpRollingWithGcRoots(live.getName(), dump))
                return parseDump(dump, windowMs, true);

            Recording copy = live.copy(false);
            copy.stop();
            return parseRecording(copy, windowMs);
        } catch (Throwable t) {
            return emptyProfile("rolling_snapshot_failed_" + shortReason(t));
        } finally {
            if (dump != null) try { Files.deleteIfExists(dump); } catch (Throwable ignored) {}
        }
    }

    private static boolean dumpRollingWithGcRoots(String recordingName, Path destination) {
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            ObjectName command = new ObjectName("com.sun.management:type=DiagnosticCommand");
            if (!server.isRegistered(command)) return false;
            String[] arguments = new String[] {
                    "name=" + recordingName,
                    "filename=" + destination.toAbsolutePath(),
                    "maxage=" + ROLLING_MAX_AGE.toMinutes() + "m",
                    "maxsize=" + (ROLLING_MAX_SIZE_BYTES / (1024L * 1024L)) + "M",
                    "path-to-gc-roots=true"
            };
            server.invoke(command, "jfrDump", new Object[] { arguments }, new String[] { "[Ljava.lang.String;" });
            return Files.exists(destination) && Files.size(destination) > 0L;
        } catch (Throwable unsupportedOrDenied) {
            try { Files.deleteIfExists(destination); } catch (Throwable ignored) {}
            return false;
        }
    }

    private static String safeRecordingSide(String side) {
        if (side == null || side.isEmpty()) return "Unknown";
        StringBuilder out = new StringBuilder(Math.min(24, side.length()));
        for (int i = 0; i < side.length() && out.length() < 24; i++) {
            char ch = side.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '-' || ch == '_') out.append(ch);
        }
        return out.length() == 0 ? "Unknown" : out.toString();
    }

    /** Package-visible for the rehearsal harness: the harness drives its own JFR recording and parses it here. */
    static Profile parseDump(Path dump, long windowMs, boolean gcRootPathRequested) {
        try {
            Map<String, Long> modBytes = new LinkedHashMap<>();
            Map<String, Long> classBytes = new LinkedHashMap<>();
            Map<String, Long> loaderBytes = new LinkedHashMap<>();
            Map<String, Long> oldModBytes = new LinkedHashMap<>();
            Map<String, Long> oldClassBytes = new LinkedHashMap<>();
            Map<String, Long> oldRoots = new LinkedHashMap<>();
            Map<String, Long> oldReferrerMods = new LinkedHashMap<>();
            Map<String, Long> oldReferrerClasses = new LinkedHashMap<>();
            Map<String, Long> oldOwnerClasses = new LinkedHashMap<>();
            long events = 0L, noStack = 0L, noModFrame = 0L, byObjectClass = 0L;
            long sampledBytes = 0L, attributedBytes = 0L, oldSamples = 0L, oldBytes = 0L, oldPathSamples = 0L;
            long oldPathTruncated = 0L, oldPathSkippedLinks = 0L;
            long oldObjectArrays = 0L, oldObjectNonArrays = 0L, selfRetainedSamples = 0L;
            long oldFieldReadFailures = 0L, oldHeapContextBytes = 0L;
            try (RecordingFile file = new RecordingFile(dump)) {
                while (file.hasMoreEvents()) {
                    RecordedEvent event = file.readEvent();
                    String eventName = event.getEventType().getName();
                    if (EVENT.equals(eventName)) {
                        events++;
                        long weight = positiveNumber(event, "weight", 1L);
                        sampledBytes = safeAdd(sampledBytes, weight);
                        RecordedClass allocated = recordedClass(event.getValue("objectClass"));
                        String className = allocated == null ? "unknown" : allocated.getName();
                        classBytes.merge(simpleName(className), weight, AllocationProfiler::safeAdd);
                        String loader = loaderName(allocated);
                        if (loader != null) loaderBytes.merge(loader, weight, AllocationProfiler::safeAdd);
                        RecordedStackTrace stack = event.getStackTrace();
                        boolean hasStack = stack != null && !stack.getFrames().isEmpty();
                        String mod = hasStack ? modOfStack(stack) : null;
                        if (!hasStack) noStack++;
                        else if (mod == null) noModFrame++;
                        if (mod == null) {
                            String owner = modOfClass(allocated);
                            if (owner != null) { mod = owner; byObjectClass++; }
                        }
                        if (mod != null) {
                            modBytes.merge(mod, weight, AllocationProfiler::safeAdd);
                            attributedBytes = safeAdd(attributedBytes, weight);
                        }
                    } else if (OLD_OBJECT_EVENT.equals(eventName)) {
                        oldSamples++;
                        // jdk.OldObjectSample carries NO per-object size field (field list verified on JDK 17
                        // and 21: startTime, duration, eventThread, stackTrace, allocationTime, objectAge,
                        // lastKnownHeapUsage, object, arrayElements, root - no objectSize, no weight). Reading
                        // the non-existent objectSize was the 1.17.0 sampled_kb=0 bug. Probe-verified semantics
                        // (scripts/jfr_oldobject_probe3): arrayElements IS per-object and exact for arrays
                        // (byte[64] -> 64, byte[32] -> 32), while lastKnownHeapUsage is HEAP-WIDE context - the
                        // JVM's surviving heap at the GC that last saw the object (byte[64] and byte[32] report
                        // the same ~8 MB value) - so it must never be summed as an object size. Non-arrays have
                        // no size signal at all and count as one sample each; garbage arrayElements
                        // (Integer.MIN_VALUE, seen for non-arrays) is treated as absent, not zero.
                        RecordedObject oldObject = recordedObject(event.getValue("object"));
                        RecordedClass type = oldObject == null ? null : recordedClass(oldObject.getValue("type"));
                        String className = type == null ? "unknown" : type.getName();
                        // a field that cannot be READ (throwing JDK build) must not drop the sample: the
                        // sample still counts in the class/mod maps with weight 1, and the read failure
                        // is reported so a sampled_kb=0 can be told apart from "no size on this JDK"
                        long elements = fieldNumber(event, "arrayElements");
                        long size = elements < 0L ? 0L : estimatedArrayBytes(type, elements);
                        if (elements < 0L) oldFieldReadFailures++;
                        if (size > 0L) oldObjectArrays++; else oldObjectNonArrays++;
                        oldBytes = safeAdd(oldBytes, size);
                        oldClassBytes.merge(simpleName(className), Math.max(1L, size), AllocationProfiler::safeAdd);
                        String mod = modOfClass(type);
                        if (mod == null) mod = modOfStack(event.getStackTrace());
                        if (mod != null) oldModBytes.merge(mod, Math.max(1L, size), AllocationProfiler::safeAdd);
                        long heapContext = fieldNumber(event, "lastKnownHeapUsage");
                        if (heapContext < 0L) oldFieldReadFailures++;
                        else if (heapContext > oldHeapContextBytes) oldHeapContextBytes = heapContext;
                        RecordedObject root = recordedObject(event.getValue("root"));
                        if (root != null) {
                            String system = stringValue(root, "system");
                            String rootType = stringValue(root, "type");
                            String rootName = system == null ? rootType : rootType == null ? system : system + "/" + rootType;
                            if (rootName != null) oldRoots.merge(DiagnosticsLog.clean(rootName), 1L, Long::sum);
                        }
                        if (gcRootPathRequested && root != null) {
                            PathWalk pathWalk = collectReferrerPath(oldObject, oldReferrerMods, oldReferrerClasses, oldOwnerClasses);
                            if (pathWalk.found()) oldPathSamples++;
                            if (pathWalk.truncated()) oldPathTruncated++;
                            oldPathSkippedLinks = safeAdd(oldPathSkippedLinks, pathWalk.skippedLinks());
                            if (pathWalk.selfRetained()) selfRetainedSamples++;
                        }
                    }
                }
            }
            return new Profile(windowMs, events, noStack, noModFrame, byObjectClass,
                    sampledBytes, attributedBytes, oldSamples, oldBytes, oldPathSamples, oldPathTruncated,
                    oldPathSkippedLinks, gcRootPathRequested,
                    sortByBytesDesc(modBytes), sortByBytesDesc(classBytes), sortByBytesDesc(loaderBytes),
                    sortByBytesDesc(oldModBytes), sortByBytesDesc(oldClassBytes), sortByBytesDesc(oldRoots),
                    sortByBytesDesc(oldReferrerMods), sortByBytesDesc(oldReferrerClasses),
                    sortByBytesDesc(oldOwnerClasses), selfRetainedSamples, oldObjectArrays, oldObjectNonArrays,
                    oldFieldReadFailures, oldHeapContextBytes, null);
        } catch (Throwable t) {
            return emptyProfile("parse_failed_" + shortReason(t));
        }
    }

    /**
     * Walk at most 32 sampled referrer links. Each unique mod on a path gets one candidate vote per
     * OldObjectSample; duplicate classes and repeated/cyclic addresses are ignored. This is path evidence,
     * not a claim that the first mod in the chain created the retention bug. A java.lang.Class holder is
     * resolved to the class it represents (the static-field owner) and that name goes through the package
     * index; own-class holders count the path as self-retention.
     */
    private record PathWalk(boolean found, boolean truncated, long skippedLinks, boolean selfRetained) {}

    private static PathWalk collectReferrerPath(RecordedObject oldObject,
                                                Map<String, Long> modSamples,
                                                Map<String, Long> classSamples,
                                                Map<String, Long> ownerClasses) {
        if (oldObject == null) return new PathWalk(false, false, 0L, false);
        RecordedObject referrer = recordedObject(safeValue(oldObject, "referrer"));
        if (referrer == null) return new PathWalk(false, false, 0L, false);
        Set<Long> seenAddresses = new HashSet<>();
        Set<String> seenMods = new HashSet<>();
        Set<String> seenClasses = new HashSet<>();
        boolean selfRetained = false;
        RecordedObject cursor = referrer;
        long skippedLinks = 0L;
        int depth = 0;
        for (; depth < 32 && cursor != null; depth++) {
            Object skipped = safeValue(cursor, "skip");
            if (skipped instanceof Number number) skippedLinks = safeAdd(skippedLinks, Math.max(0L, number.longValue()));
            RecordedObject holder = recordedObject(safeValue(cursor, "object"));
            if (holder == null) { cursor = null; break; }
            Object addressValue = safeValue(holder, "address");
            if (addressValue instanceof Number address && !seenAddresses.add(address.longValue())) break;
            RecordedClass holderClass = recordedClass(safeValue(holder, "type"));
            if (holderClass != null) {
                String className = holderClass.getName();
                if (className != null && seenClasses.add(className))
                    classSamples.merge(simpleName(className), 1L, AllocationProfiler::safeAdd);
                if (className != null && className.startsWith(SELF_CLASS_PREFIX)) selfRetained = true;
                String mod = modOfClass(holderClass);
                if (mod != null) seenMods.add(mod);
                // a java.lang.Class holder is a class mirror holding STATIC fields: JFR writes the represented
                // class into the holder's description ("Class Name: com/foo/Bar", verified on JDK 17). That name
                // goes through the package index, so a static-field retention path names its owner class and its
                // mod candidate instead of stopping at an anonymous "Class".
                if ("java.lang.Class".equals(className)) {
                    String represented = representedClassName(stringValue(holder, "description"));
                    if (represented != null && seenClasses.add(represented)) {
                        classSamples.merge(simpleName(represented), 1L, AllocationProfiler::safeAdd);
                        ownerClasses.merge(simpleName(represented), 1L, AllocationProfiler::safeAdd);
                    }
                    if (represented != null && represented.startsWith(SELF_CLASS_PREFIX)) selfRetained = true;
                    String ownerMod = represented == null ? null : ModPackageIndex.modOfClassName(represented);
                    if (ownerMod != null) seenMods.add(ownerMod);
                }
            }
            cursor = recordedObject(safeValue(holder, "referrer"));
        }
        for (String mod : seenMods) modSamples.merge(mod, 1L, AllocationProfiler::safeAdd);
        return new PathWalk(!seenAddresses.isEmpty(), depth >= 32 && cursor != null, skippedLinks, selfRetained);
    }

    /** The package prefix of this mod's own classes, for the self-retention counter. */
    private static final String SELF_CLASS_PREFIX = "com.yaseen.lagsentinel.";

    /**
     * jdk.OldObjectSample carries NO per-object size field (field list verified on JDK 17 and 21).
     * For arrays the element count IS on the event and is exact (probe: byte[64] -> 64), so the
     * retained bytes are estimated as elements * primitive width + header. lastKnownHeapUsage is
     * HEAP-WIDE surviving-heap context, not a per-object size (probe: byte[64] and byte[32] report
     * the same value), so it is reported as old_object_heap_context_mb and never summed as bytes.
     */
    private static long estimatedArrayBytes(RecordedClass type, long elements) {
        if (type == null || elements <= 0L) return 0L;
        String name = type.getName();
        if (name == null || name.length() < 2 || name.charAt(0) != '[') return 0L;
        long elementBytes;
        switch (name.charAt(1)) {
            case 'B': case 'Z': elementBytes = 1L; break;
            case 'S': case 'C': elementBytes = 2L; break;
            case 'I': case 'F': elementBytes = 4L; break;
            case 'J': case 'D': elementBytes = 8L; break;
            default: elementBytes = 4L; break; // object arrays, compressed oops assumed
        }
        return elements * elementBytes + 16L;
    }

    /** "Class Name: com/foo/Bar" (a java.lang.Class holder's description) -> "com.foo.Bar", or null. */
    private static String representedClassName(String description) {
        if (description == null) return null;
        int at = description.indexOf("Class Name:");
        if (at < 0) return null;
        String name = description.substring(at + "Class Name:".length()).trim();
        if (name.isEmpty() || name.contains(" ")) return null;
        return name.replace('/', '.');
    }

    private static Object safeValue(RecordedObject object, String field) {
        try { return object == null ? null : object.getValue(field); }
        catch (Throwable ignored) { return null; }
    }

    /**
     * The package index (mods=, packages=, build_ms=, ...) is identical for the whole session - it is built
     * once at startup from the same jars. Repeating its 138 characters on every allocation record added
     * nothing but bytes, so it is written in full on the first allocation record of a session and every
     * later record points at it. The key stays present, so existing parsers keep seeing alloc_index=.
     */
    private static long allocIndexSession = Long.MIN_VALUE;
    private static boolean allocIndexWritten;

    private static synchronized String allocIndexField() {
        long session = DiagnosticsLog.sessionId();
        if (session != allocIndexSession) { allocIndexSession = session; allocIndexWritten = false; }
        if (!allocIndexWritten) { allocIndexWritten = true; return " alloc_index=" + ModPackageIndex.summary(); }
        return " alloc_index=see_first_alloc_record_of_this_session";
    }

    static String profileFields(Profile profile) {
        if (profile == null) return " alloc_profile=disabled_by_config";
        if (profile.error() != null) return " alloc_profile=unavailable reason=" + profile.error();
        StringBuilder out = new StringBuilder(256);
        if (profile.usable()) {
            out.append(" alloc_attribution=loader_then_package_index").append(allocIndexField())
                    .append(" alloc_mods=").append(csvMb(profile.modBytes(), 4))
                    .append(" alloc_classes=").append(csvMb(profile.classBytes(), 3))
                    .append(" alloc_layers=").append(csvMb(profile.loaderBytes(), 3))
                    .append(" alloc_events=").append(profile.events())
                    .append(" alloc_window_ms=").append(profile.windowMs())
                    .append(" alloc_sampled_mb=").append(profile.sampledBytes() / 1048576L)
                    .append(" alloc_attributed_mb=").append(profile.attributedBytes() / 1048576L)
                    .append(" alloc_coverage_pct=").append(profile.attributionCoverage())
                    .append(" alloc_top_share_pct=").append(profile.topModShare())
                    .append(" alloc_with_stack=").append(profile.events() - profile.noStack())
                    .append(" alloc_no_stack=").append(profile.noStack())
                    .append(" alloc_no_mod_frame=").append(profile.noModFrame())
                    .append(" alloc_by_object_class=").append(profile.byObjectClass());
            if (profile.modBytes().isEmpty() && profile.events() > 0L) {
                if (profile.stacksMissing()) out.append(" alloc_profile_note=stack_trace_disabled_or_unavailable");
                else out.append(ModPackageIndex.ready()
                        ? " alloc_profile_note=no_indexed_mod_package_in_sampled_frames_owner_unknown"
                        : " alloc_profile_note=mod_package_index_not_available_owner_unknown");
            }
        } else {
            out.append(" alloc_profile=too_few_samples alloc_events=").append(profile.events())
                    .append(" alloc_sampled_mb=").append(profile.sampledBytes() / 1048576L);
        }
        out.append(" old_object_samples=").append(profile.oldObjectSamples())
                .append(" old_object_sampled_kb=").append(profile.oldObjectBytes() / 1024L)
                .append(" old_object_heap_context_mb=").append(profile.oldObjectHeapContextBytes() / 1048576L)
                .append(" old_object_alloc_mods=").append(csvKb(profile.oldObjectModBytes(), 4))
                .append(" old_object_classes=").append(csvKb(profile.oldObjectClassBytes(), 4))
                .append(" old_object_roots=").append(csvCounts(profile.oldObjectRootSystems(), 3))
                .append(" gc_root_path_requested=").append(profile.gcRootPathRequested())
                .append(" old_object_path_samples=").append(profile.oldObjectPathSamples())
                .append(" old_object_path_truncated_samples=").append(profile.oldObjectPathTruncatedSamples())
                .append(" old_object_path_skipped_links=").append(profile.oldObjectPathSkippedLinks())
                .append(" old_object_referrer_mods=").append(csvCounts(profile.oldObjectReferrerModSamples(), 4))
                .append(" old_object_referrer_classes=").append(csvCounts(profile.oldObjectReferrerClassSamples(), 5))
                .append(" old_object_static_owners=").append(csvCounts(profile.oldObjectStaticOwners(), 4))
                .append(" old_object_self_retained=").append(profile.oldObjectSelfRetained())
                .append(" old_object_arrays=").append(profile.oldObjectArrays())
                .append(" old_object_non_arrays=").append(profile.oldObjectNonArrays())
                .append(" old_object_read_failures=").append(profile.oldObjectFieldReadFailures())
                .append(" old_object_size_note=").append(sizeNote(profile));
        if (profile.oldObjectSamples() == 0L)
            out.append(" old_object_note=no_old_object_samples_in_this_jfr_window");
        if (profile.gcRootPathRequested() && profile.oldObjectPathSamples() == 0L)
            out.append(" old_object_path_note=no_sampled_reference_path_available");
        if (!profile.gcRootPathRequested())
            out.append(" old_object_path_note=gc_root_path_dump_unavailable_or_not_requested");
        return out.toString();
    }

    /**
     * What the old-object byte fields mean for THIS profile - every sampled_kb=0 case names its
     * cause (1.19.0, from probe-verified field semantics): array elements give per-array estimates,
     * non-arrays have no size signal on any JDK, and an unreadable field is counted as a read failure.
     */
    private static String sizeNote(Profile profile) {
        if (profile.oldObjectBytes() > 0L)
            return "bytes_estimated_from_array_elements_heap_context_is_surviving_heap_not_object_size";
        if (profile.oldObjectSamples() == 0L)
            return "no_old_object_samples_in_this_jfr_window";
        if (profile.oldObjectFieldReadFailures() > 0L)
            return "oldobject_size_fields_unreadable_on_this_jdk_samples_counted_not_weighted";
        return "no_array_samples_jdk_reports_no_object_size_field_samples_counted_not_weighted";
    }

    private static long positiveNumber(RecordedEvent event, String field, long fallback) {
        try {
            Object value = event.getValue(field);
            if (value instanceof Number number) return Math.max(0L, number.longValue());
        } catch (Throwable ignored) {}
        return fallback;
    }

    /**
     * A JFR field value clamped to >= 0, or -1 when the field cannot be read at all on this JDK.
     * The getLong fallback covers JDK builds where the generic getValue path throws for primitive
     * fields (observed intermittently on 17.0.21.1 in a probe run).
     */
    private static long fieldNumber(RecordedEvent event, String field) {
        try {
            Object value = event.getValue(field);
            if (value instanceof Number number) return Math.max(0L, number.longValue());
        } catch (Throwable ignored) {}
        try { return Math.max(0L, event.getLong(field)); } catch (Throwable ignored) {}
        return -1L;
    }

    private static long safeAdd(long left, long right) {
        if (right <= 0L) return left;
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private static RecordedClass recordedClass(Object value) {
        return value instanceof RecordedClass type ? type : null;
    }

    private static RecordedObject recordedObject(Object value) {
        return value instanceof RecordedObject object ? object : null;
    }

    private static String stringValue(RecordedObject object, String key) {
        try {
            Object value = object.getValue(key);
            return value == null ? null : String.valueOf(value);
        } catch (Throwable ignored) { return null; }
    }

    /** First mod-owned frame in a sampled allocation stack, mapped through the class-loader mod id. */
    private static String modOfStack(RecordedStackTrace stack) {
        if (stack == null) return null;
        int seen = 0;
        for (RecordedFrame frame : stack.getFrames()) {
            if (seen++ >= 60) break;
            RecordedMethod method = frame.getMethod();
            if (method == null || method.getType() == null) continue;
            String mod = modOfLoader(method.getType());
            if (mod != null) return mod;
        }
        return null;
    }

    private static String modOfLoader(RecordedClass type) {
        String module = loaderName(type);
        if (module != null && ModAttribution.isKnownMod(module)) return ModAttribution.modOf(module);
        // Forge loads all mods through shared loaders (TRANSFORMER, bootstrap), so the loader rarely names the mod:
        // fall back to the exact package of the class, from the index built out of the mod jars
        return type == null ? null : ModPackageIndex.modOfClassName(type.getName());
    }

    /** The short loader name of a class, or null. */
    private static String loaderName(RecordedClass type) {
        if (type == null) return null;
        String loader;
        try {
            jdk.jfr.consumer.RecordedClassLoader classLoader = type.getClassLoader();
            loader = classLoader == null ? null : classLoader.getName();
        } catch (Throwable ignored) { return null; }
        if (loader == null || loader.isEmpty()) return null;
        int slash = loader.lastIndexOf('/');
        String module = slash >= 0 ? loader.substring(slash + 1) : loader;
        int at = module.indexOf('@');
        if (at > 0) module = module.substring(0, at);
        return module.isEmpty() ? null : module;
    }

    private static String modOfClass(RecordedClass type) { return modOfLoader(type); }

    private static Map<String, Long> sortByBytesDesc(Map<String, Long> bytes) {
        Map<String, Long> out = new LinkedHashMap<>();
        bytes.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    private static String csvMb(Map<String, Long> bytes, int limit) { return csvScaled(bytes, limit, 1048576L); }
    private static String csvKb(Map<String, Long> bytes, int limit) { return csvScaled(bytes, limit, 1024L); }

    private static String csvScaled(Map<String, Long> bytes, int limit, long scale) {
        if (bytes.isEmpty()) return "none";
        StringBuilder out = new StringBuilder();
        bytes.entrySet().stream().limit(limit).forEach(e -> {
            if (out.length() > 0) out.append(',');
            out.append(e.getKey()).append(':').append(e.getValue() / scale);
        });
        return out.toString();
    }

    private static String csvCounts(Map<String, Long> counts, int limit) {
        if (counts.isEmpty()) return "none";
        StringBuilder out = new StringBuilder();
        counts.entrySet().stream().limit(limit).forEach(e -> {
            if (out.length() > 0) out.append(',');
            out.append(e.getKey()).append(':').append(e.getValue());
        });
        return out.toString();
    }

    private static String simpleName(String typeName) {
        if (typeName == null) return "unknown";
        int dot = typeName.lastIndexOf('.');
        return dot < 0 ? typeName : typeName.substring(dot + 1);
    }

    private static String shortReason(Throwable t) {
        String name = t.getClass().getSimpleName();
        return name.isEmpty() ? "unexpected_error" : DiagnosticsLog.clean(name);
    }
}
