package com.yaseen.lagsentinel;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;

/**
 * Off-heap visibility (1.18.0): the heap watchdogs are blind to direct ByteBuffers and mapped files -
 * a mod can hold gigabytes outside the Java heap while heap_used_mb, heap_percent and the GC look
 * perfectly normal. The 2026-12-09 session proved it: ~3 GiB of direct pressure in the truth ledger
 * while MEMORY_LEAK_EVIDENCE answered heap_growth_mb=5 and declared nothing.
 *
 * <p>This probe reads the JVM's buffer pools through the platform MXBeans on every memory check,
 * feeds the totals into the memory records ({@link #fields()}), and writes RAM_PRESSURE_DIRECT when
 * the direct pool stays above the configured threshold for the configured hold time - the same
 * sustained-pressure shape the heap path uses. The record names the pressure and its growth rate;
 * it never guesses which mod holds the memory (direct buffers are not attributable from the pool).
 */
final class DirectMemoryProbe {
    private static final long MIB = 1_048_576L;
    private static final long WARN_COOLDOWN_NS = 30_000_000_000L;

    private static final class State {
        volatile long highSinceMs;
        volatile long lastWarnMs;
        volatile long lastUsedMb = -1L;
        volatile long lastUsedMs;
    }

    private static final Map<String, State> STATES = new HashMap<>();

    private DirectMemoryProbe() {}

    /** Pool totals for memory records: " direct_used_mb=N direct_buffer_count=N mapped_used_mb=N ..." or empty. */
    static synchronized String fields() {
        long direct = -1, directCount = -1, mapped = -1, mappedCount = -1;
        for (BufferPoolMXBean pool : pools()) {
            try {
                String name = pool.getName();
                if ("direct".equals(name)) { direct = pool.getMemoryUsed(); directCount = pool.getCount(); }
                else if (name.startsWith("mapped")) { mapped = Math.max(mapped, pool.getMemoryUsed()); mappedCount = Math.max(mappedCount, pool.getCount()); }
            } catch (Throwable ignored) { }
        }
        if (direct < 0) return "";
        return " direct_used_mb=" + direct / MIB + " direct_buffer_count=" + directCount
                + (mapped < 0 ? "" : " mapped_used_mb=" + mapped / MIB + " mapped_buffer_count=" + mappedCount);
    }

    /**
     * Called on every memory check for each side. Tracks how long the direct pool has stayed above the
     * threshold and writes RAM_PRESSURE_DIRECT with a 30 s per-side cooldown when the pressure is
     * sustained (one allocation spike never warns).
     */
    static synchronized void observe(String side, long nowMs) {
        long directUsedMb = directUsedMb();
        if (directUsedMb < 0) return;
        State state = STATES.computeIfAbsent(side, k -> new State());

        double growthMbPerMin = 0.0;
        if (state.lastUsedMb >= 0 && state.lastUsedMs > 0 && nowMs > state.lastUsedMs) {
            growthMbPerMin = (directUsedMb - state.lastUsedMb) * 60_000.0 / (nowMs - state.lastUsedMs);
        }
        state.lastUsedMb = directUsedMb;
        state.lastUsedMs = nowMs;

        long thresholdMb = Math.max(32, DiagnosticsConfig.directMemoryWarnMb());
        long holdMs = Math.max(1, DiagnosticsConfig.directMemoryHoldSeconds()) * 1_000L;
        if (directUsedMb >= thresholdMb) {
            if (state.highSinceMs == 0L) state.highSinceMs = nowMs;
        } else {
            state.highSinceMs = 0L;
            return;
        }
        if (nowMs - state.highSinceMs < holdMs) return;
        if (state.lastWarnMs != 0L && nowMs - state.lastWarnMs < WARN_COOLDOWN_NS / 1_000_000L) return;
        state.lastWarnMs = nowMs;
        Runtime runtime = Runtime.getRuntime();
        DiagnosticsLog.log("RAM_PRESSURE_DIRECT side=" + side
                + " direct_used_mb=" + directUsedMb
                + " threshold_mb=" + thresholdMb
                + String.format(Locale.ROOT, " direct_growth_mb_per_min=%.1f", growthMbPerMin)
                + " held_ms=" + (nowMs - state.highSinceMs)
                + " heap_used_mb=" + (runtime.totalMemory() - runtime.freeMemory()) / MIB
                + " heap_max_mb=" + runtime.maxMemory() / MIB
                + fields()
                + " note=off_heap_pressure_the_heap_and_gc_stay_normal_buffers_are_not_attributable_from_the_pool");
    }

    private static long directUsedMb() {
        for (BufferPoolMXBean pool : pools()) {
            if ("direct".equals(pool.getName())) {
                try { return pool.getMemoryUsed() / MIB; } catch (Throwable ignored) { return -1L; }
            }
        }
        return -1L;
    }

    private static List<BufferPoolMXBean> pools() {
        try { return ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class); }
        catch (Throwable t) { return List.of(); }
    }
}
