package com.yaseen.lagsentinel;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.StringJoiner;

/**
 * The per-side workload census the other 1.10.0 systems read (entities, chunks). Every one-second scan
 * already walks the entities; this class turns that walk into a bounded picture: how many entities are
 * alive, which mod namespace owns them (registration evidence, never spawn proof), which types dominate,
 * how many chunks are loaded per dimension and how many chunk load events arrived.
 *
 * Records written (at most one pair per 30 s per side):
 * <ul>
 * <li>{@code ENTITY_CENSUS} — entities, growth over the window, top mod namespaces by entities, top types,
 *     chunk load events of the last 60 s.</li>
 * <li>{@code CHUNK_CENSUS} (server only, at most 4 dimensions) — loaded chunks per dimension with the chunk
 *     load event candidates of {@link ChunkProvenanceTracker} and the honest note that stack presence is not
 *     request evidence.</li>
 * </ul>
 *
 * Pure Java and bounded; feeds {@link CapacityAssessor} (scene size) and {@link MemoryChurnTracker}
 * (workload growth that justifies a heap rise). The per-side maps are strictly separated, so a single
 * player session never mixes its client scan into the server numbers.
 *
 * <p><b>Lock order (audit C1):</b> this class's monitor is a LEAF. No method ever calls
 * {@link DiagnosticsLog} (or any other subsystem) while holding it: {@link #endScan} builds the census
 * text under the monitor and logs it after leaving the block. Callers may therefore hold their own
 * monitor and take this one (CapacityAssessor, RetentionTrend, WarningSystem do), and the reverse edge
 * that used to close a deadlock cycle no longer exists.
 */
final class WorkloadCensus {
    /** One census pair per side per this interval. */
    static final long CENSUS_INTERVAL_NS = 30_000_000_000L;
    private static final long DELTA_WINDOW_NS = 120_000_000_000L;
    private static final int TOP_LIMIT = 5;
    private static final int MAX_DIMENSIONS = 4;

    /** Instant workload picture of one side. */
    record Snapshot(long entities, long loadedChunks, long chunkLoads60s) {}

    /** Growth of one side over a window. */
    record Delta(long entityGrowth, long chunkLoads) {}

    private static final class Side {
        final Map<String, Integer> byMod = new HashMap<>();
        final Map<String, Integer> byType = new HashMap<>();
        final Map<String, Integer> loadedChunksByDimension = new HashMap<>();
        final Deque<long[]> totals = new ArrayDeque<>();     // {ns, entities of that scan}
        final Deque<long[]> chunkLoadMarks = new ArrayDeque<>(); // {ns, cumulativeChunkLoads}
        long cumulativeChunkLoads;
        long lastCensusNs;
        int scanTotal;
    }

    private static final Map<String, Side> SIDES = new HashMap<>();
    private static long session = -1L;

    private WorkloadCensus() {}

    private static Side side(String name) {
        return SIDES.computeIfAbsent(name == null ? "unknown" : name, k -> new Side());
    }

