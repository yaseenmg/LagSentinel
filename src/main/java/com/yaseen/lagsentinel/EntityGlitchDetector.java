package com.yaseen.lagsentinel;

import java.util.HashMap;
import java.util.Map;

/**
 * Watches every scanned entity in memory and reports only the ones that break a rule. Nothing is written for a
 * normal entity. Rules: nan_position, duplicate_uuid, health_impossible, velocity_impossible (more than 100 blocks
 * per second), position_jump (more than 50 blocks in one tick, players excluded because of teleports) and tick_frozen
 * (moves but its tick counter does not advance). The spawn_burst rule needs join events and lives in {@link LogPolicy}.
 * No Minecraft types are used, so the rules can be tested on their own.
 */
final class EntityGlitchDetector {
    static final double MAX_SPEED_BLOCKS_PER_SECOND = 100.0;
    static final double MAX_JUMP_BLOCKS_PER_TICK = 50.0;
    private static final long REPEAT_NS = 60_000_000_000L;
    private static final int MAX_REPORTS = 300;
    private static final int FROZEN_SCANS = 3;

    record Glitch(String rule, String detail) {}

    private static final class Track {
        double x, y, z;
        int tick;
        long ns;
        int frozen;
        int epoch; // scan number in which this entity was last seen: replaces a per-scan "seen" set (no allocation)
    }

    // keyed per side by the entity id object itself (UUID on the game thread): no per-entity String is built per scan
    private static final Map<String, Map<Object, Track>> TRACKS = new HashMap<>();
    private static final Map<String, int[]> EPOCH = new HashMap<>();
    private static final Map<String, Long> LAST_REPORT = new HashMap<>();
    private static int reports;
    private static boolean limitReported;
    private static long session = -1;

    private EntityGlitchDetector() {}

    static synchronized void reset() {
        TRACKS.clear(); EPOCH.clear(); LAST_REPORT.clear(); reports = 0; limitReported = false;
    }

    /** Call once at the start of a scan of one side (client or server). */
    static synchronized void beginScan(String side, long sessionId) {
        if (sessionId != session) { reset(); session = sessionId; }
        int[] epoch = EPOCH.get(side);
        if (epoch == null) EPOCH.put(side, new int[] {1}); else epoch[0]++;
    }

    /** Call once at the end of a scan: forgets entities that were not seen (they left the world). */
    static synchronized void endScan(String side) {
        int[] epoch = EPOCH.get(side);
        Map<Object, Track> tracks = TRACKS.get(side);
        if (epoch == null || tracks == null) return;
        final int current = epoch[0];
        tracks.values().removeIf(t -> t.epoch != current);
        if (LAST_REPORT.size() > 2048) LAST_REPORT.clear();
    }

    /** String-id overload kept for tests and callers without a UUID object. */
    static synchronized Glitch observe(String side, String uuid, String type, double x, double y, double z,
                                       double vx, double vy, double vz, boolean living, double health, double maxHealth,
                                       boolean alive, int tickCount, long nowNs) {
        return observeId(side, uuid, type, x, y, z, vx, vy, vz, living, health, maxHealth, alive, tickCount, nowNs);
    }

    /** Game-thread entry point: the UUID object is the key, so nothing is allocated for a normal entity except a first-time Track. */
    static synchronized Glitch observe(String side, java.util.UUID uuid, String type, double x, double y, double z,
                                       double vx, double vy, double vz, boolean living, double health, double maxHealth,
                                       boolean alive, int tickCount, long nowNs) {
        return observeId(side, uuid, type, x, y, z, vx, vy, vz, living, health, maxHealth, alive, tickCount, nowNs);
    }

    /** Returns the first broken rule, or null when the entity looks normal (or the same rule was reported recently). */
    private static Glitch observeId(String side, Object id, String type, double x, double y, double z,
                                       double vx, double vy, double vz, boolean living, double health, double maxHealth,
                                       boolean alive, int tickCount, long nowNs) {
        int[] epochRef = EPOCH.get(side);
        if (epochRef == null) { epochRef = new int[] {1}; EPOCH.put(side, epochRef); }
        final int epoch = epochRef[0];
        Map<Object, Track> tracks = TRACKS.computeIfAbsent(side, k -> new HashMap<>());
        Track track = tracks.get(id);
        if (track == null) { track = new Track(); tracks.put(id, track); }
        boolean duplicate = track.epoch == epoch;
        track.epoch = epoch;
        boolean known = track.ns != 0;
        Glitch found = null;

        double speedPerSecond = Math.sqrt(vx * vx + vy * vy + vz * vz) * 20.0;
        double moved = known ? Math.sqrt(sq(x - track.x) + sq(y - track.y) + sq(z - track.z)) : 0.0;
        int ticks = known ? tickCount - track.tick : 0;

        if (!finite(x) || !finite(y) || !finite(z)) {
            found = new Glitch("nan_position", "pos_not_finite");
        } else if (duplicate) {
            found = new Glitch("duplicate_uuid", "same_uuid_twice_in_one_scan");
        } else if (living && alive && (Double.isNaN(health) || health < 0.0 || (maxHealth > 0.0 && health > maxHealth + 0.01))) {
            found = new Glitch("health_impossible", "health=" + round(health) + " max_health=" + round(maxHealth));
        } else if (finite(speedPerSecond) && speedPerSecond > MAX_SPEED_BLOCKS_PER_SECOND) {
            found = new Glitch("velocity_impossible", "speed_blocks_per_s=" + round(speedPerSecond));
        } else if (known && !"minecraft:player".equals(type) && ticks >= 0 && moved / Math.max(1, ticks) > MAX_JUMP_BLOCKS_PER_TICK) {
            found = new Glitch("position_jump", "moved_blocks=" + round(moved) + " ticks=" + Math.max(1, ticks));
        } else if (known && alive && ticks == 0 && moved > 0.05 && nowNs - track.ns >= 900_000_000L) {
            track.frozen++;
            if (track.frozen >= FROZEN_SCANS) found = new Glitch("tick_frozen", "moved_blocks=" + round(moved) + " tick_count=" + tickCount);
        } else if (ticks != 0) {
            track.frozen = 0;
        }

        if (finite(x) && finite(y) && finite(z)) { track.x = x; track.y = y; track.z = z; }
        if (!known || ticks != 0 || nowNs - track.ns >= 900_000_000L) { track.tick = tickCount; track.ns = nowNs; }
        if (track.ns == 0) track.ns = nowNs;

        if (found == null) return null;
        String limitKey = side + "|" + id + "|" + found.rule();
        Long last = LAST_REPORT.get(limitKey);
        if (last != null && nowNs - last < REPEAT_NS) return null;
        if (reports >= MAX_REPORTS) {
            // audit L17: the cap used to be silent - say once that detection stopped
            if (!limitReported) {
                limitReported = true;
                return new Glitch("report_limit", "max_reports_reached=" + MAX_REPORTS
                        + " further_glitches_are_not_reported_until_the_session_resets");
            }
            return null;
        }
        LAST_REPORT.put(limitKey, nowNs);
        reports++;
        return found;
    }

    private static boolean finite(double v) { return !Double.isNaN(v) && !Double.isInfinite(v); }
    private static double sq(double v) { return v * v; }
    private static String round(double v) { return Double.isNaN(v) ? "NaN" : String.format(java.util.Locale.ROOT, "%.2f", v); }
}
