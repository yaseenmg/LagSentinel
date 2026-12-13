package com.yaseen.lagsentinel;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Hardware versus mod: the verdict layer behind every measured hitch (1.10.0).
 *
 * The question is no longer only "which code was running during the hitch" but "could this machine have
 * handled the scene at all". A weak device shows itself BEFORE the hitch: its steady baseline is already
 * slow (tick average at or above 40 ms, fps average at or below 25), its scene is far above what the
 * player count explains, or its garbage collector eats the CPU. A mod fault shows itself IN the samples:
 * one mod owns the dominant share of the sampled frames.
 *
 * Verdicts, in decision order:
 * <ul>
 * <li>{@code mod_specific} (high) — top_mod with share >= 60% and samples >= 20. A specific mod owned the
 *     hitch, weak or strong device alike; when the scene is heavy the note says the mod drives the heavy
 *     scene, when the baseline is healthy it says the device was NOT the bottleneck.</li>
 * <li>{@code hardware_memory} — a GC storm (8+ collections/min) during a 1 s+ hitch: the machine ran out
 *     of heap; {@link MemoryChurnTracker} judges leak versus small heap separately.</li>
 * <li>{@code mod_suspected} (medium) — attribution present but weaker (share >= 45%, samples >= 10).</li>
 * <li>{@code self_instrumentation} — the dominant sampled frames are this mod's own sampler, with no mod owning
 *     them: the profile is measuring itself, so no external mod is blamed (1.10.2).</li>
 * <li>{@code hardware_capacity} — no dominant code, but the scene is heavy or the baseline is degraded:
 *     the device was at its limit before the hitch started.</li>
 * <li>{@code unattributed} — everything normal and no dominant frame; no claim is made.</li>
 * </ul>
 *
 * Pure Java: the baseline is an EWMA over steady-phase readings fed by the second snapshots, workload
 * numbers come from {@link WorkloadCensus}, GC counts from the JDK beans. Nothing here logs; the callers
 * log the returned strings, so this class never touches DiagnosticsLog (safe under the warning lock).
 */
final class CapacityAssessor {
    /** Scene thresholds above which the device is plausibly just overwhelmed. */
    static final int HEAVY_ENTITIES = 2000;
    static final int HEAVY_LOADED_CHUNKS = 2500;
    /** Collections per minute that count as GC pressure. */
    static final long GC_STORM_PER_MIN = 8;
    /** Steady tick average (server) / fps average (client) that marks the baseline degraded. */
    static final double DEGRADED_TICK_MS = 40.0;
    static final double LOW_FPS = 25.0;
    /** Steady readings needed before the baseline may be called degraded. */
    static final int BASELINE_SAMPLES = 20;

    private static final class Baseline {
        double ewma = -1.0;
        int samples;
        boolean degraded;
    }

    private static final Map<String, Baseline> BASELINES = new HashMap<>();
    /** {ns, cumulativeGcCount, cumulativeOldGenGcCount} once per second; the rate is computed from the span. */
    private static final Deque<long[]> GC_WINDOW = new ArrayDeque<>();
    private static final long GC_WINDOW_SPAN_NS = 60_000_000_000L;
    /** A gap longer than this means nobody was sampling (menu, paused game): the old window is discarded. */
    private static final long GC_SAMPLE_GAP_NS = 5_000_000_000L;
    private static long lastGcCount = -1L;
    private static long lastGcSampleNs;
    /** Last computed collections-per-minute, refreshed once per second by {@link #sampleGc()}. */
    private static int lastGcPerMinute;
    /** Collections per minute of OLD-generation collectors in the same window (audit H1). */
    private static int lastOldGcPerMinute;
    /** Heap occupancy at or above this is real exhaustion evidence, not mere GC churn. */
    static final double HEAP_EXHAUSTION_PERCENT = 85.0;

    private CapacityAssessor() {}

    /** Test hook: clears baselines and the GC window. */
    static synchronized void resetForTest() {
        BASELINES.clear();
        GC_WINDOW.clear();
        lastGcCount = -1L;
        lastGcSampleNs = 0L;
        lastGcPerMinute = 0;
        lastOldGcPerMinute = 0;
    }

    /** Once per second from the server second snapshot: feeds the tick baseline. */
    static synchronized void observeTick(String side, long tickMs, String phase) {
        observe(side, tickMs, -1.0, phase);
    }

    /** Once per second from the client second snapshot: feeds the fps baseline. */
    static synchronized void observeFrame(String side, double fps, String phase) {
        observe(side, -1.0, fps, phase);
    }

