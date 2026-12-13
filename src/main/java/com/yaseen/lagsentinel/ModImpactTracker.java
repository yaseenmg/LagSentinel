package com.yaseen.lagsentinel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded, session-local evidence ledger. It summarizes repeated observations by mod, but never
 * turns stack presence into a causal verdict. Entity namespaces are strong evidence of registration,
 * not proof that the mod spawned every observed entity.
 *
 * Since 1.10.0 the profiles are partitioned per side: the server and the client of a single-player
 * session keep separate counters and emit separate MOD_IMPACT_PROFILE records, so the side= field is
 * accurate and an entity joining both logical worlds is not counted twice into one profile.
 */
final class ModImpactTracker {
    private static final long REPORT_NS = 30_000_000_000L;
    private static long session = -1L;
    /** side -> (mod -> profile); per-side last-report time so both sides emit independently. */
    private static final Map<String, Map<String, Profile>> bySide = new HashMap<>();
    private static final Map<String, Long> lastReportNs = new HashMap<>();

    private ModImpactTracker() {}

    private static Map<String, Profile> profiles(String side) {
        return bySide.computeIfAbsent(side == null ? "unknown" : side, k -> new HashMap<>());
    }

    static synchronized void resetIfNeeded() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        lastReportNs.clear();
        bySide.clear();
    }

    static synchronized void recordHitch(String mod, String frame, long durationMs, String side) {
        resetIfNeeded();
        if (mod == null || mod.isBlank() || "none".equals(mod)) return;
        Profile p = profiles(side).computeIfAbsent(mod, k -> new Profile());
        p.hitches++;
        p.hitchMs += Math.max(0L, durationMs);
        if (frame != null && !frame.isBlank()) {
            if (p.frames.size() < 4) p.frames.add(frame);
            p.behaviors.add(HybridEvidenceEngine.behaviorOf(frame));
        }
    }

    static synchronized void recordEntityGrowth(String side, String dimension, String type, int oldCount, int newCount) {
        resetIfNeeded();
        String mod = namespace(type);
        if (mod == null || "minecraft".equals(mod) || "forge".equals(mod)) return;
        int added = newCount - oldCount;
        if (added <= 0) return;
        Profile p = profiles(side).computeIfAbsent(mod, k -> new Profile());
        p.entityGrowth += added;
        p.entityCurrent += newCount;
        p.entityTypes.merge(type, added, Integer::sum);
    }

    /** Records a mod frame observed while the loader dispatches an entity join event (sampled: 1 in 8 events). */
    static synchronized void recordEntityJoin(String side, String type, String mod, String frame) {
        resetIfNeeded();
        if (mod == null || mod.isBlank() || "none".equals(mod)) return;
        Profile p = profiles(side).computeIfAbsent(mod, k -> new Profile());
        p.spawnEvents++;
        if (type != null && !type.isBlank()) p.spawnTypes.merge(type, 1, Integer::sum);
        if (frame != null && !frame.isBlank() && p.frames.size() < 4) p.frames.add(frame);
    }

    /** Emits at most one bounded profile per 30 seconds per side, outside the warning decision logic. */
    static synchronized void emitPeriodic(String side, long nowNs) {
        resetIfNeeded();
        String key = side == null ? "unknown" : side;
        Long last = lastReportNs.get(key);
        if (last != null && last != 0L && nowNs - last < REPORT_NS) return;
        Map<String, Profile> sideProfiles = profiles(key);
        if (sideProfiles.isEmpty()) return;
        lastReportNs.put(key, nowNs);
        List<Map.Entry<String, Profile>> entries = new ArrayList<>(sideProfiles.entrySet());
        entries.sort(Map.Entry.<String, Profile>comparingByValue(Comparator.comparingLong(Profile::score).reversed())
                .thenComparing(Map.Entry.comparingByKey()));
        int written = 0;
        for (Map.Entry<String, Profile> entry : entries) {
            if (written++ >= 8) break;
            Profile p = entry.getValue();
            String types = p.entityTypes.isEmpty() ? "none" : joinTypes(p.entityTypes);
            String spawnedTypes = p.spawnTypes.isEmpty() ? "none" : joinTypes(p.spawnTypes);
            DiagnosticsLog.log("MOD_IMPACT_PROFILE side=" + key + " mod=" + DiagnosticsLog.clean(entry.getKey())
                    + " hitches=" + p.hitches + " hitch_ms=" + p.hitchMs
                    + " entity_growth=" + p.entityGrowth + " entity_current_sum=" + p.entityCurrent
                    + " entity_types=" + DiagnosticsLog.clean(types)
                    + " spawn_events=" + p.spawnEvents
                    + (p.spawnEvents > 0 ? " join_stack_sampling=every_8th_join_event" : "")
                    + " spawn_types=" + DiagnosticsLog.clean(spawnedTypes)
                    + " behavior_tags=" + DiagnosticsLog.clean(p.behaviors.isEmpty() ? "none" : String.join(",", p.behaviors))
                    + " task_frames=" + DiagnosticsLog.clean(p.frames.isEmpty() ? "none" : String.join(",", p.frames))
                    + " evidence=" + evidence(p)
                    + " attribution_note=stack_presence_is_statistical_entity_namespace_is_registration_not_spawn_proof");
        }
        if (entries.size() > 8)
            DiagnosticsLog.log("MOD_IMPACT_PROFILE_TRUNCATED side=" + key + " mods=" + entries.size() + " written=8");
        sideProfiles.clear();
    }

    static String heapAttributionNote(long nowNs, long riseBytes) {
        String server = StackSampler.recentModCandidates("server", nowNs - 10_000_000_000L, nowNs);
        String client = StackSampler.recentModCandidates("client", nowNs - 10_000_000_000L, nowNs);
        String candidates = "none".equals(server) ? client : ("none".equals(client) ? server : server + ";" + client);
        if ("none".equals(candidates))
            return "memory_mod=unknown memory_verdict=unknown allocation_attribution=unavailable_without_allocation_profiler "
                    + HybridEvidenceEngine.heapAssessment(riseBytes, candidates);
        return "memory_mod_candidates=" + DiagnosticsLog.clean(candidates)
                + " memory_verdict=uncertain allocation_attribution=stack_presence_correlation_only "
                + HybridEvidenceEngine.heapAssessment(riseBytes, candidates);
    }

    private static String evidence(Profile p) {
        if (p.spawnEvents > 0 && p.hitches > 0) return "spawn_call_stack_and_hitch_correlation";
        if (p.spawnEvents > 0) return "spawn_call_stack_evidence";
        if (p.hitches > 0 && p.entityGrowth > 0) return "mixed_stack_correlation_and_entity_namespace";
        if (p.hitches > 0) return "stack_correlation_not_causality";
        return "entity_namespace_registration_evidence";
    }

    private static String joinTypes(Map<String, Integer> types) {
        StringBuilder out = new StringBuilder();
        types.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(4).forEach(e -> {
                    if (out.length() > 0) out.append(',');
                    out.append(e.getKey()).append(':').append(e.getValue());
                });
        return out.toString();
    }

    private static String namespace(String type) {
        if (type == null) return null;
        int colon = type.indexOf(':');
        return colon > 0 ? type.substring(0, colon) : null;
    }

    private static final class Profile {
        long hitches, hitchMs, entityGrowth, entityCurrent, spawnEvents;
        final List<String> frames = new ArrayList<>();
        final java.util.LinkedHashSet<String> behaviors = new java.util.LinkedHashSet<>();
        final Map<String, Integer> entityTypes = new HashMap<>();
        final Map<String, Integer> spawnTypes = new HashMap<>();
        long score() { return hitchMs + entityGrowth * 10L; }
    }
}
