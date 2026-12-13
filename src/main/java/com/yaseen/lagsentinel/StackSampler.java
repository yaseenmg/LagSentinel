package com.yaseen.lagsentinel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Samples the stack of one thread (the server thread or the client thread) at a fixed interval into a ring
 * buffer that covers the last ten seconds. When a hitch ends, {@link #describe} summarises the samples taken
 * during it: which mod's code was running most often, and in which function.
 *
 * Sampling uses Thread.getStackTrace, which waits for a JVM safepoint, so the result is a statistical picture
 * and not an exact profile. A hitch shorter than the sample interval may have no samples at all.
 */
final class StackSampler {
    private static final int MAX_FRAMES = 512;
    private static final int MAX_REPORTED_MODS = 8;
    private static final int MAX_EXAMPLES_PER_MOD = 3;
    private static final long WINDOW_MS = 10_000L;

    private static volatile StackSampler server;
    private static volatile StackSampler client;

    private final String name;
    private final Supplier<Thread> target;
    private final long intervalMs;
    private final long[] times;
    private final StackTraceElement[][] stacks;
    private final Thread.State[] states;
    private int next;
    private int filled;
    private volatile boolean running = true;
    private volatile Thread worker;
    /** Hard floor for the sampling interval (audit L10): the ring keeps 10 s of samples, so 1 ms would
     *  retain millions of frame references. 10 ms keeps the ring at ~1000 entries. */
    static final long MIN_INTERVAL_MS = 10L;
    /** Hard cap of the ring, independent of the interval (audit L10). */
    static final int MAX_CAPACITY = 2_000;

    StackSampler(String name, Supplier<Thread> target, long intervalMs) {
        this.name = name;
        this.target = target;
        // audit L10: clamp the effective interval and the ring so a 1 ms config cannot retain hundreds of MB
        this.intervalMs = Math.max(MIN_INTERVAL_MS, intervalMs);
        int capacity = (int) Math.max(20L, Math.min(MAX_CAPACITY, WINDOW_MS / this.intervalMs + 1L));
        this.times = new long[capacity];
        this.stacks = new StackTraceElement[capacity][];
        this.states = new Thread.State[capacity];
    }

    // ------------------------------------------------------------------ lifecycle

    static void startServer(Supplier<Thread> thread) {
        stopServer();
        server = startIfEnabled("server", thread);
    }

    static void stopServer() {
        StackSampler old = server;
        server = null;
        if (old != null) old.running = false;
    }

    /** The client sampler lives for the whole game session, so it is only created once. */
    static void startClient(Supplier<Thread> thread) {
        if (client != null) return;
        client = startIfEnabled("client", thread);
    }

    private static StackSampler startIfEnabled(String name, Supplier<Thread> thread) {
        long interval = DiagnosticsConfig.samplerIntervalMs();
        if (interval <= 0L) return null;
        StackSampler sampler = new StackSampler(name, thread, interval);
        sampler.launch();
        return sampler;
    }

    /** Starts (or restarts) the sampler's daemon thread. */
    private void launch() {
        Thread thread = new Thread(this::run, "LagSentinel-Sampler-" + name);
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY + 3);
        worker = thread;
        thread.start();
    }

    /**
     * Core-guardian entry (audit M6): the sampler thread used to die silently on any throwable outside
     * {@link #add}. It is restarted when it is gone, and the restart is reported by CoreIntegrity.
     */
    static boolean ensureRunning() {
        boolean restarted = false;
        StackSampler serverSampler = server;
        if (serverSampler != null && serverSampler.mayRestart()) {
            serverSampler.launch();
            restarted = true;
        }
        StackSampler clientSampler = client;
        if (clientSampler != null && clientSampler.mayRestart()) {
            clientSampler.launch();
            restarted = true;
        }
        return restarted;
    }

    private boolean threadAlive() {
        Thread thread = worker;
        return thread != null && thread.isAlive();
    }

    /** After three consecutive failures the thread exits but the sampler stays registered; the guardian
     *  restarts it after this cooldown instead of once per second. */
    private volatile long restartNotBeforeNs;

    private boolean mayRestart() {
        return running && !threadAlive() && System.nanoTime() >= restartNotBeforeNs;
    }

    private void run() {
        int consecutiveFailures = 0;
        while (running) {
            try {
                Thread.sleep(intervalMs);
                Thread watched = target.get();
                if (watched == null || !watched.isAlive()) continue;
                Thread.State state = watched.getState();
                if (state == Thread.State.NEW || state == Thread.State.TERMINATED) continue;
                StackTraceElement[] frames = watched.getStackTrace();
                add(System.nanoTime(), frames, state);
                consecutiveFailures = 0;
                restartNotBeforeNs = 0L;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable error) {
                // audit M6: never die silently - report through the supervisor and stop after three
                // consecutive failures so CoreIntegrity can replace this sampler.
                consecutiveFailures++;
                DiagnosticsLog.logOrHold("SELF_SYSTEM_FAILURE id=stack_sampler kind=detector status=error"
                        + " consecutive_failures=" + consecutiveFailures
                        + " reason=" + DiagnosticsLog.clean(error.getClass().getSimpleName() + ": " + error.getMessage()));
                if (consecutiveFailures >= 3) {
                    restartNotBeforeNs = System.nanoTime() + 60_000_000_000L;
                    return; // the thread ends; the sampler stays registered for the guardian
                }
            }
        }
    }

    // ------------------------------------------------------------------ buffer

    synchronized void add(long nanoTime, StackTraceElement[] frames, Thread.State state) {
        StackTraceElement[] kept = frames.length > MAX_FRAMES ? Arrays.copyOf(frames, MAX_FRAMES) : frames;
        times[next] = nanoTime;
        stacks[next] = kept;
        states[next] = state;
        next = (next + 1) % times.length;
        if (filled < times.length) filled++;
    }

    private synchronized List<Object[]> samplesBetween(long fromNs, long toNs) {
        List<Object[]> result = new ArrayList<>();
        for (int i = 0; i < filled; i++) {
            long t = times[i];
            if (t >= fromNs && t <= toNs) result.add(new Object[] {stacks[i], states[i]});
        }
        return result;
    }

    // ------------------------------------------------------------------ report

    /**
     * Summary of the samples between two System.nanoTime values, as key=value text for a log line.
     * top_mod is the mod with the innermost frame most often; "none" means vanilla, Fabric/Forge or library code.
     */
    String describe(long fromNs, long toNs) {
        List<Object[]> samples = samplesBetween(fromNs, toNs);
        int total = samples.size();
        if (total == 0) {
            return "samples=0 attribution=unavailable_hitch_shorter_than_sample_interval sample_interval_ms=" + intervalMs;
        }
        Map<String, Integer> modCounts = new HashMap<>();
        Map<String, Integer> allModCounts = new HashMap<>();
        Map<String, Integer> renderSkipped = new HashMap<>();
        Map<String, Integer> librarySkipped = new HashMap<>();
        Map<String, java.util.Set<String>> allModFrames = new java.util.TreeMap<>();
        int truncated = 0;
        int omittedFrameOccurrences = 0;
        int selfFramesIgnored = 0;
        Map<String, Map<String, Integer>> modFrames = new HashMap<>();
        Map<String, Integer> topFrames = new HashMap<>();
        Map<String, Integer> stateCounts = new HashMap<>();
        // how many samples had this mod's own sampler as the innermost real frame (1.10.2): without this the
        // self frames are dropped from the tally and the report silently blames whatever is below them
        Map<String, Integer> selfTopFrames = new HashMap<>();
        int selfTopSamples = 0;

        for (Object[] sample : samples) {
            StackTraceElement[] frames = (StackTraceElement[]) sample[0];
            stateCounts.merge(String.valueOf(sample[1]), 1, Integer::sum);

            if (frames.length >= MAX_FRAMES) truncated++;
            java.util.Set<String> seenMods = new java.util.HashSet<>();
            for (StackTraceElement frame : frames) {
                if (ModAttribution.isSelf(frame)) { selfFramesIgnored++; continue; }
                String owner = ModAttribution.modOf(frame);
                if (owner == null) continue;
                if (seenMods.add(owner)) allModCounts.merge(owner, 1, Integer::sum);
                java.util.Set<String> examples = allModFrames.computeIfAbsent(owner, k -> new java.util.LinkedHashSet<>());
                String example = ModAttribution.shortFrame(frame);
                if (examples.contains(example) || examples.size() < MAX_EXAMPLES_PER_MOD) examples.add(example);
                else omittedFrameOccurrences++;
            }
            String mod = null;
            String modFrame = null;
            for (StackTraceElement frame : frames) {
                String owner = ModAttribution.modOf(frame);
                if (owner == null) continue;
                // render-only mods and libraries are never the top_mod (session-11 report 2.1 / 2.3): keep
                // walking down the stack to the first real mod; what was skipped stays visible in the report
                if (ModAttribution.isRenderMod(owner)) {
                    renderSkipped.merge(owner, 1, Integer::sum);
                    continue;
                }
                if (ModAttribution.isLibraryLike(owner)) {
                    librarySkipped.merge(owner, 1, Integer::sum);
                    continue;
                }
                mod = owner;
                modFrame = ModAttribution.shortFrame(frame);
                break;
            }
            if (mod != null) {
                modCounts.merge(mod, 1, Integer::sum);
                modFrames.computeIfAbsent(mod, k -> new HashMap<>()).merge(modFrame, 1, Integer::sum);
            }
            for (StackTraceElement frame : frames) {
                if (!ModAttribution.isJdk(frame)) {
                    if (ModAttribution.isSelf(frame)) {
                        selfTopSamples++;
                        selfTopFrames.merge(ModAttribution.shortFrame(frame), 1, Integer::sum);
                    }
                    topFrames.merge(ModAttribution.fullFrame(frame), 1, Integer::sum);
                    break;
                }
            }
        }

        String topMod = "none";
        int topModCount = 0;
        for (Map.Entry<String, Integer> entry : modCounts.entrySet()) {
            if (entry.getValue() > topModCount
                    || (entry.getValue() == topModCount && entry.getKey().compareTo(topMod) < 0)) {
                topMod = entry.getKey();
                topModCount = entry.getValue();
            }
        }

        StringBuilder text = new StringBuilder(256);
        int selfShare = percent(selfTopSamples, total);
        // the dominant frames are this mod's own sampler: never name the next mod below them as the cause
        boolean selfDominant = selfShare >= 50;
        if (selfDominant) {
            topMod = "none";
            topModCount = 0;
        }
        text.append("samples=").append(total)
                .append(" sample_interval_ms=").append(intervalMs)
                .append(" top_mod=").append(topMod)
                .append(" top_mod_share=").append(percent(topModCount, total)).append('%')
                .append(" self_top_share=").append(selfShare).append('%')
                .append(" self_top_frame=").append(selfTopSamples == 0 ? "none" : DiagnosticsLog.clean(first(selfTopFrames)))
                .append(" self_dominant=").append(selfDominant);
        if (!modCounts.isEmpty()) {
            text.append(" mods=").append(ranked(modCounts, total, MAX_REPORTED_MODS));
            text.append(" top_mod_frame=").append(first(modFrames.get(topMod)));
        }
        if (!renderSkipped.isEmpty())
            text.append(" top_mod_skipped_render=").append(ranked(renderSkipped, total, 3));
        if (!librarySkipped.isEmpty())
            text.append(" top_mod_skipped_library=").append(ranked(librarySkipped, total, 3));
        text.append(" all_stack_mods=").append(ranked(allModCounts, total, MAX_REPORTED_MODS));
        text.append(" all_stack_frame_examples=");
        if (allModFrames.isEmpty()) text.append("none");
        else allModFrames.forEach((mod, frames) -> text.append(mod).append('[')
                .append(DiagnosticsLog.clean(String.join(";", frames))).append("]|"));
        text.append(" frame_examples_per_mod_cap=").append(MAX_EXAMPLES_PER_MOD)
                .append(" omitted_frame_occurrences=").append(omittedFrameOccurrences)
                .append(" self_frames_ignored=").append(selfFramesIgnored);
        text.append(" stack_frame_cap=").append(MAX_FRAMES).append(" samples_at_cap=").append(truncated)
                .append(" attribution_note=sampled_presence_is_not_proof_of_causality");
        text.append(" top_frame=").append(first(topFrames));
        text.append(" states=").append(ranked(stateCounts, total, 4, false));
        return text.toString();
    }

    static String describeServer(long fromNs, long toNs) {
        StackSampler sampler = server;
        return sampler == null ? "samples=0 attribution=sampler_disabled" : sampler.describe(fromNs, toNs);
    }

    static String describeClient(long fromNs, long toNs) {
        StackSampler sampler = client;
        return sampler == null ? "samples=0 attribution=sampler_disabled" : sampler.describe(fromNs, toNs);
    }

    /** Candidate mods visible in recent samples; presence is context, not allocation proof. */
    static String recentModCandidates(String side, long fromNs, long toNs) {
        StackSampler sampler = "server".equals(side) ? server : client;
        return sampler == null ? "none" : sampler.candidates(fromNs, toNs);
    }

    private String candidates(long fromNs, long toNs) {
        Map<String, Integer> counts = new HashMap<>();
        for (Object[] sample : samplesBetween(fromNs, toNs)) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (StackTraceElement frame : (StackTraceElement[]) sample[0]) {
                String mod = ModAttribution.modOf(frame);
                if (mod != null && seen.add(mod)) counts.merge(mod, 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) return "none";
        StringBuilder out = new StringBuilder();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(4).forEach(e -> {
                    if (out.length() > 0) out.append(',');
                    out.append(e.getKey()).append(':').append(e.getValue());
                });
        return out.toString();
    }

    /** For watchdog monitors: names starting with "server" use the server sampler, others the client one. */
    static String describeFor(String monitorName, long fromNs, long toNs) {
        return monitorName != null && monitorName.startsWith("server")
                ? describeServer(fromNs, toNs) : describeClient(fromNs, toNs);
    }

    // ------------------------------------------------------------------ helpers

    private static int percent(int part, int total) {
        return total == 0 ? 0 : (int) Math.round(part * 100.0 / total);
    }

    private static String ranked(Map<String, Integer> counts, int total, int limit) {
        return ranked(counts, total, limit, true);
    }

    private static String ranked(Map<String, Integer> counts, int total, int limit, boolean asPercent) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> b.getValue().intValue() != a.getValue().intValue()
                ? Integer.compare(b.getValue(), a.getValue()) : a.getKey().compareTo(b.getKey()));
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < entries.size() && i < limit; i++) {
            if (i > 0) text.append(',');
            Map.Entry<String, Integer> entry = entries.get(i);
            text.append(entry.getKey()).append(':');
            if (asPercent) text.append(String.format(Locale.ROOT, "%d%%", percent(entry.getValue(), total)));
            else text.append(entry.getValue());
        }
        return text.length() == 0 ? "none" : text.toString();
    }

    private static String first(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) return "none";
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount || (entry.getValue() == bestCount && entry.getKey().compareTo(best) < 0)) {
                best = entry.getKey();
                bestCount = entry.getValue();
            }
        }
        return DiagnosticsLog.clean(best);
    }
}