    /** Above this many chunk loads per minute the scene is streaming, not steady: the reading is not a baseline. */
    private static final long STREAMING_LOADS_PER_MINUTE = 120L;
    /** Why the last reading was or was not used, for the HITCH_VERDICT line. */
    private static volatile String lastScene = "unknown";

    private static void observe(String side, double tickMs, double fps, String phase) {
        // the GC rate is sampled once per second no matter which side reports, so a hitch verdict always has a
        // real per-minute number: 1.10.1 only ever read this inside assess(), and never stored lastGcCount, so
        // gc_per_min was 0 in every line of the session log and hardware_memory could never fire (1.10.2)
        sampleGc();
        if (!"steady".equals(phase)) return;
        double value = tickMs >= 0.0 ? tickMs : fps;
        if (value < 0.0) return;
        // 1.19.1: a "steady" phase label only says the game left its loading screen. A world that is still
        // streaming thousands of chunks ticks at 300-500 ms and used to poison the EWMA until the device was
        // labelled hardware_capacity with confidence=high. The baseline is only fed by calm scenes.
        long loads = ChunkLifecycleTracker.loadsInLastMinute(System.nanoTime());
        if (loads >= STREAMING_LOADS_PER_MINUTE) {
            lastScene = "streaming_skipped loads_60s=" + loads;
            return;
        }
        lastScene = "calm loads_60s=" + loads;
        Baseline baseline = BASELINES.computeIfAbsent(side, k -> new Baseline());
        baseline.ewma = baseline.ewma < 0.0 ? value : baseline.ewma * 0.9 + value * 0.1;
        if (baseline.samples < 100_000) baseline.samples++;
        baseline.degraded = baseline.samples >= BASELINE_SAMPLES
                && (tickMs >= 0.0 ? baseline.ewma >= DEGRADED_TICK_MS : baseline.ewma <= LOW_FPS);
    }

    /**
     * Short capacity field for the warning detail lines; null when the assessment is switched off.
     * Safe to call while the warning lock is held: reads only its own state, logs nothing.
     */
    static String hitchVerdict(String side, long durationMs, String topMod, String attribution, String phase) {
        if (!DiagnosticsConfig.capacityAssessment()) return null;
        Verdict verdict = assess(side, durationMs, topMod, attribution);
        StringBuilder out = new StringBuilder(96);
        out.append("capacity_verdict=").append(verdict.code).append(" capacity_confidence=").append(verdict.confidence);
        if (!verdict.reasons.isEmpty()) out.append(" capacity_reasons=").append(verdict.reasons);
        return out.toString();
    }

    /**
     * The full HITCH_VERDICT record for the log, written right after the HITCH_ATTRIBUTION line of the same
     * hitch; null when the assessment is switched off. The caller logs it.
     */
    static String fullVerdictLine(String side, long durationMs, String attribution, String phase) {
        if (!DiagnosticsConfig.capacityAssessment()) return null;
        String topMod = kv(attribution, "top_mod");
        Verdict verdict = assess(side, durationMs, topMod == null ? "none" : topMod, attribution);
        WorkloadCensus.Snapshot workload = WorkloadCensus.snapshot(side);
        Baseline baseline = BASELINES.get(side);
        String baselineText = baseline == null || baseline.ewma < 0.0
                ? "unknown"
                : String.format(Locale.ROOT, "%.1f", baseline.ewma);
        java.lang.management.MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long heapMax = heap.getMax();
        double heapPercent = heapMax > 0L ? heap.getUsed() * 100.0 / heapMax : -1.0;
        String allocMod = MemoryChurnTracker.allocationCandidate(side);
        RetentionTrend.Reading retention = RetentionTrend.peek(side);
        String memoryCandidate = retention.suspected() ? "retention_trend"
                : (allocMod == null || "none".equals(allocMod) ? "none" : allocMod);
        return "HITCH_VERDICT side=" + side + " duration_ms=" + durationMs + " phase=" + phase
                + " verdict=" + verdict.code + " confidence=" + verdict.confidence
                + " baseline_" + ("server".equals(side) ? "tick_ms=" : "fps=") + baselineText
                + " baseline_degraded=" + (baseline != null && baseline.degraded)
                + " baseline_scene=" + lastScene
                + " entities=" + workload.entities() + " loaded_chunks=" + workload.loadedChunks()
                + " chunk_loads_60s=" + workload.chunkLoads60s() + " gc_per_min=" + verdict.gcPerMin
                // audit H1: without these, a hardware_memory verdict could not be checked against the heap
                + " old_gc_per_min=" + lastOldGcPerMinute
                + " heap_used_mb=" + heap.getUsed() / 1048576L
                + " heap_max_mb=" + (heapMax < 0L ? -1L : heapMax / 1048576L)
                + " heap_percent=" + (heapPercent < 0.0 ? "unknown" : String.format(Locale.ROOT, "%.1f", heapPercent))
                + " alloc_mod=" + (allocMod == null ? "none" : allocMod)
                + " memory_candidate=" + memoryCandidate
                + " top_mod=" + (topMod == null ? "none" : topMod)
                + " top_mod_share=" + (kv(attribution, "top_mod_share") == null ? "unknown" : kv(attribution, "top_mod_share"))
                + " self_top_share=" + (kv(attribution, "self_top_share") == null ? "unknown" : kv(attribution, "self_top_share"))
                + (verdict.reasons.isEmpty() ? "" : " reasons=" + verdict.reasons)
                + ' ' + RetentionTrend.summary(side)
                + ' ' + AdaptiveSensitivity.evidence()
                + " hybrid_confidence=" + SignalStats.num(HybridEvidenceEngine.fusedConfidence(
                        !"unattributed".equals(verdict.code), retention.confidence(),
                        AdaptiveSensitivity.gcZ(), parseDouble(stripPercent(kv(attribution, "top_mod_share")), 0.0)), 2)
                + " note=statistical_verdict_scene_size_plus_attribution_not_proof";
    }

