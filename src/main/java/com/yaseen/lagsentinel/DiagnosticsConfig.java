package com.yaseen.lagsentinel;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Common config: single-journal settings and diagnostic budgets.
 *
 * <p>Fabric has no config system of its own, so this is a plain properties file in the loader's
 * config directory. Every key, default and accessor of the NeoForge/Forge config is preserved;
 * only the storage changed. The file is created with all defaults on first launch and read once
 * at startup.
 */
final class DiagnosticsConfig {
    private static final String FILE_NAME = "lagsentinel-common.properties";
    private static final int DEFAULT_MAX_PENDING = 200_000;

    /** One source of truth for defaults: used by the accessors and by the generated file. */
    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();
    private static final Properties VALUES = new Properties();
    private static boolean loaded;

    static {
        // logging
        DEFAULTS.put("logging.maxPendingRecords", Integer.toString(DEFAULT_MAX_PENDING));
        DEFAULTS.put("logging.logEntityStates", "true");
        DEFAULTS.put("logging.logEntityTicks", "true");
        DEFAULTS.put("logging.logEntityJoinLeave", "true");
        DEFAULTS.put("logging.logEntityGone", "false");
        DEFAULTS.put("logging.logSounds", "true");
        DEFAULTS.put("logging.verboseEntityLogging", "false");
        DEFAULTS.put("logging.legacyPreIncidentHistory", "false");
        DEFAULTS.put("logging.entityMovementBlocks", "2");
        DEFAULTS.put("logging.compactLog", "true");
        DEFAULTS.put("logging.deltaLogging", "true");
        DEFAULTS.put("logging.selfSupervisionEnabled", "true");
        DEFAULTS.put("logging.selfSupervisionRollcallSeconds", "300");
        DEFAULTS.put("logging.selfSupervisionRepeatCooldownSeconds", "60");
        DEFAULTS.put("logging.maxLineChars", "500");
        DEFAULTS.put("logging.heartbeatSampleSeconds", "10");
        // detection
        DEFAULTS.put("detection.slowTickMs", "500");
        DEFAULTS.put("detection.slowTickStackFrames", "25");
        DEFAULTS.put("detection.memoryWarnPercent", "95");
        DEFAULTS.put("detection.entityHotspotThreshold", "100");
        DEFAULTS.put("detection.samplerIntervalMs", "50");
        DEFAULTS.put("detection.settlingSeconds", "30");
        DEFAULTS.put("detection.capacityAssessment", "true");
        DEFAULTS.put("detection.memoryChurnTracking", "true");
        DEFAULTS.put("detection.memoryTrendTracking", "true");
        DEFAULTS.put("detection.leakMbPerMinute", "1");
        DEFAULTS.put("detection.periodicCensus", "true");
        DEFAULTS.put("detection.chunkTicketProbe", "true");
        DEFAULTS.put("detection.memoryAllocationProfiling", "true");
        DEFAULTS.put("detection.leakEvidence", "true");
        // crashAnalysis
        DEFAULTS.put("crashAnalysis.analyzeCrashes", "true");
        DEFAULTS.put("crashAnalysis.logLinesInAnalysis", "150");
        // warnings
        DEFAULTS.put("warnings.warningsEnabled", "true");
        DEFAULTS.put("warnings.earlyWarnings", "true");
        DEFAULTS.put("warnings.warningCooldownSeconds", "30");
        DEFAULTS.put("warnings.orangeCooldownSeconds", "60");
        DEFAULTS.put("warnings.redCooldownSeconds", "120");
        // protection
        DEFAULTS.put("protection.protectionLockdownAttempts", "3");
        DEFAULTS.put("protection.protectionLockdownWindowSeconds", "60");
        // watchdog
        DEFAULTS.put("watchdog.watchdogEnabled", "true");
        DEFAULTS.put("watchdog.watchdogIntervalSeconds", "15");
        DEFAULTS.put("watchdog.watchdogSilenceSeconds", "60");
        DEFAULTS.put("watchdog.watchdogStatusSeconds", "60");
        // offheap
        DEFAULTS.put("offheap.directMemoryWarnMb", "256");
        DEFAULTS.put("offheap.directMemoryHoldSeconds", "2");
        // stall
        DEFAULTS.put("stall.lockWaitScanMs", "600");
        DEFAULTS.put("stall.lockWaitThresholdMs", "1000");
        DEFAULTS.put("stall.slowStreakSeconds", "8");
        DEFAULTS.put("stall.diskIoScanMs", "5000");
        DEFAULTS.put("stall.diskIoPressureMiBps", "25");
        DEFAULTS.put("stall.diskIoPressureWindowMs", "10000");
        // conflicts
        DEFAULTS.put("conflicts.enabled", "true");
        DEFAULTS.put("conflicts.resourceReloadAudit", "true");
        DEFAULTS.put("conflicts.observedLoaderErrors", "true");
    }

