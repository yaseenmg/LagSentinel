package com.yaseen.lagsentinel;

/**
 * The machine profile, captured once per session start (1.10.0). Cores and heap size say what the device
 * CAN do; they are capacity context for the hitch verdicts ({@link CapacityAssessor}), never a benchmark
 * of the running game. Pure Java, no Minecraft dependency, one line, no per-tick cost.
 */
final class HostProfile {
    private HostProfile() {}

    /** Returns the HOST_PROFILE record line; logged once at session start. */
    static String capture() {
        Runtime runtime = Runtime.getRuntime();
        int cores = runtime.availableProcessors();
        long maxHeapMb = runtime.maxMemory() / 1048576L;
        String powerClass;
        if (cores <= 4 || maxHeapMb < 3000L) powerClass = "LOW";
        else if (cores >= 8 && maxHeapMb >= 6000L) powerClass = "HIGH";
        else powerClass = "MID";
        return "HOST_PROFILE cores=" + cores + " max_heap_mb=" + maxHeapMb + " power_class=" + powerClass
                + " note=capacity_context_for_hitch_verdicts_not_a_benchmark";
    }
}
