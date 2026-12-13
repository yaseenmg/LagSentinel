package com.yaseen.lagsentinel;

import java.util.concurrent.atomic.LongAdder;

/**
 * Measures this mod's own work, so the log can state its cost instead of leaving an external profiler to find it.
 * Time is accumulated around every event handler / tick handler of the mod (kinds TICK, EVENT, CLIENT) and, separately and
 * inclusive of lock wait, around every {@code DiagnosticsLog.log} call (kind LOG, which is a subset of the others and is
 * never added to the share). Nothing here allocates per call: two nanoTime reads and two LongAdder updates.
 */
final class SelfCost {
    static final int TICK = 0, EVENT = 1, CLIENT = 2, LOG = 3, LOG_WAIT = 4, REPORT_IO = 5, GROWTH_STACK = 6;
    private static final int KINDS = 7;
    private static final String[] NAMES = {"tick", "events", "client", "log", "log_wait", "report_io", "growth_stack"};
    private static final LongAdder[] NS = {new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder()};
    private static final LongAdder[] CALLS = {new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder()};

    private SelfCost() {}

    static long begin() { return System.nanoTime(); }

    static void end(int kind, long startNs) {
        NS[kind].add(System.nanoTime() - startNs);
        CALLS[kind].increment();
    }

    /** A moving baseline: take() returns what was spent since the previous take() of the same window. */
    static final class Window {
        private final long[] lastNs = new long[KINDS];
        private final long[] lastCalls = new long[KINDS];
        private long lastWall = System.nanoTime();
        private long wallNs;
        private final long[] ns = new long[KINDS];
        private final long[] calls = new long[KINDS];

        synchronized String take() {
            long now = System.nanoTime();
            wallNs = Math.max(1L, now - lastWall);
            lastWall = now;
            for (int i = 0; i < KINDS; i++) {
                long n = NS[i].sum(), c = CALLS[i].sum();
                ns[i] = n - lastNs[i]; calls[i] = c - lastCalls[i];
                lastNs[i] = n; lastCalls[i] = c;
            }
            return format();
        }

        long wallMs() { return wallNs / 1_000_000L; }

        /** Share of wall time spent in the mod's tick/event/client handlers (log is already inside them). */
        double sharePercent() { return 100.0 * (ns[TICK] + ns[EVENT] + ns[CLIENT]) / wallNs; }

        private String format() {
            return " diag_tick_ms=" + ms(ns[TICK]) + " diag_events_ms=" + ms(ns[EVENT]) + " diag_client_ms=" + ms(ns[CLIENT])
                    + " diag_log_ms=" + ms(ns[LOG]) + " diag_log_calls=" + calls[LOG] + " diag_event_calls=" + calls[EVENT]
                    + " diag_log_wait_ms=" + ms(ns[LOG_WAIT]) + " diag_report_io_ms=" + ms(ns[REPORT_IO])
                    + " diag_growth_stack_capture_ms=" + ms(ns[GROWTH_STACK])
                    + " diag_measurement=elapsed_inclusive_not_cpu background_metrics_not_added_to_handler_share=true"
                    + " diag_share_pct=" + String.format(java.util.Locale.ROOT, "%.2f", sharePercent());
        }

        private static String ms(long nanos) { return String.format(java.util.Locale.ROOT, "%.1f", nanos / 1_000_000.0); }
    }

    static String names() { return String.join(",", NAMES); }
}