    private static synchronized Verdict assess(String side, long durationMs, String topMod, String attribution) {
        int gcPerMin = gcPerMinute();
        int oldGcPerMin = oldGcPerMinute();
        WorkloadCensus.Snapshot workload = WorkloadCensus.snapshot(side);
        Baseline baseline = BASELINES.get(side);
        boolean heavyScene = workload.entities() >= HEAVY_ENTITIES || workload.loadedChunks() >= HEAVY_LOADED_CHUNKS;
        boolean gcStorm = gcPerMin >= GC_STORM_PER_MIN;
        boolean degraded = baseline != null && baseline.degraded;
        int share = parseInt(stripPercent(kv(attribution, "top_mod_share")), 0);
        long samples = parseLong(kv(attribution, "samples"), 0L);
        boolean knownMod = topMod != null && !"none".equals(topMod);
        int selfShare = parseInt(stripPercent(kv(attribution, "self_top_share")), 0);
        List<String> reasons = new ArrayList<>(2);
        // audit H1: a hardware_memory verdict must be backed by the heap it claims ran out, not by the GC
        // count alone (a young-gen storm on a healthy 10 GB heap crossed the old fixed bar).
        java.lang.management.MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long heapMax = heap.getMax();
        double heapPercent = heapMax > 0L ? heap.getUsed() * 100.0 / heapMax : -1.0;
        RetentionTrend.Reading leak = RetentionTrend.peek(side);
        boolean retentionClimbing = leak.suspected()
                || ("unexplained_growth_below_confidence".equals(leak.verdict()) && leak.unexplainedMbPerMin() > 0.2);
        boolean heapExhausted = heapPercent >= HEAP_EXHAUSTION_PERCENT || retentionClimbing;
        // 0. the dominant frames belong to this mod's own sampler: say so instead of blaming a neighbour or
        //    leaving the hitch unattributed. 1.10.1 dropped the lagsentinel frames from the mod tally and then
        //    reported top_mod=none (or the next mod at 20%) on hitches that were 5/5 self frames (1.10.2)
        if (!knownMod && selfShare >= 50) {
            reasons.add("own_instrumentation_dominant");
            if (heavyScene) reasons.add("heavy_scene");
            if (gcStorm) reasons.add("gc_storm_observed");
            if (retentionClimbing) reasons.add("post_gc_retention_floor_climbing");
            return new Verdict("self_instrumentation", gcStorm ? "high" : "medium", join(reasons), gcPerMin);
        }
        // 1. one mod owned the samples: it is the cause, weak or strong device alike
        if (knownMod && share >= 60 && samples >= 20) {
            if (heavyScene) reasons.add("heavy_scene_driven_by_attributed_mod");
            if (degraded) reasons.add("baseline_degraded_but_attribution_dominant");
            else if (!heavyScene) reasons.add("baseline_healthy_scene_normal_device_not_the_bottleneck");
            return new Verdict("mod_specific", "high", join(reasons), gcPerMin);
        }
        // 1a2. menu and world-loading frames are loading work, not capacity: 1.11.0 made the first title
        //      frame after the welcome notice report hardware_memory because the collector was busy loading
        //      resources. A mod that truly owned the samples is still named above; everything weaker is
        //      honestly labelled loading instead of memory (1.11.2).
        String clientPhase = PhaseTracker.client();
        if ("client".equals(side) && ("menu".equals(clientPhase) || "world_loading".equals(clientPhase))) {
            if (heavyScene) reasons.add("heavy_scene");
            reasons.add("loading_phase_work_not_capacity");
            return new Verdict("loading", "low", join(reasons), gcPerMin);
        }
        // 1b. the heap is losing memory while the collector works around it: the retention trend and the GC
        //     rate are two independent channels, and when both move the hitch is a memory event, not a weak
        //     device and not an unattributed scene (1.11.0)
        long memoryBarMs = (long) (400L * AdaptiveSensitivity.hitchBarFactor());
        if (leak.suspected() && durationMs >= memoryBarMs) {
            reasons.add("post_gc_retention_climbing");
            reasons.add("gc_rate_" + gcPerMin + "_per_min");
            if (leak.confidence() >= 0.7) reasons.add("leak_confidence_high");
            if (heavyScene) reasons.add("heavy_scene");
            return new Verdict("memory_pressure_leak", leak.confidence() >= 0.7 ? "high" : "medium", join(reasons), gcPerMin);
        }
        // 2. the machine ran out of heap (MemoryChurnTracker judges leak versus small heap separately). The
        //    1 s bar is lowered while this session is under pressure, because that is exactly when the
        //    collector-driven hitches are too short to be named under a fixed bar (1.11.0)
        long gcBarMs = (long) (1000L * AdaptiveSensitivity.hitchBarFactor());
        if (gcStorm && durationMs >= gcBarMs) {
            if (heapExhausted) {
                reasons.add("heap_exhausted_gc_storm");
                if (heapPercent >= HEAP_EXHAUSTION_PERCENT)
                    reasons.add("heap_percent_at_or_above_" + (int) HEAP_EXHAUSTION_PERCENT);
                else reasons.add("post_gc_retention_floor_climbing");
                if (oldGcPerMin >= Math.max(1, GC_STORM_PER_MIN / 2)) reasons.add("old_gen_collections_present");
                else if (oldGcPerMin == 0) reasons.add("young_gc_churn_no_old_gen_collections");
                if (gcBarMs < 1000L) reasons.add("adaptive_bar_lowered_for_this_session");
                if (degraded) reasons.add("baseline_degraded");
                if (heavyScene) reasons.add("heavy_scene");
                return new Verdict("hardware_memory", degraded ? "high" : "medium", join(reasons), gcPerMin);
            }
            // A GC storm with a healthy heap is allocation churn, not weak hardware: keep the measured fact
            // and let attribution/capacity decide below (audit H1).
            reasons.add("gc_churn_without_heap_exhaustion");
            if (oldGcPerMin > 0) reasons.add("old_gen_collections_present");
        }
        // 2b. the collector is unusually busy for this session (learned baseline, not a fixed number) and it
        //     was running during the hitch: name the pressure honestly at low confidence instead of leaving
        //     a real memory hitch in the unattributed bucket (1.11.0)
        if (AdaptiveSensitivity.level() >= 1 && gcPerMin >= 4 && durationMs >= gcBarMs) {
            boolean byGc = AdaptiveSensitivity.gcZ() >= 2.0;
            boolean byHeap = heapPercent >= HEAP_EXHAUSTION_PERCENT;
            boolean byLeak = leak.suspected();
            if (byGc) reasons.add("gc_above_this_session_baseline");
            if (byHeap) reasons.add("heap_percent_above_85");
            if (byLeak) reasons.add("retention_trend_suspected");
            if (!byGc && !byHeap && !byLeak) reasons.add("adaptive_pressure_level_raised");
            reasons.add("gc_active_during_hitch");
            if (heavyScene) reasons.add("heavy_scene");
            return new Verdict("memory_pressure", "low", join(reasons), gcPerMin);
        }
        // 3. attribution present but weaker
        if (knownMod && share >= 45 && samples >= 10) {
            if (heavyScene) reasons.add("heavy_scene_weakens_attribution");
            if (degraded) reasons.add("baseline_degraded");
            return new Verdict("mod_suspected", "medium", join(reasons), gcPerMin);
        }
        // 4. no dominant code: judge by capacity signals
        if (heavyScene) reasons.add("scene_above_capacity_thresholds");
        if (degraded) reasons.add("baseline_degraded_" + ("server".equals(side) ? "tick_ms" : "fps"));
        if (heavyScene || degraded) {
            return new Verdict("hardware_capacity", degraded ? "high" : "medium", join(reasons), gcPerMin);
        }
        // 5. nothing unusual: no claim
        if (!knownMod) reasons.add("scene_normal_no_dominant_frame");
        return new Verdict("unattributed", "low", join(reasons), gcPerMin);
    }

