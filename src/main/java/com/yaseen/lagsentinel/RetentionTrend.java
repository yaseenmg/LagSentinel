package com.yaseen.lagsentinel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Post-GC retention trend: the memory channel that does not need the heap to be full (1.11.0).
 *
 * <p>1.10.x only spoke about a leak when the heap stayed at 90%+ for a minute. That rule can never see a
 * slow leak on a large heap: a session on a 10 GB heap that is losing 30 MB per minute sits at 25% for
 * hours. This class measures the part of the heap that survives garbage collection - the retention floor -
 * and asks two separate questions:</p>
 *
 * <ol>
 * <li><b>Is the floor going up?</b> A robust Theil-Sen slope over the post-GC samples gives MB per minute;
 *     a Mann-Kendall z says whether the rise is monotonic or just noise. Neither is fooled by one spike.</li>
 * <li><b>Did the workload grow by enough to pay for it?</b> The session's own entity and loaded-chunk
 *     counts are recorded with every sample and a least-squares fit prices them in MB per entity. The part
 *     of the slope the workload cannot pay for is the <em>unexplained</em> slope, and only that part can
 *     support a leak suspicion.</li>
 * </ol>
 *
 * <p>The result is self-calibrated per session: the same rule is used for every mod pack, every world and
 * every heap size, and nothing here knows the name of any mod. Wording stays honest - a trend is evidence,
 * not proof of who allocated.</p>
 *
 * <p>Records (bounded, anti-spam per side):</p>
 * <ul>
 * <li>{@code MEMORY_LEAK_TREND} - every two minutes once six post-GC samples exist, even while the verdict
 *     is stable, so the slope is visible instead of being reported only when it fires.</li>
 * <li>{@code MEMORY_LEAK_SUSPECTED detector=retention_trend} - when the unexplained slope, the
 *     monotonicity and the confidence all agree; carries rate, headroom and an ETA to exhaustion.</li>
 * </ul>
 *
 * <p>Never logs itself: returns the lines to {@link MemoryChurnTracker}, which the heap observer drains.
 */
final class RetentionTrend {
    /** At most one retention sample per this interval: a GC storm must not flood the series. */
    static final long MIN_SPACING_NS = 5_000_000_000L;
    /** Up to 960 samples = 80 minutes at one every five seconds, so a very slow leak also accumulates. */
    static final int MAX_POINTS = 960;
    /** Pairwise slopes are quadratic; 48 points (about 1 128 pairs) is plenty and stays cheap. */
    static final int SUBSAMPLE = 48;
    /** Fewer post-GC samples than this cannot support any statement. */
    static final int MIN_POINTS = 6;
    /** Shortest window that may produce a suspicion: shorter spans are still warming up after world load. */
    static final double MIN_WINDOW_MIN = 6.0;
    /** Retained growth (MB) that must have accumulated before a suspicion is allowed at all. */
    static final double MIN_GROWTH_MB = 48.0;
    /** Minimum Mann-Kendall z before a rise counts as monotonic. */
    static final double MONOTONIC_Z = 2.0;
    /** Minimum confidence before a rise counts as a suspicion. */
    static final double MIN_CONFIDENCE = 0.55;
    /** Start a rolling allocator capture before the full leak threshold, after a persistent early rise. */
    private static final int EARLY_CAPTURE_MIN_POINTS = 4;
    private static final double EARLY_CAPTURE_MIN_WINDOW_MIN = 1.5;
    private static final double EARLY_CAPTURE_MIN_SLOPE_MB_PER_MIN = 0.5;
    private static final double EARLY_CAPTURE_MIN_Z = 1.0;
    /** Stop the rolling JFR ring after five minutes with no upward retention evidence. */
    private static final long CAPTURE_IDLE_STOP_NS = 300_000_000_000L;
    /** Interval of the always-on trend line. */
    static final long TREND_INTERVAL_NS = 120_000_000_000L;
    /** Interval of the suspected-leak record. */
    static final long SUSPECT_INTERVAL_NS = 300_000_000_000L;

    /** One post-GC reading: time in minutes from the first sample, retained MB, heap max MB, workload units. */
    private static final class Point {
        final double tMin;
        final double usedMb;
        final double maxMb;
        final double units;

        Point(double tMin, double usedMb, double maxMb, double units) {
            this.tMin = tMin;
            this.usedMb = usedMb;
            this.maxMb = maxMb;
            this.units = units;
        }
    }

