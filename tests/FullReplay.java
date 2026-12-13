package com.yaseen.lagsentinel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Full-fidelity replay: feeds a captured 1.7.3 session log through the REAL 1.7.4 pipeline
 * (DiagnosticsLog -> LogPolicy -> taps -> WarningSystem -> recorder) on the captured session clock, and prints
 * what the new rules would have shown in game and written to the log. Skips the old layer's own output
 * (warning lines, INCIDENT_ONGOING, status=ended) and the header/appendix, so only the raw telemetry is replayed.
 * Usage: java com.yaseen.lagsentinel.FullReplay <input-session-file> <output-dir>
 */
public class FullReplay {
    static final List<String> SHOWN = new ArrayList<>();
    static final long[] NOW = {System.currentTimeMillis()};

    static final class Recorder implements WarningSystem.Display {
        public void show(WarningSystem.Warning w) {
            SHOWN.add(NOW[0] + "|" + w.level + "|" + (w.refresh ? "REFRESH" : "SHOW") + "|" + w.text);
        }
    }

    static boolean replayable(String line) {
        int bar = line.indexOf(" | ");
        if (bar < 0) return false;
        String record = line.substring(bar + 3);
        if (record.startsWith("DETAIL_APPENDIX") || record.startsWith("[")) return false; // appendix / old detail rows
        String label = record.contains(" ") ? record.substring(0, record.indexOf(' ')) : record;
        switch (label) {
            case "SESSION_START": case "SESSION_SUMMARY": case "SESSION_END": case "LOG_GUIDE": case "FORMAT":
            case "OLD_LOG_CLEANUP": case "LOG_DIRECTORY": case "LOG_STORAGE": case "LOG_SEGMENT_ROTATE":
            case "LOG_SEGMENT_START": case "LOG_RECORDS_DROPPED": case "INCIDENT_CONTEXT_START":
            // the old layer's incident outputs: RENDER/SERVER incidents are recomputed from the raw
            // attributions (feeding them too would double-count the red gate's session counter);
            // EXPLOSION incidents are kept because OBSERVED_EXPLOSION was suppressed in 1.7.3 and
            // cannot be regenerated from the file
            case "RENDER_INCIDENT": case "SERVER_INCIDENT": case "MINOR_HITCHES": case "ENTITY_GLITCH":
                return false;
            default:
                break;
        }
        // the old warning layer's own output: the 1.7.4 layer regenerates its own from the incidents
        if (record.contains("WARNING id=WRN-") || record.startsWith("INCIDENT_ONGOING")
                || (record.contains("status=ended") && record.contains("_WARNING"))) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        Path in = Path.of(args[0]);
        Path outDir = Path.of(args[1]);
        List<String> lines = Files.readAllLines(in);
        long inBytes = 0;
        int fed = 0;

        DiagnosticsLog.start(outDir, "client");
        WarningSystem.setDisplay("client", new Recorder());
        WarningSystem.setDisplay("server", new Recorder());
        WarningSystem.setSettings(new WarningSystem.Settings() {
            @Override public boolean warningsEnabled() { return true; }
            @Override public boolean earlyWarnings() { return true; }
            @Override public boolean showYellow() { return true; }
            @Override public boolean showOrange() { return true; }
            @Override public int yellowCooldownSeconds() { return 30; }
            @Override public int orangeCooldownSeconds() { return 60; }
            @Override public int redCooldownSeconds() { return 120; }
            @Override public boolean consoleWarnings() { return false; }
        });
        DiagnosticsLog.CLOCK = () -> NOW[0];
        WarningSystem.MILLIS = () -> NOW[0];

        for (String line : lines) {
            if (line.contains("--- DETAIL_APPENDIX ---")) break;
            inBytes += line.length() + 1;
            if (!replayable(line)) continue;
            int bar = line.indexOf(" | ");
            long ms = Instant.parse(line.substring(0, bar)).toEpochMilli();
            NOW[0] = ms;
            DiagnosticsLog.log(line.substring(bar + 3));
            fed++;
        }
        DiagnosticsLog.stop("replay");

        // wait for the writer, then read the produced session log
        Path file = null;
        for (int i = 0; i < 200; i++) {
            try (java.util.stream.Stream<Path> files = Files.list(outDir.resolve(DiagnosticsLog.LOG_FOLDER))) {
                file = files.filter(p -> p.getFileName().toString().endsWith(".txt"))
                        .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified())).orElse(null);
            }
            if (file != null && Files.readString(file).contains("SESSION_END")) break;
            Thread.sleep(50);
        }
        List<String> out = file == null ? List.of() : Files.readAllLines(file);
        long outBytes = out.stream().mapToLong(l -> l.length() + 1L).sum();

        System.out.println("=== REPLAY SUMMARY ===");
        System.out.println("input_lines=" + lines.size() + " fed_records=" + fed + " input_bytes=" + inBytes);
        System.out.println("output_file=" + (file == null ? "NONE" : file.getFileName()) + " output_lines=" + out.size() + " output_bytes=" + outBytes);
        long attributed = out.stream().filter(l -> l.contains("verdict=ATTRIBUTED")).count();
        System.out.println("verdict_attributed_lines=" + attributed + " (must be 0)");
        long ctxChunk = out.stream().filter(l -> l.contains(" | CHUNK_LOAD ")).count();
        long ctxJoin = out.stream().filter(l -> l.contains(" | ENTITY_JOIN ")).count();
        long ctxHeaders = out.stream().filter(l -> l.contains("INCIDENT_CONTEXT_START")).count();
        System.out.println("chunk_load_written=" + ctxChunk + " entity_join_written=" + ctxJoin + " context_blocks=" + ctxHeaders);
        System.out.println("--- in-game red timeline (fresh + refresh) ---");
        for (String s : SHOWN) if (s.contains("|RED|")) System.out.println("  " + s.replaceFirst("\\d+\\|", Instant.ofEpochMilli(Long.parseLong(s.split("\\|")[0])) + " | "));
        System.out.println("--- confirmed incidents in the output ---");
        out.stream().filter(l -> l.contains("INCIDENT id=") && l.contains("verdict=CONFIRMED"))
                .forEach(l -> System.out.println("  " + l.substring(l.indexOf(" | ") + 3, Math.min(l.length(), l.indexOf(" | ") + 220))));
        System.out.println("--- incidents blocked by the red gate ---");
        out.stream().filter(l -> l.contains("INCIDENT id=") && !l.contains("verdict=CONFIRMED"))
                .forEach(l -> System.out.println("  " + l.substring(l.indexOf(" | ") + 3, Math.min(l.length(), l.indexOf(" | ") + 220))));
        System.out.println("=== END ===");
    }
}
