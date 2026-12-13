package com.yaseen.lagsentinel;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Event aggregation for repeated damage. A burst is the same target taking the same kind of damage from the same
 * kind of source over and over (a skeleton standing in a cactus, a drowned suffocating in a wall, a turret
 * peppering one target). The first event of a burst is logged in full; the repeats are counted and written as one
 * LIVING_ATTACK_SUMMARY / LIVING_DAMAGE_SUMMARY line every five seconds and when the burst goes quiet.
 *
 * Never folded: anything caused by a player, explosions, lethal or heavy hits, and the death itself (the open
 * bursts of a target are written out right before its death record).
 *
 * 1.0.0 privacy: the burst summary no longer carries the nearest player and what they held
 * (near_player= / player_item=) - that described the player, not the damage.
 */
final class CombatLogAggregator {
    private static final long REPORT_EVERY_NS = 5_000_000_000L;
    private static final long QUIET_NS = 1_000_000_000L;
    private static final Map<String, Burst> BURSTS = new HashMap<>();
    private static long session = -1L;

    private CombatLogAggregator() {}

    /**
     * Loads this class during mod init. The JVM shutdown hook calls {@link #flushAll(long)}, and at
     * shutdown the mod class loader may already be closed; loading the class while it is open
     * prevents a NoClassDefFoundError in the hook.
     */
    static void eagerLoad() {}

    /** True = log this event in full; false = it was folded into a burst. */
    static synchronized boolean accept(String kind, String side, LivingEntity target, DamageSource source, double amount, long now) {
        ensureSession();
        Entity causing = source.getEntity();
        if (causing instanceof Player) return true;
        String type = sourceType(source);
        if (type.contains("explosion")) return true;
        float health = target.getHealth();
        if (amount >= health || amount >= 10.0 || amount >= target.getMaxHealth() * 0.3) {
            flushTarget(target.getUUID().toString(), now);
            return true;
        }
        String causingType = causing == null ? "none" : LagSentinel.entityTypeId(causing);
        String key = kind + "|" + side + "|" + target.getUUID() + "|" + type + "|" + causingType;
        Burst burst = BURSTS.get(key);
        if (burst == null) {
            BURSTS.put(key, new Burst(kind, side, target.getUUID().toString(), LagSentinel.entityTypeId(target),
                    type, causingType, now, health));
            return true;
        }
        burst.lastNs = now;
        burst.total += amount;
        burst.max = Math.max(burst.max, amount);
        burst.repeats++;
        burst.lastHealth = health;
        if (now - burst.lastReportNs >= REPORT_EVERY_NS) {
            emit(burst, now);
            burst.lastReportNs = now;
            burst.repeats = 0;
            burst.total = 0;
            burst.max = 0;
        }
        return false;
    }

    /** Called once per second from the heartbeat: bursts that went quiet are written out and closed. */
    static synchronized void flush(long now) {
        ensureSession();
        Iterator<Map.Entry<String, Burst>> it = BURSTS.entrySet().iterator();
        while (it.hasNext()) {
            Burst b = it.next().getValue();
            if (now - b.lastNs < QUIET_NS) continue;
            if (b.repeats > 0) emit(b, now);
            it.remove();
        }
    }

    /** Writes and closes every open burst of one target; used before its death record. */
    static synchronized void flushTarget(String uuid, long now) {
        Iterator<Map.Entry<String, Burst>> it = BURSTS.entrySet().iterator();
        while (it.hasNext()) {
            Burst b = it.next().getValue();
            if (!b.uuid.equals(uuid)) continue;
            if (b.repeats > 0) emit(b, now);
            it.remove();
        }
    }

    /** Writes everything still open (session end). */
    static synchronized void flushAll(long now) {
        for (Burst b : BURSTS.values()) if (b.repeats > 0) emit(b, now);
        BURSTS.clear();
    }

    private static String sourceType(DamageSource source) {
        return source.typeHolder().unwrapKey().map(k -> k.identifier().toString()).orElse("unknown");
    }

    private static void emit(Burst b, long now) {
        String label = "attack".equals(b.kind) ? "LIVING_ATTACK_SUMMARY" : "LIVING_DAMAGE_SUMMARY";
        DiagnosticsLog.log(label + " side=" + b.side + " target_type=" + b.targetType
                + " source=" + b.source + " causing_type=" + b.causingType + " repeats=" + b.repeats
                + " accumulated_damage=" + fmt(b.total) + " max_single=" + fmt(b.max)
                + " target_health_first=" + fmt(b.firstHealth) + " target_health_now=" + fmt(b.lastHealth)
                + " window_ms=" + ((now - b.firstNs) / 1_000_000L)
                + " note=repeated_damage_aggregated");
    }

    private static String fmt(double v) { return String.format(java.util.Locale.ROOT, "%.2f", v); }

    private static void ensureSession() {
        long current = DiagnosticsLog.sessionId();
        if (current != session) { BURSTS.clear(); session = current; }
    }

    private static final class Burst {
        final String kind, side, uuid, targetType, source, causingType;
        final long firstNs;
        final float firstHealth;
        long lastNs, lastReportNs;
        float lastHealth;
        double total, max;
        int repeats;

        Burst(String kind, String side, String uuid, String targetType, String source, String causingType, long now,
              float health) {
            this.kind = kind; this.side = side; this.uuid = uuid; this.targetType = targetType; this.source = source;
            this.causingType = causingType; this.firstNs = now; this.lastNs = now; this.lastReportNs = now;
            this.firstHealth = health; this.lastHealth = health;
        }
    }
}
