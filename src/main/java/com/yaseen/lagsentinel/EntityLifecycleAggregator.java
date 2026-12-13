package com.yaseen.lagsentinel;

import net.minecraft.world.entity.Entity;
import java.util.HashMap;
import java.util.Map;

/** Aggregates only the known high-volume decorative marker entity type. */
final class EntityLifecycleAggregator {
    private static final Map<String, Counts> COUNTS = new HashMap<>();
    private static long session = -1L;

    private EntityLifecycleAggregator() {}

    static synchronized boolean shouldAggregate(Entity entity) {
        return "minecraft:armor_stand".equals(LagSentinel.entityTypeId(entity));
    }

    static synchronized void record(String side, String dimension, Entity entity, boolean join) {
        ensureSession();
        String key = side + "|" + dimension + "|" + LagSentinel.entityTypeId(entity);
        Counts c = COUNTS.computeIfAbsent(key, k -> new Counts());
        if (join) c.joins++; else c.leaves++;
    }

    static synchronized void flush(String side) {
        ensureSession();
        COUNTS.entrySet().removeIf(entry -> {
            if (!entry.getKey().startsWith(side + "|")) return false;
            Counts c = entry.getValue();
            if (c.joins != 0 || c.leaves != 0) {
                String[] p = entry.getKey().split("\\|", 3);
                DiagnosticsLog.log("ENTITY_LIFECYCLE_SUMMARY side=" + p[0] + " dimension=" + p[1]
                        + " type=" + p[2] + " joins=" + c.joins + " leaves=" + c.leaves
                        + " reason=high_volume_static_entity");
            }
            return true;
        });
    }

    private static void ensureSession() {
        long current = DiagnosticsLog.sessionId();
        if (current != session) { COUNTS.clear(); session = current; }
    }

    private static final class Counts { int joins, leaves; }
}