    private DiagnosticsConfig() {}

    /** Reads the config once; call after the loader has created its config directory. */
    static synchronized void load() {
        if (loaded) return;
        loaded = true;
        Path file = FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
        if (Files.isRegularFile(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                VALUES.load(in);
            } catch (IOException | RuntimeException ignored) {
                // unreadable file: every accessor falls back to its default
            }
        } else {
            migrateLegacyToml(file);
            writeDefaults(file);
        }
    }

    /** Reads the old Forge config once, so a user's settings survive the port, then writes the new file. */
    private static void migrateLegacyToml(Path propertiesFile) {
        Path toml = propertiesFile.resolveSibling("lagsentinel-common.toml");
        if (!Files.isRegularFile(toml)) return;
        String section = "";
        try {
            for (String raw : Files.readAllLines(toml)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length() - 1).trim();
                    continue;
                }
                int equals = line.indexOf('=');
                if (equals <= 0) continue;
                String key = line.substring(0, equals).trim();
                String value = line.substring(equals + 1).trim();
                // Forge may append a comment to the value; the values here are plain booleans/ints.
                int comment = value.indexOf(" #");
                if (comment > 0) value = value.substring(0, comment).trim();
                String fullKey = section.isEmpty() ? key : section + "." + key;
                if (DEFAULTS.containsKey(fullKey)) VALUES.setProperty(fullKey, value);
            }
        } catch (IOException | RuntimeException ignored) {
            // migration is best effort; defaults still apply
        }
    }

    private static void writeDefaults(Path file) {
        StringBuilder out = new StringBuilder();
        out.append("# LagSentinel configuration (Fabric 26.1.2)\n");
        out.append("# Values are read once at startup. Delete a line to use its default.\n");
        String section = "";
        for (Map.Entry<String, String> entry : DEFAULTS.entrySet()) {
            String key = entry.getKey();
            String current = key.substring(0, key.indexOf('.'));
            if (!current.equals(section)) {
                section = current;
                out.append('\n').append('#').append(" ---------------------------------------------------------------- ")
                        .append(section).append('\n');
            }
            out.append(key).append('=').append(VALUES.getProperty(key, entry.getValue())).append('\n');
        }
        try {
            Files.createDirectories(file.getParent());
            try (OutputStream stream = Files.newOutputStream(file)) {
                stream.write(out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignored) {
            // defaults still apply in memory
        }
    }

    private static String get(String key) {
        return VALUES.getProperty(key, DEFAULTS.getOrDefault(key, ""));
    }

    private static boolean readBoolean(String key) {
        return Boolean.parseBoolean(get(key));
    }

    private static int readInt(String key) {
        try {
            return Integer.parseInt(get(key).trim());
        } catch (RuntimeException e) {
            return Integer.parseInt(DEFAULTS.getOrDefault(key, "0"));
        }
    }

    // ---------------------------------------------------------------- accessors (unchanged API)

    static boolean conflictDetection() { return readBoolean("conflicts.enabled"); }
    static boolean conflictResourceAudit() { return readBoolean("conflicts.resourceReloadAudit"); }
    static boolean conflictRuntimeErrors() { return readBoolean("conflicts.observedLoaderErrors"); }

    static int maxPendingRecords() { return readInt("logging.maxPendingRecords"); }
    static long slowTickMs() { return readInt("detection.slowTickMs"); }
    static int slowTickFrames() { return readInt("detection.slowTickStackFrames"); }
    static int memoryWarnPercent() { return readInt("detection.memoryWarnPercent"); }
    static int hotspotThreshold() { return readInt("detection.entityHotspotThreshold"); }
    static int samplerIntervalMs() { return readInt("detection.samplerIntervalMs"); }
    static int settlingSeconds() { return readInt("detection.settlingSeconds"); }
    static boolean capacityAssessment() { return readBoolean("detection.capacityAssessment"); }
    static boolean memoryChurnTracking() { return readBoolean("detection.memoryChurnTracking"); }
    static boolean memoryTrendTracking() { return readBoolean("detection.memoryTrendTracking"); }
    static int leakMbPerMinute() { return readInt("detection.leakMbPerMinute"); }
    static boolean periodicCensus() { return readBoolean("detection.periodicCensus"); }
    static boolean chunkTicketProbe() { return readBoolean("detection.chunkTicketProbe"); }
    static boolean leakEvidence() { return readBoolean("detection.leakEvidence"); }
    static boolean memoryAllocationProfiling() { return readBoolean("detection.memoryAllocationProfiling"); }

    static boolean legacyPreIncidentHistory() { return readBoolean("logging.legacyPreIncidentHistory"); }
    static boolean logEntityStates() { return readBoolean("logging.logEntityStates"); }
    static boolean logEntityTicks() { return readBoolean("logging.logEntityTicks"); }
    static boolean logEntityJoinLeave() { return readBoolean("logging.logEntityJoinLeave"); }
    static boolean logEntityGone() { return readBoolean("logging.logEntityGone"); }
    static boolean verboseEntities() { return readBoolean("logging.verboseEntityLogging"); }
    static boolean compactLog() { return readBoolean("logging.compactLog"); }
    static int maxLineChars() { return readInt("logging.maxLineChars"); }
    static int heartbeatSampleSeconds() { return readInt("logging.heartbeatSampleSeconds"); }
    static int entityMovementBlocks() { return readInt("logging.entityMovementBlocks"); }
    static boolean logSounds() { return readBoolean("logging.logSounds"); }

    static boolean analyzeCrashes() { return readBoolean("crashAnalysis.analyzeCrashes"); }
    static int crashLogLines() { return readInt("crashAnalysis.logLinesInAnalysis"); }

    // ---------------------------------------------------------------- warnings

    static boolean warningsEnabled() { return readBoolean("warnings.warningsEnabled"); }
    static boolean earlyWarnings() { return readBoolean("warnings.earlyWarnings"); }
    static int warningCooldownSeconds() { return readInt("warnings.warningCooldownSeconds"); }
    static int orangeCooldownSeconds() { return readInt("warnings.orangeCooldownSeconds"); }
    static int redCooldownSeconds() { return readInt("warnings.redCooldownSeconds"); }

    static int directMemoryWarnMb() { return readInt("offheap.directMemoryWarnMb"); }
    static int directMemoryHoldSeconds() { return readInt("offheap.directMemoryHoldSeconds"); }

    static int lockWaitScanMs() { return readInt("stall.lockWaitScanMs"); }
    static int lockWaitThresholdMs() { return readInt("stall.lockWaitThresholdMs"); }
    static int slowStreakSeconds() { return readInt("stall.slowStreakSeconds"); }
    static int diskIoScanMs() { return readInt("stall.diskIoScanMs"); }
    static int diskIoPressureMiBps() { return readInt("stall.diskIoPressureMiBps"); }
    static int diskIoPressureWindowMs() { return readInt("stall.diskIoPressureWindowMs"); }

    static int protectionLockdownAttempts() { return readInt("protection.protectionLockdownAttempts"); }
    static int protectionLockdownWindowSeconds() { return readInt("protection.protectionLockdownWindowSeconds"); }

    static boolean watchdogEnabled() { return readBoolean("watchdog.watchdogEnabled"); }
    static int watchdogIntervalSeconds() { return readInt("watchdog.watchdogIntervalSeconds"); }
    static int watchdogSilenceSeconds() { return readInt("watchdog.watchdogSilenceSeconds"); }
    static int watchdogStatusSeconds() { return readInt("watchdog.watchdogStatusSeconds"); }

    static boolean deltaLogging() { return readBoolean("logging.deltaLogging"); }
    static boolean selfSupervisionEnabled() { return readBoolean("logging.selfSupervisionEnabled"); }
    static int selfSupervisionRollcallSeconds() { return readInt("logging.selfSupervisionRollcallSeconds"); }
    static int selfSupervisionRepeatCooldownSeconds() { return readInt("logging.selfSupervisionRepeatCooldownSeconds"); }
}
