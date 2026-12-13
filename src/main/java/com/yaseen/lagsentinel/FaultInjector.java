package com.yaseen.lagsentinel;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Legacy fault state kept only for internal recovery compatibility (1.19.1).
 *
 * <p>The map that holds the blocks is no longer open for writing. Its primary write methods ask
 * {@link TamperGuard} first: in a normal session every external write is dropped and written down as
 * {@code CORE_TAMPER}. No stop request is accepted in any mode, including TEST. A registry clear is never
 * accepted through the public map surface; only the supervisor's internal recovery/reset paths can mutate state.
 *
 * <p>This file deliberately still knows nothing about the supervisor: a blocked system looks exactly like a
 * system that stopped producing work, and the supervisor must notice it from the missing activity, not from a
 * notification. What it does keep, per block, is the origin (who asked, from which class and method) and the
 * start time, so the failure line of the blocked system can carry the origin instead of leaving an anonymous
 * 8-second silence in the log.
 */
final class FaultInjector {
    private static final long NO_EXPIRY = Long.MAX_VALUE;
    /** Never handed out by the supervisor; retained as a guarded legacy registry for compatibility. */
    private static final FaultMap DISABLED_UNTIL_NS = new FaultMap("fault_registry");
    private static final Map<String, String> ORIGINS = new ConcurrentHashMap<>();
    private static final Map<String, Long> STARTED_NS = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> REENABLED = new ConcurrentHashMap<>();
    private static final AtomicLong INJECTIONS = new AtomicLong();
    private static final AtomicLong REFUSED = new AtomicLong();
    private static final AtomicLong CLEARED_BY_RECOVERY = new AtomicLong();

    private FaultInjector() {}

    /**
     * The guarded map, by COMPOSITION (1.0.3 audit fix): it implements {@link java.util.concurrent.ConcurrentMap}
     * over an internal {@link ConcurrentHashMap} instead of extending it. Extending left putAll, compute,
     * computeIfPresent, replaceAll and every collection-view mutation (values().remove, iterator remove,
     * retainAll) reaching ConcurrentHashMap internals without passing this guard and without a CORE_TAMPER
     * record. Every mutating interface method now asks {@link TamperGuard}; the views are unmodifiable; the
     * mod's own writes use the direct methods, which the Map interface cannot reach.
     */
    private static final class FaultMap implements java.util.concurrent.ConcurrentMap<String, Long> {
        private final String name;
        private final ConcurrentHashMap<String, Long> store = new ConcurrentHashMap<>();

        FaultMap(String name) {
            this.name = name;
        }

        private boolean gate(String action) {
            boolean allowed = TamperGuard.allowWrite(name, action, true);
            if (!allowed) REFUSED.incrementAndGet();
            return allowed;
        }

        @Override public int size() { return store.size(); }
        @Override public boolean isEmpty() { return store.isEmpty(); }
        @Override public boolean containsKey(Object key) { return store.containsKey(key); }
        @Override public boolean containsValue(Object value) { return store.containsValue(value); }
        @Override public Long get(Object key) { return store.get(key); }
        @Override public java.util.Set<String> keySet() { return java.util.Collections.unmodifiableSet(store.keySet()); }
        @Override public java.util.Collection<Long> values() { return java.util.Collections.unmodifiableCollection(store.values()); }
        /** Audit M2: immutable entry snapshots - entry.setValue() must not reach the guarded map. */
        @Override public java.util.Set<java.util.Map.Entry<String, Long>> entrySet() {
            java.util.Set<java.util.Map.Entry<String, Long>> snapshot = new java.util.LinkedHashSet<>();
            for (java.util.Map.Entry<String, Long> entry : store.entrySet())
                snapshot.add(java.util.Map.entry(entry.getKey(), entry.getValue()));
            return java.util.Collections.unmodifiableSet(snapshot);
        }
        @Override public boolean equals(Object o) { return store.equals(o); }
        @Override public int hashCode() { return store.hashCode(); }
        @Override public String toString() { return store.toString(); }
        @Override public Long getOrDefault(Object key, Long def) { return store.getOrDefault(key, def); }
        @Override public void forEach(java.util.function.BiConsumer<? super String, ? super Long> action) { store.forEach(action); }

        @Override
        public Long put(String key, Long value) {
            if (!gate("put")) return null;
            return store.put(key, value);
        }

        @Override
        public Long putIfAbsent(String key, Long value) {
            if (!gate("put_if_absent")) return null;
            return store.putIfAbsent(key, value);
        }

        @Override
        public Long replace(String key, Long value) {
            if (!gate("replace")) return null;
            return store.replace(key, value);
        }

        @Override
        public boolean replace(String key, Long oldValue, Long newValue) {
            if (!gate("replace")) return false;
            return store.replace(key, oldValue, newValue);
        }

        @Override
        public Long remove(Object key) {
            if (!gate("remove")) return null;
            return store.remove(key);
        }

        @Override
        public boolean remove(Object key, Object value) {
            if (!gate("remove")) return false;
            return store.remove(key, value);
        }

        @Override
        public void clear() {
            if (!gate("clear")) return;
            store.clear();
        }

        @Override
        public Long computeIfAbsent(String key, java.util.function.Function<? super String, ? extends Long> mapping) {
            if (!gate("compute_if_absent")) return null;
            return store.computeIfAbsent(key, mapping);
        }