    /** Collections per minute over the last minute of observations (0 while the window is still too short). */
    private static int gcPerMinute() { return lastGcPerMinute; }

    /** Old-generation collections per minute in the same window (audit H1: young churn is not heap pressure). */
    private static int oldGcPerMinute() { return lastOldGcPerMinute; }

    /**
     * One GC reading per second, kept in a 60 s window. The rate is derived from the real elapsed span, so a
     * window that is only 12 s old is scaled to a minute instead of being reported as a full minute of counts.
     */
    private static void sampleGc() {
        long now = System.nanoTime();
        if (lastGcSampleNs != 0L && now - lastGcSampleNs < 900_000_000L) return; // already sampled this second
        long count = totalGcCount();
        long oldCount = oldGenGcCount();
        if (lastGcSampleNs != 0L && now - lastGcSampleNs > GC_SAMPLE_GAP_NS) GC_WINDOW.clear();
        lastGcCount = count;
        lastGcSampleNs = now;
        GC_WINDOW.addLast(new long[] {now, count, oldCount});
        while (GC_WINDOW.size() > 1 && now - GC_WINDOW.peekFirst()[0] > GC_WINDOW_SPAN_NS) GC_WINDOW.removeFirst();
        long[] oldest = GC_WINDOW.peekFirst();
        if (oldest == null) { lastGcPerMinute = 0; lastOldGcPerMinute = 0; return; }
        long spanNs = now - oldest[0];
        long delta = count - oldest[1];
        long oldDelta = Math.max(0L, oldCount - oldest[2]);
        if (spanNs < 5_000_000_000L || delta <= 0L) { lastGcPerMinute = 0; lastOldGcPerMinute = 0; return; }
        double perMinute = 60.0 * 1_000_000_000.0 / spanNs;
        lastGcPerMinute = (int) Math.min(100_000L, Math.round(delta * perMinute));
        lastOldGcPerMinute = (int) Math.min(100_000L, Math.round(oldDelta * perMinute));
        // the adaptive layer learns what a normal GC rate is for THIS session, so "8 per minute" stops
        // being the only bar a memory hitch has to clear (1.11.0)
        AdaptiveSensitivity.observeGc(lastGcPerMinute);
    }

