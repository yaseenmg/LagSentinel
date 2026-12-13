package com.yaseen.lagsentinel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Who is raising the heap, and was there a clear reason? (1.10.0 — the full version of the partial
 * retention check that 1.9.0 kept in {@code DiagnosticsLog.checkMemory}.)
 *
 * A plain JVM cannot attribute allocations to mods; this tracker does the honest next-best thing: it
 * watches the heap once per second per side and correlates every significant rise with the workload
 * growth of the same window ({@link WorkloadCensus}: entities and chunk loads) and with the mods seen in
 * recent stack samples ({@link StackSampler#recentModCandidates}).
 *
 * Verdicts, one bounded line each:
 * <ul>
 * <li>{@code MEMORY_CHURN verdict=justified} — the heap rose by 64 MB+ and came back after a GC, and the
 *     same window shows real workload growth (50+ new entities or 50+ chunk loads): the memory had a
 *     clear reason, and the record names the window's stack candidates.</li>
 * <li>{@code MEMORY_CHURN verdict=churn_unexplained} — the same rise-and-release cycle, but the workload
 *     did not grow: something allocates and frees memory with no visible benefit. The stack candidates
 *     are leads, not proof.</li>
 * <li>{@code MEMORY_CHURN verdict=churn_attributed} — (1.10.1) an unexplained churn whose JFR allocation
 *     profile ({@link AllocationProfiler}, recorded while the episode was open) shows ONE mod holding
 *     60%+ of the sampled allocated bytes: the allocator is named with measured megabytes, while the
 *     note stays honest — the sample names the allocator, not its intent.</li>
 * <li>{@code MEMORY_LEAK_SUSPECTED verdict=leak_suspected} — the heap has been pinned at 90%+ for a full
 *     minute without returning after GC; the correlation fields say whether the workload grew to explain
 *     it (many entities) or not (a leak).</li>
 * </ul>
 *
 * Pure Java, one line per closed episode at most, at least 30 s between two lines per side, so a
 * sawtooth heap cannot spam the log. Never logs itself: returns the lines to the caller
 * ({@code DiagnosticsLog.checkMemory}).
 */
final class MemoryChurnTracker {
    /** Heap rise (MB over the settle level) that opens an episode. */
    static final long RISE_MB = 64L;
    /** Workload growth inside the episode window that justifies its memory. */
    static final long CORRELATE_ENTITY_GROWTH = 50;
    static final long CORRELATE_CHUNK_LOADS = 50;
    /** An episode longer than this closes even without GC recovery. */
    static final long EPISODE_TIMEOUT_NS = 180_000_000_000L;
    /** Heap must be pinned this long at or above the leak level before a leak line is written. */
    static final long LEAK_HOLD_NS = 60_000_000_000L;
    /** Heap percent at or above which the leak clock runs. */
    static final double LEAK_HEAP_PERCENT = 90.0;
    /** Minimum interval between two lines of one side (anti-spam). */
    static final long MIN_LINE_INTERVAL_NS = 30_000_000_000L;
    /** GC-freed MB that mark a settle point (the new normal level). */
    private static final long SETTLE_FREE_MB = 16L;

    private static final class SideState {
        final Deque<long[]> window = new ArrayDeque<>(); // {ns, usedMb}
        long settleMb = -1L;
        long prevUsedMb = -1L;
        long[] episode = null; // {startNs, startMb, peakMb}
        boolean episodeProfiled;
        long leakSinceNs;
        boolean leakWarned;
        long lastLineNs;
    }

    private static final Map<String, SideState> SIDES = new HashMap<>();
    /** side -> the last mod named by a measured allocation profile or growth-stack window (audit H1 evidence). */
    private static final Map<String, String> LAST_ALLOC_CANDIDATE = new HashMap<>();
    private static long session = -1L;

    private MemoryChurnTracker() {}

    private static void reset() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        // audit M1: a recording that belonged to the previous session is closed, not leaked. Without this
        // AllocationProfiler kept a RUNNING recording for the side and every later start was refused.
        AllocationProfiler.resetSessionAsync();
        SIDES.clear();
        LAST_ALLOC_CANDIDATE.clear();
    }

    /** Test hook. */
    static synchronized void resetForTest() {
        session = DiagnosticsLog.sessionId();
        AllocationProfiler.resetSessionAsync();
        SIDES.clear();
        LAST_ALLOC_CANDIDATE.clear();
    }

    /** The best in-memory allocation candidate for a side, or "none"; never a log line. */
    static synchronized String allocationCandidate(String side) {
        reset();
        String named = LAST_ALLOC_CANDIDATE.get(side);
        if (named != null) return named;
        String stacks = StackSampler.recentModCandidates(side, System.nanoTime() - 120_000_000_000L, System.nanoTime());
        if (stacks == null || stacks.isEmpty() || "none".equals(stacks)) return "none";
        int colon = stacks.indexOf(':');
        int comma = stacks.indexOf(',');
        int end = comma < 0 ? stacks.length() : comma;
        return colon > 0 && colon < end ? stacks.substring(0, colon) : stacks.substring(0, end);
    }

    /**
     * One heap reading (once per second per side, from checkMemory). Returns zero or one record line.
     * {@code gcCountDelta} is the number of GC collections since the previous reading.
     */
    static synchronized List<String> observe(String side, long usedBytes, long maxBytes, long gcCountDelta, long nowNs) {
        reset();
        SideState s = SIDES.computeIfAbsent(side, k -> new SideState());
        List<String> out = new ArrayList<>(1);
        long usedMb = usedBytes / 1048576L;
        s.window.addLast(new long[] {nowNs, usedMb});
        while (s.window.size() > 150 || (!s.window.isEmpty() && nowNs - s.window.peekFirst()[0] > 180_000_000_000L))
            s.window.removeFirst();

        // settle point: after a GC that freed at least 16 MB while no episode is open, that level is the new normal
        if (gcCountDelta > 0L && s.episode == null && s.prevUsedMb >= 0L && s.prevUsedMb - usedMb >= SETTLE_FREE_MB)
            s.settleMb = usedMb;
        if (s.settleMb < 0L) s.settleMb = usedMb; // the first reading becomes the baseline
        s.prevUsedMb = usedMb;

        // open a rise episode when the heap leaves the settled level; its allocation recording opens with it
        if (s.episode == null && usedMb - s.settleMb >= RISE_MB) {
            s.episode = new long[] {nowNs, s.settleMb, usedMb};
            s.episodeProfiled = profilingAllowed(side);
            if (s.episodeProfiled) AllocationProfiler.start(side);
            // Parallel stack probe: byte[] retention is invisible to class-name attribution
            GrowthStackProbe.begin(side, nowNs);
            GrowthStackProbe.sample(side);
        }
        if (s.episode != null) {
            s.episode[2] = Math.max(s.episode[2], usedMb);
            GrowthStackProbe.sample(side);
        }

        // leak clock: heap pinned near max
        double percent = maxBytes > 0L ? usedBytes * 100.0 / maxBytes : 0.0;
        if (percent >= LEAK_HEAP_PERCENT) {
            if (s.leakSinceNs == 0L) s.leakSinceNs = nowNs;
            if (!s.leakWarned && nowNs - s.leakSinceNs >= LEAK_HOLD_NS && nowNs - s.lastLineNs >= MIN_LINE_INTERVAL_NS) {
                s.leakWarned = true;
                s.lastLineNs = nowNs;
                out.add(leakLine(side, s, usedMb, maxBytes, nowNs));
            }
        } else {
            s.leakSinceNs = 0L;
            s.leakWarned = false;
        }

        // episode close: a GC pulled the heap back towards the episode start (churn), or the episode timed out
        if (s.episode != null) {
            boolean recovered = gcCountDelta > 0L && usedMb <= s.episode[1] + RISE_MB / 2L;
            boolean timedOut = nowNs - s.episode[0] >= EPISODE_TIMEOUT_NS;
            if (recovered || timedOut) {
                long riseMb = s.episode[2] - s.episode[1];
                // the recording always closes with its episode, even when the line itself is anti-spam suppressed,
                // so the next episode never inherits another episode's allocation window. 1.10.2: close it on the
                // profiler thread — dumping up to 32 MB and parsing it here used to stall the game thread
                AllocationProfiler.Profile profile = null;
                if (s.episodeProfiled) {
                    AllocationProfiler.stopAndParseAsync(side, "rise_mb=" + riseMb + " recovered=" + recovered
                            + " window_ms=" + Math.max(0L, (nowNs - s.episode[0]) / 1_000_000L));
                    profile = AllocationProfiler.PENDING;
                } else if (DiagnosticsConfig.memoryAllocationProfiling()) {
                    // the recording was never opened because the episode started in a menu/loading phase
                    profile = AllocationProfiler.SKIPPED_LOADING;
                }
                if (riseMb >= RISE_MB && nowNs - s.lastLineNs >= MIN_LINE_INTERVAL_NS) {
                    s.lastLineNs = nowNs;
                    out.add(churnLine(side, s.episode, riseMb, recovered, nowNs, profile));
                }
                s.episode = null;
                s.settleMb = usedMb;
            }
        }
        // 1.11.0: the retention-trend channel is fed on every reading, not only while a rise episode is open,
        // so a slow leak that never crosses the 64 MB rise bar and never reaches 90% is still measured.
        if (DiagnosticsConfig.memoryTrendTracking()) {
            out.addAll(RetentionTrend.observe(side, usedBytes, maxBytes, gcCountDelta, nowNs));
        }
        return out;
    }

    /**
     * True when an allocation recording may open on this side. Menu and loading phases are excluded: their
     * allocations belong to the resource loader, the profile cannot separate them from a fault, and starting
     * JFR there spends CPU exactly when the game is loading classes and textures (1.11.1).
     */
    static boolean profilingAllowed(String side) {
        if (!DiagnosticsConfig.memoryAllocationProfiling()) return false;
        String phase = "client".equals(side) ? PhaseTracker.client() : PhaseTracker.server();
        return !"menu".equals(phase) && !"world_loading".equals(phase) && !"starting".equals(phase);
    }

    private static String churnLine(String side, long[] episode, long riseMb, boolean recovered, long nowNs,
                                    AllocationProfiler.Profile profile) {
        WorkloadCensus.Delta workload = WorkloadCensus.deltaSince(side, episode[0], nowNs);
        String candidates = StackSampler.recentModCandidates(side, episode[0], nowNs);
        // 1.10.x let any worldgen window excuse a 64 MB rise (50 new entities or 50 chunk loads is normal in
        // a growing world), which is exactly how a real leak hid on top of loading work. Workload growth may
        // explain an episode only while the post-GC retention floor is not itself climbing (1.11.0).
        RetentionTrend.Reading trend = RetentionTrend.peek(side);
        boolean workloadExplains = workload.entityGrowth() >= CORRELATE_ENTITY_GROWTH
                || workload.chunkLoads() >= CORRELATE_CHUNK_LOADS;
        boolean retentionStillRising = "leak_suspected".equals(trend.verdict())
                || "unexplained_growth_below_confidence".equals(trend.verdict())
                || "slow_growth".equals(trend.verdict());
        // A rise that recovered after GC can be workload-related; an unrecovered rise or a separate
        // post-GC retention trend must never be dismissed just because entities/chunks also increased.
        boolean justified = recovered && workloadExplains && trend.usable() && !retentionStillRising;
        boolean usable = profile != null && profile.usable();
        String attributedMod = null;
        String attrSource = "none";
        if (!justified && usable) {
            String mod = profile.topMod();
            if (mod != null && profile.topModShare() >= AllocationProfiler.ATTRIBUTION_SHARE) {
                attributedMod = mod;
                attrSource = "jfr_allocation_sample";
            }
        }
        // Fallback when JFR is empty or arrays dominate: growth-window thread stacks
        if (!justified && attributedMod == null) {
            String stackMod = GrowthStackProbe.dominantAllocator(side);
            if (stackMod != null) {
                attributedMod = stackMod;
                attrSource = "growth_window_thread_stacks";
            }
        }
        if (attributedMod != null) rememberAllocationCandidate(side, attributedMod);
        String verdict = justified ? "justified"
                : attributedMod != null ? "churn_attributed" : "churn_unexplained";
        StringBuilder out = new StringBuilder("MEMORY_CHURN side=").append(side)
                .append(" rise_mb=").append(riseMb)
                .append(" peak_mb=").append(episode[2])
                .append(" window_ms=").append(Math.max(0L, (nowNs - episode[0]) / 1_000_000L))
                .append(" gc_recovered=").append(recovered)
                .append(" correlated_entity_growth=").append(workload.entityGrowth())
                .append(" correlated_chunk_loads=").append(workload.chunkLoads())
                .append(" stack_candidates=").append(DiagnosticsLog.clean(candidates))
                .append(' ').append(GrowthStackProbe.fields(side))
                .append(' ').append(trend.fields())
                .append(" verdict=").append(verdict);
        if (justified) {
            out.append(" reason=workload_growth_matches_heap_rise");
        } else if (attributedMod != null) {
            out.append(AllocationProfiler.profileFields(profile))
                    .append(" reason=one_mod_dominates_sampled_allocations alloc_mod=").append(attributedMod)
                    .append(" alloc_source=").append(attrSource)
                    .append(" note=allocation_or_stack_sample_names_the_allocator_not_its_intent")
                    .append(" retention_owner=unknown");
        } else {
            out.append(AllocationProfiler.profileFields(profile))
                    .append(workloadExplains
                            ? (trend.usable()
                                    ? " reason=workload_growth_present_but_post_gc_retention_climbs"
                                    : " reason=workload_growth_correlated_but_post_gc_trend_not_yet_ready")
                            : " reason=no_matching_workload_growth");
            if (usable) out.append(" note=allocates_then_releases_without_clear_benefit")
                    .append(" note2=allocation_sample_names_the_allocator_not_its_intent");
            else if (profile != null && profile == AllocationProfiler.PENDING)
                out.append(" note=alloc_profile_still_parsing_on_worker")
                        .append(" note2=see_the_following_MEMORY_CHURN_ALLOC_line_for_the_result");
            else out.append(" note=allocates_then_releases_without_clear_benefit");
        }
        GrowthStackProbe.end(side);
        return out.toString();
    }

    /** Test hook: the churn line with an injected allocation profile, bypassing the real JFR recording. */
    static String churnLineForTest(String side, long[] episode, long riseMb, boolean recovered, long nowNs,
                                   AllocationProfiler.Profile profile) {
        return churnLine(side, episode, riseMb, recovered, nowNs, profile);
    }

    private static synchronized void rememberAllocationCandidate(String side, String mod) {
        if (side != null && mod != null && !mod.isBlank() && !"none".equals(mod)) LAST_ALLOC_CANDIDATE.put(side, mod);
    }

    private static String leakLine(String side, SideState s, long usedMb, long maxBytes, long nowNs) {
        long windowStartNs = s.window.isEmpty() ? nowNs - LEAK_HOLD_NS : s.window.peekFirst()[0];
        WorkloadCensus.Delta workload = WorkloadCensus.deltaSince(side, windowStartNs, nowNs);
        String candidates = StackSampler.recentModCandidates(side, nowNs - 60_000_000_000L, nowNs);
        RetentionTrend.Reading trend = RetentionTrend.peek(side);
        boolean workloadExplains = workload.entityGrowth() >= CORRELATE_ENTITY_GROWTH
                || workload.chunkLoads() >= CORRELATE_CHUNK_LOADS;
        boolean explained = workloadExplains && trend.explained();
        double percent = maxBytes > 0L ? usedMb * 100.0 / (maxBytes / 1048576L) : 0.0;
        return "MEMORY_LEAK_SUSPECTED side=" + side
                + " detector=saturation"
                + " heap_percent=" + SignalStats.num(percent, 1)
                + " heap_used_mb=" + usedMb
                + " heap_max_mb=" + maxBytes / 1048576L
                + " held_ms=" + (nowNs - s.leakSinceNs) / 1_000_000L
                + " correlated_entity_growth=" + workload.entityGrowth()
                + " correlated_chunk_loads=" + workload.chunkLoads()
                + " stack_candidates=" + DiagnosticsLog.clean(candidates)
                + ' ' + trend.fields()
                + " workload_growth_present=" + workloadExplains
                + " verdict=" + (explained ? "explained_growth" : "leak_suspected")
                + (explained
                        ? " reason=post_gc_growth_is_statistically_explained_by_workload"
                        : workloadExplains
                        ? " reason=workload_growth_correlated_but_not_enough_to_explain_post_gc_retention"
                        : " reason=heap_not_returning_after_gc_no_matching_workload")
                + " retention_owner=unknown"
                + " retention_note=allocation_candidates_do_not_prove_which_mod_keeps_objects_reachable";
    }
}
