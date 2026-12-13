package com.yaseen.lagsentinel;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Continuous one-second scans, meaningful disk deltas, and bounded immutable pre-incident context.
 * No live Minecraft entity references are exposed to watchdog threads.
 */
final class EntitySnapshotTracker {
    private static final long SUMMARY_NS = 30_000_000_000L;
    private static final long HISTORY_NS = 5_000_000_000L;
    private static final int MAX_HISTORY_ENTITIES = 2048;
    private static final Map<String, EntitySnapshotTracker> TRACKERS = new ConcurrentHashMap<>();
    private static final java.util.concurrent.ThreadPoolExecutor CONTEXT_WRITER = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(2), task -> {
                Thread thread = new Thread(task, "LagSentinel-EntityContext");
                thread.setDaemon(true); thread.setPriority(Thread.MIN_PRIORITY + 2); return thread;
            });
    private final Map<String, EntitySample> anchors = new HashMap<>();
    private final Map<String, Integer> missing = new HashMap<>();
    private final Set<String> seen = new HashSet<>();
    private final Map<String, Integer> population = new HashMap<>();
    private final Map<String, Integer> reportedPopulation = new HashMap<>();
    /** dimension -> packed chunk position -> entity count, without building a string per entity. */
    private final Map<String, Map<Long, int[]>> chunkCounts = new HashMap<>();
    /** dimension -> type -> "dimension|type", so the population key is not rebuilt for every entity. */
    private final Map<String, Map<String, String>> populationKeys = new HashMap<>();
    private final Deque<Snapshot> history = new ArrayDeque<>();
    private List<EntitySample> scanSamples = new ArrayList<>();
    private volatile String lastSummary = "no_scan_yet";
    private long sequence, scanNs, lastSummaryNs, lastHotspotNs, changed, ticks, gone, lastIncidentNs;
    private boolean summaryDue, keyframe;

    void reset() {
        anchors.clear(); missing.clear(); seen.clear(); population.clear(); reportedPopulation.clear();
        lastSummaryNs = lastHotspotNs = sequence = 0;
        lastSummary = "no_scan_yet";
        synchronized (history) { history.clear(); lastIncidentNs = 0; }
    }

    void begin(String side, long nowNanos, String worldSummary) {
        TRACKERS.put(side, this);
        WorkloadCensus.beginScan(side);
        SelfSupervisor.run("entity_lifecycle_monitor", () -> EntityLifecycleMonitor.beginScan(side));
        scanNs = nowNanos; sequence++;
        seen.clear(); population.clear(); chunkCounts.clear(); scanSamples = new ArrayList<>();
        changed = ticks = gone = 0;
        summaryDue = lastSummaryNs == 0 || nowNanos - lastSummaryNs >= SUMMARY_NS;
        keyframe = summaryDue && DiagnosticsConfig.verboseEntities();
        if (summaryDue || DiagnosticsConfig.verboseEntities())
            if (!DiagnosticsLog.dropped("ENTITY_SNAPSHOT_BEGIN")) DiagnosticsLog.log("ENTITY_SNAPSHOT_BEGIN side=" + side + " seq=" + sequence
                    + " scan_interval_s=1 report_interval_s=30 mode=" + (keyframe ? "FULL_KEYFRAME" : "MEANINGFUL_DELTA")
                    + " " + worldSummary);
    }

    void record(String side, Entity entity) {
        String dim = LagSentinel.dimensionId(entity.level());
        String type = LagSentinel.entityTypeId(entity);
        if (entity instanceof Player) {
            WorkloadCensus.countEntity(side, type);
            return;
        }
        // per-side entity census (1.10.0): bounded counters the capacity verdicts and the churn
        // correlation read; one map merge per entity, no allocation on the hot path
        WorkloadCensus.countEntity(side, type);
        // Mod-agnostic lifecycle tracking: learn this entity type's real removal pattern, not its name.
        SelfSupervisor.run("entity_lifecycle_monitor", () -> EntityLifecycleMonitor.observed(side, dim, type, entity.getUUID(), entity.tickCount, scanNs));
        String key = dim + "|" + entity.getUUID();
        seen.add(key); missing.remove(key);
        Map<String, String> byType = populationKeys.computeIfAbsent(dim, k -> new HashMap<>());
        String populationKey = byType.get(type);
        if (populationKey == null) {
            populationKey = dim + "|" + type;
            byType.put(type, populationKey);
        }
        population.merge(populationKey, 1, Integer::sum);
        var chunk = entity.chunkPosition();
        long packedChunk = ((long) chunk.x() << 32) | (chunk.z() & 0xffffffffL);
        chunkCounts.computeIfAbsent(dim, k -> new HashMap<>()).computeIfAbsent(packedChunk, k -> new int[1])[0]++;
        long signature = LagSentinel.entityChangeFingerprint(entity);
        EntitySample sample = null;
        if (DiagnosticsConfig.legacyPreIncidentHistory() && scanSamples.size() < MAX_HISTORY_ENTITIES) {
            sample = newSample(key, type, signature, entity);
            scanSamples.add(sample);
        }
        AreaEntityMonitor.capture(side, entity);
        EntitySample old = anchors.get(key);
        double threshold = DiagnosticsConfig.entityMovementBlocks();
        boolean moved = false;
        if (old != null) {
            double dx = entity.getX() - old.x, dy = entity.getY() - old.y, dz = entity.getZ() - old.z;
            moved = dx * dx + dy * dy + dz * dz >= threshold * threshold;
        }
        boolean significant = old == null || old.signature != signature || moved;
        if (significant || keyframe) {
            if (DiagnosticsConfig.logEntityStates() && DiagnosticsConfig.verboseEntities()) {
                if (!DiagnosticsLog.dropped("ENTITY_STATE")) DiagnosticsLog.log("ENTITY_STATE side=" + side + " seq=" + sequence + " change="
                        + (old == null ? "new_or_reloaded" : keyframe ? "keyframe" : moved ? "movement_threshold" : "meaningful_state_changed")
                        + " dimension=" + dim + " " + LagSentinel.entityDescription(entity));
                changed++;
                // movement is relative to the last WRITTEN position, not the last scan
                anchors.put(key, sample != null ? sample : newSample(key, type, signature, entity));
            } else if (old == null) anchors.put(key, sample != null ? sample : newSample(key, type, signature, entity));
        } else {
            ticks++;
            if (DiagnosticsConfig.verboseEntities() && DiagnosticsConfig.logEntityTicks())
                    if (!DiagnosticsLog.dropped("ENTITY_TICK")) DiagnosticsLog.log("ENTITY_TICK side=" + side + " seq=" + sequence + " dimension=" + dim
                        + " type=" + type + " tick_count=" + entity.tickCount);
        }
    }

    private static EntitySample newSample(String key, String type, long signature, Entity entity) {
        var motion = entity.getDeltaMovement();
        Entity vehicle = entity.getVehicle();
        return new EntitySample(key, type, signature, entity.tickCount,
                entity.getX(), entity.getY(), entity.getZ(),
                entity instanceof LivingEntity living ? living.getHealth() : Float.NaN,
                motion.x, motion.y, motion.z,
                entity.isAlive(), entity.onGround(), entity.isPassenger(),
                vehicle == null ? "none" : vehicle.getUUID().toString());
    }

    void end(String side) {
        SelfSupervisor.run("entity_lifecycle_monitor", () -> {
            for (EntityLifecycleMonitor.Anomaly anomaly : EntityLifecycleMonitor.scanEnd(side, scanNs)) {
                String detail = "dimension=" + anomaly.dimension() + " type=" + anomaly.type()
                        + " active=" + anomaly.active() + " overdue=" + anomaly.overdue()
                        + " observed_discard_age_p90_ticks=" + anomaly.p90Ticks()
                        + " comparison_threshold_ticks=" + anomaly.expectedTicks()
                        + " oldest_ticks=" + anomaly.oldestTicks() + " completed_discard_samples=" + anomaly.completedSamples()
                        + " sustained_scans=" + anomaly.sustainedScans()
                        + " basis=fresh_join_events_discard_events_and_full_census"
                        + " assessment=RETENTION_PATTERN_CANDIDATE natural_expiry_confirmed=false leak_confirmed=false cause_confirmed=false";
                DiagnosticsLog.log("ENTITY_LIFECYCLE_RETENTION side=" + side + " " + detail);
                WarningSystem.lifecycleRetention(side, anomaly.dimension() + "|" + anomaly.type(), detail, anomaly.severe());
            }
            if (summaryDue) {
                EntityLifecycleMonitor.Coverage c = EntityLifecycleMonitor.coverage(side);
                DiagnosticsLog.log("ENTITY_LIFECYCLE_COVERAGE side=" + side + " tracked=" + c.active()
                        + " learned_contexts=" + c.learnedContexts() + " tracking_rejected_total=" + c.rejected()
                        + " censored_total=" + c.censored() + " killed_excluded_total=" + c.killed()
                        + " untracked_removals_total=" + c.unobservedRemovals()
                        + " percentile_recomputations=" + c.percentileComputations()
                        + " counters_scope=session_all_sides complete=" + (c.rejected() == 0)
                        + " no_baseline_means_unknown=true missed_census_not_death=true");
            }
        });
        WorkloadCensus.endScan(side, scanNs);
        Iterator<Map.Entry<String, EntitySample>> it = anchors.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (seen.contains(entry.getKey())) continue;
            int n = missing.merge(entry.getKey(), 1, Integer::sum);
            // A missing scan is context, not proof of unload/death.  Keep only an aggregate;
            // one line per entity created large logs without adding a diagnosis.
            if (n == 11) gone++;
            if (n >= 60) { missing.remove(entry.getKey()); it.remove(); }
        }
        if (summaryDue) {
            if (gone > 0)
                DiagnosticsLog.log("ENTITY_NOT_IN_LOADED_SUMMARY side=" + side + " notices=" + gone
                        + " severity=CONTEXT_ONLY note=not_seen_in_scan_not_proof_of_error_or_death");
            Set<String> keys = new TreeSet<>(population.keySet());
            keys.addAll(reportedPopulation.keySet());
            for (String key : keys) {
                int count = population.getOrDefault(key, 0);
                int previousCount = reportedPopulation.getOrDefault(key, 0);
                if (reportedPopulation.containsKey(key) && reportedPopulation.get(key) == count) continue;
                String[] parts = key.split("\\|", 2);
                DiagnosticsLog.log("ENTITY_POPULATION side=" + side + " seq=" + sequence + " dimension=" + parts[0]
                        + " type=" + parts[1] + " count=" + count + " report_interval_s=30 changed_only=true");
                ModImpactTracker.recordEntityGrowth(side, parts[0], parts[1], previousCount, count);
            }
            reportedPopulation.clear(); reportedPopulation.putAll(population);
            if (DiagnosticsConfig.logEntityTicks() && !DiagnosticsConfig.verboseEntities())
                if (!DiagnosticsLog.dropped("ENTITY_TICK")) DiagnosticsLog.log("ENTITY_TICK side=" + side + " mode=AGGREGATE entities_seen=" + seen.size()
                        + " unchanged_this_scan=" + ticks + " note=tick_count_alone_never_triggers_ENTITY_STATE");
            lastSummaryNs = scanNs;
        }
        reportHotspot(side);
        lastSummary = "entities=" + seen.size() + " changed=" + changed + " top_types=" + topTypes();
        ModImpactTracker.emitPeriodic(side, scanNs);
        if (summaryDue || DiagnosticsConfig.verboseEntities())
            if (!DiagnosticsLog.dropped("ENTITY_SNAPSHOT_END")) DiagnosticsLog.log("ENTITY_SNAPSHOT_END side=" + side + " seq=" + sequence + " entities_seen=" + seen.size()
                    + " states_written=" + changed + " unchanged=" + ticks + " persistent_missing_notices=" + gone
                    + " keyframe=" + keyframe);
        if (DiagnosticsConfig.legacyPreIncidentHistory()) {
            Snapshot snapshot = new Snapshot(scanNs, List.copyOf(scanSamples), seen.size());
            synchronized (history) {
                history.addLast(snapshot);
                while (!history.isEmpty() && (history.size() > 11 || scanNs - history.peekFirst().ns > HISTORY_NS * 2)) history.removeFirst();
            }
        }
    }

    String summary() { return lastSummary; }

    static void awaitContext(long waitMs) {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        try {
            CONTEXT_WRITER.execute(done::countDown);
            done.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            DiagnosticsLog.log("INCIDENT_ENTITY_CONTEXT_PENDING_AT_SHUTDOWN bounded_pending_tasks=2");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    static void incident(String side, long onsetNs, long nowNs, String reason) {
        EntitySnapshotTracker tracker = TRACKERS.get(side);
        if (tracker != null && !DiagnosticsLog.dropped("HITCH_ENTITY_SUMMARY")) DiagnosticsLog.log("HITCH_ENTITY_SUMMARY side=" + side + " reason=" + reason
                + " " + tracker.summary() + " full_snapshots=start_and_end_once_per_incident");
        if (tracker != null && DiagnosticsConfig.legacyPreIncidentHistory() && nowNs - onsetNs >= 500_000_000L)
            tracker.dump(side, onsetNs, nowNs, reason);
        if (nowNs - onsetNs >= 100_000_000L || AreaEntityMonitor.pending(side))
            AreaEntityMonitor.completedHitch(side, onsetNs, nowNs, reason);
    }

    private void dump(String side, long onsetNs, long nowNs, String reason) {
        List<Snapshot> snapshots;
        synchronized (history) {
            // Avoid dumping the same rolling context on every hitch or both watchdogs.
            if (lastIncidentNs != 0 && nowNs - lastIncidentNs < HISTORY_NS) {
                DiagnosticsLog.log("INCIDENT_ENTITY_CONTEXT_REF side=" + side + " reason=" + reason
                        + " previous_context_ns=" + lastIncidentNs + " deduplicated=true");
                return;
            }
            snapshots = history.stream().filter(s -> s.ns > onsetNs - HISTORY_NS && s.ns <= onsetNs).toList();
            if (snapshots.size() > 5) snapshots = snapshots.subList(snapshots.size() - 5, snapshots.size());
            lastIncidentNs = nowNs;
        }
        final List<Snapshot> captured = List.copyOf(snapshots);
        long session = DiagnosticsLog.sessionId();
        try {
            CONTEXT_WRITER.execute(() -> {
                if (session != DiagnosticsLog.sessionId()) return;
                emitContext(side, onsetNs, nowNs, reason, captured, session);
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            DiagnosticsLog.log("INCIDENT_ENTITY_CONTEXT_SKIPPED side=" + side
                    + " reason=context_worker_busy bounded_pending_tasks=2");
        }
    }

    private void emitContext(String side, long onsetNs, long nowNs, String reason, List<Snapshot> snapshots, long session) {
        DiagnosticsLog.log("INCIDENT_ENTITY_CONTEXT_BEGIN side=" + side + " reason=" + reason
                + " context_ns=" + nowNs + " requested_pre_onset_s=5 scan_interval_s=1 snapshots=" + snapshots.size()
                + " pre_onset_context_available=" + !snapshots.isEmpty()
                + " complete_five_samples=" + (snapshots.size() == 5)
                + " max_entities_per_snapshot=" + MAX_HISTORY_ENTITIES + " note=context_not_causality");
        int written = 0, repeated = 0;
        Map<String, EntitySample> emitted = new HashMap<>();
        for (Snapshot snapshot : snapshots) {
            if (session != DiagnosticsLog.sessionId()) return;
            // Preserve actual sample age; missing pre-onset snapshots are reported, never fabricated.
            DiagnosticsLog.log("INCIDENT_ENTITY_SCAN side=" + side + " age_ms=" + Math.max(0, (nowNs - snapshot.ns) / 1_000_000)
                    + " relative_to_onset_ms=" + (snapshot.ns - onsetNs) / 1_000_000
                    + " entities_seen=" + snapshot.total + " captured=" + snapshot.samples.size()
                    + " truncated=" + (snapshot.total > snapshot.samples.size()));
            for (EntitySample sample : snapshot.samples) {
                EntitySample prior = emitted.get(sample.key);
                if (prior != null && prior.signature == sample.signature && prior.distanceSquared(sample) < 0.0001
                        && prior.vx == sample.vx && prior.vy == sample.vy && prior.vz == sample.vz
                        && prior.ground == sample.ground) {
                    repeated++; continue; // no duplicate full state merely because its tick counter advanced
                }
                emitted.put(sample.key, sample);
                if (!DiagnosticsLog.dropped("INCIDENT_ENTITY_STATE")) DiagnosticsLog.log("INCIDENT_ENTITY_STATE side=" + side + " sample_ns=" + snapshot.ns
                        + " type=" + sample.type + " health=" + sample.health + " tick_count=" + sample.tickCount
                        + " alive=" + sample.alive + " on_ground=" + sample.ground
                        + " passenger=" + sample.passenger + " has_vehicle=" + !"none".equals(sample.vehicle));
                written++;
            }
        }
        DiagnosticsLog.log("INCIDENT_ENTITY_CONTEXT_END side=" + side + " records=" + written + " unchanged_samples_aggregated=" + repeated);
    }

    private String topTypes() {
        Map<String, Integer> counts = new HashMap<>();
        population.forEach((key, count) -> counts.merge(key.substring(key.indexOf('|') + 1), count, Integer::sum));
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        StringJoiner join = new StringJoiner(",");
        sorted.stream().limit(3).forEach(e -> join.add(e.getKey() + "=" + e.getValue()));
        return sorted.isEmpty() ? "none" : join.toString();
    }

    private void reportHotspot(String side) {
        String bestDim = null;
        long bestChunk = 0L;
        int bestCount = 0;
        for (Map.Entry<String, Map<Long, int[]>> dimension : chunkCounts.entrySet()) {
            for (Map.Entry<Long, int[]> chunk : dimension.getValue().entrySet()) {
                if (chunk.getValue()[0] > bestCount) {
                    bestCount = chunk.getValue()[0]; bestDim = dimension.getKey(); bestChunk = chunk.getKey();
                }
            }
        }
        if (bestDim == null || bestCount < DiagnosticsConfig.hotspotThreshold()) return;
        if (lastHotspotNs != 0 && scanNs - lastHotspotNs < SUMMARY_NS) return;
        lastHotspotNs = scanNs;
        DiagnosticsLog.log("ENTITY_HOTSPOT side=" + side + " dimension=" + bestDim
                + " entities_in_chunk=" + bestCount + " top_types_in_world=" + topTypes()
                + " note=population_context_not_proof_of_lag_cause");
    }

    private static long fingerprint(String text) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < text.length(); i++) { h ^= text.charAt(i); h *= 0x100000001b3L; }
        return h;
    }
    private record Snapshot(long ns, List<EntitySample> samples, int total) {}
    private record EntitySample(String key, String type, long signature, int tickCount,
                                double x, double y, double z, float health,
                                double vx, double vy, double vz, boolean alive, boolean ground,
                                boolean passenger, String vehicle) {
        double distanceSquared(EntitySample other) {
            double dx=x-other.x, dy=y-other.y, dz=z-other.z;
            return dx*dx+dy*dy+dz*dz;
        }
    }
}
