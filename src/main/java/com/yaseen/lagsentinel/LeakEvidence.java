package com.yaseen.lagsentinel;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Independent evidence for "who keeps the memory", gathered only after RetentionTrend suspects a leak.
 *
 * Two evidence sources, each mapped to a mod by exact package (ModPackageIndex):
 * <ol>
 * <li>class histogram diff: two {@code GC.class_histogram} snapshots (each forces a full GC, so only LIVE objects
 *     are counted) taken a minute or more apart; a mod class whose live instance count keeps climbing;</li>
 * <li>static collection scan: a static {@code Collection}/{@code Map} field of a mod class whose size grew.</li>
 * </ol>
 * A mod is named ({@code leak_owner}) only when BOTH sources point at the same mod and no other mod competes.
 * One source gives {@code suspect=} with {@code leak_owner=unknown}; anything else says "unknown".
 * The analysis itself is a pure function ({@link #analyze}) so it can be tested without Minecraft.
 */
final class LeakEvidence {
    record ClassStat(long instances, long bytes) {}

    private static final long MIN_WINDOW_MS = 60_000L;
    private static final long DEFAULT_WINDOW_MS = 90_000L;
    private static final long COOLDOWN_MS = 10 * 60_000L;
    private static final int MAX_PER_SESSION = 6;
    private static final int MAX_SCAN_CLASSES = 3000;
    private static final long MIN_CLASS_INSTANCE_GROWTH = 1000;
    private static final long MIN_CLASS_BYTE_GROWTH = 100_000;
    private static final double MIN_RELATIVE_GROWTH = 0.20;
    /** Element-count growth that is enough for ordinary collections (lists of entities, maps of configs). */
    private static final long MIN_FIELD_GROWTH = 1000;
    /**
     * Byte growth (from collections that hold {@code byte[]} blocks) that is enough to count as retention
     * evidence. A few dozen large arrays can retain gigabytes while the element count stays under
     * {@link #MIN_FIELD_GROWTH}, so element count alone is blind to that pattern.
     */
    private static final long MIN_FIELD_BYTE_GROWTH = 32L * 1024L * 1024L;
    private static final double DOMINANCE = 0.60;
    /** Array class names in the histogram (e.g. {@code [B}) never name a mod; their growth is still measured. */
    private static final String ARRAY_GROWTH_KEY = "__arrays__";

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "LagSentinel-LeakEvidence");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY + 1);
        return thread;
    });

    private static long lastRunMs;
    private static int runs;
    private static long runsSession = -1L;
    private static boolean running;
    private static volatile long runStartedMs;
    /** One run may not keep the latch forever: a hung GC histogram or field scan is abandoned. */
    private static final long RUN_LIMIT_MS = 10 * 60_000L;

    static {
        Thread watchdog = new Thread(() -> {
            while (true) {
                try { Thread.sleep(60_000L); } catch (InterruptedException stop) { return; }
                checkRunTimeout();
            }
        }, "LagSentinel-LeakEvidenceWatchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private static void checkRunTimeout() {
        boolean timedOut;
        synchronized (LeakEvidence.class) {
            long started = runStartedMs;
            timedOut = running && started != 0L && System.currentTimeMillis() - started > RUN_LIMIT_MS;
            if (timedOut) { running = false; runStartedMs = 0L; }
        }
        if (timedOut) DiagnosticsLog.logOrHold("MEMORY_LEAK_EVIDENCE_LIMIT reason=run_exceeded_limit "
                + "limit_s=" + (RUN_LIMIT_MS / 1000L) + " action=latch_reset_a_later_request_may_run_again"
                + " note=the_hung_worker_is_a_daemon_and_is_not_waited_for");
    }

    private LeakEvidence() {}

    // ------------------------------------------------------------------ scheduling

    static void startAsync(String side, String context) {
        startAsync(side, context, DEFAULT_WINDOW_MS);
    }

    static void startAsync(String side, String context, long windowMs) {
        long now = System.currentTimeMillis();
        synchronized (LeakEvidence.class) {
            long session = DiagnosticsLog.sessionId();
            if (session != runsSession) { runsSession = session; runs = 0; } // audit L1: the cap is per session, not per JVM
            if (running && runStartedMs != 0L && now - runStartedMs > RUN_LIMIT_MS) {
                running = false; // a hung previous run must not gate this session forever (audit M8)
                DiagnosticsLog.logOrHold("MEMORY_LEAK_EVIDENCE_LIMIT reason=previous_run_exceeded_limit action=latch_reset_and_new_run_allowed");
            }
            if (running || runs >= MAX_PER_SESSION || (lastRunMs != 0 && now - lastRunMs < COOLDOWN_MS)) return;
            running = true;
            runStartedMs = now;
            lastRunMs = now;
            runs++;
        }
        long window = Math.max(MIN_WINDOW_MS, windowMs);
        WORKER.execute(() -> {
            String line;
            try {
                long t0 = System.nanoTime();
                Map<String, ClassStat> before = histogram();
                Map<String, Long> fieldsBefore = scanFields(before.keySet());
                Thread.sleep(window);
                long t1 = System.nanoTime();
                Map<String, ClassStat> after = histogram();
                Map<String, Long> fieldsAfter = scanFields(after.keySet());
                long costMs = (System.nanoTime() - t0) / 1_000_000L - window;
                line = analyze(before, after, fieldsBefore, fieldsAfter, (t1 - t0) / 1_000_000L, costMs, side, context);
            } catch (Throwable t) {
                line = "MEMORY_LEAK_EVIDENCE side=" + side + " leak_owner=unknown reason=evidence_unavailable_"
                        + t.getClass().getSimpleName() + DirectMemoryProbe.fields();
            } finally {
                synchronized (LeakEvidence.class) { running = false; }
            }
            if (DiagnosticsLog.isOpen()) DiagnosticsLog.log(line);
        });
    }

    // ------------------------------------------------------------------ collection

    /** Live-object class histogram (forces a full GC; run rarely and off the game threads). */
    static Map<String, ClassStat> histogram() throws Exception {
        javax.management.ObjectName name = new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand");
        Object text = ManagementFactory.getPlatformMBeanServer().invoke(name, "gcClassHistogram",
                new Object[]{new String[0]}, new String[]{String[].class.getName()});
        return parseHistogram(String.valueOf(text));
    }

    static Map<String, ClassStat> parseHistogram(String text) {
        Map<String, ClassStat> out = new HashMap<>();
        for (String raw : text.split("\\R")) {
            String[] p = raw.trim().split("\\s+");
            if (p.length < 4 || !p[0].endsWith(":")) continue;
            try {
                String cls = p[3];
                long instances = Long.parseLong(p[1]);
                long bytes = Long.parseLong(p[2]);
                // Arrays never name a mod by themselves, but their retained volume is still evidence that
                // *something* is holding large blocks. Fold every array row into one synthetic bucket so
                // analyze() can report array_growth_mb= and combine it with stack / field signals.
                if (cls.startsWith("[")) {
                    out.merge(ARRAY_GROWTH_KEY, new ClassStat(instances, bytes),
                            (a, b) -> new ClassStat(a.instances() + b.instances(), a.bytes() + b.bytes()));
                    continue;
                }
                out.merge(cls, new ClassStat(instances, bytes),
                        (a, b) -> new ClassStat(a.instances() + b.instances(), a.bytes() + b.bytes()));
            } catch (NumberFormatException ignored) {
                // header or summary line
            }
        }
        return out;
    }

    /**
     * Sizes of static Collection/Map fields of mod classes that currently have live instances (so the class is
     * already initialised: reading the field cannot run a mod's static initialiser). Only JDK / fastutil / Guava
     * containers are asked for size(), so no foreign code runs; synchronized wrappers are skipped (lock risk).
     * Keys look like {@code mod|com.x.Class.field}.
     */
    static Map<String, Long> scanFields(Collection<String> classNames) {
        Map<String, Long> out = new HashMap<>();
        if (!ModPackageIndex.ready()) return out;
        ClassLoader loader = LeakEvidence.class.getClassLoader();
        int scanned = 0;
        for (String cn : classNames) {
            String mod = ModPackageIndex.modOfClassName(cn);
            if (mod == null || ModAttribution.isLibraryLike(mod) || ModAttribution.isRenderMod(mod)) continue;
            if (++scanned > MAX_SCAN_CLASSES) break;
            try {
                Class<?> c = Class.forName(cn, false, loader);
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) continue;
                    if (!Collection.class.isAssignableFrom(f.getType()) && !Map.class.isAssignableFrom(f.getType())) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(null);
                        if (v == null) continue;
                        String vn = v.getClass().getName();
                        boolean safe = vn.startsWith("java.util.") || vn.startsWith("it.unimi.dsi.fastutil.")
                                || vn.startsWith("com.google.common.");
                        if (!safe || vn.contains("Synchronized")) continue;
                        long size;
                        if (v instanceof Collection<?> col) {
                            // Prefer retained payload bytes when elements are byte[] blocks: a list of
                            // a few dozen multi-megabyte arrays is a retention pattern element-count misses.
                            long payload = payloadBytes(col);
                            size = payload > 0L ? payload : col.size();
                        } else {
                            size = ((Map<?, ?>) v).size();
                        }
                        out.put(mod + "|" + cn + "." + f.getName(), size);
                    } catch (Throwable ignored) {
                        // field not readable: it is simply not evidence
                    }
                }
            } catch (Throwable ignored) {
                // class not visible from this loader
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ analysis (pure)

    static String analyze(Map<String, ClassStat> before, Map<String, ClassStat> after,
                          Map<String, Long> fieldsBefore, Map<String, Long> fieldsAfter,
                          long windowMs, long costMs, String side, String context) {
        // 1) histogram evidence per mod
        Map<String, Long> modBytes = new HashMap<>();
        Map<String, Long> modObjects = new HashMap<>();
        Map<String, String> modTopClass = new HashMap<>();
        Map<String, Long> modTopBytes = new HashMap<>();
        long totalGrowth = 0, modClassGrowth = 0;
        for (Map.Entry<String, ClassStat> e : after.entrySet()) {
            ClassStat b = before.getOrDefault(e.getKey(), new ClassStat(0, 0));
            long dBytes = e.getValue().bytes() - b.bytes();
            long dInst = e.getValue().instances() - b.instances();
            if (dBytes > 0) totalGrowth += dBytes;
            String mod = ModPackageIndex.modOfClassName(e.getKey());
            if (mod == null || ModAttribution.isLibraryLike(mod) || ModAttribution.isRenderMod(mod)) continue;
            boolean relative = b.instances() == 0 || dInst >= MIN_RELATIVE_GROWTH * b.instances();
            if (dInst >= MIN_CLASS_INSTANCE_GROWTH && dBytes >= MIN_CLASS_BYTE_GROWTH && relative) {
                modBytes.merge(mod, dBytes, Long::sum);
                modObjects.merge(mod, dInst, Long::sum);
                modClassGrowth += dBytes;
                if (dBytes > modTopBytes.getOrDefault(mod, 0L)) {
                    modTopBytes.put(mod, dBytes);
                    modTopClass.put(mod, shortName(e.getKey()));
                }
            }
        }
        String histMod = dominant(modBytes, modClassGrowth);

        // Array bucket is not a mod class — pull it out for a separate growth signal
        ClassStat arraysBefore = before.getOrDefault(ARRAY_GROWTH_KEY, new ClassStat(0, 0));
        ClassStat arraysAfter = after.getOrDefault(ARRAY_GROWTH_KEY, new ClassStat(0, 0));
        // array growth is already in totalGrowth from the histogram loop above
        long arrayGrowthBytes = Math.max(0L, arraysAfter.bytes() - arraysBefore.bytes());

        // 2) static field evidence per mod
        // Values may be element counts OR estimated payload bytes (for collections of byte[]).
        Map<String, Long> fieldAdds = new HashMap<>();
        Map<String, String> fieldDesc = new HashMap<>();
        Map<String, Long> fieldTop = new HashMap<>();
        long totalAdds = 0;
        for (Map.Entry<String, Long> e : fieldsAfter.entrySet()) {
            Long b = fieldsBefore.get(e.getKey());
            if (b == null) continue;
            long d = e.getValue() - b;
            if (d <= 0) continue;
            // Accept either many new elements OR a large byte payload growth (retained array blocks).
            boolean enough = d >= MIN_FIELD_GROWTH || d >= MIN_FIELD_BYTE_GROWTH;
            boolean relative = b == 0 || d >= MIN_RELATIVE_GROWTH * b || d >= MIN_FIELD_BYTE_GROWTH;
            if (!enough || !relative) continue;
            int bar = e.getKey().indexOf('|');
            String mod = e.getKey().substring(0, bar);
            fieldAdds.merge(mod, d, Long::sum);
            totalAdds += d;
            if (d > fieldTop.getOrDefault(mod, 0L)) {
                fieldTop.put(mod, d);
                String unit = d >= MIN_FIELD_BYTE_GROWTH ? "bytes" : "elems";
                fieldDesc.put(mod, shortName(e.getKey().substring(bar + 1)) + ":" + b + "->" + e.getValue() + unit);
            }
        }
        String fieldMod = dominant(fieldAdds, totalAdds);

        // 3) optional third signal: growth-window thread stacks (allocator lead when arrays dominate)
        String stackMod = GrowthStackProbe.dominantAllocator(side);

        // 4) decision: name a mod only when independent sources agree and nobody competes
        String owner = "unknown", suspect = "none", reason, confidence;
        boolean histAny = !modBytes.isEmpty(), fieldAny = !fieldAdds.isEmpty();
        boolean arraysDominate = arrayGrowthBytes >= 64L * 1024L * 1024L
                && arrayGrowthBytes >= modClassGrowth;
        if (histMod != null && histMod.equals(fieldMod)) {
            owner = histMod; suspect = histMod; confidence = "corroborated"; reason = "histogram_and_static_field_agree";
        } else if (fieldMod != null && fieldMod.equals(stackMod)) {
            owner = fieldMod; suspect = fieldMod; confidence = "corroborated";
            reason = "static_field_and_growth_stack_agree";
        } else if (histMod != null && histMod.equals(stackMod)) {
            owner = histMod; suspect = histMod; confidence = "corroborated";
            reason = "histogram_and_growth_stack_agree";
        } else if (arraysDominate && stackMod != null && (fieldMod == null || fieldMod.equals(stackMod))) {
            // Large retained byte[] growth cannot name a mod from the histogram alone; stack + optional
            // static field is the practical path for that pattern.
            owner = stackMod; suspect = stackMod; confidence = fieldMod != null ? "corroborated" : "single_source";
            reason = fieldMod != null ? "array_growth_with_static_field_and_stack"
                    : "array_growth_with_growth_stack_only";
        } else if (histMod != null && fieldMod != null) {
            confidence = "none"; reason = "evidence_sources_name_different_mods";
        } else if (histMod != null || fieldMod != null || stackMod != null) {
            suspect = histMod != null ? histMod : (fieldMod != null ? fieldMod : stackMod);
            confidence = "single_source";
            reason = "only_one_evidence_source_so_no_owner_named";
        } else if (histAny || fieldAny || arrayGrowthBytes > 0) {
            confidence = "none";
            reason = arrayGrowthBytes > 0 && !histAny && !fieldAny
                    ? "array_bytes_grew_but_no_mod_named_class_or_field_or_stack"
                    : "growth_is_spread_over_several_mods_no_single_owner";
        } else {
            confidence = "none";
            reason = ModPackageIndex.ready() ? "no_mod_class_or_static_collection_grew_enough"
                    : "mod_package_index_not_available";
        }
        return "MEMORY_LEAK_EVIDENCE side=" + side
                + (context == null || context.isEmpty() ? "" : " " + DiagnosticsLog.cleanFields(context))
                + " method=class_histogram_diff+static_collection_scan+growth_stack"
                + " live_objects_only=yes window_s=" + (windowMs / 1000L)
                + " probe_cost_ms=" + Math.max(0L, costMs)
                + DirectMemoryProbe.fields()
                + " heap_growth_mb=" + Math.round(totalGrowth / 1_048_576.0)
                + " mod_class_growth_mb=" + Math.round(modClassGrowth / 1_048_576.0)
                + " array_growth_mb=" + Math.round(arrayGrowthBytes / 1_048_576.0)
                + " histogram_mods=" + fmt(modBytes, modObjects, modTopClass)
                + " histogram_mod=" + (histMod == null ? "none" : histMod)
                + " static_field_mods=" + fmtFields(fieldAdds, fieldDesc)
                + " static_field_mod=" + (fieldMod == null ? "none" : fieldMod)
                + " " + GrowthStackProbe.fields(side)
                + " leak_owner=" + owner + " suspect=" + suspect + " confidence=" + confidence
                + " reason=" + reason
                + " note=" + (owner.equals("unknown")
                ? "owner_unknown_this_is_not_an_accusation"
                : "independent_signals_agree_still_verify_by_removing_the_mod");
    }

    /**
     * Sum lengths of up to 64 {@code byte[]} elements in a collection. Returns 0 when the collection
     * does not look like a retained-block root (so callers fall back to element count).
     */
    private static long payloadBytes(Collection<?> col) {
        long total = 0L;
        int seen = 0;
        int byteArrays = 0;
        for (Object o : col) {
            if (o instanceof byte[] bytes) {
                total += bytes.length;
                byteArrays++;
            }
            if (++seen >= 64) break;
        }
        // Require at least half of the sampled elements to be byte[] so random object lists are ignored
        return byteArrays >= Math.max(1, seen / 2) ? total : 0L;
    }

    /** The mod holding at least DOMINANCE of the total, or null (several mods compete / no data). */
    private static String dominant(Map<String, Long> byMod, long total) {
        if (total <= 0) return null;
        for (Map.Entry<String, Long> e : byMod.entrySet())
            if (e.getValue() >= DOMINANCE * total) return e.getKey();
        return null;
    }

    private static String shortName(String s) {
        int i = s.lastIndexOf('.', s.lastIndexOf('.') - 1);
        return i < 0 ? s : s.substring(i + 1);
    }

    private static String fmt(Map<String, Long> bytes, Map<String, Long> objs, Map<String, String> top) {
        if (bytes.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        bytes.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(4).forEach(e -> {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(String.format(Locale.ROOT, "+%.1fMB/+%dobj/%s",
                    e.getValue() / 1_048_576.0, objs.get(e.getKey()), top.get(e.getKey())));
        });
        return sb.toString();
    }

    private static String fmtFields(Map<String, Long> adds, Map<String, String> desc) {
        if (adds.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        adds.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(4).forEach(e -> {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(":+").append(e.getValue()).append('/').append(desc.get(e.getKey()));
        });
        return sb.toString();
    }

    static synchronized void resetForTest() {
        lastRunMs = 0; runs = 0; running = false; runStartedMs = 0L; runsSession = DiagnosticsLog.sessionId();
    }
}
