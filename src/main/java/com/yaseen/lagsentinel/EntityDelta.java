package com.yaseen.lagsentinel;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Delta logging for entities that appear in many consecutive records (attacks, damage, projectile impacts, item use).
 * The first record that mentions an entity carries its full description; every later record carries only the identity
 * (type, id, uuid) plus the fields that changed since the entity was last described. A full description is repeated
 * after {@link #FULL_EVERY_MS} so a reader who starts in the middle of a log still finds a baseline, and always when the
 * entity is dead. Entities that stand still and keep their health produce a one-token reference instead of ~400 bytes.
 */
final class EntityDelta {
    private static final long FULL_EVERY_MS = 60_000L;
    private static final int MAX_TRACKED = 4096;
    private static final double MOVE_EPSILON_SQ = 0.25; // half a block

    private static final Map<UUID, State> STATES = new LinkedHashMap<UUID, State>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<UUID, State> eldest) { return size() > MAX_TRACKED; }
    };
    private static long session = -1L;

    private EntityDelta() {}

    static synchronized String describe(Entity e) {
        if (!DiagnosticsConfig.deltaLogging()) return LagSentinel.entityDescription(e);
        long current = DiagnosticsLog.sessionId();
        if (current != session) { STATES.clear(); session = current; }
        long now = System.currentTimeMillis();
        UUID id = e.getUUID();
        State previous = STATES.get(id);
        boolean living = e instanceof LivingEntity;
        float health = living ? ((LivingEntity) e).getHealth() : 0f;
        boolean alive = e.isAlive() && (!living || health > 0f);
        if (previous == null || !alive || now - previous.fullAtMs >= FULL_EVERY_MS) {
            String full = LagSentinel.entityDescription(e);
            STATES.put(id, new State(e.getX(), e.getY(), e.getZ(), health, alive, e.onGround(), e.getVehicle() == null ? -1 : e.getVehicle().getId(), now));
            return full;
        }
        StringBuilder sb = new StringBuilder(96);
        sb.append("type=").append(LagSentinel.entityTypeId(e)).append(" delta=true");
        double dx = e.getX() - previous.x, dy = e.getY() - previous.y, dz = e.getZ() - previous.z;
        boolean changed = false;
        if (dx * dx + dy * dy + dz * dz >= MOVE_EPSILON_SQ) {
            sb.append(" movement_changed=true");
            previous.x = e.getX(); previous.y = e.getY(); previous.z = e.getZ();
            changed = true;
        }
        if (living && Math.abs(health - previous.health) >= 0.01f) {
            sb.append(" health=").append(fmt(health)).append(" health_was=").append(fmt(previous.health));
            previous.health = health;
            changed = true;
        }
        if (e.onGround() != previous.onGround) {
            sb.append(" on_ground=").append(e.onGround());
            previous.onGround = e.onGround();
            changed = true;
        }
        int vehicle = e.getVehicle() == null ? -1 : e.getVehicle().getId();
        if (vehicle != previous.vehicle) {
            sb.append(" vehicle_changed=true");
            previous.vehicle = vehicle;
            changed = true;
        }
        if (!changed) sb.append(" unchanged=true");
        sb.append(" full_ms_ago=").append(now - previous.fullAtMs);
        return sb.toString();
    }

    /** Forget an entity that left the world, so a later entity reusing nothing of it starts with a full description. */
    static synchronized void forget(Entity e) { STATES.remove(e.getUUID()); }

    private static String fmt(double v) { return String.format(java.util.Locale.ROOT, "%.2f", v); }

    private static final class State {
        double x, y, z;
        float health;
        boolean alive, onGround;
        int vehicle;
        final long fullAtMs;
        State(double x, double y, double z, float health, boolean alive, boolean onGround, int vehicle, long fullAtMs) {
            this.x = x; this.y = y; this.z = z; this.health = health; this.alive = alive; this.onGround = onGround;
            this.vehicle = vehicle; this.fullAtMs = fullAtMs;
        }
    }
}