    private static void reset() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        SIDES.clear();
    }

    /** Test hook. */
    static synchronized void resetForTest() {
        session = DiagnosticsLog.sessionId();
        SIDES.clear();
    }

    /** Start of one scan: clears the per-scan accumulators of this side. */
    static synchronized void beginScan(String sideName) {
        reset();
        Side s = side(sideName);
        s.byMod.clear();
        s.byType.clear();
        s.scanTotal = 0;
    }

    /** One scanned entity: cheap bounded counters, no allocation beyond the first map entry per key. */
    static synchronized void countEntity(String sideName, String type) {
        Side s = side(sideName);
        s.scanTotal++;
        s.byMod.merge(namespace(type), 1, Integer::sum);
        s.byType.merge(type == null ? "unknown" : type, 1, Integer::sum);
    }

    /** Server only: the loaded chunk count of one dimension, from the second snapshot. */
    static synchronized void setLoadedChunks(String sideName, String dimension, int loadedChunks) {
        reset();
        side(sideName).loadedChunksByDimension.put(dimension == null ? "unknown" : dimension, loadedChunks);
    }

    /** One chunk load event (server): a cumulative counter, pushed into the window at the next scan end. */
    static synchronized void recordChunkLoad(String sideName) {
        reset();
        side(sideName).cumulativeChunkLoads++;
    }

    /** End of one scan: remembers the total and writes the census pair when its interval elapsed.
     *  The text is prepared under the monitor and logged OUTSIDE it (lock order: this monitor is a leaf). */
    static void endScan(String sideName, long nowNs) {
        CensusJob job = null;
        synchronized (WorkloadCensus.class) {
            reset();
            Side s = side(sideName);
            s.totals.addLast(new long[] {nowNs, s.scanTotal});
            s.chunkLoadMarks.addLast(new long[] {nowNs, s.cumulativeChunkLoads});
            while (s.totals.size() > 130 || (!s.totals.isEmpty() && nowNs - s.totals.peekFirst()[0] > DELTA_WINDOW_NS + 2_000_000_000L))
                s.totals.removeFirst();
            while (s.chunkLoadMarks.size() > 130 || (!s.chunkLoadMarks.isEmpty() && nowNs - s.chunkLoadMarks.peekFirst()[0] > DELTA_WINDOW_NS + 2_000_000_000L))
                s.chunkLoadMarks.removeFirst();
            if (DiagnosticsConfig.periodicCensus() && (s.lastCensusNs == 0L || nowNs - s.lastCensusNs >= CENSUS_INTERVAL_NS)) {
                s.lastCensusNs = nowNs;
                long[] oldest = s.totals.isEmpty() ? null : s.totals.peekFirst();
                long growth = oldest == null ? 0L : Math.max(0L, s.scanTotal - oldest[1]);
                job = new CensusJob(sideName, s.scanTotal, growth,
                        new HashMap<>(s.byMod), new HashMap<>(s.byType), new HashMap<>(s.loadedChunksByDimension),
                        chunkLoadsOver(s, 60_000_000_000L, nowNs), nowNs);
            }
        }
        if (job != null) emitCensus(job);
    }

    /** Immutable copy of one side's census figures, made under the monitor and rendered outside it. */
    private record CensusJob(String sideName, int scanTotal, long growth, Map<String, Integer> byMod,
                             Map<String, Integer> byType, Map<String, Integer> loadedChunks,
                             long chunkLoads60s, long nowNs) {}

    /** Instant picture of one side for the capacity assessor; zeroed figures before the first scan. */
    static synchronized Snapshot snapshot(String sideName) {
        reset();
        Side s = side(sideName);
        long loadedChunks = 0L;
        for (int count : s.loadedChunksByDimension.values()) loadedChunks += count;
        return new Snapshot(s.scanTotal, loadedChunks, chunkLoadsOver(s, 60_000_000_000L, Long.MAX_VALUE));
    }

    /** Entity and chunk load growth of one side since fromNs (for the churn correlation). */
    static synchronized Delta deltaSince(String sideName, long fromNs, long toNs) {
        reset();
        Side s = side(sideName);
        long firstEntities = -1L, lastEntities = 0L;
        for (long[] mark : s.totals) {
            if (mark[0] < fromNs || mark[0] > toNs) continue;
            if (firstEntities < 0L) firstEntities = mark[1];
            lastEntities = mark[1];
        }
        long firstLoads = -1L, lastLoads = 0L;
        for (long[] mark : s.chunkLoadMarks) {
            if (mark[0] < fromNs || mark[0] > toNs) continue;
            if (firstLoads < 0L) firstLoads = mark[1];
            lastLoads = mark[1];
        }
        long entityGrowth = firstEntities < 0L ? 0L : Math.max(0L, lastEntities - firstEntities);
        long chunkLoads = firstLoads < 0L ? Math.max(0L, lastLoads) : Math.max(0L, lastLoads - firstLoads);
        return new Delta(entityGrowth, chunkLoads);
    }

    private static long chunkLoadsOver(Side s, long windowNs, long nowNs) {
        if (s.chunkLoadMarks.isEmpty()) return 0L;
        // a reference of Long.MAX_VALUE means "relative to the newest mark" (the instant snapshot path)
        long reference = nowNs == Long.MAX_VALUE ? s.chunkLoadMarks.peekLast()[0] : nowNs;
        long cutoff = reference - windowNs;
        long oldest = -1L, newest = -1L;
        for (long[] mark : s.chunkLoadMarks) {
            if (mark[0] < cutoff) continue;
            if (oldest < 0L) oldest = mark[1];
            newest = mark[1];
        }
        if (oldest < 0L) return 0L;
        return Math.max(0L, newest - oldest);
    }

    private static void emitCensus(CensusJob job) {
        DiagnosticsLog.log("ENTITY_CENSUS side=" + job.sideName + " entities=" + job.scanTotal
                + " growth_120s=" + job.growth
                + " top_mods_by_entities=" + top(job.byMod)
                + " top_types=" + top(job.byType)
                + " chunk_loads_60s=" + job.chunkLoads60s
                + " mod_basis=entity_type_namespace_registration_not_spawn_proof");
        if ("server".equals(job.sideName) && !job.loadedChunks.isEmpty()) {
            int written = 0;
            for (Map.Entry<String, Integer> dimension : job.loadedChunks.entrySet()) {
                if (written++ >= MAX_DIMENSIONS) break;
                String modTickets = ChunkTicketProbe.modTicketsSummary(dimension.getKey());
                String types = ChunkTicketProbe.typesSummary(dimension.getKey());
                String state = ChunkTicketProbe.probeState(dimension.getKey());
                String ownerPresence = ChunkTicketProbe.ownerPresenceSummary(dimension.getKey(), job.nowNs);
                boolean modOwned = !"none".equals(modTickets);
                boolean playerDriven = types.contains("player:");
                DiagnosticsLog.log("CHUNK_CENSUS side=server dimension=" + DiagnosticsLog.clean(dimension.getKey())
                        + " loaded_chunks=" + dimension.getValue()
                        + " chunk_lifecycle=" + ChunkLifecycleTracker.summary(dimension.getKey(), job.nowNs)
                        + " chunk_load_event_candidates=" + ChunkProvenanceTracker.candidates(dimension.getKey())
                        + " ticket_types=" + types
                        + " mod_tickets=" + modTickets
                        + " mod_ticket_presence=" + ownerPresence
                        + " ticket_probe_state=" + state
                        + " tickets_scanned=" + ChunkTicketProbe.scannedCount(dimension.getKey())
                        + " tickets_scan_truncated=" + ChunkTicketProbe.scanTruncated(dimension.getKey())
                        + " ticket_types_truncated=" + ChunkTicketProbe.typesTruncated(dimension.getKey())
                        + " ticket_owners_truncated=" + ChunkTicketProbe.ownersTruncated(dimension.getKey())
                        + (playerDriven ? " ticket_note=player_tickets_mean_view_distance_streaming_not_a_mod" : "")
                        + ("ok".equals(state) || "disabled_by_config".equals(state) || "not_run_yet".equals(state)
                                ? "" : " ticket_probe=" + state)
                        + " note=" + (modOwned
                                ? "mod_tickets_name_their_owner_owner_presence_age_is_not_individual_ticket_age"
                                : "stack_presence_is_not_request_evidence"));
            }
        }
    }

    private static String top(Map<String, Integer> counts) {
        if (counts.isEmpty()) return "none";
        StringJoiner join = new StringJoiner(",");
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(TOP_LIMIT)
                .forEach(e -> join.add(e.getKey() + "=" + e.getValue()));
        return join.toString();
    }

    private static String namespace(String type) {
        if (type == null) return "unknown";
        int colon = type.indexOf(':');
        return colon > 0 ? type.substring(0, colon) : type;
    }
}
