package com.yaseen.lagsentinel;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** Every sound is observed; repeated IDs become counted summaries rather than repetitive position lines. */
final class SoundDeduplicator {
    private static final long WINDOW_NS = 30_000_000_000L;
    private static final int MAX_IDS = 4096;
    private static final Map<String, Count> counts = new HashMap<>();
    private static long session = -1;
    private SoundDeduplicator() {}

    static boolean accept(String id, long now) {
        // Explosion evidence must never be hidden by sound de-duplication.
        // Ordinary loop/step sounds continue to be coalesced below.
        if (isExplosionEvidence(id)) return true;
        java.util.List<String> pending;
        boolean accepted;
        synchronized (counts) {
            long current = DiagnosticsLog.sessionId();
            if (session != current) { counts.clear(); session = current; }
            Count count = counts.get(id);
            if (count != null && now - count.firstNs < WINDOW_NS) {
                count.repeated++; count.lastNs = now;
                return false;
            }
            pending = new java.util.ArrayList<>();
            if (count != null) collect(id, count, pending);
            if (counts.size() >= MAX_IDS) collectExpired(now, true, pending);
            counts.put(id, new Count(now));
            accepted = true;
        }
        pending.forEach(DiagnosticsLog::log);
        return accepted;
    }

    private static boolean isExplosionEvidence(String id) {
        return "minecraft:entity.creeper.primed".equals(id)
                || "minecraft:entity.generic.explode".equals(id)
                || "minecraft:entity.tnt.primed".equals(id);
    }

    static void flush(long now, boolean force) {
        java.util.List<String> pending = new java.util.ArrayList<>();
        synchronized (counts) {
            long current = DiagnosticsLog.sessionId();
            if (session != current) { counts.clear(); session = current; return; }
            collectExpired(now, force, pending);
        }
        pending.forEach(DiagnosticsLog::log);
    }
    private static void collectExpired(long now, boolean force, java.util.List<String> out) {
        Iterator<Map.Entry<String, Count>> it = counts.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (!force && now - entry.getValue().firstNs < WINDOW_NS) continue;
            collect(entry.getKey(), entry.getValue(), out); it.remove();
        }
    }
    private static void collect(String id, Count count, java.util.List<String> out) {
        if (count.repeated > 0)
            out.add("SOUND_PLAY_SUMMARY id=" + id + " suppressed_repeats=" + count.repeated
                    + " window_ms=" + Math.max(0, (count.lastNs - count.firstNs) / 1_000_000)
                    + " note=normal_repetition_not_an_alarm");
    }
    private static final class Count {
        final long firstNs;
        long lastNs, repeated;
        Count(long now) { firstNs = lastNs = now; }
    }
}
