package com.yaseen.lagsentinel;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Session-calibrated sensitivity (1.11.0).
 *
 * <p>The 1.10.x thresholds were fixed numbers chosen for a small heap on a fast machine: a GC storm needed
 * a full second of hitch before it could be named, and the heap warning needed 95% for ten seconds. In a
 * real session that produced 39 collections per minute but only four memory verdicts, because most GC
 * hitches were shorter than the fixed bar, and the short stalls stayed unattributed.</p>
 *
 * <p>This class learns what "normal" means for the running session: the collections per minute are kept in
 * a rolling window, the median is this session's own baseline and the median absolute deviation is its own
 * noise, so the z score means "unusual for this machine and this mod pack" instead of "above 8". While the
 * session is under memory pressure the other thresholds tighten for a bounded time and every change is
 * written once as {@code ADAPTIVE_SENSITIVITY}, so nothing becomes silently stricter.</p>
 *
 * <p>Pure state and strings: it never logs, never schedules and never names a mod.</p>
 */
final class AdaptiveSensitivity {
    /** About fifteen minutes of one-second GC readings. */
    private static final int WINDOW = 900;
    /** A level change is written at most once per this interval. */
    private static final long LEVEL_LINE_INTERVAL_NS = 60_000_000_000L;
    /** A raised level relaxes back only after this much calm, so it cannot flap. */
    private static final long LEVEL_HOLD_NS = 60_000_000_000L;
    /** Below this many readings the baseline is the session's mean, not its median. */
    private static final int MIN_BASELINE = 20;

    private static final Deque<Integer> GC_RATE = new ArrayDeque<>();
    private static double baselinePerMin = -1.0;
    private static double lastZ;
    private static int level;
    private static long levelSinceNs;
    private static long lastLineNs;
    private static long session = -1L;

    private AdaptiveSensitivity() {}

    private static void reset() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        GC_RATE.clear();
        baselinePerMin = -1.0;
        lastZ = 0.0;
        level = 0;
        levelSinceNs = 0L;
        lastLineNs = 0L;
    }

    /** Test hook. */
    static synchronized void resetForTest() {
        session = DiagnosticsLog.sessionId();
        GC_RATE.clear();
        baselinePerMin = -1.0;
        lastZ = 0.0;
        level = 0;
        levelSinceNs = 0L;
        lastLineNs = 0L;
    }

    /** One collections-per-minute reading per second, from the GC sampler. */
    static synchronized void observeGc(int gcPerMinute) {
        reset();
        if (gcPerMinute < 0) return;
        GC_RATE.addLast(gcPerMinute);
        while (GC_RATE.size() > WINDOW) GC_RATE.removeFirst();
        if (GC_RATE.size() < MIN_BASELINE) {
            double sum = 0.0;
            for (int value : GC_RATE) sum += value;
            baselinePerMin = sum / GC_RATE.size();
            lastZ = 0.0;
            return;
        }
        double[] values = new double[GC_RATE.size()];
        int i = 0;
        for (int value : GC_RATE) values[i++] = value;
        baselinePerMin = SignalStats.median(values);
        double spread = SignalStats.mad(values) * 1.4826; // MAD -> standard-deviation equivalent
        double floor = Math.max(1.0, baselinePerMin * 0.5);
        double sigma = Math.max(spread, floor);
        lastZ = (gcPerMinute - baselinePerMin) / sigma;
    }

    /**
     * Recomputes the pressure level from this second's numbers and returns a transition line, or null.
     * Called once per second per side from the heap observer.
     */
    static synchronized String observePressure(String side, double heapPercent) {
        reset();
        long now = System.nanoTime();
        RetentionTrend.Reading leak = RetentionTrend.peek(side);
        double leakConfidence = leak.suspected() ? Math.max(0.55, leak.confidence()) : 0.0;
        int wanted = 0;
        if (lastZ >= 2.0 || heapPercent >= 85.0 || leak.suspected()) wanted = 1;
        if (lastZ >= 3.5 || heapPercent >= 92.0 || leakConfidence >= 0.75) wanted = 2;

        boolean changed = false;
        if (wanted > level) {
            level = wanted;
            levelSinceNs = now;
            changed = true;
        } else if (wanted < level && now - levelSinceNs >= LEVEL_HOLD_NS) {
            level = wanted;
            levelSinceNs = now;
            changed = true;
        }
        if (!changed || (lastLineNs != 0L && now - lastLineNs < LEVEL_LINE_INTERVAL_NS)) return null;
        lastLineNs = now;
        return "ADAPTIVE_SENSITIVITY side=" + side
                + " level=" + level
                + " gc_per_min=" + (GC_RATE.isEmpty() ? 0 : GC_RATE.peekLast())
                + " gc_baseline_per_min=" + SignalStats.num(Math.max(0.0, baselinePerMin), 1)
                + " gc_z=" + SignalStats.num(lastZ, 2)
                + " heap_percent=" + SignalStats.num(heapPercent, 1)
                + " leak_confidence=" + SignalStats.num(leakConfidence, 2)
                + " hitch_bar_factor=" + SignalStats.num(hitchBarFactor(), 2)
                + " note=this_session_baseline_thresholds_tighten_only_while_pressure_lasts";
    }

    /** 0 = normal, 1 = pressure, 2 = heavy pressure. */
    static synchronized int level() {
        reset();
        return level;
    }

    /** Factor applied to memory-related hitch bars: 1.0 normal, 0.75 under pressure, 0.5 under heavy pressure. */
    static synchronized double hitchBarFactor() {
        return level >= 2 ? 0.5 : level == 1 ? 0.75 : 1.0;
    }

    /** How much earlier the heap warning may fire while the session is under pressure. */
    static synchronized int warnPercentRelief() {
        return level >= 2 ? 10 : level == 1 ? 5 : 0;
    }

    /** How much shorter the heap warning's hold time is while the session is under pressure. */
    static synchronized double warnHoldFactor() {
        return level >= 2 ? 0.5 : level == 1 ? 0.75 : 1.0;
    }

    /** Current collections-per-minute z score against this session's own baseline. */
    static synchronized double gcZ() {
        reset();
        return lastZ;
    }

    /** Compact fragment for verdict and warning lines. */
    static synchronized String evidence() {
        return "pressure_level=" + level
                + " gc_baseline_per_min=" + SignalStats.num(Math.max(0.0, baselinePerMin), 1)
                + " gc_z=" + SignalStats.num(lastZ, 2);
    }
}