    /**
     * A computed trend. {@code verdict} is one of {@code insufficient_data}, {@code warming_up},
     * {@code stable}, {@code slow_growth}, {@code explained_by_workload},
     * {@code unexplained_growth_below_confidence}, {@code leak_suspected}.
     */
    record Reading(int points, double windowMin, double slopeMbPerMin, double explainedMbPerMin,
                   double unexplainedMbPerMin, double retainedMb, double heapMaxMb, double headroomMb,
                   double monotonicZ, double confidence, double unitsPerMin, double growthMb,
                   long etaMin, String verdict) {
        boolean suspected() { return "leak_suspected".equals(verdict); }

        boolean explained() { return "explained_by_workload".equals(verdict); }

        boolean usable() { return points >= MIN_POINTS && windowMin >= MIN_WINDOW_MIN; }

        /** Same numbers, different verdict text (used to hold a suspicion through one calm reading). */
        Reading withVerdict(String newVerdict) {
            return new Reading(points, windowMin, slopeMbPerMin, explainedMbPerMin, unexplainedMbPerMin,
                    retainedMb, heapMaxMb, headroomMb, monotonicZ, confidence, unitsPerMin, growthMb, etaMin, newVerdict);
        }

        /** Compact key=value fragment for other records; empty when there is not enough history yet. */
        String fields() {
            if (!usable()) return "leak_trend_yet=insufficient_data post_gc_points=" + points;
            return "leak_rate_mb_per_min=" + SignalStats.signed(slopeMbPerMin, 2)
                    + " leak_unexplained_mb_per_min=" + SignalStats.signed(unexplainedMbPerMin, 2)
                    + " leak_retained_mb=" + Math.round(retainedMb)
                    + " leak_headroom_mb=" + (headroomMb < 0.0 ? -1L : Math.round(headroomMb))
                    + " leak_confidence=" + SignalStats.num(confidence, 2)
                    + " leak_verdict=" + verdict;
        }
    }

    private static final Reading NO_DATA = new Reading(0, 0.0, 0.0, 0.0, 0.0, 0.0, -1.0, -1.0,
            0.0, 0.0, 0.0, 0.0, -1L, "insufficient_data");

    private static final class Side {
        final Deque<Point> points = new ArrayDeque<>();
        long firstNs;
        long lastSampleNs;
        long lastTrendNs;
        long lastSuspectNs;
        double lastPostGcMb = -1.0;
        double lastPostGcMaxMb = -1.0;
        long lastPostGcNs;
        long lastRiskNs;
        long lastCaptureRequestNs;
        boolean captureRequested;
        String lastVerdict = "insufficient_data";
        String heldVerdict = "";
        int calmStreak;
    }

    private static final Map<String, Side> SIDES = new HashMap<>();
    private static long session = -1L;

    private RetentionTrend() {}

