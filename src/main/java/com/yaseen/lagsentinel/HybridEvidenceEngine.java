package com.yaseen.lagsentinel;

import java.util.Locale;

/**
 * Small, deterministic hybrid layer. It combines direct event evidence with temporal and
 * stack-correlation features. It deliberately never turns a sampled stack into confirmation.
 */
final class HybridEvidenceEngine {
    private HybridEvidenceEngine() {}

    static String behaviorOf(String frame) {
        if (frame == null || frame.isBlank()) return "none";
        String s = frame.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        add(out, s, "memory_pressure", "heap", "alloc", "churn", "buffer", "byte[]", "arraylist", "hashmap");
        add(out, s, "allocation_or_compression", "compress", "serialize", "regioncompressor");
        add(out, s, "blocking_or_wait", "sleep", "wait", "join", "park", "lock", "synchronized");
        add(out, s, "file_or_resource_io", "file", "path", "stream", "reader", "writer");
        add(out, s, "entity_work", "entity", "spawn", "gib", "mob");
        add(out, s, "chunk_work", "chunk", "region", "ticket", "distance", "forced");
        add(out, s, "bulk_scan", "scan", "audit", "sorter", "index", "signature");
        add(out, s, "executor_starvation", "executor", "pool", "queue", "lease");
        add(out, s, "log_or_event_storm", "log", "event", "repeat", "storm");
        add(out, s, "render_work", "render", "shader", "texture", "bufferbuilder");
        return out.length() == 0 ? "other" : out.toString();
    }

    static String heapAssessment(long riseBytes, String candidates) {
        if (riseBytes <= 0) return "hybrid_verdict=unknown hybrid_score=0 hybrid_reasons=no_positive_heap_rise";
        if (candidates == null || candidates.isBlank() || "none".equals(candidates))
            return "hybrid_verdict=unknown hybrid_score=0 hybrid_reasons=no_stack_candidate_allocation_profiler_missing";
        int score = 1;
        String reason = "heap_rise_and_recent_stack_presence";
        if (riseBytes >= 1024L * 1048576L) { score++; reason += ",large_rise"; }
        if (topCount(candidates) >= 25) { score++; reason += ",repeated_candidate_frames"; }
        return "hybrid_verdict=" + (score >= 3 ? "probable" : "uncertain")
                + " hybrid_score=" + score + " hybrid_reasons=" + reason
                + " note=not_allocation_proof";
    }

    static String chunkAssessment(String phase, String owners, boolean hasRenderOnly) {
        if (!"steady".equals(phase))
            return "hybrid_verdict=unknown hybrid_score=0 hybrid_reasons=world_generation_or_transition_no_single_request_owner";
        if (owners == null || owners.isBlank())
            return hasRenderOnly
                    ? "hybrid_verdict=unknown hybrid_score=0 hybrid_reasons=render_stack_only_no_request_owner"
                    : "hybrid_verdict=unknown hybrid_score=0 hybrid_reasons=no_chunk_request_owner_traced";
        return "hybrid_verdict=uncertain hybrid_score=1 hybrid_reasons=chunk_frame_correlation_only"
                + " note=direct_chunk_request_hook_missing";
    }

    /**
     * Fused confidence of one verdict (1.11.0). The algorithmic layer contributes the rule that fired, the
     * statistical layer contributes how unusual the session is (retention confidence, GC z against the
     * session's own baseline) and how concentrated the attribution is. Every part is clamped, so a single
     * extreme number can never turn a weak verdict into a strong one; the sum stays a probability-like 0..1
     * that the record prints as {@code hybrid_confidence=}.
     */
    static double fusedConfidence(boolean ruleFired, double leakConfidence, double gcZ, double attributionShare) {
        double rulePart = ruleFired ? 0.45 : 0.10;
        double leakPart = SignalStats.clamp01(leakConfidence) * 0.25;
        double gcPart = SignalStats.clamp01((Math.max(0.0, gcZ) - 1.0) / 3.0) * 0.15; // audit L4: only HIGH GC raises confidence
        double attributionPart = SignalStats.clamp01(attributionShare / 100.0) * 0.15;
        return SignalStats.clamp01(rulePart + leakPart + gcPart + attributionPart);
    }

    private static int topCount(String candidates) {
        int colon = candidates.indexOf(':');
        if (colon < 0) return 0;
        int end = candidates.indexOf(',', colon);
        if (end < 0) end = candidates.length();
        try { return Integer.parseInt(candidates.substring(colon + 1, end)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static void add(StringBuilder out, String text, String label, String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                if (out.length() > 0) out.append(',');
                out.append(label);
                return;
            }
        }
    }
}