        @Override
        public Long merge(String key, Long value, java.util.function.BiFunction<? super Long, ? super Long, ? extends Long> fn) {
            if (!gate("merge")) return null;
            return store.merge(key, value, fn);
        }
        @Override
        public void putAll(java.util.Map<? extends String, ? extends Long> map) {
            if (!gate("put_all")) return;
            store.putAll(map);
        }
        @Override
        public Long computeIfPresent(String key, java.util.function.BiFunction<? super String, ? super Long, ? extends Long> fn) {
            if (!gate("compute_if_present")) return null;
            return store.computeIfPresent(key, fn);
        }
        @Override
        public Long compute(String key, java.util.function.BiFunction<? super String, ? super Long, ? extends Long> fn) {
            if (!gate("compute")) return null;
            return store.compute(key, fn);
        }
        @Override
        public void replaceAll(java.util.function.BiFunction<? super String, ? super Long, ? extends Long> fn) {
            if (!gate("replace_all")) return;
            store.replaceAll(fn);
        }

        // ---- the mod's own writes: they never pass the public Map surface, so nothing outside can reach them
        private void writeDirect(String key, long untilNs, String origin) {
            ORIGINS.put(key, origin);
            STARTED_NS.put(key, System.nanoTime());
            store.put(key, untilNs);
            INJECTIONS.incrementAndGet();
        }

        private Long removeDirect(String key) {
            STARTED_NS.remove(key);
            return store.remove(key);
        }

        private void clearDirect() {
            store.clear();
            STARTED_NS.clear();
            ORIGINS.clear();
        }
    }

    /** A stop request. All callers are refused, including callers running inside TEST. */
    static boolean disable(String id, long durationSeconds, String reason) {
        String target = id == null ? "unknown" : id.trim();
        SubSystemGuard.Decision decision = SubSystemGuard.inspectDisable(target, durationSeconds,
                reason == null || reason.isBlank() ? "unspecified" : reason);
        REFUSED.incrementAndGet();
        // SubSystemGuard records the refusal and its live origin. No fault record is created here.
        return false;
    }

    static boolean enable(String id) {
        String target = id == null ? "unknown" : id.trim();
        if (!OperatingMode.testMode()) {
            TamperGuard.allowWrite("fault_stop_request", "enable", false);
            return false;
        }
        // The guard refuses every enable request in every mode (audit L25: the old block below was
        // unreachable dead code). Recovery clears a block through forceEnableForRecovery only.
        SubSystemGuard.inspectEnable(target);
        return false;
    }

    /**
     * Used only by the recovery path; an injected stop must never become permanent.
     * Audit M3: a stack verdict alone is not a capability - the call must also come directly from the
     * supervisor's own staged recovery, verified by class identity and CodeSource, not by a name match.
     */
    static boolean forceEnableForRecovery(String id) {
        if (!recoveryCallerTrusted()) return false;
        if (DISABLED_UNTIL_NS.removeDirect(id) != null) {
            REENABLED.put(id, Boolean.TRUE);
            CLEARED_BY_RECOVERY.incrementAndGet();
            return true;
        }
        return false;
    }

    /** True only for a genuinely internal call made by {@link SelfSupervisor}'s recovery path. */
    private static boolean recoveryCallerTrusted() {
        if (!OriginTrace.originFields().contains("origin_verdict=SELF")) return false;
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            String cls = frame.getClassName();
            if (cls.equals(FaultInjector.class.getName()) || cls.equals(OriginTrace.class.getName())) continue;
            if (cls.equals(SelfSupervisor.class.getName())) return OriginTrace.isGenuinelyOurs(SelfSupervisor.class);
            return false; // any other direct caller is not the recovery path
        }
        return false;
    }

    static boolean consumeReenabled(String id) {
        return REENABLED.remove(id) != null;
    }

    static boolean isDisabled(String id) {
        if (id == null) return false;
        Long until = DISABLED_UNTIL_NS.get(id);
        if (until == null) return false;
        if (until == NO_EXPIRY || System.nanoTime() < until) return true;
        DISABLED_UNTIL_NS.removeDirect(id);
        return false;
    }

    /** How long this system has been blocked, milliseconds; -1 when it is not blocked. */
    static long blockedForMs(String id) {
        if (!isDisabled(id)) return -1L;
        Long started = STARTED_NS.get(id);
        return started == null ? -1L : (System.nanoTime() - started) / 1_000_000L;
    }

    /** How much of the injected window is left, milliseconds; -1 when there is no block or it never expires. */
    static long remainingMs(String id) {
        Long until = DISABLED_UNTIL_NS.get(id);
        if (until == null || until == NO_EXPIRY) return -1L;
        long left = (until - System.nanoTime()) / 1_000_000L;
        return Math.max(0L, left);
    }

    /** The origin of the block on this system, as it was captured when the block was written; empty when none. */
    static String originFields(String id) {
        String origin = id == null ? null : ORIGINS.get(id);
        return origin == null ? "" : origin;
    }

    /** Field text for the ledger: optional per-block origin/counters. */
    static String evidenceFields() {
        return "injections=" + INJECTIONS.get()
                + " refused_writes=" + REFUSED.get()
                + " cleared_by_recovery=" + CLEARED_BY_RECOVERY.get()
                + " tamper_refused=" + TamperGuard.refused();
    }

    static Map<String, Long> snapshot() {
        TreeMap<String, Long> active = new TreeMap<>();
        for (String id : List.copyOf(DISABLED_UNTIL_NS.keySet())) {
            if (isDisabled(id)) active.put(id, DISABLED_UNTIL_NS.get(id));
        }
        return active;
    }

    static void reset() {
        if (!OriginTrace.allowInternalHook("fault_registry", "reset")) return;
        DISABLED_UNTIL_NS.clearDirect();
        REENABLED.clear();
        INJECTIONS.set(0L);
        REFUSED.set(0L);
        CLEARED_BY_RECOVERY.set(0L);
    }
}
