package com.yaseen.lagsentinel;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * While the heap is rising, sample every live thread once per second and count which mods appear on
 * RUNNABLE stacks. Large retained byte-array roots often allocate on a worker or the server thread;
 * class histograms only show {@code [B} and cannot name a mod, so this probe supplies the missing
 * allocator lead. Presence is still not proof of retention ownership — the log wording stays honest.
 */
final class GrowthStackProbe {
    private static final class SideBag {
        final Map<String, Integer> modHits = new ConcurrentHashMap<>();
        final Map<String, Integer> frameHits = new ConcurrentHashMap<>();
        volatile long samples;
        volatile long windowStartNs;
    }

    private static final Map<String, SideBag> SIDES = new ConcurrentHashMap<>();
    /** Audit L11: all-thread dumps are expensive (safepoint), so sample at most every 5 s, on a background
     *  thread, with a frame cap - never once per second on the game thread. */
    private static final long MIN_SAMPLE_SPACING_NS = 5_000_000_000L;
    private static final int MAX_FRAMES_PER_THREAD = 128;
    private static final Map<String, Long> LAST_SAMPLE_NS = new ConcurrentHashMap<>();
    private static final java.util.Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.ExecutorService SAMPLER =
            java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "LagSentinel-GrowthStack");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY + 1);
                return thread;
            });

    private GrowthStackProbe() {}

    static void begin(String side, long nowNs) {
        SideBag bag = SIDES.computeIfAbsent(side, k -> new SideBag());
        LAST_SAMPLE_NS.remove(side);
        synchronized (bag) {
            bag.modHits.clear();
            bag.frameHits.clear();
            bag.samples = 0L;
            bag.windowStartNs = nowNs;
        }
    }

    static void end(String side) {
        SIDES.remove(side);
    }

    /** One low-cost all-thread sample request. Returns immediately: the dump runs on a daemon thread at
     *  most once per five seconds per side (audit L11). */
    static void sample(String side) {
        if (!SIDES.containsKey(side)) return;
        long now = System.nanoTime();
        Long last = LAST_SAMPLE_NS.get(side);
        if (last != null && now - last < MIN_SAMPLE_SPACING_NS) return;
        if (!IN_FLIGHT.add(side)) return;
        LAST_SAMPLE_NS.put(side, now);
        try {
            SAMPLER.execute(() -> {
                try { capture(side); } finally { IN_FLIGHT.remove(side); }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            IN_FLIGHT.remove(side);
        }
    }

    /** The actual dump and tally, on the sampler thread. */
    private static void capture(String side) {
        SideBag bag = SIDES.get(side);
        if (bag == null) return;
        Map<Thread, StackTraceElement[]> all;
        long captureStart = SelfCost.begin();
        try {
            all = Thread.getAllStackTraces();
        } catch (Throwable t) {
            return;
        } finally { SelfCost.end(SelfCost.GROWTH_STACK, captureStart); }
        Map<String, Integer> localMods = new HashMap<>();
        Map<String, Integer> localFrames = new HashMap<>();
        for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
            Thread thread = e.getKey();
            if (thread == null) continue;
            Thread.State state = thread.getState();
            if (state != Thread.State.RUNNABLE && state != Thread.State.TIMED_WAITING
                    && state != Thread.State.BLOCKED) {
                continue;
            }
            StackTraceElement[] stack = e.getValue();
            if (stack == null || stack.length == 0) continue;
            java.util.Set<String> seenMods = new java.util.HashSet<>();
            int frames = 0;
            for (StackTraceElement frame : stack) {
                if (frames++ >= MAX_FRAMES_PER_THREAD) break; // audit L11: bounded per-thread walk
                if (ModAttribution.isJdk(frame)) continue;
                String mod = ModAttribution.modOf(frame);
                if (mod == null || ModAttribution.isLibraryLike(mod) || ModAttribution.isRenderMod(mod)) continue;
                if (seenMods.add(mod)) localMods.merge(mod, 1, Integer::sum);
                // keep a short frame tag for the dominant mod only (cheap)
                if (localFrames.size() < 64) {
                    String tag = mod + "/" + ModAttribution.shortFrame(frame);
                    localFrames.merge(tag, 1, Integer::sum);
                }
            }
        }
        synchronized (bag) {
            bag.samples++;
            localMods.forEach((k, v) -> bag.modHits.merge(k, v, Integer::sum));
            localFrames.forEach((k, v) -> bag.frameHits.merge(k, v, Integer::sum));
        }
    }

    /**
     * Compact field string for MEMORY_* lines: {@code growth_stack_mods=mod:hits,... growth_stack_top_frame=...
     * growth_stack_samples=N}. Empty bag → {@code growth_stack_mods=none}.
     */
    static String fields(String side) {
        SideBag bag = SIDES.get(side);
        if (bag == null) return "growth_stack_mods=none growth_stack_samples=0";
        Map<String, Integer> mods;
        Map<String, Integer> frames;
        long samples;
        synchronized (bag) {
            mods = new HashMap<>(bag.modHits);
            frames = new HashMap<>(bag.frameHits);
            samples = bag.samples;
        }
        if (mods.isEmpty()) return "growth_stack_mods=none growth_stack_samples=" + samples;
        StringBuilder ranked = new StringBuilder();
        mods.entrySet().stream()
                .sorted((a, b) -> b.getValue().intValue() != a.getValue().intValue()
                        ? Integer.compare(b.getValue(), a.getValue()) : a.getKey().compareTo(b.getKey()))
                .limit(4)
                .forEach(e -> {
                    if (ranked.length() > 0) ranked.append(',');
                    ranked.append(e.getKey()).append(':').append(e.getValue());
                });
        String topFrame = "none";
        if (!frames.isEmpty()) {
            topFrame = frames.entrySet().stream()
                    .sorted((a, b) -> b.getValue().intValue() != a.getValue().intValue()
                            ? Integer.compare(b.getValue(), a.getValue()) : a.getKey().compareTo(b.getKey()))
                    .map(Map.Entry::getKey)
                    .findFirst()
                    .orElse("none");
        }
        String dominant = mods.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse("none");
        int total = mods.values().stream().mapToInt(Integer::intValue).sum();
        int share = total <= 0 ? 0 : (int) Math.min(100, Math.floor(100.0 * mods.getOrDefault(dominant, 0) / total));
        return "growth_stack_mods=" + ranked
                + " growth_stack_top_mod=" + dominant
                + " growth_stack_top_share=" + share
                + " growth_stack_top_frame=" + DiagnosticsLog.clean(topFrame)
                + " growth_stack_samples=" + samples;
    }

    /** Dominant mod if it holds >= 60% of growth-stack hits and at least 5 samples, else null. */
    static String dominantAllocator(String side) {
        SideBag bag = SIDES.get(side);
        if (bag == null) return null;
        Map<String, Integer> mods;
        long samples;
        synchronized (bag) {
            mods = new HashMap<>(bag.modHits);
            samples = bag.samples;
        }
        if (samples < 5 || mods.isEmpty()) return null;
        int total = mods.values().stream().mapToInt(Integer::intValue).sum();
        if (total <= 0) return null;
        Map.Entry<String, Integer> top = mods.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .orElse(null);
        if (top == null) return null;
        if (top.getValue() * 100L / total < 60L) return null;
        return top.getKey();
    }

    static synchronized void resetForTest() {
        SIDES.clear();
    }
}
