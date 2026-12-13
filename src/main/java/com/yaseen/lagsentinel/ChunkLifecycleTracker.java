package com.yaseen.lagsentinel;

import java.util.PriorityQueue;
import java.util.HashMap;
import java.util.Map;

/**
 * Bounded chunk load/unload lifecycle evidence. It stores coordinates and timestamps only (never Chunk objects),
 * so the diagnostic tracker cannot keep chunks alive. Residence time is the observed interval between the loader's
 * Load and Unload events; it is not an owner attribution and can be incomplete when the tracker starts late or
 * reaches its configured active-chunk cap.
 */
final class ChunkLifecycleTracker {
    static final long EVENT_WINDOW_NS = 60_000_000_000L;
    static final int MAX_ACTIVE_CHUNKS_PER_DIMENSION = 16_384;
    static final int MAX_EVENTS_PER_DIMENSION = 4_096;
    static final int MAX_DIMENSIONS = 8;

    private record Event(long atNs, boolean load, long residenceNs,
                         boolean unmatchedUnload, boolean duplicateLoad) {}
    private static final class DimensionState {
        final Map<Long, Long> activeSince = new HashMap<>();
        // Timestamp heap keeps eviction O(log n) even when event callbacks arrive out of order.
        final PriorityQueue<Event> events = new PriorityQueue<>(java.util.Comparator.comparingLong(Event::atNs));
        boolean trackingTruncated;
        boolean eventCapHit;
        long lastEventCapHitNs;
    }

    private static final Map<String, DimensionState> DIMENSIONS = new HashMap<>();
    private static long session = -1L;

    private ChunkLifecycleTracker() {}

    static synchronized void onLoad(String dimension, int x, int z) {
        onLoad(dimension, x, z, System.nanoTime());
    }

    static synchronized void onLoad(String dimension, int x, int z, long nowNs) {
        reset();
        DimensionState state = dimension(dimension);
        if (state == null) return;
        long key = chunkKey(x, z);
        if (state.activeSince.containsKey(key)) {
            addEvent(state, new Event(nowNs, true, 0L, false, true));
            return;
        }
        if (state.activeSince.size() >= MAX_ACTIVE_CHUNKS_PER_DIMENSION) {
            state.trackingTruncated = true;
        } else {
            state.activeSince.put(key, nowNs);
        }
        addEvent(state, new Event(nowNs, true, 0L, false, false));
    }

    static synchronized void onUnload(String dimension, int x, int z) {
        onUnload(dimension, x, z, System.nanoTime());
    }

    static synchronized void onUnload(String dimension, int x, int z, long nowNs) {
        reset();
        DimensionState state = dimension(dimension);
        if (state == null) return;
        Long start = state.activeSince.remove(chunkKey(x, z));
        if (start == null) {
            addEvent(state, new Event(nowNs, false, 0L, true, false));
        } else {
            addEvent(state, new Event(nowNs, false, Math.max(0L, nowNs - start), false, false));
        }
    }

    static synchronized String summary(String dimension, long nowNs) {
        reset();
        DimensionState state = DIMENSIONS.get(dimension == null ? "unknown" : dimension);
        if (state == null) return "active_tracked=0 loads_60s=0 unloads_60s=0 residence_samples=0";
        prune(state, nowNs);
        long loads = 0L;
        long unloads = 0L;
        long residenceSamples = 0L;
        long totalResidenceNs = 0L;
        long maxResidenceNs = 0L;
        long oldestActiveNs = 0L;
        long unmatchedUnloads = 0L;
        long duplicateLoads = 0L;
        for (Event event : state.events) {
            if (event.load()) loads++;
            else {
                unloads++;
                if (event.unmatchedUnload()) unmatchedUnloads++;
                if (event.residenceNs() > 0L) {
                    residenceSamples++;
                    totalResidenceNs = safeAdd(totalResidenceNs, event.residenceNs());
                    maxResidenceNs = Math.max(maxResidenceNs, event.residenceNs());
                }
            }
            if (event.duplicateLoad()) duplicateLoads++;
        }
        for (long started : state.activeSince.values()) {
            long age = Math.max(0L, nowNs - started);
            oldestActiveNs = Math.max(oldestActiveNs, age);
        }
        long averageResidenceNs = residenceSamples == 0L ? 0L : totalResidenceNs / residenceSamples;
        return "active_tracked=" + state.activeSince.size()
                + " oldest_active_s=" + oldestActiveNs / 1_000_000_000L
                + " loads_60s=" + loads
                + " unloads_60s=" + unloads
                + " residence_samples=" + residenceSamples
                + " avg_residence_s=" + averageResidenceNs / 1_000_000_000L
                + " max_residence_s=" + maxResidenceNs / 1_000_000_000L
                + " unmatched_unloads_60s=" + unmatchedUnloads
                + " duplicate_loads_60s=" + duplicateLoads
                + " tracking_truncated=" + state.trackingTruncated
                + " events_truncated_60s=" + (state.eventCapHit
                        && nowNs >= state.lastEventCapHitNs
                        && nowNs - state.lastEventCapHitNs <= EVENT_WINDOW_NS);
    }

    /**
     * Chunk loads in the last minute across every dimension (1.19.1). A calm-scene reading for the capacity
     * baseline: while the world streams, the tick average is generation work, not the device's steady state.
     * Audit L12: iterate in place - copies of every dimension's event queue per second were pure churn.
     */
    static synchronized long loadsInLastMinute(long nowNs) {
        reset();
        long total = 0L;
        for (DimensionState state : DIMENSIONS.values()) {
            prune(state, nowNs);
            for (Event event : state.events) {
                if (event.load()) total++;
            }
        }
        return total;
    }

    private static DimensionState dimension(String dimension) {
        String key = dimension == null ? "unknown" : dimension;
        DimensionState state = DIMENSIONS.get(key);
        if (state != null) return state;
        if (DIMENSIONS.size() >= MAX_DIMENSIONS) return null;
        state = new DimensionState();
        DIMENSIONS.put(key, state);
        return state;
    }

    private static void addEvent(DimensionState state, Event event) {
        state.events.add(event);
        while (state.events.size() > MAX_EVENTS_PER_DIMENSION) {
            state.events.poll();
            state.eventCapHit = true;
            state.lastEventCapHitNs = Math.max(state.lastEventCapHitNs, event.atNs());
        }
    }

    private static void prune(DimensionState state, long nowNs) {
        long cutoff = nowNs - EVENT_WINDOW_NS;
        // Event callbacks can originate on different chunk worker threads, so timestamps may enter this
        // deque out of order. Remove by timestamp rather than assuming FIFO time ordering.
        state.events.removeIf(event -> event.atNs() < cutoff || event.atNs() > nowNs);
    }

    private static long chunkKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private static long safeAdd(long left, long right) {
        if (right <= 0L) return left;
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    static synchronized void resetForTest() {
        session = DiagnosticsLog.sessionId();
        DIMENSIONS.clear();
    }

    private static void reset() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        DIMENSIONS.clear();
    }
}
