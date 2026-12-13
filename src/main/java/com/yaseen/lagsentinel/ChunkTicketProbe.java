package com.yaseen.lagsentinel;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Chunk ticket attribution (1.10.1): who is forcing chunks to load and stay loaded?
 *
 * The 1.10.0 census counted loaded chunks and chunk load events, and its honest answer about the
 * requester was "stack presence is not request evidence" — the load events run on vanilla worker
 * threads, so the stacks never show the requester. The tickets ARE the request: every forced chunk
 * load on the server is driven by a ticket in the level's distance manager. Vanilla tickets
 * (player, portal, forced ...) are typed; on Forge, chunk tickets can additionally carry an owner
 * object whose {@code modId} field names the mod that asked. Fabric uses the same vanilla ticket
 * model without a mod-owner object, so on Fabric the type counts stay and the mod-owner counts are
 * honestly empty. This probe reads them once per second, per dimension, and the census publishes
 * the counts:
 *
 * <ul>
 * <li>{@code ticket_types=player:1300,forced:120} — the forcing sources by type name; a
 *     player-ticket count means view-distance streaming, not a mod.</li>
 * <li>{@code mod_tickets=chunky:120} — tickets whose owner object names a mod (Forge only). This is
 *     direct evidence: the mod registered the ticket itself, so the ticket names its own owner.</li>
 * </ul>
 *
 * Pure reflection with no Minecraft compile dependency, because a remapped 1.20.1 runtime renames
 * vanilla FIELDS while keeping official CLASS names. So nothing is looked up by name:
 * fields are found by declared type (the field whose type is the distance manager, the map field
 * whose values are tickets), ticket types are read through their {@code toString()}, and an
 * owner class that names a mod keeps its real {@code modId} field. Anything unexpected
 * degrades to {@code ticket_probe=unavailable reason=...} and the old stack-sampling evidence
 * stays as it was. Bounded: at most {@link #MAX_TICKETS_SCANNED} tickets per scan.
 */
final class ChunkTicketProbe {
    /** Cap per scan; thousands of player tickets must not make the second snapshot expensive. */
    static final int MAX_TICKETS_SCANNED = 8000;
    /** Bounded output per dimension. */
    private static final int MAX_TYPES = 12;

    private static long session = -1L;
    /** dimension -> {type name -> ticket count}. */
    private static final Map<String, Map<String, Long>> TYPES_BY_DIMENSION = new HashMap<>();
    /** dimension -> {mod id -> ticket count} (owner objects only; Fabric's vanilla tickets have none). */
    private static final Map<String, Map<String, Long>> MODS_BY_DIMENSION = new HashMap<>();
    /**
     * dimension -> owner id -> continuous owner presence. This tracks how long an owner has kept
     * at least one ticket visible across scans; it intentionally does NOT claim the same ticket object
     * survived for that duration.
     */
    private static final Map<String, Map<String, OwnerPresence>> OWNER_PRESENCE = new HashMap<>();
    private static final int MAX_TRACKED_OWNERS = 16;
    private static final class OwnerPresence {
        final long firstSeenNs;
        long lastSeenNs;
        long lastChangeNs;
        long currentCount;
        long peakCount;
        int consecutiveScans;
        OwnerPresence(long nowNs, long count) {
            firstSeenNs = nowNs;
            lastSeenNs = nowNs;
            lastChangeNs = nowNs;
            currentCount = count;
            peakCount = count;
            consecutiveScans = 1;
        }
        void update(long nowNs, long count) {
            if (count != currentCount) lastChangeNs = nowNs;
            currentCount = count;
            peakCount = Math.max(peakCount, count);
            lastSeenNs = nowNs;
            consecutiveScans++;
        }
    }
    private static final Map<String, Long> SCANNED_BY_DIMENSION = new HashMap<>();
    private static final Map<String, Boolean> TRUNCATED_BY_DIMENSION = new HashMap<>();
    private static final Map<String, Boolean> TYPES_TRUNCATED_BY_DIMENSION = new HashMap<>();
    private static final Map<String, Boolean> OWNERS_TRUNCATED_BY_DIMENSION = new HashMap<>();
    /** Probe outcome is dimension-scoped; a failed nether scan must not describe a successful overworld scan. */
    private static final Map<String, String> PROBE_STATE_BY_DIMENSION = new HashMap<>();
    /** Latest probe outcome, retained for legacy aggregate diagnostics/tests. */
    private static volatile String probeState = "not_run_yet";
    /** Reflection field cache: one entry per class, so repeated scans do not re-list fields. */
    private static final Map<Class<?>, Field[]> FIELDS = new HashMap<>();

    private ChunkTicketProbe() {}

    private static synchronized void reset() {
        long current = DiagnosticsLog.sessionId();
        if (current == session) return;
        session = current;
        TYPES_BY_DIMENSION.clear();
        MODS_BY_DIMENSION.clear();
        OWNER_PRESENCE.clear();
        SCANNED_BY_DIMENSION.clear();
        TRUNCATED_BY_DIMENSION.clear();
        TYPES_TRUNCATED_BY_DIMENSION.clear();
        OWNERS_TRUNCATED_BY_DIMENSION.clear();
        PROBE_STATE_BY_DIMENSION.clear();
        probeState = "not_run_yet";
    }

    /** Test hook. */
    static synchronized void resetForTest() {
        session = DiagnosticsLog.sessionId();
        TYPES_BY_DIMENSION.clear();
        MODS_BY_DIMENSION.clear();
        OWNER_PRESENCE.clear();
        SCANNED_BY_DIMENSION.clear();
        TRUNCATED_BY_DIMENSION.clear();
        TYPES_TRUNCATED_BY_DIMENSION.clear();
        OWNERS_TRUNCATED_BY_DIMENSION.clear();
        PROBE_STATE_BY_DIMENSION.clear();
        probeState = "not_run_yet";
    }

    /**
     * One scan of one dimension's chunk source (called from the server second snapshot).
     * {@code chunkSource} is the {@code ServerChunkCache}; everything inside is reached by reflection.
     */
    static synchronized void scan(String dimension, Object chunkSource) {
        scan(dimension, chunkSource, System.nanoTime());
    }

    /** Deterministic-time test hook. */
    static synchronized void scan(String dimension, Object chunkSource, long nowNs) {
        reset();
        String dim = dimension == null ? "unknown" : dimension;
        // stale counts are worse than no counts: clear this dimension before anything else
        TYPES_BY_DIMENSION.remove(dim);
        MODS_BY_DIMENSION.remove(dim);
        SCANNED_BY_DIMENSION.remove(dim);
        TRUNCATED_BY_DIMENSION.remove(dim);
        TYPES_TRUNCATED_BY_DIMENSION.remove(dim);
        OWNERS_TRUNCATED_BY_DIMENSION.remove(dim);
        if (!DiagnosticsConfig.chunkTicketProbe()) {
            OWNER_PRESENCE.remove(dim);
            setProbeState(dim, "disabled_by_config");
            return;
        }
        try {
            if (chunkSource == null) { OWNER_PRESENCE.remove(dim); setProbeState(dim, "unavailable_null_chunk_source"); return; }
            Object manager = fieldOfDeclaredType(chunkSource, "DistanceManager");
            if (manager == null) { OWNER_PRESENCE.remove(dim); setProbeState(dim, "unavailable_distance_manager_not_found"); return; }
            Map<?, ?> tickets = ticketMap(manager);
            if (tickets == null) { OWNER_PRESENCE.remove(dim); setProbeState(dim, "unavailable_ticket_map_not_found"); return; }
            Map<String, Long> types = new LinkedHashMap<>();
            Map<String, Long> mods = new LinkedHashMap<>();
            int scanned = 0;
            boolean truncated = false;
            outer: for (Object value : tickets.values()) {
                for (Object ticket : elements(value)) {
                    if (scanned >= MAX_TICKETS_SCANNED) { truncated = true; break outer; }
                    scanned++;
                    String type = ticketType(ticket);
                    types.merge(type == null ? "unknown" : DiagnosticsLog.clean(type), 1L, Long::sum);
                    String owner = ticketModOwner(ticket);
                    if (owner != null) mods.merge(owner, 1L, Long::sum);
                }
            }
            boolean typesTruncated = types.size() > MAX_TYPES;
            if (typesTruncated) {
                Map<String, Long> trimmed = new LinkedHashMap<>();
                long overflow = 0L;
                int kept = 0;
                for (Map.Entry<String, Long> entry : types.entrySet().stream()
                        .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                                .thenComparing(Map.Entry.comparingByKey())).toList()) {
                    if (kept++ < MAX_TYPES - 1) trimmed.put(entry.getKey(), entry.getValue());
                    else overflow += entry.getValue();
                }
                trimmed.put("truncated_more_types", overflow);
                types.clear();
                types.putAll(trimmed);
            }
            boolean ownersTruncated = mods.size() > MAX_TRACKED_OWNERS;
            if (ownersTruncated) {
                Map<String, Long> trimmed = new LinkedHashMap<>();
                mods.entrySet().stream()
                        .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                                .thenComparing(Map.Entry.comparingByKey()))
                        .limit(MAX_TRACKED_OWNERS)
                        .forEach(entry -> trimmed.put(entry.getKey(), entry.getValue()));
                mods.clear();
                mods.putAll(trimmed);
            }
            TYPES_BY_DIMENSION.put(dim, types);
            MODS_BY_DIMENSION.put(dim, mods);
            SCANNED_BY_DIMENSION.put(dim, (long) scanned);
            TRUNCATED_BY_DIMENSION.put(dim, truncated);
            TYPES_TRUNCATED_BY_DIMENSION.put(dim, typesTruncated);
            OWNERS_TRUNCATED_BY_DIMENSION.put(dim, ownersTruncated);
            updateOwnerPresence(dim, mods, nowNs);
            setProbeState(dim, truncated ? "ok_scan_capped" : "ok");
        } catch (Throwable t) {
            OWNER_PRESENCE.remove(dim);
            setProbeState(dim, "unavailable_" + failure(t));
        }
    }

    private static void updateOwnerPresence(String dimension, Map<String, Long> current, long nowNs) {
        Map<String, OwnerPresence> previous = OWNER_PRESENCE.computeIfAbsent(dimension, key -> new LinkedHashMap<>());
        previous.keySet().removeIf(owner -> !current.containsKey(owner));
        current.forEach((owner, count) -> {
            OwnerPresence presence = previous.get(owner);
            if (presence == null) previous.put(owner, new OwnerPresence(nowNs, count));
            else presence.update(nowNs, count);
        });
    }

    /** "player:1300,portal:2,unknown:1" for one dimension, or "none". */
    static synchronized String typesSummary(String dimension) {
        reset();
        Map<String, Long> types = TYPES_BY_DIMENSION.get(dimension == null ? "unknown" : dimension);
        return csv(types, MAX_TYPES);
    }

    /** Mod-owned ticket counts for one dimension, or none (always none on Fabric). */
    static synchronized String modTicketsSummary(String dimension) {
        reset();
        return csv(MODS_BY_DIMENSION.get(dimension == null ? "unknown" : dimension), MAX_TRACKED_OWNERS);
    }

    /** "chunky:120,ftbchunks:40" summed across dimensions (bounded), or "none". */
    static synchronized String modTicketsSummary() {
        reset();
        Map<String, Long> summed = new LinkedHashMap<>();
        for (Map<String, Long> mods : MODS_BY_DIMENSION.values())
            for (Map.Entry<String, Long> e : mods.entrySet())
                summed.merge(e.getKey(), e.getValue(), Long::sum);
        return csv(summed, 4);
    }

    /**
     * Owner-presence trend for one dimension. Age means consecutive observation of this owner having tickets,
     * not the age of an individual ticket object. Example: chunky:count=12,peak=14,presence_s=90,stable_s=30,scans=91.
     */
    static synchronized String ownerPresenceSummary(String dimension, long nowNs) {
        reset();
        Map<String, OwnerPresence> owners = OWNER_PRESENCE.get(dimension == null ? "unknown" : dimension);
        if (owners == null || owners.isEmpty()) return "none";
        StringBuilder out = new StringBuilder();
        owners.entrySet().stream()
                .sorted(Map.Entry.<String, OwnerPresence>comparingByValue(
                        java.util.Comparator.comparingLong((OwnerPresence p) -> p.currentCount).reversed()
                                .thenComparingLong(p -> p.firstSeenNs)))
                .limit(MAX_TRACKED_OWNERS)
                .forEach(entry -> {
                    OwnerPresence p = entry.getValue();
                    if (out.length() > 0) out.append(';');
                    out.append(entry.getKey()).append(":count=").append(p.currentCount)
                            .append(",peak=").append(p.peakCount)
                            .append(",presence_s=").append(Math.max(0L, nowNs - p.firstSeenNs) / 1_000_000_000L)
                            .append(",stable_s=").append(Math.max(0L, nowNs - p.lastChangeNs) / 1_000_000_000L)
                            .append(",scans=").append(p.consecutiveScans);
                });
        return out.toString();
    }

    static synchronized long scannedCount(String dimension) {
        reset();
        return SCANNED_BY_DIMENSION.getOrDefault(dimension == null ? "unknown" : dimension, 0L);
    }

    static synchronized boolean scanTruncated(String dimension) {
        reset();
        return TRUNCATED_BY_DIMENSION.getOrDefault(dimension == null ? "unknown" : dimension, false);
    }

    static synchronized boolean typesTruncated(String dimension) {
        reset();
        return TYPES_TRUNCATED_BY_DIMENSION.getOrDefault(dimension == null ? "unknown" : dimension, false);
    }

    static synchronized boolean ownersTruncated(String dimension) {
        reset();
        return OWNERS_TRUNCATED_BY_DIMENSION.getOrDefault(dimension == null ? "unknown" : dimension, false);
    }

    /** Total mod-owned tickets in one dimension (zero on Fabric). */
    static synchronized long modTicketTotal(String dimension) {
        reset();
        long total = 0L;
        Map<String, Long> mods = MODS_BY_DIMENSION.get(dimension == null ? "unknown" : dimension);
        if (mods != null) for (long count : mods.values()) total += count;
        return total;
    }

    /** Total mod-owned tickets across dimensions; zero when the probe found none or never ran. */
    static synchronized long modTicketTotal() {
        reset();
        long total = 0L;
        for (Map<String, Long> mods : MODS_BY_DIMENSION.values())
            for (long count : mods.values()) total += count;
        return total;
    }

    /** Latest probe outcome, for compatibility with compact aggregate diagnostics. */
    static synchronized String probeState() { return probeState; }

    /** Probe outcome for this exact dimension. */
    static synchronized String probeState(String dimension) {
        reset();
        return PROBE_STATE_BY_DIMENSION.getOrDefault(dimension == null ? "unknown" : dimension, "not_run_yet");
    }

    private static void setProbeState(String dimension, String state) {
        probeState = state;
        PROBE_STATE_BY_DIMENSION.put(dimension == null ? "unknown" : dimension, state);
    }

    // ------------------------------------------------------------------ reflection helpers

    private static Field[] fields(Class<?> owner) {
        return FIELDS.computeIfAbsent(owner, k -> {
            java.util.List<Field> usable = new java.util.ArrayList<>();
            for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        usable.add(f);
                    } catch (Throwable ignored) {
                        // inaccessible field: skip it, other fields carry the evidence
                    }
                }
            }
            return usable.toArray(new Field[0]);
        });
    }

    private static Object value(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The first field of {@code owner} whose declared type's simple name matches, null when absent. */
    private static Object fieldOfDeclaredType(Object owner, String simpleTypeName) {
        for (Field field : fields(owner.getClass())) {
            Class<?> type = field.getType();
            if (type.getSimpleName().equals(simpleTypeName)) {
                Object found = value(field, owner);
                if (found != null) return found;
            }
        }
        return null;
    }

    /**
     * The map field of the distance manager whose values are ticket sets. Found by shape: a map
     * whose generic type mentions the ticket class, falling back to a map whose first value holds
     * elements of a class called Ticket.
     */
    private static Map<?, ?> ticketMap(Object manager) {
        for (Field field : fields(manager.getClass())) {
            Object candidate = value(field, manager);
            if (!(candidate instanceof Map)) continue;
            if (field.getGenericType().getTypeName().contains("Ticket")) return (Map<?, ?>) candidate;
            for (Object set : ((Map<?, ?>) candidate).values()) {
                for (Object element : elements(set)) {
                    if (element != null && element.getClass().getSimpleName().equals("Ticket")) return (Map<?, ?>) candidate;
                    break;
                }
            }
        }
        return null;
    }

    /** The elements of a map value (a sorted set of tickets), or nothing for other value shapes. */
    private static Iterable<?> elements(Object value) {
        if (value instanceof Iterable) return (Iterable<?>) value;
        return java.util.List.of();
    }

    /** The ticket's type name through its TicketType field's toString() (never renamed at runtime). */
    private static String ticketType(Object ticket) {
        for (Field field : fields(ticket.getClass())) {
            Object type = value(field, ticket);
            if (type == null || !type.getClass().getSimpleName().equals("TicketType")) continue;
            String name = type.toString();
            if (name != null && !name.isBlank() && name.indexOf('.') < 0) return name;
        }
        return null;
    }

    /**
     * The mod id of an owner-carrying ticket: the ticket field whose value is the ticket owner object.
     * Such owner classes keep their real names ({@code ...TicketOwner}) and their real
     * {@code modId} field — neither is renamed at runtime. Vanilla tickets (player, portal ...)
     * have plain keys and return null: they are counted under their type instead. Fabric uses only
     * the vanilla shape, so this returns null there.
     */
    private static String ticketModOwner(Object ticket) {
        for (Field field : fields(ticket.getClass())) {
            Object key = value(field, ticket);
            if (key == null) continue;
            Class<?> keyClass = key.getClass();
            String simple = keyClass.getSimpleName().toLowerCase(java.util.Locale.ROOT);
            if (!simple.contains("ticketowner")) continue;
            String modId = null;
            for (Field ownerField : fields(keyClass)) {
                if (ownerField.getName().equals("modId") && ownerField.getType() == String.class) {
                    modId = (String) value(ownerField, key);
                    break;
                }
            }
            if (modId == null) {
                // unknown owner shape: fall back to any String field that is a known mod id
                for (Field ownerField : fields(keyClass)) {
                    if (ownerField.getType() != String.class) continue;
                    String candidate = (String) value(ownerField, key);
                    if (ModAttribution.isKnownMod(candidate)) { modId = candidate; break; }
                }
            }
            if (modId != null && !modId.isBlank()) return DiagnosticsLog.clean(modId);
        }
        return null;
    }

    private static String csv(Map<String, Long> counts, int limit) {
        if (counts == null || counts.isEmpty()) return "none";
        StringBuilder out = new StringBuilder();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(limit)
                .forEach(e -> {
                    if (out.length() > 0) out.append(',');
                    out.append(e.getKey()).append(':').append(e.getValue());
                });
        return out.toString();
    }

    private static String failure(Throwable t) {
        String name = t.getClass().getSimpleName();
        return name.isEmpty() ? "unexpected_error" : DiagnosticsLog.clean(name);
    }
}