    private static long totalGcCount() {
        long count = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc.getCollectionCount() > 0) count += gc.getCollectionCount();
        }
        return count;
    }

    /**
     * Old-generation collections only. Collector names are the JVM's own ("G1 Young Generation" /
     * "G1 Old Generation", "PS Scavenge" / "PS MarkSweep", "Copy" / "MarkSweepCompact", ZGC, Shenandoah...),
     * so a young-only storm can be told apart from real old-gen pressure.
     */
    private static long oldGenGcCount() {
        long count = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            String name = gc.getName() == null ? "" : gc.getName().toLowerCase(Locale.ROOT);
            boolean young = name.contains("young") || name.contains("scavenge") || name.contains("parnew") || name.contains("copy");
            boolean old = name.contains("old") || name.contains("mark") || name.contains("mixed")
                    || name.contains("concurrent") || name.contains("cms") || name.contains("zgc") || name.contains("shenandoah")
                    || name.contains("serial");
            if (old && !young && gc.getCollectionCount() > 0) count += gc.getCollectionCount();
        }
        return count;
    }

    private static final class Verdict {
        final String code, confidence, reasons;
        final int gcPerMin;
        Verdict(String code, String confidence, String reasons, int gcPerMin) {
            this.code = code; this.confidence = confidence; this.reasons = reasons; this.gcPerMin = gcPerMin;
        }
    }

    private static String join(List<String> reasons) {
        return reasons.isEmpty() ? "none" : String.join(",", reasons);
    }

    // ------------------------------------------------------------------ key=value helpers (same semantics as WarningSystem.kvValue)

    private static String kv(String text, String key) {
        if (text == null) return null;
        String token = key + '=';
        int start;
        if (text.startsWith(token)) start = token.length();
        else {
            int i = text.indexOf(' ' + token);
            if (i < 0) return null;
            start = i + token.length() + 1;
        }
        int end = text.indexOf(' ', start);
        return end < 0 ? text.substring(start) : text.substring(start, end);
    }

    private static long parseLong(String s, long fallback) {
        try { return s == null ? fallback : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static int parseInt(String s, int fallback) {
        try { return s == null ? fallback : Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static double parseDouble(String s, double fallback) {
        try { return s == null ? fallback : Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static String stripPercent(String s) { return s == null ? null : s.replace("%", ""); }
}
