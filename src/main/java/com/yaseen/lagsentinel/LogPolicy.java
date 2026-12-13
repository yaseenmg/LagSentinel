package com.yaseen.lagsentinel;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides what reaches the single session log. Every record passes through {@link #process}, which
 * <ul>
 * <li>drops records that never help diagnose anything (periodic world snapshots, steady heartbeats, distant sounds,
 * per-entity rows, JDK stack frames) and counts what was dropped;</li>
 * <li>folds related records into one line per incident (RENDER_INCIDENT, SERVER_INCIDENT, EXPLOSION_INCIDENT) with a
 * verdict CONFIRMED / STRONG / WEAK / UNKNOWN;</li>
 * <li>caps every line at {@link #maxLine} characters and keeps the full text for the detail appendix at the end of the same file.</li>
 * </ul>
 * It has no Minecraft dependency and is driven by the caller's clock, so it can be tested by replaying a log.
 *
 * <p>1.19.0: CLIENT_FREEZE and SERVER_SLOW_STREAK are counted as incidents in their own right (freezes= / streaks=
 * in the SESSION_SUMMARY) and carry a severity (SEVERE 10-30 s, CRITICAL over 30 s). Render/server incidents over
 * those durations carry the same severity. An attribution with NO stack samples used to form no incident group at
 * all - exactly the big unattributable stalls (I/O reads as native) the 1.18.0 window work was about - so a
 * sample-less attribution of 10 s or more now still forms its incident with verdict UNKNOWN instead of vanishing.
 */
final class LogPolicy {
    private static final Pattern KV = Pattern.compile("(\\w+)=(\\S+)");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    /** Group window: attributions of the same mod/frame closer than this belong to one incident. */
    private static final long GROUP_GAP_MS = 60_000L;
    /** Two attributions closer than this are the same freeze seen by two monitors. */
    private static final long SAME_EPISODE_MS = 1_500L;
    private static final long EXPLOSION_WINDOW_MS = 90_000L;
    private static final long EXPLOSION_SPAWN_MS = 1_500L;
    private static final double EXPLOSION_SPAWN_RADIUS = 16.0;
    /** Bounded open-blast list (audit L16): a mod spawning thousands of blasts per second must not grow it. */
    static final int MAX_OPEN_EXPLOSIONS = 64;
    private static final int BURST_LOG_THRESHOLD = 50;
    private static final int BURST_KEEP_PER_SECOND = 20;
    private static final double SOUND_MAX_DISTANCE = 32.0;
    /** Incident severity (1.19.0): a 10 s+ freeze/stall/incident is SEVERE, 30 s+ is CRITICAL. */
    static final long SEVERE_MS = 10_000L;
    static final long CRITICAL_MS = 30_000L;

    private static boolean enabled = true;
    private static int maxLine = 500;
    private static long heartbeatSampleMs = 60_000L;

    private static long written;
    private static long suppressedTotal;
    private static final Map<String, Long> SUPPRESSED = new TreeMap<>();
    private static final Map<String, Integer> ENTITY_COUNTS = new HashMap<>();
    private static final Map<String, Long> LAST_HEARTBEAT = new HashMap<>();
    private static final Map<String, StackState> STACKS = new HashMap<>();
    private static final Map<String, long[]> BURSTS = new HashMap<>(); // type -> {windowStartMs, joins, leaves, burstLogged}
    private static final Map<String, Integer> AGGREGATE_LAST = new HashMap<>();
    private static final Map<String, Group> GROUPS = new LinkedHashMap<>();
    private static final List<Explosion> EXPLOSIONS = new ArrayList<>();
    private static final List<String> DETAILS = new ArrayList<>();
    private static final Map<String, Double> CAUSE_SCORE = new HashMap<>();
    private static int renderIds, serverIds, explosionIds, glitchIds, truncated;
    private static int confirmed, strong, weak, unknown, glitches;
    private static int serverExplosions;
    private static int freezes, streaks;
    private static Owner lastOwner;
    private static final Map<String, long[]> MINOR = new TreeMap<>();            // side -> {count, total_ms}
    /** stall identity (side + last_progress_ns) -> group key, so one stall is never counted twice. */
    private static final Map<String, String> STALL_GROUPS = new HashMap<>();
    private static final Map<String, Map<String, Integer>> MINOR_MODS = new HashMap<>();
    private static int minorTotal;
    /** CHUNK_LOAD/ENTITY_JOIN records wait here in memory and are written only when a confirmed incident claims
     *  their window (1.7.4): this per-event traffic used to be more than half of a 10-minute session log
     *  (session-1 report 6: 5194 CHUNK_LOAD + 5881 ENTITY_JOIN of 21188 lines). */
    private static final ArrayDeque<Object[]> CONTEXT = new ArrayDeque<>();
    /** 4000 records cover 60-90 s of join/chunk traffic, so an incident can still claim its own window
     *  even though it fires about a minute after that window closed. */
    private static final int CONTEXT_CAP = 4000;
    /** Context records that a confirmed incident just claimed pass through here once: they are written verbatim
     *  instead of being routed back into the context ring (a flushed CHUNK_LOAD must not become a pending
     *  context record again). */
    private static final java.util.Set<String> PASSTHROUGH = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private LogPolicy() {}

    // ------------------------------------------------------------------ configuration and lifecycle

    static synchronized void configure(boolean compact, int lineLimit, int heartbeatSampleSeconds) {
        enabled = compact;
        maxLine = Math.max(200, lineLimit);
        heartbeatSampleMs = Math.max(0, heartbeatSampleSeconds) * 1000L;
    }

    static synchronized void reset() {
        written = 0; suppressedTotal = 0;
        SUPPRESSED.clear(); ENTITY_COUNTS.clear(); LAST_HEARTBEAT.clear(); STACKS.clear(); BURSTS.clear();
        AGGREGATE_LAST.clear(); GROUPS.clear(); EXPLOSIONS.clear(); DETAILS.clear(); CAUSE_SCORE.clear();
        TAP_LINES.clear();
        renderIds = serverIds = explosionIds = glitchIds = truncated = 0;
        confirmed = strong = weak = unknown = glitches = 0;
        serverExplosions = 0; lastOwner = null;
        freezes = streaks = 0;
        MINOR.clear(); MINOR_MODS.clear(); minorTotal = 0;
        CONTEXT.clear();
        PASSTHROUGH.clear();
    }

    // ------------------------------------------------------------------ main entry point

    /** Returns the records (without timestamp) that should be written for this record; usually zero or one.
     *  The whole body is guarded: a broken record or a close failure must never kill the calling thread
     *  (the LagSentinel-Watch monitors log from their own threads and must survive every error). */
    static synchronized List<String> process(String message, long nowMs) {
        List<String> out = new ArrayList<>(2);
        if (!enabled) { out.add(message); written++; return out; }
        if (!PASSTHROUGH.isEmpty() && PASSTHROUGH.remove(message)) { written++; out.add(message); return out; }
        try {
            closeExpired(nowMs, out);
        } catch (Throwable error) {
            out.add("LOG_POLICY_ERROR where=closeExpired error=" + errorTrace(error));
        }
        String label = labelOf(message);
        if (label.equals("CONFLICT_DETAIL") || label.equals("CONFLICT_EVIDENCE") || label.equals("CONFLICT_TARGET_OWNER") ||
                label.equals("CONFLICT_FINDING") && (message.contains("kind=DEAD_CODE_CANDIDATE ") || message.contains("kind=BROKEN_METHOD_CANDIDATE ") ||
                message.contains("kind=RUNTIME_LINKAGE_FAILURE ") || message.contains("kind=RUNTIME_MIXIN_FAILURE "))) {out.add(message);written++;return out;}
        if (label.startsWith("CONFLICT_")) { emit(message, out); return out; }
        if (NoiseGate.isIncidentLabel(label)) NoiseGate.markHitch();
        if (NoiseGate.shouldDrop(label)) {
            // 1.19.2: normal play (block breaks, clicks, sounds, idle entity counts) is only kept when an
            // incident happened in the same second. Dropped, and counted, never silently vanishing.
            suppress(label);
            return out;
        }
        try {
            switch (label) {
            case "WORLD_SNAPSHOT": worldSnapshot(message, out); break;
            case "SERVER_HEARTBEAT": case "CLIENT_HEARTBEAT": heartbeat(label, message, nowMs, out); break;
            case "SOUND_PLAY": sound(message, out); break;
            case "THREAD_STALL_STACK_BEGIN": case "THREAD_STALL_STACK_END": suppress(label); break;
            case "THREAD_STALL_STACK": case "SLOW_TICK_STACK": case "THREAD_STALL_LOCK_OWNER_STACK":
            case "SLOW_TICK_LOCK_OWNER_STACK": case "LOCK_WAIT_STUCK_STACK": stackFrame(label, message, out); break;
            case "HITCH_CONTEXT": case "HITCH_ENTITY_SUMMARY": case "ENTITY_STATE": case "ENTITY_TICK":
            case "ENTITY_SNAPSHOT_BEGIN": case "ENTITY_SNAPSHOT_END":
                suppress(label); break;
            // 1.0.0 privacy: the near-player area records were removed completely. No producer
            // exists any more; if one ever reappears it is contained (counted and discarded),
            // never published to the log.
            case "LAG_AREA_ENTITY": case "LAG_AREA_ENTITY_OVERFLOW":
            case "LAG_AREA_SNAPSHOT_BEGIN": case "LAG_AREA_SNAPSHOT_END":
                suppress(label); break;
            case "ENTITY_JOIN": entityJoin(message, nowMs, out); break;
            case "CHUNK_LOAD": context(message, nowMs); break;
            case "ENTITY_LEAVE": entityLeave(message, nowMs, out); break;
            case "OBSERVED_EXPLOSION": explosion(message, nowMs, out); break;
            case "OBSERVED_EXPLOSION_SOUND":
                if (serverExplosions > 0) suppress(label); else emit(message, out);
                break;
            case "THREAD_STALL_LOCK_OWNER": lockOwner(message, nowMs); emit(message, out); break;
            case "HITCH_ATTRIBUTION": case "THREAD_STALL_ATTRIBUTION": case "SLOW_TICK_ATTRIBUTION":
                attribution(label, message, nowMs, out); break;
            case "CLIENT_FREEZE": freeze(message, out); break;
            case "SERVER_SLOW_STREAK": streak(message, out); break;
            case "ENTITY_GLITCH": glitch(message, out); break;
            case "LOG_GUIDE": case "FORMAT": written++; out.add(message); break;
            default:
                if (label.startsWith("INCIDENT_ENTITY_")) suppress(label); else emit(message, out);
            }
        } catch (Throwable error) {
            // keep the record and keep the thread alive: log what broke, then pass the record through
            out.add("LOG_POLICY_ERROR where=process label=" + label + " error=" + errorTrace(error));
            out.add(message);
        }
        return out;
    }

    /** Closes every open incident (session end) and returns their lines. */
    static synchronized List<String> flush(long nowMs) {
        List<String> out = new ArrayList<>();
        if (!enabled) return out;
        closeGroups(nowMs, true, out);
        closeExplosions(nowMs, true, out);
        for (Map.Entry<String, long[]> e : MINOR.entrySet()) {
            List<Map.Entry<String, Integer>> mods = new ArrayList<>(MINOR_MODS.get(e.getKey()).entrySet());
            mods.sort((a, b) -> b.getValue() - a.getValue());
            StringBuilder top = new StringBuilder();
            for (int i = 0; i < mods.size() && i < 5; i++) top.append(i > 0 ? "," : "").append(mods.get(i).getKey()).append(':').append(mods.get(i).getValue());
            emit("MINOR_HITCHES side=" + e.getKey() + " count=" + e.getValue()[0] + " total_ms=" + e.getValue()[1]
                    + " each_under_ms=500 top_mods=" + top + " verdict=WEAK cause=none", out);
        }
        MINOR.clear(); MINOR_MODS.clear();
        return out;
    }

    static synchronized String summaryLine() {
        String top = "none";
        double best = 0;
        for (Map.Entry<String, Double> e : CAUSE_SCORE.entrySet())
            if (e.getValue() > best) { best = e.getValue(); top = e.getKey(); }
        return "SESSION_SUMMARY incidents_total=" + (confirmed + strong + weak + unknown)
                + " confirmed=" + confirmed + " strong=" + strong + " weak=" + weak + " unknown=" + unknown
                + " minor_hitches=" + minorTotal + " entity_glitches=" + glitches
                + " freezes=" + freezes + " slow_streaks=" + streaks
                + " top_cause=" + top
                + " lines_written=" + written + " lines_suppressed=" + suppressedTotal;
    }

    /** Detail appendix lines, ordered by incident id, plus the suppression statistics. */
    static synchronized List<String> details() {
        List<String> out = new ArrayList<>(DETAILS);
        out.sort(String::compareTo);
        StringBuilder stats = new StringBuilder("[POLICY_STATS] suppressed_total=" + suppressedTotal + " by_label=");
        boolean first = true;
        for (Map.Entry<String, Long> e : SUPPRESSED.entrySet()) {
            if (!first) stats.append(',');
            stats.append(e.getKey()).append(':').append(e.getValue());
            first = false;
        }
        out.add(0, stats.toString());
        return out;
    }

    // ------------------------------------------------------------------ simple suppression rules

    private static void worldSnapshot(String message, List<String> out) {
        Map<String, String> kv = kv(message);
        String key = kv.getOrDefault("side", "?") + "|" + kv.getOrDefault("dimension", "?");
        int now = parseInt(kv.get("entities"), -1);
        Integer prev = ENTITY_COUNTS.put(key, now);
        suppress("WORLD_SNAPSHOT");
        if (prev != null && now >= 0 && Math.abs(now - prev) >= Math.max(50, prev / 2))
            emit("ENTITY_COUNT_JUMP side=" + kv.getOrDefault("side", "?") + " dimension=" + kv.getOrDefault("dimension", "?")
                    + " from=" + prev + " to=" + now, out);
    }

    private static void heartbeat(String label, String message, long nowMs, List<String> out) {
        Map<String, String> kv = kv(message);
        boolean steady = "steady".equals(kv.get("phase"));
        boolean bad = steady && ("CLIENT_HEARTBEAT".equals(label)
                ? parseInt(kv.get("fps"), 999) < 20 : parseInt(kv.get("tick_ms"), 0) > 100);
        Long last = LAST_HEARTBEAT.get(label);
        Long lastBad = LAST_HEARTBEAT.get(label + "!");
        boolean sampleDue = heartbeatSampleMs > 0 && (last == null || nowMs - last >= heartbeatSampleMs);
        boolean badDue = bad && (lastBad == null || nowMs - lastBad >= 5_000L); // a slow period is already in the hitch lines
        if (badDue) LAST_HEARTBEAT.put(label + "!", nowMs);
        if (badDue || sampleDue) {
            LAST_HEARTBEAT.put(label, nowMs);
            emit(message, out);
        } else suppress(label);
    }

    private static void sound(String message, List<String> out) {
        // 1.0.0 privacy: the distance_to_player field was removed from SOUND_PLAY, so there is
        // nothing distance-based to fold on; SoundDeduplicator and the noise gate still bound the volume.
        emit(message, out);
    }

    private static final class StackState { boolean realKept; }

    /** Of each stack keep the top frame and the first frame that is not JDK code. */
    private static void stackFrame(String label, String message, List<String> out) {
        Map<String, String> kv = kv(message);
        String key = label + "|" + kv.getOrDefault("monitor", "?") + "|" + kv.getOrDefault("owner_thread", "");
        int frame = parseInt(kv.get("frame"), 0);
        StackState state = STACKS.computeIfAbsent(key, k -> new StackState());
        String at = kv.getOrDefault("at", "");
        boolean real = !(at.startsWith("java.base@") || at.startsWith("java.") || at.startsWith("jdk.")
                || at.contains("jdk.internal") || at.startsWith("unknown"));
        if (frame == 0) {
            state.realKept = real;
            emit(message, out);
        } else if (!state.realKept && real) {
            state.realKept = true;
            emit(message, out);
        } else suppress(label);
    }

    private static void aggregate(String message, List<String> out) {
        // kept for old logs/tools: NEAR_ENTITY_AGGREGATE has no producer since 1.19.5
        Map<String, String> kv = kv(message);
        String key = kv.getOrDefault("side", "?") + "|" + kv.getOrDefault("type", "?");
        int count = parseInt(kv.get("count"), 0);
        Integer previous = AGGREGATE_LAST.put(key, count);
        if (previous == null || previous != count) emit(message, out); else suppress("NEAR_ENTITY_AGGREGATE");
    }


    // ------------------------------------------------------------------ entities

    private static long[] burst(String type, long nowMs) {
        long[] b = BURSTS.computeIfAbsent(type, k -> new long[] {nowMs, 0, 0, 0});
        if (nowMs - b[0] >= 1000L) { b[0] = nowMs; b[1] = 0; b[2] = 0; b[3] = 0; }
        return b;
    }

    private static void entityJoin(String message, long nowMs, List<String> out) {
        Map<String, String> kv = kv(message);
        String type = kv.getOrDefault("type", "unknown");
        long[] b = burst(type, nowMs);
        b[1]++;
        if (b[1] >= BURST_LOG_THRESHOLD && b[3] == 0) {
            b[3] = 1;
            glitch("ENTITY_GLITCH side=" + kv.getOrDefault("side", "?") + " type=" + type
                    + " rule=spawn_burst count_per_second>=" + BURST_LOG_THRESHOLD + " verdict=STRONG", out);
        }
        // entities that appear right after a server explosion belong to that explosion
        if (!type.startsWith("minecraft:")) {
            double[] p = position(kv.get("pos"));
            for (Explosion e : EXPLOSIONS) {
                if (nowMs - e.openMs <= EXPLOSION_SPAWN_MS && nowMs >= e.openMs && p != null
                        && distance(p[0], p[1], p[2], e.x, e.y, e.z) <= EXPLOSION_SPAWN_RADIUS) {
                    e.spawned++;
                    e.spawnedTypes.merge(type, 1, Integer::sum);
                }
            }
        }
        // the join records are context evidence: they wait in memory and are written only when a confirmed
        // incident claims their window (1.7.4); the burst glitch above is untouched
        context(message, nowMs);
    }

    /** Keeps a per-event context record in memory instead of writing it to the log. */
    private static void context(String message, long nowMs) {
        suppress(labelOf(message));
        while (CONTEXT.size() >= CONTEXT_CAP) CONTEXT.pollFirst();
        CONTEXT.addLast(new Object[] {nowMs, message});
    }

    /** HH:mm:ss.SSS wall clock -> ms of the UTC day; -1 when the text is missing or unparsable. */
    private static long clockMs(String clock) {
        if (clock == null) return -1L;
        String[] parts = clock.split("[:.]");
        if (parts.length < 3) return -1L; // audit L23: "1:2" used to throw ArrayIndexOutOfBoundsException into the game thread
        try {
            return Long.parseLong(parts[0]) * 3_600_000L + Long.parseLong(parts[1]) * 60_000L
                    + Long.parseLong(parts[2]) * 1_000L + (parts.length > 3 ? Long.parseLong(parts[3]) : 0L);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * Writes the context records of one confirmed incident: CHUNK_LOAD and ENTITY_JOIN lines whose wall time is
     * inside [first-10s, last+10s] (explosions use their blast time for both bounds). The picked records are
     * consumed, so overlapping incident windows never write the same line twice; at most 60 records per
     * incident, the newest kept. Called from the warning layer when the red actually fires.
     */
    static synchronized List<String> flushContext(String incidentId, String firstClock, String lastClock) {
        List<String> out = new ArrayList<>();
        if (CONTEXT.isEmpty()) return out;
        long from = clockMs(firstClock);
        long to = clockMs(lastClock);
        if (from < 0 || to < 0) {
            from = -1_000_000L;
            to = Long.MAX_VALUE / 2;
        } else {
            from -= 10_000L;
            to += 10_000L;
        }
        List<String> picked = new ArrayList<>();
        Iterator<Object[]> it = CONTEXT.iterator();
        while (it.hasNext()) {
            Object[] entry = it.next();
            long ms = (Long) entry[0] % 86_400_000L;
            if (ms >= from && ms <= to) {
                picked.add((String) entry[1]);
                it.remove();
            }
        }
        if (picked.isEmpty()) return out;
        if (picked.size() > 60) picked = new ArrayList<>(picked.subList(picked.size() - 60, picked.size()));
        out.add("INCIDENT_CONTEXT_START id=" + incidentId + " records=" + picked.size());
        for (String line : picked) {
            // audit L6: PASSTHROUGH must hold exactly the text the caller receives, i.e. AFTER the
            // maxLine cap. Storing the untruncated line meant a long context record was never matched
            // by process() and got context()'d a second time.
            emit(line, out);
            PASSTHROUGH.add(out.get(out.size() - 1));
        }
        return out;
    }

    private static void entityLeave(String message, long nowMs, List<String> out) {
        // like the join records, leave records are context evidence (1.8.0): they wait in memory and are written
        // only when a confirmed incident claims their window
        burst(kv(message).getOrDefault("type", "unknown"), nowMs)[2]++;
        context(message, nowMs);
    }

    private static void glitch(String message, List<String> out) {
        glitches++;
        String line = message.contains(" id=") ? message
                : message.replaceFirst(" ", " id=GLI-" + String.format("%03d", ++glitchIds) + " ");
        emit(line, out);
    }

    // ------------------------------------------------------------------ lock owner

    private static final class Owner {
        final long ms; final String thread, mod;
        Owner(long ms, String thread, String mod) { this.ms = ms; this.thread = thread; this.mod = mod; }
    }

    private static void lockOwner(String message, long nowMs) {
        Map<String, String> kv = kv(message);
        String ownerMod = kv.getOrDefault("owner_mod", "");
        int colon = ownerMod.indexOf(':');
        lastOwner = new Owner(nowMs, kv.getOrDefault("owner_thread", "?"), colon > 0 ? ownerMod.substring(0, colon) : ownerMod);
    }

    // ------------------------------------------------------------------ attribution -> incidents

    private static final class Event {
        String side, phase = "?", screen = "", mod = "none", frame = "unknown", mods = "", examples = "";
        long durationMs, samples; int share;
        /** Same value = the SAME stall still in progress, reported again (1.19.1). */
        String stallKey;
    }

    private static final class Group {
        final boolean render; final String mod, frameKey;
        int count; long totalMs, maxMs, samples, shareWeighted, firstMs, lastMs, episodeMs, episodeMaxMs;
        String phase = "?", screen = "", frame = "", mods = "", examples = "", ownerThread = "", ownerMod = "";
        final List<Long> durations = new ArrayList<>();
        /** One stall keeps one group: repeats of the same stall may raise max_ms, never total_ms. */
        String stallKey;
        Group(boolean render, String mod, String frameKey) { this.render = render; this.mod = mod; this.frameKey = frameKey; }
    }

    private static void attribution(String label, String message, long nowMs, List<String> out) {
        Map<String, String> kv = kv(message);
        Event ev = new Event();
        String monitor = kv.get("monitor");
        ev.side = kv.containsKey("side") ? kv.get("side") : (monitor != null && monitor.startsWith("client") ? "client" : "server");
        ev.phase = kv.getOrDefault("phase", "?");
        ev.screen = kv.getOrDefault("screen", "");
        ev.durationMs = parseLong(kv.containsKey("duration_ms") ? kv.get("duration_ms") : kv.get("stalled_ms"), 0);
        ev.samples = parseLong(kv.get("samples"), 0);
        ev.mod = kv.getOrDefault("top_mod", "none");
        ev.share = parseInt(stripPercent(kv.get("top_mod_share")), 0);
        ev.frame = kv.getOrDefault("top_mod_frame", "unknown");
        ev.mods = topMods(kv.getOrDefault("all_stack_mods", kv.getOrDefault("mods", "")), 5);
        ev.examples = kv.getOrDefault("all_stack_frame_examples", "");
        ev.stallKey = kv.get("last_progress_ns");
        if (ev.samples > 0) feedGroup(ev, nowMs);
        else if (ev.durationMs >= SEVERE_MS) feedGroup(ev, nowMs);
        if ("client".equals(ev.side) && ev.durationMs >= 300) assignClientHitch(ev, nowMs);
        emit(shorten(message), out);
    }

    // ------------------------------------------------------- freeze and slow-streak incident counting

    /** A freeze/streak line is kept verbatim, counted, and severity-tagged for the SESSION_SUMMARY. */
    private static void freeze(String message, List<String> out) {
        freezes++;
        emit(severityTag(message), out);
    }

    private static void streak(String message, List<String> out) {
        streaks++;
        emit(severityTag(message), out);
    }

    /** Appends severity=SEVERE|CRITICAL from the line's duration_ms (never re-tags a line that has one). */
    private static String severityTag(String message) {
        long ms = parseLong(kv(message).get("duration_ms"), 0);
        if (ms < SEVERE_MS || message.contains("severity=")) return message;
        return message + " severity=" + (ms >= CRITICAL_MS ? "CRITICAL" : "SEVERE");
    }

    private static void feedGroup(Event ev, long nowMs) {
        boolean render = "client".equals(ev.side);
        String frameKey = ev.frame.contains("(") ? ev.frame.substring(0, ev.frame.indexOf('(')) : ev.frame;
        String key = (render ? "R|" : "S|") + ev.mod + "|" + frameKey;
        if (ev.stallKey != null && !ev.stallKey.isBlank()) {
            // 1.19.1: a stall that is still the same stall (same last_progress_ns) was re-reported ten times in
            // the 20:00 session, each line with a longer duration, and the incident summed 2368+47547 ms of
            // "ten" events. One stall is ONE event: the duration may only grow to its own maximum.
            String stallId = (render ? "R|" : "S|") + ev.stallKey;
            String existingKey = STALL_GROUPS.get(stallId);
            Group existing = existingKey == null ? null : GROUPS.get(existingKey);
            if (existing != null) {
                existing.lastMs = nowMs;
                if (ev.durationMs > existing.episodeMaxMs) {
                    existing.totalMs += ev.durationMs - existing.episodeMaxMs;
                    existing.episodeMaxMs = ev.durationMs;
                }
                if (ev.durationMs >= existing.maxMs) {
                    existing.maxMs = ev.durationMs; existing.phase = ev.phase; existing.screen = ev.screen;
                    existing.frame = ev.frame; existing.mods = ev.mods; existing.examples = ev.examples;
                }
                existing.samples = Math.max(existing.samples, ev.samples);
                return;
            }
            STALL_GROUPS.put(stallId, key);
        }
        Group g = GROUPS.get(key);
        if (g == null) {
            g = new Group(render, ev.mod, frameKey);
            g.firstMs = nowMs - ev.durationMs;
            GROUPS.put(key, g);
        }
        if (g.stallKey == null && ev.stallKey != null && !ev.stallKey.isBlank()) g.stallKey = ev.stallKey;
        if (g.count == 0 || nowMs - g.lastMs >= SAME_EPISODE_MS) {
            g.count++; g.totalMs += ev.durationMs; g.episodeMaxMs = ev.durationMs;
        } else if (ev.durationMs > g.episodeMaxMs) {
            g.totalMs += ev.durationMs - g.episodeMaxMs; g.episodeMaxMs = ev.durationMs;
        }
        g.lastMs = nowMs;
        g.samples += ev.samples; g.shareWeighted += (long) ev.share * ev.samples;
        if (ev.durationMs >= g.maxMs) {
            g.maxMs = ev.durationMs; g.phase = ev.phase; g.screen = ev.screen; g.frame = ev.frame;
            g.mods = ev.mods; g.examples = ev.examples;
        }
        if (g.durations.size() < 40) g.durations.add(ev.durationMs);
        if (!g.render && lastOwner != null && Math.abs(nowMs - lastOwner.ms) <= 6_000L) {
            g.ownerThread = lastOwner.thread; g.ownerMod = lastOwner.mod;
        }
    }

    /** CONFIRMED: in the steady phase, repeated or heavy, one mod; STRONG: clear but weaker or in a loading phase
     *  (settling included — session-11 report 2.4: loading work must never reach CONFIRMED); WEAK: low share/few samples. */
    private static String verdict(Group g) {
        if ("none".equals(g.mod)) return "UNKNOWN";
        long avg = g.samples == 0 ? 0 : g.shareWeighted / g.samples;
        // audit L5: only an explicit steady phase may reach CONFIRMED. An attribution without a phase
        // field ("?") is unknown and is treated like loading, exactly like rule 6 says.
        boolean loading = !"steady".equals(g.phase);
        boolean ownerAgrees = g.mod.equals(g.ownerMod);
        if (!loading && avg >= 70 && g.samples >= 20) return "CONFIRMED";
        if (!loading && ownerAgrees && g.samples >= 10 && avg >= 50) return "CONFIRMED";
        if (avg >= 50 && g.samples >= 10) return "STRONG";
        return "WEAK";
    }

    private static void closeExpired(long nowMs, List<String> out) {
        if (!GROUPS.isEmpty()) closeGroups(nowMs, false, out);
        if (!EXPLOSIONS.isEmpty()) closeExplosions(nowMs, false, out);
    }

    private static void closeGroups(long nowMs, boolean all, List<String> out) {
        // snapshot before iterating (defense in depth: drainTaps already keeps the warning layer out of this
        // loop, the copy keeps it safe even if something calls back in later)
        for (Map.Entry<String, Group> entry : new ArrayList<>(GROUPS.entrySet())) {
            Group g = entry.getValue();
            if (!all && nowMs - g.lastMs < GROUP_GAP_MS) continue;
            GROUPS.remove(entry.getKey());
            STALL_GROUPS.values().removeIf(groupKey -> !GROUPS.containsKey(groupKey));
            String earlyVerdict = verdict(g);
            if (("WEAK".equals(earlyVerdict) || "UNKNOWN".equals(earlyVerdict)) && g.maxMs < 500) {
                String side = g.render ? "client" : "server";
                long[] m = MINOR.computeIfAbsent(side, k -> new long[2]);
                m[0] += g.count; m[1] += g.totalMs; minorTotal += g.count;
                MINOR_MODS.computeIfAbsent(side, k -> new HashMap<>()).merge(g.mod, g.count, Integer::sum);
                continue;
            }
            String id = g.render ? String.format("REN-%03d", ++renderIds) : String.format("SRV-%03d", ++serverIds);
            String v = verdict(g);
            long avg = g.samples == 0 ? 0 : g.shareWeighted / g.samples;
            String cause = "CONFIRMED".equals(v) || "STRONG".equals(v) ? g.mod : "none";
            count(v, cause);
            emit((g.render ? "RENDER_INCIDENT" : "SERVER_INCIDENT") + " id=" + id
                    + " first=" + CLOCK.format(Instant.ofEpochMilli(g.firstMs)) + " last=" + CLOCK.format(Instant.ofEpochMilli(g.lastMs))
                    + " count=" + g.count + " total_ms=" + g.totalMs + " max_ms=" + g.maxMs + " phase=" + g.phase
                    + " top_mod=" + g.mod + " frame=" + shortFrame(g.frame) + " samples=" + g.samples + " share=" + avg + "%"
                    + (g.ownerMod.isEmpty() ? "" : " lock_owner=" + g.ownerThread + " owner_mod=" + g.ownerMod)
                    + " verdict=" + v + " cause=" + cause
                    + (g.maxMs >= SEVERE_MS ? " severity=" + (g.maxMs >= CRITICAL_MS ? "CRITICAL" : "SEVERE") : ""), out);
            addDetail(id + "_DETAIL", "frame=" + g.frame + " screen=" + g.screen + " mods=" + g.mods
                    + " durations_ms=" + g.durations + " frame_examples=" + clip(g.examples, 600));
        }
    }

    // ------------------------------------------------------------------ explosions

    private static final class Explosion {
        final long openMs; final double x, y, z; final String source; final int blocks, entities; final String iso;
        int spawned; final Map<String, Integer> spawnedTypes = new LinkedHashMap<>();
        long serverHitchMs;
        Event clientHit; long clientHitOnsetMs;
        Explosion(long openMs, double x, double y, double z, String source, int blocks, int entities) {
            this.openMs = openMs; this.x = x; this.y = y; this.z = z; this.source = source; this.blocks = blocks;
            this.entities = entities; this.iso = CLOCK.format(Instant.ofEpochMilli(openMs));
        }
    }

    /**
     * 1.0.0 privacy: the server-side explosion is registered here DIRECTLY by AreaEntityMonitor.
     * The position, source and counts stay inside the mod (they still drive the blast dedup and the
     * spawn correlation) and are never written into the log.
     */
    static synchronized void noteServerExplosion(double x, double y, double z, String source, int blocks, int entities, long nowMs) {
        for (Explosion e : EXPLOSIONS)
            if (nowMs - e.openMs < 500L && distance(x, y, z, e.x, e.y, e.z) < 1.0) return; // second observer, same blast
        serverExplosions++;
        if (EXPLOSIONS.size() >= MAX_OPEN_EXPLOSIONS) {
            omittedExplosions++; // audit L16: bounded list, the omission is counted and reported
            return;
        }
        EXPLOSIONS.add(new Explosion(nowMs, x, y, z, source, blocks, entities));
    }

    private static int omittedExplosions;

    /**
     * Spawn correlation without writing anything: the entity's position is matched against the open server
     * blasts entirely in memory (audit M4). The old path parsed {@code pos=} out of the ENTITY_JOIN text,
     * which the only producer never writes for privacy - so the correlation could never match.
     */
    static synchronized void noteEntitySpawn(String side, String type, double x, double y, double z, long nowMs) {
        if (!"server".equals(side) || type == null || type.startsWith("minecraft:")) return;
        for (Explosion e : EXPLOSIONS) {
            if (nowMs - e.openMs <= EXPLOSION_SPAWN_MS && nowMs >= e.openMs
                    && distance(x, y, z, e.x, e.y, e.z) <= EXPLOSION_SPAWN_RADIUS) {
                e.spawned++;
                e.spawnedTypes.merge(type, 1, Integer::sum);
            }
        }
    }

    private static void explosion(String message, long nowMs, List<String> out) {
        Map<String, String> kv = kv(message);
        if (!"server".equals(kv.get("side"))) { emit(message, out); return; }
        // server blasts are registered through noteServerExplosion; a server line here is a leftover producer
        suppress("OBSERVED_EXPLOSION");
    }

    /** A client hitch belongs to the most recent explosion that started before the hitch began. */
    private static void assignClientHitch(Event ev, long nowMs) {
        long onset = nowMs - ev.durationMs;
        Explosion target = null;
        for (Explosion e : EXPLOSIONS)
            if (e.openMs - 500L <= onset && onset - e.openMs <= EXPLOSION_WINDOW_MS && (target == null || e.openMs > target.openMs)) target = e;
        if (target != null && (target.clientHit == null || hitScore(ev) > hitScore(target.clientHit))) {
            target.clientHit = ev; target.clientHitOnsetMs = onset;
        }
    }

    /** The hitch whose attribution is clearest wins; duration only breaks ties. */
    private static long hitScore(Event ev) {
        return ((long) ev.share * Math.min(ev.samples, 100L)) * 1_000_000L + ev.durationMs;
    }

    private static void closeExplosions(long nowMs, boolean all, List<String> out) {
        if (omittedExplosions > 0) {
            int omitted = omittedExplosions;
            omittedExplosions = 0;
            emit("EXPLOSION_LIMIT omitted=" + omitted + " open_cap=" + MAX_OPEN_EXPLOSIONS
                    + " note=too_many_open_blasts_the_oldest_ones_are_still_processed", out);
        }
        // snapshot before iterating, like closeGroups (drainTaps keeps the warning layer out; the copy insures)
        for (Explosion e : new ArrayList<>(EXPLOSIONS)) {
            if (!all && nowMs - e.openMs < EXPLOSION_WINDOW_MS) continue;
            EXPLOSIONS.remove(e);
            String id = String.format("EXP-%03d", ++explosionIds);
            String spawnedType = "none"; int best = 0;
            for (Map.Entry<String, Integer> t : e.spawnedTypes.entrySet()) if (t.getValue() > best) { best = t.getValue(); spawnedType = t.getKey(); }
            String spawnedMod = spawnedType.contains(":") ? spawnedType.substring(0, spawnedType.indexOf(':')) : "none";
            String verdict = "UNKNOWN", cause = "none", impact = "none";
            StringBuilder tail = new StringBuilder();
            if (e.clientHit != null) {
                Event h = e.clientHit;
                long after = Math.max(0, e.clientHitOnsetMs - e.openMs);
                impact = "client_hitch";
                tail.append(" client_hitch_ms=").append(h.durationMs).append(" client_hitch_after_ms=").append(after)
                    .append(" client_top_mod=").append(h.mod).append(" client_frame=").append(shortFrame(h.frame))
                    .append(" client_samples=").append(h.samples).append(" client_share=").append(h.share).append('%')
                    .append(" client_phase=").append(h.phase);
                boolean sameMod = !"none".equals(spawnedMod) && spawnedMod.equals(h.mod);
                if (sameMod && h.share >= 70 && h.samples >= 20) {
                    verdict = after <= 10_000L ? "CONFIRMED" : "STRONG"; cause = h.mod;
                } else if (sameMod) { verdict = "WEAK"; cause = "none"; }
                else { verdict = "WEAK"; cause = "none"; }
            }
            count(verdict, cause);
            emit("EXPLOSION_INCIDENT id=" + id + " time=" + e.iso + " source=" + clip(e.source, 12) + " blocks=" + e.blocks
                    + " entities=" + e.entities + " spawned=" + e.spawned + " spawned_mod=" + spawnedMod
                    + " spawned_type=" + spawnedType + " impact=" + impact + tail + " verdict=" + verdict + " cause=" + cause, out);
            addDetail(id + "_DETAIL", "source=" + e.source
                    + " spawned_types=" + e.spawnedTypes + (e.clientHit == null ? "" : " client_mods=" + e.clientHit.mods
                    + " client_frame_full=" + e.clientHit.frame + " client_phase=" + e.clientHit.phase));
        }
    }

    private static void count(String verdict, String cause) {
        switch (verdict) {
            case "CONFIRMED": confirmed++; CAUSE_SCORE.merge(cause, 3.0, Double::sum); break;
            case "STRONG": strong++; CAUSE_SCORE.merge(cause, 2.0, Double::sum); break;
            case "WEAK": weak++; break;
            default: unknown++;
        }
        if ("none".equals(cause)) CAUSE_SCORE.remove("none");
    }

    // ------------------------------------------------------------------ output helpers

    private static final String[] STRIP = {"all_stack_frame_examples", "frame_examples_per_mod_cap", "omitted_frame_occurrences",
            "self_frames_ignored", "stack_frame_cap", "samples_at_cap", "attribution_note", "sample_interval_ms"};

    private static final Pattern[] STRIP_PATTERNS = java.util.Arrays.stream(STRIP)
            .map(key -> Pattern.compile(" " + key + "=\\S*")).toArray(Pattern[]::new);
    private static final Pattern MODS_PATTERN = Pattern.compile(" mods=(\\S*)");
    private static final Pattern STACK_MODS_PATTERN = Pattern.compile(" all_stack_mods=(\\S*)");

    /** Removes the long per-mod frame list and keeps only the three biggest mods. */
    static String shorten(String message) {
        String s = message;
        for (Pattern pattern : STRIP_PATTERNS) s = pattern.matcher(s).replaceAll("");
        s = replaceMods(s, "mods"); s = replaceMods(s, "all_stack_mods");
        return s;
    }

    private static String replaceMods(String s, String key) {
        Matcher m = (key.equals("mods") ? MODS_PATTERN : STACK_MODS_PATTERN).matcher(s);
        StringBuffer b = new StringBuffer();
        while (m.find()) m.appendReplacement(b, Matcher.quoteReplacement(" " + key + "=" + topMods(m.group(1), 3)));
        m.appendTail(b);
        return b.toString();
    }

    private static String topMods(String list, int n) {
        if (list == null || list.isEmpty()) return "";
        String[] parts = list.split(",");
        if (parts.length <= n) return list;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) { if (i > 0) b.append(','); b.append(parts[i]); }
        return b.toString();
    }

    private static void emit(String line, List<String> out) {
        // the warning layer reads the FULL line before the cap; the tap runs later from drainTaps(), never
        // inside an open GROUPS/EXPLOSIONS iteration — a red warning logged mid-iteration used to re-enter
        // LogPolicy and throw ConcurrentModificationException, killing the LagSentinel-Watch thread
        // (session 2026-12-07 03:05:24). 1.7.0 fix.
        TAP_LINES.add(line);
        // bounded: the tap is drained by the next log entry, but a producer that logs thousands of lines in one
        // pass (a chunk storm) used to grow this list with the session (1.10.2)
        if (TAP_LINES.size() > TAP_LINE_CAP) TAP_LINES.remove(0);
        String text = line;
        if (text.length() > maxLine) {
            String id = "LINE-" + String.format("%04d", ++truncated);
            addDetail(id, clip(text, 4000));
            text = text.substring(0, maxLine - 40) + "...[truncated " + (line.length() - maxLine + 40) + " chars, see " + id + "]";
        }
        written++;
        out.add(text);
    }

    /** Incident/lock-owner lines waiting for the warning layer; filled by emit(), drained by the log entry points. */
    private static final List<String> TAP_LINES = new ArrayList<>();
    /** Hard cap of the tap buffer: older lines in one batch are dropped, the newest survive. */
    private static final int TAP_LINE_CAP = 1024;

    /** Feeds the collected lines to the warning layer. Called after process()/flush() returned, so a warning
     *  logged by the tap can safely re-enter LogPolicy without hitting an open iteration.
     *  Audit M14: a defect in the warning layer must degrade to a policy error line, never escape into the
     *  game thread that happened to be logging. Returns at most one bounded error line. */
    static synchronized List<String> drainTaps() {
        if (TAP_LINES.isEmpty()) return List.of();
        List<String> drained = new ArrayList<>(TAP_LINES);
        TAP_LINES.clear();
        String firstError = null;
        for (String line : drained) {
            try {
                WarningSystem.onEmittedLine(line);
            } catch (Throwable error) {
                if (firstError == null) firstError = "LOG_POLICY_ERROR where=drainTaps error=" + errorTrace(error);
            }
        }
        return firstError == null ? List.of() : List.of(firstError);
    }

    private static void addDetail(String id, String text) {
        if (DETAILS.size() < 4000) DETAILS.add("[" + id + "] " + text);
    }

    /** Labels the policy always drops (no parsing, no condition): their producers may skip building the text. */
    static synchronized boolean dropUnbuilt(String label) {
        if (!enabled) return false;
        switch (label) {
        case "HITCH_CONTEXT": case "HITCH_ENTITY_SUMMARY": case "ENTITY_STATE": case "ENTITY_TICK":
        case "ENTITY_SNAPSHOT_BEGIN": case "ENTITY_SNAPSHOT_END":
        case "THREAD_STALL_STACK_BEGIN": case "THREAD_STALL_STACK_END":
            suppress(label); return true;
        default:
            if (label.startsWith("INCIDENT_ENTITY_")) { suppress(label); return true; }
            return false;
        }
    }

    private static void suppress(String label) {
        suppressedTotal++;
        SUPPRESSED.merge(label, 1L, Long::sum);
    }

    private static String shortFrame(String frame) {
        int p = frame.indexOf('(');
        return clip(p > 0 ? frame.substring(0, p) : frame, 90);
    }

    private static String clip(String s, int n) { return s.length() <= n ? s : s.substring(0, n); }

    /** Compact one-line throwable: class, message and the first frame; never throws itself. */
    private static String errorTrace(Throwable error) {
        StackTraceElement[] frames = error.getStackTrace();
        return DiagnosticsLog.clean(error + (frames.length == 0 ? "" : " at=" + frames[0]));
    }

    // ------------------------------------------------------------------ parsing helpers

    static String labelOf(String message) {
        int sp = message.indexOf(' ');
        return sp < 0 ? message : message.substring(0, sp);
    }

    static Map<String, String> kv(String message) {
        // hand-written equivalent of the former (\\w+)=(\\S+) regex find loop (first value of a key wins): same results, no Matcher
        Map<String, String> map = new HashMap<>();
        int n = message.length(), i = 0;
        while (i < n) {
            char c = message.charAt(i);
            if (!isWord(c)) { i++; continue; }
            int j = i;
            while (j < n && isWord(message.charAt(j))) j++;
            if (j + 1 < n && message.charAt(j) == '=' && !isSpace(message.charAt(j + 1))) {
                int k = j + 1;
                while (k < n && !isSpace(message.charAt(k))) k++;
                map.putIfAbsent(message.substring(i, j), message.substring(j + 1, k));
                i = k;
            } else i = j;
        }
        return map;
    }

    private static boolean isWord(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_'; }
    private static boolean isSpace(char c) { return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r'; }

    private static String stripPercent(String s) { return s == null ? null : s.replace("%", ""); }
    private static int parseInt(String s, int def) { try { return s == null ? def : Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; } }
    private static long parseLong(String s, long def) { try { return s == null ? def : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return def; } }
    private static double parseDouble(String s, double def) { try { return s == null ? def : Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return def; } }

    private static double[] position(String s) {
        if (s == null) return null;
        String[] p = s.split(",");
        if (p.length != 3) return null;
        try { return new double[] {Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2])}; }
        catch (NumberFormatException e) { return null; }
    }

    private static double distance(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2, dy = y1 - y2, dz = z1 - z2;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