    private static void reset() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        for (String side : SIDES.keySet()) AllocationProfiler.stopRollingAsync(side, "session_reset");
        SIDES.clear();
    }

    /** Test hook. */
    static synchronized void resetForTest() {
        for (String side : SIDES.keySet()) AllocationProfiler.stopRollingAsync(side, "test_reset");
        session = DiagnosticsLog.sessionId();
        SIDES.clear();
    }

    /**
     * One heap reading (once per second per side). A sample is kept only after a garbage collection, because
     * only then does the used heap show what the session actually keeps. Returns zero, one or two lines.
     */
    static synchronized List<String> observe(String side, long usedBytes, long maxBytes, long gcCountDelta, long nowNs) {
        reset();
        List<String> out = new ArrayList<>(2);
        if (!DiagnosticsConfig.memoryTrendTracking()) return out;
        Side s = SIDES.computeIfAbsent(side, k -> new Side());
        if (s.firstNs == 0L) s.firstNs = nowNs;
        double usedMb = usedBytes / 1048576.0;
        double maxMb = maxBytes > 0L ? maxBytes / 1048576.0 : -1.0;

        boolean afterGc = gcCountDelta > 0L;
        boolean spaced = nowNs - s.lastSampleNs >= MIN_SPACING_NS;
        if (afterGc && (s.lastSampleNs == 0L || spaced)) {
            WorkloadCensus.Snapshot workload = WorkloadCensus.snapshot(side);
            double units = workload.entities() + workload.loadedChunks() * 0.125;
            double tMin = (nowNs - s.firstNs) / 60_000_000_000.0;
            s.points.addLast(new Point(tMin, usedMb, maxMb, units));
            s.lastPostGcMb = usedMb;
            s.lastPostGcMaxMb = maxMb;
            s.lastPostGcNs = nowNs;
            s.lastSampleNs = nowNs;
            while (s.points.size() > MAX_POINTS) s.points.removeFirst();
        }

        Reading reading = compute(s);
        Reading reported = holdVerdict(s, reading);
        s.lastVerdict = reported.verdict();

        boolean earlyRisk = hasEarlyPersistentRise(s);
        if (reading.suspected() || earlyRisk) {
            s.lastRiskNs = nowNs;
            if (MemoryChurnTracker.profilingAllowed(side)
                    && (s.lastCaptureRequestNs == 0L || nowNs - s.lastCaptureRequestNs >= 30_000_000_000L)) {
                s.lastCaptureRequestNs = nowNs;
                s.captureRequested = true;
                AllocationProfiler.startRollingAsync(side);
            }
        } else if (s.captureRequested && s.lastRiskNs > 0L
                && nowNs - s.lastRiskNs >= CAPTURE_IDLE_STOP_NS) {
            s.captureRequested = false;
            s.lastCaptureRequestNs = 0L;
            AllocationProfiler.stopRollingAsync(side, "retention_trend_stable_for_5m");
        }

        boolean trendDue = reading.usable()
                && (s.lastTrendNs == 0L || nowNs - s.lastTrendNs >= TREND_INTERVAL_NS);
        if (trendDue) {
            s.lastTrendNs = nowNs;
            out.add(trendLine(side, reported, nowNs));
        }
        boolean suspectDue = reading.suspected()
                && (s.lastSuspectNs == 0L || nowNs - s.lastSuspectNs >= SUSPECT_INTERVAL_NS);
        if (suspectDue) {
            s.lastSuspectNs = nowNs;
            out.add(suspectLine(side, s, reading, nowNs));
            if (DiagnosticsConfig.memoryAllocationProfiling()) {
                AllocationProfiler.snapshotRollingAsync(side,
                        "detector=retention_trend window_min=" + SignalStats.num(reading.windowMin(), 1)
                                + " unexplained_mb_per_min=" + SignalStats.signed(reading.unexplainedMbPerMin(), 2)
                                + " confidence=" + SignalStats.num(reading.confidence(), 2));
            }
            if (DiagnosticsConfig.leakEvidence()) {
                LeakEvidence.startAsync(side, "detector=retention_trend");
            }
        }
        return out;
    }

    /**
     * A suspicion is held through a single calm reading and dropped after two, so a sawtooth that dips for one
     * sample cannot make the verdict flap. The numbers are always the current ones, only the wording is held.
     */
    private static Reading holdVerdict(Side s, Reading reading) {
        if (reading.suspected()) {
            s.heldVerdict = "leak_suspected";
            s.calmStreak = 0;
            return reading;
        }
        if (!"leak_suspected".equals(s.heldVerdict)) return reading;
        s.calmStreak++;
        if (s.calmStreak <= 2) return reading.withVerdict("leak_suspected");
        s.heldVerdict = "";
        s.calmStreak = 0;
        return reading;
    }

    /** The current trend of a side without sampling or logging; never null. */
    static synchronized Reading peek(String side) {
        reset();
        Side s = SIDES.get(side);
        return s == null ? NO_DATA : compute(s);
    }

    /** Compact fragment for the warning and verdict layers; never empty. */
    static String summary(String side) {
        return peek(side).fields();
    }

    // ------------------------------------------------------------------ math

    private static Reading compute(Side s) {
        int n = s.points.size();
        // retained_mb is deliberately the latest accepted post-GC point, never an EWMA of pre- and post-GC reads.
        double retained = s.lastPostGcMb < 0.0 ? 0.0 : s.lastPostGcMb;
        double latestMax = s.lastPostGcMaxMb;
        if (n < MIN_POINTS) {
            return new Reading(n, 0.0, 0.0, 0.0, 0.0, retained, latestMax, -1.0,
                    0.0, 0.0, 0.0, 0.0, -1L, "insufficient_data");
        }
        List<Point> picked = subsample(s.points);
        int m = picked.size();
        double[] x = new double[m];
        double[] y = new double[m];
        double[] max = new double[m];
        double[] units = new double[m];
        for (int i = 0; i < m; i++) {
            Point p = picked.get(i);
            x[i] = p.tMin;
            y[i] = p.usedMb;
            max[i] = p.maxMb;
            units[i] = p.units;
        }
        double windowMin = x[m - 1] - x[0];
        double slope = SignalStats.theilSen(x, y);
        double unitsSlope = SignalStats.theilSen(x, units);
        double mbPerUnit = SignalStats.olsSlope(units, y);
        double explained = mbPerUnit > 0.0 ? mbPerUnit * unitsSlope : 0.0;
        if (explained > slope) explained = slope; // a workload may pay for growth, never for a leak
        if (explained < 0.0) explained = 0.0;
        double unexplained = slope - explained;
        double z = SignalStats.mannKendallZ(y);
        // Use the latest known maximum as well as the trend window median; heap max may change with JVM ergonomics.
        double heapMaxMb = latestMax > 0.0 ? latestMax : SignalStats.median(max);
        double headroom = heapMaxMb > 0.0 ? Math.max(0.0, heapMaxMb - retained) : -1.0;
        double growthMb = slope * windowMin;

        double percentPerMin = heapMaxMb > 0.0 ? slope * 100.0 / heapMaxMb : 0.0;
        double magnitude = SignalStats.clamp01(percentPerMin); // 1% of the heap per minute = full marks
        double monotonic = SignalStats.clamp01((Math.abs(z) - 1.64) / 1.64);
        double persistence = SignalStats.clamp01((m - 4) / 8.0);
        double residual = SignalStats.clamp01(unexplained / Math.max(0.5, slope * 0.5));
        double confidence = 0.30 * magnitude + 0.28 * monotonic + 0.22 * persistence + 0.20 * residual;
        if (slope <= 0.0) confidence = Math.min(confidence, 0.35);

        long etaMin = unexplained > 0.2 && headroom > 0.0
                ? Math.round(headroom * 0.9 / unexplained)
                : -1L;

        double threshold = Math.max(0.5, DiagnosticsConfig.leakMbPerMinute());
        boolean leak = windowMin >= MIN_WINDOW_MIN
                && growthMb >= MIN_GROWTH_MB
                && unexplained >= threshold
                && z >= MONOTONIC_Z
                && confidence >= MIN_CONFIDENCE
                && stillRising(picked);
        String verdict;
        if (windowMin < MIN_WINDOW_MIN) verdict = "warming_up";
        else if (slope <= 0.25) verdict = "stable";
        else if (leak) verdict = "leak_suspected";
        else if (explained >= slope * 0.7) verdict = "explained_by_workload";
        else if (unexplained >= threshold * 0.5) verdict = "unexplained_growth_below_confidence";
        else verdict = "slow_growth";

        return new Reading(m, windowMin, slope, explained, unexplained, retained, heapMaxMb, headroom, z, confidence,
                unitsSlope, growthMb, etaMin, verdict);
    }

    /** Early, deliberately lower-confidence signal used only to start a bounded rolling JFR ring. */
    private static boolean hasEarlyPersistentRise(Side side) {
        if (side.points.size() < EARLY_CAPTURE_MIN_POINTS) return false;
        List<Point> picked = subsample(side.points);
        int n = picked.size();
        double[] x = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            x[i] = picked.get(i).tMin;
            y[i] = picked.get(i).usedMb;
        }
        double window = x[n - 1] - x[0];
        if (window < EARLY_CAPTURE_MIN_WINDOW_MIN || SignalStats.mannKendallZ(y) < EARLY_CAPTURE_MIN_Z)
            return false;
        double slope = SignalStats.theilSen(x, y);
        double[] units = new double[n];
        for (int i = 0; i < n; i++) units[i] = picked.get(i).units;
        double unitsSlope = SignalStats.theilSen(x, units);
        double mbPerUnit = SignalStats.olsSlope(units, y);
        double explained = mbPerUnit > 0.0 ? Math.max(0.0, Math.min(slope, mbPerUnit * unitsSlope)) : 0.0;
        return slope - explained >= EARLY_CAPTURE_MIN_SLOPE_MB_PER_MIN;
    }

    /**
     * True when the second half of the window still climbs at least half as fast as the first half. A one-time
     * warm-up ramp (class loading, texture upload, world-generation caches) flattens and fails this test, while
     * a real retention leak keeps the same slope. Generic by construction: it looks only at the shape.
     */
    private static boolean stillRising(List<Point> points) {
        int n = points.size();
        if (n < 6) return false;
        int mid = n / 2;
        double[] x1 = new double[mid];
        double[] y1 = new double[mid];
        double[] x2 = new double[n - mid];
        double[] y2 = new double[n - mid];
        for (int i = 0; i < mid; i++) {
            x1[i] = points.get(i).tMin;
            y1[i] = points.get(i).usedMb;
        }
        for (int i = mid; i < n; i++) {
            x2[i - mid] = points.get(i).tMin;
            y2[i - mid] = points.get(i).usedMb;
        }
        double first = SignalStats.theilSen(x1, y1);
        double second = SignalStats.theilSen(x2, y2);
        return first > 0.0 ? second >= first * 0.5 : second > 0.25;
    }

    /** Evenly thinned copy of the series, always keeping the first and the last sample. */
    private static List<Point> subsample(Deque<Point> points) {
        List<Point> all = new ArrayList<>(points);
        int n = all.size();
        if (n <= SUBSAMPLE) return all;
        List<Point> picked = new ArrayList<>(SUBSAMPLE);
        int previous = -1;
        for (int k = 0; k < SUBSAMPLE; k++) {
            int index = (int) Math.round(k * (n - 1.0) / (SUBSAMPLE - 1.0));
            if (index == previous) continue;
            picked.add(all.get(index));
            previous = index;
        }
        if (picked.get(picked.size() - 1) != all.get(n - 1)) picked.add(all.get(n - 1));
        return picked;
    }

    // ------------------------------------------------------------------ records

    private static String trendLine(String side, Reading r, long nowNs) {
        return "MEMORY_LEAK_TREND side=" + side
                + " detector=retention_trend"
                + " post_gc_points=" + r.points()
                + " window_min=" + SignalStats.num(r.windowMin(), 1)
                + " growth_mb=" + SignalStats.signed(r.growthMb(), 1)
                + " growth_mb_per_min=" + SignalStats.signed(r.slopeMbPerMin(), 2)
                + " explained_mb_per_min=" + SignalStats.signed(r.explainedMbPerMin(), 2)
                + " unexplained_mb_per_min=" + SignalStats.signed(r.unexplainedMbPerMin(), 2)
                + " retained_mb=" + Math.round(r.retainedMb())
                + " heap_max_mb=" + (r.heapMaxMb() < 0.0 ? -1L : Math.round(r.heapMaxMb()))
                + " headroom_mb=" + (r.headroomMb() < 0.0 ? -1L : Math.round(r.headroomMb()))
                + " monotonic_z=" + SignalStats.num(r.monotonicZ(), 2)
                + " confidence=" + SignalStats.num(r.confidence(), 2)
                + " workload_units_per_min=" + SignalStats.signed(r.unitsPerMin(), 1)
                + " eta_to_exhaustion_min=" + r.etaMin()
                + " verdict=" + r.verdict()
                + " note=post_gc_floor_trend_is_evidence_not_allocation_proof";
    }

    private static String suspectLine(String side, Side s, Reading r, long nowNs) {
        long windowStartNs = s.firstNs;
        WorkloadCensus.Delta workload = WorkloadCensus.deltaSince(side, windowStartNs, nowNs);
        String candidates = StackSampler.recentModCandidates(side, nowNs - 120_000_000_000L, nowNs);
        return "MEMORY_LEAK_SUSPECTED side=" + side
                + " detector=retention_trend"
                + " growth_mb_per_min=" + SignalStats.signed(r.slopeMbPerMin(), 2)
                + " unexplained_mb_per_min=" + SignalStats.signed(r.unexplainedMbPerMin(), 2)
                + " explained_mb_per_min=" + SignalStats.signed(r.explainedMbPerMin(), 2)
                + " retained_mb=" + Math.round(r.retainedMb())
                + " heap_max_mb=" + (r.heapMaxMb() < 0.0 ? -1L : Math.round(r.heapMaxMb()))
                + " headroom_mb=" + (r.headroomMb() < 0.0 ? -1L : Math.round(r.headroomMb()))
                + " window_min=" + SignalStats.num(r.windowMin(), 1)
                + " post_gc_points=" + r.points()
                + " monotonic_z=" + SignalStats.num(r.monotonicZ(), 2)
                + " confidence=" + SignalStats.num(r.confidence(), 2)
                + " eta_to_exhaustion_min=" + r.etaMin()
                + " workload_units_per_min=" + SignalStats.signed(r.unitsPerMin(), 1)
                + " correlated_entity_growth=" + workload.entityGrowth()
                + " correlated_chunk_loads=" + workload.chunkLoads()
                + " stack_candidates=" + DiagnosticsLog.clean(candidates)
                + " verdict=leak_suspected"
                + " reason=post_gc_floor_climbs_after_workload_is_paid_for"
                + " note=trend_not_allocation_proof_start_an_allocation_profile_to_name_the_allocator";
    }
}
