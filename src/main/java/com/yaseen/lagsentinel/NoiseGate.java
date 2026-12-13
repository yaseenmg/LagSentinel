package com.yaseen.lagsentinel;

import java.util.Set;

/**
 * Keeps ordinary gameplay out of the log (1.19.2).
 *
 * <p>A sound playing, the entity count of a quiet second: none of it explains a freeze. Earlier sessions had
 * a few thousand such records that made the hundreds that matter harder to find.
 *
 * <p>Rule: those records are written only when something actually happened around them - a hitch, a stall, a
 * freeze or an incident within the last second. Otherwise they are dropped and counted (POLICY_STATS stays
 * honest about how many were suppressed), so "nothing happened here" is true in the log instead of being
 * buried under normal play.
 *
 * <p>1.0.0 privacy: the player-action records (BLOCK_BREAK, BLOCK_PLACE, the three PLAYER_*_CLICK
 * records) and the player snapshots were removed entirely, so they are no longer part of this gate.
 */
final class NoiseGate {
    /** Records that only matter next to an incident. */
    private static final Set<String> QUIET = Set.of(
            "SOUND_PLAY", "ENTITY_POPULATION", "ENTITY_SNAPSHOT", "WORLD_SNAPSHOT");

    private static volatile long lastHitchNs;

    private NoiseGate() {}

    /** A hitch or incident label is proof that the second around it is worth keeping. */
    static boolean isIncidentLabel(String label) {
        return label.contains("HITCH") || label.contains("STALL") || label.contains("FREEZE")
                || label.startsWith("SLOW_") || label.contains("INCIDENT");
    }

    static void markHitch() {
        lastHitchNs = System.nanoTime();
    }

    /** True when this record belongs to normal play and no incident is anywhere near it. */
    static boolean shouldDrop(String label) {
        if (label == null || !QUIET.contains(label)) return false;
        long last = lastHitchNs;
        return last == 0L || System.nanoTime() - last > 1_000_000_000L;
    }

    static boolean armed() {
        return lastHitchNs != 0L;
    }

    /** Test support. */
    static void resetForTest() {
        lastHitchNs = 0L;
    }
}
