package com.yaseen.lagsentinel;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Bounded, short-window event-context evidence for chunk loads. A mod seen on an event stack is still only a
 * candidate: it is not proof that the mod requested the chunk. Keeping a rolling window avoids session-long
 * counters making an old caller appear current long after the event stopped.
 */
final class ChunkProvenanceTracker {
    static final long WINDOW_NS = 120_000_000_000L;
    private static final int MAX_EVENTS_PER_DIMENSION = 512;
    private static final int MAX_DIMENSIONS = 8;

    private record Event(long atNs, String mod) {}
    private static long session = -1L;
    private static final Map<String, Deque<Event>> byDimension = new HashMap<>();

    private ChunkProvenanceTracker() {}

    static synchronized void record(String dimension, String mod) {
        record(dimension, mod, System.nanoTime());
    }

    static synchronized void record(String dimension, String mod, long nowNs) {
        reset();
        if (mod == null || mod.isBlank() || "none".equals(mod)) return;
        String dim = dimension == null ? "unknown" : dimension;
        Deque<Event> events = byDimension.get(dim);
        if (events == null) {
            if (byDimension.size() >= MAX_DIMENSIONS) return;
            events = new ArrayDeque<>();
            byDimension.put(dim, events);
        }
        events.addLast(new Event(nowNs, DiagnosticsLog.clean(mod)));
        prune(events, nowNs);
    }

    static synchronized String candidates(String dimension) {
        return candidates(dimension, System.nanoTime());
    }

    static synchronized String candidates(String dimension, long nowNs) {
        reset();
        Deque<Event> events = byDimension.get(dimension == null ? "unknown" : dimension);
        if (events == null || events.isEmpty()) return "none";
        prune(events, nowNs);
        if (events.isEmpty()) return "none";
        Map<String, Integer> counts = new HashMap<>();
        for (Event event : events) counts.merge(event.mod(), 1, Integer::sum);
        StringBuilder out = new StringBuilder();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(4).forEach(e -> {
                    if (out.length() > 0) out.append(',');
                    out.append(e.getKey()).append(':').append(e.getValue());
                });
        return out.length() == 0 ? "none" : out.toString();
    }

    private static void prune(Deque<Event> events, long nowNs) {
        long cutoff = nowNs - WINDOW_NS;
        while (!events.isEmpty() && (events.size() > MAX_EVENTS_PER_DIMENSION || events.peekFirst().atNs() < cutoff))
            events.removeFirst();
    }

    static synchronized void resetForTest() {
        session = DiagnosticsLog.sessionId();
        byDimension.clear();
    }

    private static void reset() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        byDimension.clear();
    }
}
