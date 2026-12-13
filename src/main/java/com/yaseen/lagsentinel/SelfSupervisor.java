package com.yaseen.lagsentinel;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Supervises the mod's own subsystems while it runs, so a subsystem that errors out or quietly stops producing
 * anything is written to the log plainly, instead of just going dark for the rest of the session.
 *
 * <p>Call sites wrap each subsystem's periodic work in {@link #run} (or {@link #get} for a value), passing the
 * subsystem's registered id. On an uncaught exception the supervisor swallows it (so one broken subsystem cannot
 * stop the ones next to it in the same tick), records it, and logs {@code SELF_SYSTEM_FAILURE} - once
 * immediately, then re-affirmed at most once per {@code selfSupervisionRepeatCooldownSeconds} while it keeps
 * failing. The first successful call after a failure logs {@code SELF_SYSTEM_RECOVERED}.
 *
 * <p>A subsystem that never throws but also never does anything (e.g. its precondition is silently never met) is
 * a different failure mode: call {@link #markActive} whenever it actually produces something, and register it
 * with an expected silence window ({@code expectedIntervalSeconds}); {@link #sweep} marks it {@code stalled} once
 * that window is exceeded while the subsystem is enabled. The silence clock starts at the first successful
 * {@link #run}/{@link #get} or explicit {@link #markActive}, not at registration; a subsystem that has not yet
 * had a chance to run (for example, while the client is still at the title screen) is not considered stalled.
 * A subsystem with no natural cadence (fires only on a rare event) should pass
 * {@code expectedIntervalSeconds <= 0} to opt out of the stall check - it is still covered by the error check
 * through {@link #run}/{@link #get}.
 *
 * <p>Recovery (1.16.0, bounded in 1.19.0): while a subsystem is in ERROR, every next supervised call after a
 * 2 s cooldown is a logged recovery attempt, up to {@code MAX_RECOVERY_ATTEMPTS}; after that the subsystem is
 * marked {@code SELF_SYSTEM_PERMANENTLY_FAILED} once and no further attempt lines are written (attempt=4,5,6...
 * used to keep counting forever). A later genuine success still resets the state and logs
 * {@code SELF_SYSTEM_RECOVERED}, so "permanent" means "no more retries", not "no more observation".
 *
 * <p>{@link #sweep}, called once a tick from each side's main tick handler, both runs the stall check and writes
 * {@code SELF_SYSTEM_ROLLCALL} at most once per {@code selfSupervisionRollcallSeconds}. A status line for one
 * subsystem is also written immediately on any transition (enabled/disabled/error/stalled -> something else),
 * so a mid-session failure is never only visible in the next periodic roll call.
 *
 * <p>Session-end states (1.19.4): every subsystem keeps a running account of HOW it stopped and WHETHER it
 * came back ({@code failures}, {@code recovers}, {@code totalDownNs}, {@code lastStopCause}); the log session
 * close path asks for it with {@link #logFinalStates} and writes one {@code SYSTEMS_FINAL} line per system.
 * All of this class's records go through {@code DiagnosticsLog.logOrHold}: while the log is dead or
 * fault-blocked they are held in memory and replayed into the rebuilt session.
 */
final class SelfSupervisor {
    enum Status { ENABLED, DISABLED, ERROR, STALLED }
    private static final int MAX_RECOVERY_ATTEMPTS = 3;
    private static volatile long RECOVERY_RETRY_DELAY_NS = 2_000_000_000L;

    /** Test hook: the rehearsal harness drives exhaustion without waiting real seconds between calls. */
    static void testOnlyRetryDelay(long ns) { RECOVERY_RETRY_DELAY_NS = ns; }

    /**
     * Set from the first server tick ever seen (1.19.4). Before any server exists - a client sitting at the
     * title screen, say - server-side subsystems have had no chance to run at all, so "never ran" is not a
     * finding there; the 1.19.3 session logged seven such false alarms from the main menu.
     */
    private static volatile boolean serverObserved;
    private static volatile long serverObservedAtNs;

    /** Called from the server tick handler so "never ran" only fires once a server actually existed. */
    static void markServerObserved() {
        if (serverObserved) return;
        serverObserved = true;
        serverObservedAtNs = System.nanoTime();
    }

    private static final class SubsystemEntry {
        final String id, kind;
        final BooleanSupplier enabledCheck;
        final int expectedIntervalSeconds;
        volatile Status status = Status.DISABLED;
        volatile long statusSinceNs;
        volatile long lastOkNs;
        volatile long lastActivityNs;
        volatile long lastFailureLogNs;
        volatile int consecutiveFailures;
        volatile int recoveryAttempts;
        volatile long lastRecoveryAttemptNs;
        volatile boolean permanentlyFailed;
        volatile String reason = "";
        /** 1 s cache of the config check (audit L9): the sweep must not read the config per frame. */
        volatile long enabledCheckedNs;
        volatile boolean enabledCached;
        /** 1.19.1: a fault block is a staged event, not a single-sweep erase. */
        volatile long registeredAtNs;
        volatile long blockedSinceNs;
        volatile int blockStage;
        volatile String blockOrigin = "";
        /** A probe that cannot exist on this platform says so once and opts out of the stall check. */
        volatile boolean unavailable;
        /** Session-end accounting (1.19.4): how it stopped and whether it came back. */
        volatile int failureCount;
        volatile int recoveryCount;
        volatile long totalDownNs;
        volatile long downStartNs;
        volatile String lastStopCause = "";

        SubsystemEntry(String id, String kind, BooleanSupplier enabledCheck, int expectedIntervalSeconds) {
            this.id = id;
            this.kind = kind;
            this.enabledCheck = enabledCheck;
            this.expectedIntervalSeconds = expectedIntervalSeconds;
        }
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Throwable;
    }

    @FunctionalInterface
    interface ThrowingSupplier<T> {
        T get() throws Throwable;
    }

    /**
     * The live registry, guarded (1.19.1). A caller that reaches it through reflection and clears it is
     * refused and recorded (CORE_TAMPER); the shadow copy below rebuilds it within a second anyway.
     */
    static final GuardedRegistry REGISTRY = new GuardedRegistry();
    /** Never handed out: the registration as it was made, so a cleared registry can be rebuilt exactly. */
    private static final Map<String, Registration> SHADOW = new ConcurrentHashMap<>();
    private static final Set<String> NEVER_RAN_LOGGED = ConcurrentHashMap.newKeySet();

    /** One registration as it was made; the enabled check is kept, not re-derived. */
    private record Registration(String id, String kind, BooleanSupplier enabledCheck, int expectedIntervalSeconds) {}

    /**
     * Registry guarded by COMPOSITION, not inheritance (1.0.3 audit fix). The previous version extended
     * {@link ConcurrentHashMap}, which exposes a write surface far larger than the six methods it overrode:
     * putAll, compute, computeIfPresent, merge, replace (both), replaceAll and every collection view
     * mutation (values().remove, entrySet().iterator().remove(), keySet().retainAll(...)) reach
     * ConcurrentHashMap internals directly, with no override seeing them and no CORE_TAMPER record - a
     * reflection caller could silently remove or replace supervised entries. This class implements
     * {@link java.util.concurrent.ConcurrentMap} instead: every mutating interface method asks
     * {@link TamperGuard} first, the views handed out are unmodifiable, and the only unwritten path is the
     * package-private putDirect/clearDirect used by this class itself.
     */
    static final class GuardedRegistry implements java.util.concurrent.ConcurrentMap<String, SubsystemEntry> {
        private final ConcurrentHashMap<String, SubsystemEntry> store = new ConcurrentHashMap<>();

        @Override public int size() { return store.size(); }
        @Override public boolean isEmpty() { return store.isEmpty(); }
        @Override public boolean containsKey(Object key) { return store.containsKey(key); }
        @Override public boolean containsValue(Object value) { return store.containsValue(value); }
        @Override public SubsystemEntry get(Object key) { return store.get(key); }
        @Override public java.util.Set<String> keySet() { return java.util.Collections.unmodifiableSet(store.keySet()); }
        @Override public java.util.Collection<SubsystemEntry> values() { return java.util.Collections.unmodifiableCollection(store.values()); }
        /** Audit M2: an unmodifiable SET of live entries is not enough - entry.setValue() still writes
         *  into the backing map. Hand out immutable entry snapshots instead. */
        @Override public java.util.Set<java.util.Map.Entry<String, SubsystemEntry>> entrySet() {
            java.util.Set<java.util.Map.Entry<String, SubsystemEntry>> snapshot = new java.util.LinkedHashSet<>();
            for (java.util.Map.Entry<String, SubsystemEntry> entry : store.entrySet())
                snapshot.add(java.util.Map.entry(entry.getKey(), entry.getValue()));
            return java.util.Collections.unmodifiableSet(snapshot);
        }
        @Override public boolean equals(Object o) { return store.equals(o); }
        @Override public int hashCode() { return store.hashCode(); }
        @Override public String toString() { return store.toString(); }
        @Override public SubsystemEntry getOrDefault(Object key, SubsystemEntry def) { return store.getOrDefault(key, def); }
        @Override public void forEach(java.util.function.BiConsumer<? super String, ? super SubsystemEntry> action) { store.forEach(action); }

        @Override public SubsystemEntry put(String key, SubsystemEntry value) {
            return TamperGuard.allowWrite("supervisor_registry", "put", false) ? store.put(key, value) : null;
        }
        @Override public SubsystemEntry putIfAbsent(String key, SubsystemEntry value) {
            return TamperGuard.allowWrite("supervisor_registry", "put_if_absent", false) ? store.putIfAbsent(key, value) : null;
        }
        @Override public void putAll(java.util.Map<? extends String, ? extends SubsystemEntry> map) {
            if (TamperGuard.allowWrite("supervisor_registry", "put_all", false)) store.putAll(map);
        }
        @Override public SubsystemEntry remove(Object key) {
            return TamperGuard.allowWrite("supervisor_registry", "remove", false) ? store.remove(key) : null;
        }
        @Override public boolean remove(Object key, Object value) {
            return TamperGuard.allowWrite("supervisor_registry", "remove", false) && store.remove(key, value);
        }
        @Override public void clear() {
            if (TamperGuard.allowWrite("supervisor_registry", "clear", false)) store.clear();
        }
        @Override public SubsystemEntry computeIfAbsent(String key, java.util.function.Function<? super String, ? extends SubsystemEntry> fn) {
            return TamperGuard.allowWrite("supervisor_registry", "compute_if_absent", false)
                    ? store.computeIfAbsent(key, fn) : null;
        }
        @Override public SubsystemEntry computeIfPresent(String key, java.util.function.BiFunction<? super String, ? super SubsystemEntry, ? extends SubsystemEntry> fn) {
            return TamperGuard.allowWrite("supervisor_registry", "compute_if_present", false)
                    ? store.computeIfPresent(key, fn) : null;
        }
        @Override public SubsystemEntry compute(String key, java.util.function.BiFunction<? super String, ? super SubsystemEntry, ? extends SubsystemEntry> fn) {
            return TamperGuard.allowWrite("supervisor_registry", "compute", false) ? store.compute(key, fn) : null;
        }
        @Override public SubsystemEntry merge(String key, SubsystemEntry value, java.util.function.BiFunction<? super SubsystemEntry, ? super SubsystemEntry, ? extends SubsystemEntry> fn) {
            return TamperGuard.allowWrite("supervisor_registry", "merge", false) ? store.merge(key, value, fn) : null;
        }
        @Override public SubsystemEntry replace(String key, SubsystemEntry value) {
            return TamperGuard.allowWrite("supervisor_registry", "replace", false) ? store.replace(key, value) : null;
        }
        @Override public boolean replace(String key, SubsystemEntry oldValue, SubsystemEntry newValue) {
            return TamperGuard.allowWrite("supervisor_registry", "replace", false) && store.replace(key, oldValue, newValue);
        }
        @Override public void replaceAll(java.util.function.BiFunction<? super String, ? super SubsystemEntry, ? extends SubsystemEntry> fn) {
            if (TamperGuard.allowWrite("supervisor_registry", "replace_all", false)) store.replaceAll(fn);
        }
        // the mod's own writes: package-private, invisible to the Map interface a reflection caller sees
        void putDirect(String key, SubsystemEntry value) { store.put(key, value); }
        void clearDirect() { store.clear(); }
    }
    private static volatile long lastRollCallNs;
    private static volatile long lastSweepNs;
    private static volatile boolean startupLogged;
    /** Only one sweep at a time (audit L28: client and server threads used to run it concurrently). */
    private static final java.util.concurrent.atomic.AtomicBoolean SWEEPING = new java.util.concurrent.atomic.AtomicBoolean();
    /** Log session the never-ran/startup state belongs to; reset on a new session (audit L19). */
    private static volatile long sweepSession = -1L;
    private static volatile long rosterSession = -1L;

    private SelfSupervisor() {}

    /**
     * Registers a subsystem the first time it is seen (later calls are no-ops, so a call site can register on
     * every invocation without cost). {@code expectedIntervalSeconds <= 0} disables the stall check for this one.
     */
    static void register(String id, String kind, BooleanSupplier enabledCheck, int expectedIntervalSeconds) {
        if (id == null) return;
        SHADOW.putIfAbsent(id, new Registration(id, kind, enabledCheck, expectedIntervalSeconds));
        if (REGISTRY.containsKey(id)) return;
        SubsystemEntry entry = new SubsystemEntry(id, kind, enabledCheck, expectedIntervalSeconds);
        entry.registeredAtNs = System.nanoTime();
        REGISTRY.putDirect(id, entry);
    }

    static int size() {
        return REGISTRY.size();
    }

    /** The registrations as they were made (ids only), for the guardian's comparison. */
    static java.util.List<String> shadowIds() {
        return new TreeMap<>(SHADOW).keySet().stream().collect(java.util.stream.Collectors.toList());
    }

    /**
     * Rebuilds a cleared registry from the shadow copy, keeping the original cadences. Returns the number of
     * systems present afterwards. Called by the core guardian only.
     */
    static synchronized int restoreFromShadow() {
        for (Registration registration : SHADOW.values()) {
            if (REGISTRY.containsKey(registration.id())) continue;
            SubsystemEntry entry = new SubsystemEntry(registration.id(), registration.kind(), registration.enabledCheck(),
                    registration.expectedIntervalSeconds());
            entry.registeredAtNs = System.nanoTime();
            REGISTRY.putDirect(registration.id(), entry);
        }
        return REGISTRY.size();
    }

    /**
     * A probe that cannot work on this platform (for example the disk probe without /proc) reports itself
     * once here: it is not stalled, it is unavailable, and the two must never be confused in the log.
     */
    static void markUnavailable(String id, String reason) {
        SubsystemEntry entry = REGISTRY.get(id);
        if (entry == null) return;
        if (entry.unavailable) return;
        entry.unavailable = true;
        entry.lastActivityNs = System.nanoTime();
        DiagnosticsLog.logOrHold("SELF_SYSTEM_UNAVAILABLE id=" + entry.id + " kind=" + entry.kind
                + " reason=" + DiagnosticsLog.clean(reason)
                + " note=this_probe_cannot_run_on_this_platform_it_is_not_stalled_and_it_will_not_report_a_recovery");
    }

    /** Capability becomes available after a successful measurement, not a fabricated error recovery. */
    static void markAvailable(String id) {
        SubsystemEntry entry=REGISTRY.get(id);
        if(entry==null || !entry.unavailable)return;
        entry.unavailable=false;
        DiagnosticsLog.logOrHold("SELF_SYSTEM_AVAILABLE id="+entry.id+" kind="+entry.kind+" reason=platform_measurement_succeeded"
                +" note=capability_transition_not_error_recovery");
    }
    static java.util.List<String> ids() {
        return sorted().stream().map(entry -> entry.id).collect(java.util.stream.Collectors.toList());
    }

    /** Config-side enabled state of one registered subsystem (no fault-block check, no stall state). */
    static boolean configEnabled(String id) {
        SubsystemEntry entry = REGISTRY.get(id);
        return entry == null || isEnabled(entry);
    }

    /**
     * The startup roster (1.17.0): every supervised system on its own line with its state at this
     * moment (ENABLED or DISABLED, injected fault blocks included), plus the two protection components
     * that sit outside the supervised registry by design. Written wherever a log session starts, so
     * the single newest latest_session-N.txt opens with the systems it will be watching.
     */
    static void logSystemsRoster() {
        // audit L19: the roster is written once per log SESSION AND STATE; integrated play calls this from
        // both the client tick and serverStarting, and the second call used to duplicate the whole block.
        // A roster that changed (a capability became unavailable, a fault was injected) is still written.
        long sessionNow = DiagnosticsLog.sessionId();
        java.util.List<String> ids = ids();
        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add("SYSTEM_ROSTER_BEGIN count=" + (ids.size() + 2) + " supervised=" + ids.size() + " external=2"
                + " note=one_line_per_system_state_at_log_start_mid_session_changes_come_as_SELF_SYSTEM_records");
        for (String id : ids) {
            boolean enabled = !FaultInjector.isDisabled(id) && configEnabled(id);
            String state=enabled?"ENABLED":"DISABLED";
            if(enabled && id.equals("disk_io_probe")) {
                SubsystemEntry entry=REGISTRY.get(id);
                state=entry!=null && entry.unavailable?"UNAVAILABLE":DiskIoProbe.capabilityState();
            }
            lines.add("SYSTEM_ROSTER system="+id+" state="+state+" config_enabled="+enabled
                    +(id.equals("disk_io_probe")?DiskIoProbe.rosterFields():""));
        }
        lines.add("SYSTEM_ROSTER system=protection_guard state=ENABLED policy=always_refuse_outside_test_window");
        lines.add("SYSTEM_ROSTER system=external_watchdog state="
                + (DiagnosticsConfig.watchdogEnabled() ? "ENABLED" : "DISABLED"));
        lines.add("SYSTEM_ROSTER_END");
        String signature = String.join("\n", lines);
        synchronized (ROSTER_LOCK) {
            if (rosterSession == sessionNow && signature.equals(lastRosterSignature)) return;
            rosterSession = sessionNow;
            lastRosterSignature = signature;
        }
        for (String line : lines) DiagnosticsLog.logOrHold(line);
    }

    private static final Object ROSTER_LOCK = new Object();
    private static volatile String lastRosterSignature = "";

    /**
     * The session-end roster (1.19.4): one line per supervised system stating how it ended the session -
     * how many times it stopped (failures=), how many times it came back (recovers=), the accumulated
     * downtime, HOW it last stopped (last_stop_cause=) and whether it is up right now (recovered=).
     * Called from the log session close path. Deliberately NOT synchronized: it runs under the
     * DiagnosticsLog lock and must never take this class's lock (the reverse order exists in
     * {@link #transition}), so no lock cycle is possible.
     */
    static void logFinalStates() {
        java.util.List<SubsystemEntry> entries = sorted();
        if (entries.isEmpty()) return;
        long nowNs = System.nanoTime();
        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add("SYSTEMS_FINAL_BEGIN count=" + entries.size() + " supervised=" + entries.size() + " external=0"
                + " note=state_of_every_system_at_the_end_of_this_session_how_it_stopped_and_whether_it_recovered_external_components_have_no_session_state");
        for (SubsystemEntry entry : entries) {
            // A true ERROR/STALLED/DISABLED must not be hidden by absence of prior success.
            boolean neverRan = entry.status == Status.ENABLED
                    && entry.lastOkNs == 0L && entry.lastActivityNs == 0L && !entry.unavailable;
            String finalStatus = entry.unavailable ? "unavailable"
                    : (neverRan ? "never_ran" : entry.status.name().toLowerCase(java.util.Locale.ROOT));
            String recovered = entry.failureCount == 0 ? "never_failed"
                    : ((entry.status == Status.ENABLED || entry.status == Status.DISABLED) ? "true" : "false");
            long downNs = entry.totalDownNs;
            if (entry.downStartNs != 0L) downNs += Math.max(0L, nowNs - entry.downStartNs);
            lines.add("SYSTEM_FINAL id=" + entry.id + " kind=" + entry.kind
                    + " final_status=" + finalStatus
                    + " failures=" + entry.failureCount
                    + " recovers=" + entry.recoveryCount
                    + " downtime_s=" + downNs / 1_000_000_000L
                    + " recovered=" + recovered
                    + " permanently_failed=" + entry.permanentlyFailed
                    + " last_stop_cause=" + (entry.failureCount == 0 && entry.lastStopCause.isEmpty() ? "none"
                            : compactCause(entry.lastStopCause)));
        }
        lines.add("SYSTEMS_FINAL_END");
        for (String line : lines) DiagnosticsLog.logOrHold(line);
    }

    /** Keeps a stop cause short enough for one line while still naming the real reason. */
    private static String compactCause(String cause) {
        if (cause == null || cause.isBlank()) return "none";
        String c = cause.length() > 90 ? cause.substring(0, 90) : cause;
        return DiagnosticsLog.clean(c);
    }

    /** The origin_mod field of a captured origin line, or "" when absent. */
    private static String originModOf(String origin) {
        if (origin == null || origin.isEmpty()) return "";
        int at = origin.indexOf("origin_mod=");
        if (at < 0) return "";
        int from = at + "origin_mod=".length();
        int end = origin.indexOf(' ', from);
        return origin.substring(from, end < 0 ? origin.length() : end);
    }

    /** Call when a subsystem produces real output, so {@link #sweep} can tell "ran" from "actually did something". */
    static void markActive(String id) {
        SubsystemEntry entry = REGISTRY.get(id);
        if (entry != null) entry.lastActivityNs = System.nanoTime();
    }

    /** Records a completed execution on a direct path such as DiagnosticsLog.logLocked().
     * No monitor, logging, recovery transition or registry mutation: safe under the logger's lock.
     * A write attempt with no healthy session or while fault-blocked MUST NOT call this.
     */
    static void markSuccessful(String id) {
        SubsystemEntry entry = REGISTRY.get(id);
        if (entry == null) return;
        long nowNs = System.nanoTime();
        entry.lastOkNs = nowNs;
        entry.lastActivityNs = nowNs;
    }

    /** Runs {@code body} under supervision for the already-registered subsystem {@code id}. */
    static void run(String id, ThrowingRunnable body) {
        get(id, () -> { body.run(); return null; });
    }

    /** Same as {@link #run}, returning the body's value (or {@code null} if it failed). */
    static <T> T get(String id, ThrowingSupplier<T> body) {
        SubsystemEntry entry = REGISTRY.get(id);
        if (entry == null) { // called before register(): run unsupervised rather than lose the call
            register(id, "unregistered", null, 0);
            entry = REGISTRY.get(id);
        }
        long now = System.nanoTime();
        // Deliberately do not change the registry state here. A blind fault injection must look
        // exactly like a subsystem that stopped producing work on its own.
        if (FaultInjector.isDisabled(id)) return null;
        if (entry.status == Status.ERROR && !entry.permanentlyFailed
                && now - entry.lastRecoveryAttemptNs >= RECOVERY_RETRY_DELAY_NS) {
            entry.lastRecoveryAttemptNs = now;
            entry.recoveryAttempts++;
            DiagnosticsLog.logOrHold("SELF_SYSTEM_RECOVERY_ATTEMPT id=" + entry.id + " kind=" + entry.kind
                    + " attempt=" + entry.recoveryAttempts + " max_attempts=" + MAX_RECOVERY_ATTEMPTS
                    + " action=retry_supervised_execution reason=" + entry.reason);
        }
        try {
            T result = body.get();
            entry.lastOkNs = now;
            entry.consecutiveFailures = 0;
            entry.recoveryAttempts = 0;
            entry.permanentlyFailed = false;
            if (entry.blockedSinceNs != 0L) {
                entry.blockedSinceNs = 0L;
                entry.blockStage = 0;
                entry.blockOrigin = "";
            }
            if (entry.status == Status.ERROR || entry.status == Status.STALLED) {
                // transition() does the down/up accounting (noteUp) as well as the RECOVERED line
                transition(entry, Status.ENABLED, "", now);
            }
            return result;
        } catch (Throwable t) {
            if (fatal(t)) throw (Error) t;
            now = System.nanoTime();
            entry.consecutiveFailures++;
            String reason = DiagnosticsLog.clean(t.getClass().getSimpleName() + ": " + t.getMessage());
            StackTraceElement[] trace = t.getStackTrace();
            String at = trace.length == 0 ? "unknown" : trace[0].toString();
            entry.reason = reason + " at=" + at;
            boolean firstFailure = entry.status != Status.ERROR;
            boolean dueForRepeat = now - entry.lastFailureLogNs >= repeatCooldownNs();
            if (firstFailure || dueForRepeat) {
                entry.lastFailureLogNs = now;
                long lastOkAgoS = entry.lastOkNs == 0L ? -1L : (now - entry.lastOkNs) / 1_000_000_000L;
                DiagnosticsLog.logOrHold("SELF_SYSTEM_FAILURE id=" + entry.id + " kind=" + entry.kind + " status=error"
                        + " consecutive_failures=" + entry.consecutiveFailures + " last_ok_s_ago=" + lastOkAgoS
                        + " reason=" + entry.reason + (firstFailure ? "" : " repeat=true"));
            }
            if (firstFailure) {
                // audit L28: one synchronized state-change path (the sweep uses transition(), this uses
                // markError()), never a direct write racing the sweep's transitions and accounting.
                markError(entry, now);
            }
            if (entry.recoveryAttempts >= MAX_RECOVERY_ATTEMPTS && !entry.permanentlyFailed) {
                entry.permanentlyFailed = true;
                DiagnosticsLog.logOrHold("SELF_SYSTEM_RECOVERY_EXHAUSTED id=" + entry.id + " kind=" + entry.kind
                        + " status=error attempts=" + entry.recoveryAttempts + " max_attempts=" + MAX_RECOVERY_ATTEMPTS
                        + " reason=" + entry.reason);
                DiagnosticsLog.logOrHold("SELF_SYSTEM_PERMANENTLY_FAILED id=" + entry.id + " kind=" + entry.kind
                        + " attempts=" + entry.recoveryAttempts + " max_attempts=" + MAX_RECOVERY_ATTEMPTS
                        + " reason=" + entry.reason
                        + " note=no_more_recovery_attempt_lines_a_later_success_still_logs_self_system_recovered");
            }
            return null;
        }
    }

    /**
     * Accounts for one down episode starting (1.19.4): how it stopped is remembered for the session-end
     * SYSTEMS_FINAL line. Called only when the system was NOT already down, so failureCount counts
     * distinct stop episodes, not repeats of the same one.
     */
    private static void noteDown(SubsystemEntry entry, long nowNs, String cause) {
        if (entry.downStartNs == 0L) entry.downStartNs = nowNs;
        entry.failureCount++;
        entry.lastStopCause = cause;
    }

    /** Accounts for one up transition after a down episode: accumulated downtime and recovery count. */
    private static void noteUp(SubsystemEntry entry, long nowNs) {
        if (entry.downStartNs != 0L) {
            entry.totalDownNs += Math.max(0L, nowNs - entry.downStartNs);
            entry.downStartNs = 0L;
        }
        entry.recoveryCount++;
    }

    private static boolean fatal(Throwable t) {
        return t instanceof ThreadDeath || t instanceof VirtualMachineError || t instanceof LinkageError;
    }

    /** Nanoseconds since the last sweep() call, for the external watchdog; -1 = never swept (audit L20). */
    static long sweepAgeNs() {
        long last = lastSweepNs;
        return last == 0L ? -1L : System.nanoTime() - last;
    }

    /** Call once per tick from each side's main tick handler. Cheap when nothing is due. */
    static void sweep(long nowNs) {
        if (!SWEEPING.compareAndSet(false, true)) return; // one sweep at a time, whichever thread wins
        try {
            lastSweepNs = nowNs; // proof of life for the external watchdog
            long sessionNow = DiagnosticsLog.sessionId();
            if (sessionNow != sweepSession) {
                // audit L19: never-ran and startup state are per LOG SESSION, not per JVM
                sweepSession = sessionNow;
                NEVER_RAN_LOGGED.clear();
                startupLogged = false;
                rosterSession = -1L;
            }
            // audit L9: iterate the live view instead of copying and sorting the whole registry per sweep
            if (!startupLogged && !REGISTRY.isEmpty()) {
                // Seed each state before logging the first roster. Otherwise every SubsystemEntry still has its default
                // DISABLED value here and the loop below immediately logs a contradictory ENABLED transition.
                for (SubsystemEntry entry : REGISTRY.values()) {
                    boolean enabled = isEnabled(entry);
                    entry.status = enabled && !FaultInjector.isDisabled(entry.id) ? Status.ENABLED : Status.DISABLED;
                    entry.statusSinceNs = nowNs;
                }
                startupLogged = true;
                for (SubsystemEntry entry : REGISTRY.values()) logRoster(entry, nowNs);
            }
            for (SubsystemEntry entry : REGISTRY.values()) {
                boolean enabled = isEnabled(entry);
                if (!enabled) {
                    if (entry.status != Status.DISABLED) transition(entry, Status.DISABLED, "", nowNs);
                    continue;
                }
                if (FaultInjector.isDisabled(entry.id)) {
                    // 1.19.1 staged recovery. The old sweep erased the block on its FIRST pass, so the log showed
                    // down_for_s=0 and an 8 s injection left no evidence at all; and because it never set the
                    // re-enabled marker, the logger's own RECOVERED line could never fire. Now the block is
                    // observed first, requested clear second, forced clear third - and the RECOVERED line comes
                    // from the state transition when the block is actually gone.
                    if (entry.blockedSinceNs == 0L) {
                        entry.blockedSinceNs = nowNs;
                        entry.blockStage = 0;
                        entry.blockOrigin = FaultInjector.originFields(entry.id);
                    }
                    if (entry.status != Status.ERROR) enterBlocked(entry, nowNs);
                    long blockedMs = FaultInjector.blockedForMs(entry.id);
                    int stage = blockedMs < 0L ? 1 : (blockedMs >= 5_000L ? 3 : (blockedMs >= 2_000L ? 2 : 1));
                    if (stage > entry.blockStage) {
                        entry.blockStage = stage;
                        entry.lastRecoveryAttemptNs = nowNs;
                        entry.recoveryAttempts++;
                        String action = stage == 1 ? "observe_the_silence_before_touching_anything"
                                : (stage == 2 ? "request_the_block_be_cleared" : "force_clear_the_block_and_retry");
                        DiagnosticsLog.logOrHold("SELF_SYSTEM_RECOVERY_ATTEMPT id=" + entry.id + " kind=" + entry.kind
                                + " attempt=" + entry.recoveryAttempts + " max_attempts=" + MAX_RECOVERY_ATTEMPTS
                                + " stage=" + stage + " action=" + action
                                + " reason=execution_blocked_before_execution"
                                + " blocked_for_ms=" + blockedMs
                                + " remaining_ms=" + FaultInjector.remainingMs(entry.id));
                        if (stage == 3) {
                            boolean cleared = FaultInjector.forceEnableForRecovery(entry.id);
                            DiagnosticsLog.logOrHold("SELF_SYSTEM_RECOVERY_ATTEMPT id=" + entry.id + " kind=" + entry.kind
                                    + " attempt=" + entry.recoveryAttempts + " stage=3 action=block_clear_result"
                                    + " result=" + (cleared ? "block_cleared" : "block_already_gone")
                                    + " note=the_next_sweep_must_report_the_system_recovered");
                        }
                    }
                    continue;
                }
                // Clearing an injected block only makes execution possible again. Recovery is not confirmed until
                // a supervised call below actually completes successfully.
                if (entry.status == Status.DISABLED) transition(entry, Status.ENABLED, "", nowNs);
                if (entry.status == Status.ERROR && !"execution_blocked_before_execution".equals(entry.reason)) continue;
                if (entry.unavailable) continue; // a probe that cannot run here is not stalled
                // 1.19.4: "never ran" only fires once a server has actually been observed in this JVM. The
                // 1.19.3 session wrote seven of these from the title screen: server-side subsystems that had
                // no chance to run yet were presented as findings. A client that never opens a world is not a
                // fault report, so the gate is the existence of a server, and the wait time starts from the
                // moment that server first ticked, not from JVM start.
                if (entry.expectedIntervalSeconds > 0 && entry.lastOkNs == 0L && entry.lastActivityNs == 0L
                        && serverObserved
                        && nowNs - Math.max(entry.registeredAtNs, serverObservedAtNs) >= entry.expectedIntervalSeconds * 2_000_000_000L
                        && NEVER_RAN_LOGGED.add(entry.id)) {
                    DiagnosticsLog.logOrHold("SELF_SYSTEM_NEVER_RAN id=" + entry.id + " kind=" + entry.kind
                            + " registered_s_ago=" + (nowNs - entry.registeredAtNs) / 1_000_000_000L
                            + " expected_interval_s=" + entry.expectedIntervalSeconds
                            + " note=registered_but_no_execution_was_ever_observed_after_a_server_existed_check_the_call_site_not_the_system");
                }
                if (entry.expectedIntervalSeconds <= 0) continue;
                // A successful run()/get() already counts as activity (most subsystems have nothing stronger to
                // report); markActive() raises the bar further for a subsystem whose own "no exception" is not
                // proof that it did anything useful.
                long lastSeenNs = Math.max(entry.lastActivityNs, entry.lastOkNs);
                if (lastSeenNs == 0L) continue; // no observed execution/activity yet; registration is not a baseline
                long sinceActivityS = (nowNs - lastSeenNs) / 1_000_000_000L;
                boolean stalled = sinceActivityS >= entry.expectedIntervalSeconds;
                if (stalled && entry.status != Status.ERROR && entry.status != Status.STALLED) {
                    String reason = "no_activity_observed_in_" + sinceActivityS + "s";
                    // audit L18: a stall is its own state (SELF_SYSTEM_STALLED), not an error
                    transition(entry, Status.STALLED, reason, nowNs);
                } else if (!stalled && entry.status == Status.STALLED) {
                    transition(entry, Status.ENABLED, "", nowNs);
                }
            }
            if (lastRollCallNs == 0L) { lastRollCallNs = nowNs; return; }
            if (nowNs - lastRollCallNs < rollCallIntervalNs()) return;
            lastRollCallNs = nowNs;
            rollCall(nowNs);
        } finally {
            SWEEPING.set(false);
        }
    }

    private static boolean isEnabled(SubsystemEntry entry) {
        long now = System.nanoTime();
        if (now - entry.enabledCheckedNs < 1_000_000_000L) return entry.enabledCached; // audit L9: cache config reads
        boolean enabled;
        try {
            enabled = entry.enabledCheck == null || entry.enabledCheck.getAsBoolean();
        } catch (Throwable t) {
            if (fatal(t)) throw (Error) t;
            String reason = DiagnosticsLog.clean(t.getClass().getSimpleName() + ": " + t.getMessage());
            if (!reason.equals(entry.reason)) {
                entry.reason = "enabled_check_failed_" + reason;
                DiagnosticsLog.logOrHold("SELF_SYSTEM_FAILURE id=" + entry.id + " kind=" + entry.kind
                        + " status=error reason=" + entry.reason);
            }
            enabled = true;
        }
        entry.enabledCached = enabled;
        entry.enabledCheckedNs = now;
        return enabled;
    }

    /**
     * The first sweep that sees a block writes ONE failure line that carries the block's origin, its age and
     * what is left of the injected window. The old line had none of that, so the log could not say who blocked
     * a system - the harness was on the record only as a mod that had loaded.
     */
    private static synchronized void enterBlocked(SubsystemEntry entry, long nowNs) {
        long blockedMs = FaultInjector.blockedForMs(entry.id);
        long lastOkAgoS = entry.lastOkNs == 0L ? -1L : (nowNs - entry.lastOkNs) / 1_000_000_000L;
        entry.status = Status.ERROR;
        entry.statusSinceNs = nowNs;
        entry.reason = "execution_blocked_before_execution";
        // 1.19.4: the session-end line says WHO blocked it, not just that a block exists
        String originMod = originModOf(entry.blockOrigin);
        noteDown(entry, nowNs, originMod.isEmpty() ? "fault_block" : "fault_block_by_" + originMod);
        DiagnosticsLog.logOrHold("SELF_SYSTEM_FAILURE id=" + entry.id + " kind=" + entry.kind + " status=error"
                + " detection=fault_block last_ok_s_ago=" + lastOkAgoS
                + " blocked_for_ms=" + blockedMs
                + " remaining_ms=" + FaultInjector.remainingMs(entry.id)
                + (entry.blockOrigin.isEmpty() ? " origin=unknown" : " " + entry.blockOrigin)
                + " note=the_system_is_still_enabled_its_work_was_blocked_before_it_ran");
    }

    /** The one synchronized path for a failure observed by {@link #get} (audit L28). */
    private static synchronized void markError(SubsystemEntry entry, long nowNs) {
        Status previous = entry.status;
        if (previous == Status.ERROR) return;
        entry.status = Status.ERROR;
        entry.statusSinceNs = nowNs;
        if (previous != Status.STALLED) noteDown(entry, nowNs, entry.reason);
    }

    private static synchronized void transition(SubsystemEntry entry, Status next, String reason, long nowNs) {        Status previous = entry.status;
        long previousSinceNs = entry.statusSinceNs;
        entry.status = next;
        entry.statusSinceNs = nowNs;
        entry.reason = reason;
        if (previous == next) return;
        // 1.19.4 accounting: a stop episode starts here (stall, state-transition error or a block) and ends
        // at the ENABLED branch below, so the session-end SYSTEMS_FINAL line can say how it stopped and for
        // how long it was down. The lines the transitions write are unchanged.
        if (next == Status.ERROR || next == Status.STALLED) {
            if (previous != Status.ERROR && previous != Status.STALLED) noteDown(entry, nowNs, reason);
        } else if (next == Status.ENABLED && (previous == Status.ERROR || previous == Status.STALLED)) {
            noteUp(entry, nowNs);
        }
        if (next == Status.ENABLED && (previous == Status.ERROR || previous == Status.STALLED)) {
            long downForS = previousSinceNs == 0L ? -1L : (nowNs - previousSinceNs) / 1_000_000_000L;
            DiagnosticsLog.logOrHold("SELF_SYSTEM_RECOVERED id=" + entry.id + " kind=" + entry.kind + " status=enabled"
                    + " was=" + previous.name().toLowerCase(java.util.Locale.ROOT) + " down_for_s=" + downForS);
            return;
        }
        if (next == Status.STALLED) {
            DiagnosticsLog.logOrHold("SELF_SYSTEM_STALLED id=" + entry.id + " kind=" + entry.kind + " status=stalled reason=" + reason);
            return;
        }
        if (next == Status.ERROR && previous != Status.ERROR) {
            DiagnosticsLog.logOrHold("SELF_SYSTEM_FAILURE id=" + entry.id + " kind=" + entry.kind
                    + " status=error detection=state_transition reason=" + reason);
            return;
        }
        logRoster(entry, nowNs);
    }

    private static void logRoster(SubsystemEntry entry, long nowNs) {
        DiagnosticsLog.logOrHold("SELF_SYSTEM_STATUS id=" + entry.id + " kind=" + entry.kind
                + " status=" + entry.status.name().toLowerCase(java.util.Locale.ROOT)
                + (entry.reason.isEmpty() ? "" : " reason=" + entry.reason));
    }

    private static void rollCall(long nowNs) {
        int enabled = 0, disabled = 0, error = 0, stalled = 0;
        StringBuilder idsError = new StringBuilder(), idsStalled = new StringBuilder();
        for (SubsystemEntry entry : REGISTRY.values()) {
            switch (entry.status) {
                case ENABLED: enabled++; break;
                case DISABLED: disabled++; break;
                case ERROR: error++; append(idsError, entry.id); break;
                case STALLED: stalled++; append(idsStalled, entry.id); break;
            }
        }
        DiagnosticsLog.logOrHold("SELF_SYSTEM_ROLLCALL total=" + REGISTRY.size() + " enabled=" + enabled + " disabled=" + disabled
                + " error=" + error + " stalled=" + stalled
                + " ids_error=" + (idsError.length() == 0 ? "none" : idsError)
                + " ids_stalled=" + (idsStalled.length() == 0 ? "none" : idsStalled));
    }

    private static void append(StringBuilder b, String id) {
        if (b.length() > 0) b.append(',');
        b.append(id);
    }

    private static java.util.List<SubsystemEntry> sorted() {
        return new TreeMap<>(REGISTRY).values().stream().collect(java.util.stream.Collectors.toList());
    }

    private static long repeatCooldownNs() {
        return Math.max(5, DiagnosticsConfig.selfSupervisionRepeatCooldownSeconds()) * 1_000_000_000L;
    }

    private static long rollCallIntervalNs() {
        return Math.max(30, DiagnosticsConfig.selfSupervisionRollcallSeconds()) * 1_000_000_000L;
    }

    /** Test/replay support: drops all registrations and timers. Gated and recorded (audit M10). */
    static void reset() {
        if (!OriginTrace.allowInternalHook("supervisor_registry", "reset")) return;
        REGISTRY.clearDirect();
        SHADOW.clear();
        NEVER_RAN_LOGGED.clear();
        lastRollCallNs = 0L;
        lastSweepNs = 0L;
        startupLogged = false;
        serverObserved = false;
        serverObservedAtNs = 0L;
    }
}
