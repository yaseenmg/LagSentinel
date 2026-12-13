package com.yaseen.lagsentinel;

import java.util.Arrays;
import java.util.Locale;

/**
 * Dependency-free statistics for the adaptive layer (1.11.0).
 *
 * <p>Every method is pure: no state, no logging, no Minecraft types. The robust estimators (median,
 * median absolute deviation, Theil-Sen slope, Mann-Kendall trend) are used instead of a plain mean and a
 * plain least-squares line because a single GC spike or one loading pause must not decide whether the
 * session has a memory leak.</p>
 */
final class SignalStats {
    private SignalStats() {}

    static double median(double[] values) {
        if (values == null || values.length == 0) return 0.0;
        double[] copy = values.clone();
        Arrays.sort(copy);
        int n = copy.length;
        return (n & 1) == 1 ? copy[n / 2] : (copy[n / 2 - 1] + copy[n / 2]) / 2.0;
    }

    /** Median absolute deviation: a spread that one outlier cannot inflate. */
    static double mad(double[] values) {
        if (values == null || values.length == 0) return 0.0;
        double center = median(values);
        double[] deviations = new double[values.length];
        for (int i = 0; i < values.length; i++) deviations[i] = Math.abs(values[i] - center);
        return median(deviations);
    }

    /** Robust slope of y per x: the median of all pairwise slopes (Theil-Sen). */
    static double theilSen(double[] x, double[] y) {
        int n = Math.min(x == null ? 0 : x.length, y == null ? 0 : y.length);
        if (n < 2) return 0.0;
        double[] slopes = new double[n * (n - 1) / 2];
        int k = 0;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                double dx = x[j] - x[i];
                if (dx == 0.0) continue;
                slopes[k++] = (y[j] - y[i]) / dx;
            }
        }
        if (k == 0) return 0.0;
        return median(Arrays.copyOf(slopes, k));
    }

    /**
     * Mann-Kendall trend statistic, normalised to a z value (positive = rising). Uses the continuity
     * correction and ignores ties; it answers "is this series going one way?", never "how fast?".
     */
    static double mannKendallZ(double[] y) {
        int n = y == null ? 0 : y.length;
        if (n < 4) return 0.0;
        long s = 0L;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                double d = y[j] - y[i];
                if (d > 0.0) s++;
                else if (d < 0.0) s--;
            }
        }
        double variance = n * (n - 1.0) * (2.0 * n + 5.0) / 18.0;
        if (variance <= 0.0) return 0.0;
        double z = s > 0L ? (s - 1.0) / Math.sqrt(variance)
                : s < 0L ? (s + 1.0) / Math.sqrt(variance) : 0.0;
        return z;
    }

    /** Least-squares slope of y on x (used to price the workload, not to smooth the heap). */
    static double olsSlope(double[] x, double[] y) {
        int n = Math.min(x == null ? 0 : x.length, y == null ? 0 : y.length);
        if (n < 3) return 0.0;
        double meanX = mean(x, n);
        double meanY = mean(y, n);
        double covariance = 0.0;
        double varianceX = 0.0;
        for (int i = 0; i < n; i++) {
            double dx = x[i] - meanX;
            covariance += dx * (y[i] - meanY);
            varianceX += dx * dx;
        }
        return varianceX <= 0.0 ? 0.0 : covariance / varianceX;
    }

    static double mean(double[] values, int count) {
        if (values == null || count <= 0) return 0.0;
        int n = Math.min(count, values.length);
        double sum = 0.0;
        for (int i = 0; i < n; i++) sum += values[i];
        return sum / n;
    }

    static double clamp01(double value) {
        if (value < 0.0) return 0.0;
        if (value > 1.0) return 1.0;
        return value;
    }

    /**
     * Two-sided confidence from a z value. {@code tanh(0.851 * |z|)} is a smooth, cheap approximation of the
     * normal two-sided confidence (0.93 at z=2, 0.99 at z=3) that needs no erf table and cannot go negative.
     */
    static double confidenceFromZ(double z) {
        if (Double.isNaN(z) || Double.isInfinite(z)) return 0.0;
        return clamp01(Math.tanh(0.851 * Math.abs(z)));
    }

    /** Fixed-decimal text independent of the machine locale. */
    static String num(double value, int decimals) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return "0";
        return String.format(Locale.ROOT, "%." + Math.max(0, decimals) + "f", value);
    }

    /** Signed fixed-decimal text, so a slope always shows its direction. */
    static String signed(double value, int decimals) {
        String text = num(value, decimals);
        return value > 0.0 && !text.startsWith("-") ? "+" + text : text;
    }
}
