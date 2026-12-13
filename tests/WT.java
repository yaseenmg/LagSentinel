package com.yaseen.lagsentinel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Regression checks for the warning layer after the session-1 report (1.7.4):
 * <ul>
 * <li>YELLOW and ORANGE are log-only information — they never reach the screen, the chat or the console;</li>
 * <li>RED is the only level that shows, hotbar only (never the chat), and only through the five-condition gate:
 * phase=steady, verdict=CONFIRMED, samples >= 20, share >= 70%, same mod+frame >= 3 (line or session), with
 * explosion incidents carrying their spawn evidence instead of the count;</li>
 * <li>verdict=ATTRIBUTED is gone: a measured hitch is never red and never opens an incident, so no
 * INCIDENT_ONGOING / status=ended chain hangs off it — one explosion is one incident and one red;</li>
 * <li>loading phases (menu/world_loading/settling) log type=loading and never warn;</li>
 * <li>CHUNK_LOAD/ENTITY_JOIN are written only when a confirmed incident claims their window;</li>
 * <li>cooldowns 30/60/120 with (xN) hotbar refresh and folded log lines, one warning per second, gibs 10/100,
 * chunk attribution without mod names, and the reentrant-ConcurrentModificationException regression.</li>
 * </ul>
 * Isolated, no Minecraft.
 */
public class WT {
    static int checks;
    static final List<String> SHOWN = new ArrayList<>();
    static boolean failed;

    static final class Recorder implements WarningSystem.Display {
        public void show(WarningSystem.Warning w) {
            SHOWN.add(w.level + "|" + (w.refresh ? "REFRESH|" : "SHOW|") + (w.hotbarOnly ? "HOTBAR|" : "") + w.text);
        }
    }

    static void check(String name, boolean ok) {
        checks++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) WT.failed = true;
    }

    static long shown(String level) {
        return SHOWN.stream().filter(s -> s.startsWith(level + "|SHOW|")).count();
    }

    static long refreshed(String level) {
        return SHOWN.stream().filter(s -> s.startsWith(level + "|REFRESH|")).count();
    }

    static String last() {
        return SHOWN.isEmpty() ? "" : SHOWN.get(SHOWN.size() - 1);
    }

    /** Every red the recorder saw is hotbar-only: the chat stays quiet for every level. */
    static boolean allRedsHotbarOnly() {
        return SHOWN.stream().filter(s -> s.startsWith("RED|")).allMatch(s -> s.contains("|HOTBAR|"));
    }

    static WarningSystem.Settings settings(int yellow, int orange, int red, boolean enabled, boolean early) {
        return new WarningSystem.Settings() {
            @Override public boolean warningsEnabled() { return enabled; }
            @Override public boolean earlyWarnings() { return early; }
            @Override public boolean showYellow() { return true; }
            @Override public boolean showOrange() { return true; }
            @Override public int yellowCooldownSeconds() { return yellow; }
            @Override public int orangeCooldownSeconds() { return orange; }
            @Override public int redCooldownSeconds() { return red; }
            @Override public boolean consoleWarnings() { return false; }
        };
    }

    static String utcClock() {
        return LocalTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS"));
    }

    static Path logFile(Path dir) throws Exception {
        try (Stream<Path> files = Files.list(dir.resolve(DiagnosticsLog.LOG_FOLDER))) {
            return files.filter(p -> p.getFileName().toString().endsWith(".txt"))
                    .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified())).orElseThrow();
        }
    }

    static List<String> stopAndRead(Path dir, String reason) throws Exception {
        DiagnosticsLog.stop(reason);
        // the writer thread is async: the file may not exist for the first few hundred ms, so list safely
        Path file = null;
        for (int i = 0; i < 100; i++) {
            try (Stream<Path> files = Files.list(dir.resolve(DiagnosticsLog.LOG_FOLDER))) {
                file = files.filter(p -> p.getFileName().toString().endsWith(".txt"))
                        .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified())).orElse(null);
            }
            if (file != null && Files.readString(file).contains("SESSION_END")) break;
            Thread.sleep(50);
        }
        if (file == null) throw new IllegalStateException("no session log was written for " + reason);
        return Files.readAllLines(file);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("wt");
        DiagnosticsLog.start(dir, "client");
        WarningSystem.setDisplay("client", new Recorder());
        // zero cooldowns for the rule tests; dedicated phases below cover cooldowns, repeats and the screen gate
        WarningSystem.setSettings(settings(0, 0, 0, true, true));

        // ---- orange hitch: full English log line, quiet screen
        long t = System.nanoTime();
        WarningSystem.hitch("server", t, t + 720_000_000L,
                "samples=15 top_mod=sample_mod top_mod_share=76% top_mod_frame=example.sample.World.sync(world.java:9)", "steady");
        check("orange hitch is log-only, nothing on the screen", shown("ORANGE") == 0 && SHOWN.isEmpty());
        check("the orange log line keeps the full evidence format",
                WarningSystem.lastWarningLine().contains("[ORANGE WARNING]") && WarningSystem.lastWarningLine().contains("type=real_lag")
                        && WarningSystem.lastWarningLine().contains("duration_ms=720") && WarningSystem.lastWarningLine().contains("top_mod=sample_mod"));

        // ---- under 200 ms is not even logged
        WarningSystem.hitch("server", t + 10_000_000_000L, t + 10_000_000_000L + 150_000_000L, "samples=0");
        check("150 ms hitch is not logged", SHOWN.isEmpty());

        // ---- a measured 2.2 s hitch with a known mod is orange evidence, never red (session-1 report 4)
        Thread.sleep(1100);
        long t2 = t + 20_000_000_000L;
        WarningSystem.hitch("server", t2, t2 + 2_204_000_000L, "samples=3 top_mod=moda", "steady");
        check("measured big hitch never shows red", shown("RED") == 0 && shown("ORANGE") == 0);
        check("measured big hitch is orange log evidence", WarningSystem.lastWarningLine().contains("[ORANGE WARNING]")
                && WarningSystem.lastWarningLine().contains("top_mod=moda"));

        // ---- 2 s+ hitch WITHOUT a known mod: same orange evidence, honest note
        Thread.sleep(1100);
        long t3 = t + 40_000_000_000L;
        WarningSystem.hitch("server", t3, t3 + 2_500_000_000L, "samples=0 top_mod=none", "steady");
        check("unknown-cause big lag is orange log evidence", shown("RED") == 0
                && WarningSystem.lastWarningLine().contains("note=cause_unknown_check_full_log"));

        // ---- one ongoing freeze is one episode of log evidence: no warnings, no incident chain
        Thread.sleep(1100);
        long t4 = t + 60_000_000_000L;
        WarningSystem.hitch("server", t4, t4 + 2_100_000_000L, "samples=30 top_mod=moda", "steady");
        WarningSystem.stall("server_tick", 15_000L, t4, t4 + 15_000_000_000L, "samples=20 top_mod=moda", "steady");
        WarningSystem.stall("server_tick", 45_000L, t4, t4 + 45_000_000_000L, "samples=60 top_mod=moda", "steady");
        WarningSystem.stall("server_tick", 70_000L, t4, t4 + 70_000_000_000L, "samples=90 top_mod=moda", "steady");
        WarningSystem.hitch("server", t4, t4 + 53_450_000_000L, "samples=90 top_mod=moda", "steady");
        check("a 70-second freeze shows nothing without a confirmed incident", shown("RED") == 0 && shown("ORANGE") == 0);

        // ---- early monitors are log-only information
        Thread.sleep(1100);
        for (int s = 0; s < 34; s++) WarningSystem.observeEntityCount(65, t + s * 1_000_000_000L);
        WarningSystem.observeEntityCount(200, t + 34_000_000_000L);
        check("entities rising is log-only", shown("YELLOW") == 0);
        check("entities rising log line keeps the full evidence format",
                WarningSystem.lastWarningLine().contains("[YELLOW WARNING]") && WarningSystem.lastWarningLine().contains("type=entities_rising")
                        && WarningSystem.lastWarningLine().contains("old=65") && WarningSystem.lastWarningLine().contains("new=200"));
        String beforeRise = WarningSystem.lastWarningLine();
        WarningSystem.observeEntityCount(150, t + 70_000_000_000L);
        check("rise of 85 is under the threshold", WarningSystem.lastWarningLine() == beforeRise);

        Thread.sleep(1100);
        long hb = 1300L * 1048576L;
        for (int s = 0; s < 62; s++) WarningSystem.observeHeap(hb, t + s * 1_000_000_000L);
        WarningSystem.observeHeap(3100L * 1048576L, t + 62_000_000_000L);
        check("heap rise is log-only with the full evidence",
                shown("YELLOW") == 0 && WarningSystem.lastWarningLine().contains("[YELLOW WARNING]") && WarningSystem.lastWarningLine().contains("type=heap_rising")
                        && WarningSystem.lastWarningLine().contains("rise_mb=1800"));

        Thread.sleep(1100);
        WarningSystem.lifecycleRetention("server", "demo:temporary_effect",
                "active=12 overdue=4 expected_lifetime_ticks_p90=90 completed_lifetimes=12", false);
        check("learned lifecycle retention is log-only yellow evidence",
                shown("YELLOW") == 0 && WarningSystem.lastWarningLine().contains("[YELLOW WARNING]")
                        && WarningSystem.lastWarningLine().contains("type=entity_lifecycle_retention")
                        && WarningSystem.lastWarningLine().contains("completed_lifetimes=12"));

        Thread.sleep(1100);
        SHOWN.clear();
        WarningSystem.glitch("client", "velocity_impossible", "somemod:bolt", "uuid=u1");
        check("impossible velocity is log-only", shown("YELLOW") == 0
                && WarningSystem.lastWarningLine().contains("[YELLOW WARNING]") && WarningSystem.lastWarningLine().contains("type=entity_glitch")
                && WarningSystem.lastWarningLine().contains("rule=velocity_impossible"));
        WarningSystem.glitch("client", "nan_position", "somemod:bolt", "uuid=u1 pos_not_finite");
        check("NaN position is orange evidence, not a red", shown("RED") == 0
                && WarningSystem.lastWarningLine().contains("[ORANGE WARNING]") && WarningSystem.lastWarningLine().contains("type=near_crash")
                && WarningSystem.lastWarningLine().contains("rule=nan_position") && WarningSystem.lastWarningLine().contains("verdict=MEASURED"));

        Thread.sleep(1100);
        for (int s = 0; s <= 5; s++) WarningSystem.observeTick(128, t + s * 1_000_000_000L);
        check("tick slowing is log-only", shown("YELLOW") == 0
                && WarningSystem.lastWarningLine().contains("[YELLOW WARNING]") && WarningSystem.lastWarningLine().contains("type=tick_slowing")
                && WarningSystem.lastWarningLine().contains("tick_ms=128"));

        Thread.sleep(1100);
        WarningSystem.observeChunks("minecraft:overworld", 1240, 441, t);
        check("chunk tracker is log-only and never blames a mod", shown("YELLOW") == 0
                && WarningSystem.lastWarningLine().contains("[YELLOW WARNING]") && WarningSystem.lastWarningLine().contains("loaded_chunks=1240")
                && WarningSystem.lastWarningLine().contains("top_mod=none"));
        String beforePlateau = WarningSystem.lastWarningLine();
        Thread.sleep(1100);
        WarningSystem.observeChunks("minecraft:overworld", 1240, 441, t);
        check("the same chunk count never logs again (plateau)", WarningSystem.lastWarningLine() == beforePlateau);
        Thread.sleep(1100);
        WarningSystem.observeChunks("minecraft:overworld", 1500, 441, t);
        check("chunk growth past the last warned count logs again", WarningSystem.lastWarningLine().contains("loaded_chunks=1500"));
        String beforeUnder = WarningSystem.lastWarningLine();
        Thread.sleep(1100);
        WarningSystem.observeChunks("minecraft:overworld", 400, 441, t);
        check("chunks under the limit are not logged", WarningSystem.lastWarningLine() == beforeUnder);

        // ---- the only in-game red: a confirmed incident through the five-condition gate
        Thread.sleep(1100);
        SHOWN.clear();
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-002 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000 max_ms=2204"
                + " phase=steady top_mod=sample_mod frame=example.sample.World.sync samples=40 share=80%"
                + " lock_owner=Worker-Main-31 owner_mod=sample_mod verdict=CONFIRMED cause=sample_mod");
        check("CONFIRMED incident warns red in the single shape", shown("RED") == 1
                && last().contains("[RED] Confirmed lag from sample_mod"));
        check("red warnings are hotbar-only", allRedsHotbarOnly());
        check("the red carries verdict and incident id in the log",
                WarningSystem.lastWarningLine().contains("verdict=CONFIRMED") && WarningSystem.lastWarningLine().contains("incident_id=SRV-002"));

        // ---- switches
        WarningSystem.setSettings(settings(0, 0, 0, false, true));
        SHOWN.clear();
        WarningSystem.glitch("client", "velocity_impossible", "x:y", "uuid=u9");
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-003 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000 max_ms=2204"
                + " phase=steady top_mod=swm samples=40 share=80% verdict=CONFIRMED cause=swm");
        check("master switch silences everything including reds", SHOWN.isEmpty());
        WarningSystem.setSettings(settings(0, 0, 0, true, false));
        WarningSystem.glitch("client", "velocity_impossible", "x:y", "uuid=u9");
        check("earlyWarnings=false silences yellow decisions", SHOWN.isEmpty());

        // ---- helpers
        check("seconds formats ms", WarningSystem.seconds(720).equals("720ms"));
        check("seconds formats 2.2 s", WarningSystem.seconds(2204).equals("2.2s"));
        check("seconds formats 23 s", WarningSystem.seconds(23607).equals("23s"));
        check("frameClass extracts class", "EntityGib".equals(WarningSystem.frameClass("net.dries007.x.EntityGib.tick(some.java:1)")));

        // ---- cooldowns and repeats on the REAL red path: confirmed incidents, red 2 s (fast window)
        Thread.sleep(1100);
        WarningSystem.setSettings(settings(1, 1, 2, true, true));
        Thread.sleep(1100);
        SHOWN.clear();
        // three confirmed incidents of the same mod+frame, count=1 each: the session counter unlocks the third
        for (int i = 1; i <= 3; i++)
            DiagnosticsLog.log("SERVER_INCIDENT id=SRV-10" + i + " first=00:52:40.000 last=00:53:00.000 count=1 total_ms=1500"
                    + " max_ms=1500 phase=steady top_mod=gatemod frame=com.gate.F.run samples=40 share=94%"
                    + " verdict=CONFIRMED cause=gatemod");
        check("count=1 incidents stay log-only until the frame repeats 3 times", shown("RED") == 1);
        check("the third sighting fires the red", last().contains("[RED] Confirmed lag from gatemod"));
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-104 first=00:52:40.000 last=00:53:00.000 count=1 total_ms=1500"
                + " max_ms=1500 phase=steady top_mod=gatemod frame=com.gate.F.run samples=40 share=94%"
                + " verdict=CONFIRMED cause=gatemod");
        check("a repeat inside the red cooldown refreshes the hotbar with (xN)", refreshed("RED") == 1 && last().contains("(x2)"));
        SHOWN.clear();
        Thread.sleep(2100);
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-105 first=00:52:40.000 last=00:53:00.000 count=1 total_ms=1500"
                + " max_ms=1500 phase=steady top_mod=gatemod frame=com.gate.F.run samples=40 share=94%"
                + " verdict=CONFIRMED cause=gatemod");
        check("after the red cooldown the cause warns again", shown("RED") == 1);
        SHOWN.clear();
        Thread.sleep(1100);
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-106 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000"
                + " max_ms=2204 phase=steady top_mod=othermod frame=com.other.G.run samples=40 share=80%"
                + " verdict=CONFIRMED cause=othermod");
        check("a different mod still warns immediately", shown("RED") == 1);

        // ---- gate rejections: verdict / samples / share / phase
        SHOWN.clear();
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-107 first=00:52:40.000 last=00:53:00.000 count=9 total_ms=5000"
                + " max_ms=2204 phase=steady top_mod=weak1 frame=com.w1.A samples=389 share=98% verdict=STRONG cause=weak1");
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-108 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000"
                + " max_ms=2204 phase=steady top_mod=weak2 frame=com.w2.A samples=11 share=100% verdict=CONFIRMED cause=weak2");
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-109 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000"
                + " max_ms=2204 phase=steady top_mod=weak3 frame=com.w3.A samples=40 share=17% verdict=CONFIRMED cause=weak3");
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-110 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000"
                + " max_ms=2204 phase=settling top_mod=weak4 frame=com.w4.A samples=40 share=98% verdict=CONFIRMED cause=weak4");
        check("STRONG verdict, few samples, low share and loading phase never turn red", SHOWN.isEmpty());

        // ---- explosions: one blast is one incident and one red, spawn evidence instead of count
        SHOWN.clear();
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-111 first=" + utcClock() + " last=" + utcClock() + " count=3 total_ms=5000"
                + " max_ms=2204 phase=steady top_mod=fragmod frame=com.frag.A samples=40 share=90%"
                + " verdict=CONFIRMED cause=fragmod");
        Thread.sleep(1100);
        SHOWN.clear();
        String blast = utcClock();
        DiagnosticsLog.log("CHUNK_LOAD dimension=minecraft:overworld chunk_x=12 chunk_z=-7");
        DiagnosticsLog.log("ENTITY_JOIN side=server type=mobdismemberment:gib entity=gib1 pos=100,64,100");
        DiagnosticsLog.log("ENTITY_JOIN side=server type=mobdismemberment:gib entity=gib2 pos=101,64,100");
        DiagnosticsLog.log("CHUNK_LOAD dimension=minecraft:overworld chunk_x=13 chunk_z=-7");
        DiagnosticsLog.log("EXPLOSION_INCIDENT id=EXP-001 time=" + blast + " source=b8925d78-b9f blocks=314 entities=2"
                + " spawned=6 spawned_mod=mobdismemberment spawned_type=mobdismemberment:gib impact=client_hitch"
                + " client_hitch_ms=2856 client_hitch_after_ms=2101 client_top_mod=mobdismemberment"
                + " client_frame=EntityGib.m_8119_ client_samples=45 client_share=100% client_phase=steady"
                + " verdict=CONFIRMED cause=mobdismemberment");
        check("an explosion incident is red on the first occurrence", shown("RED") == 1
                && last().contains("[RED] Confirmed lag from mobdismemberment"));
        SHOWN.clear();
        DiagnosticsLog.log("EXPLOSION_INCIDENT id=EXP-002 time=" + utcClock() + " source=x blocks=10 entities=0"
                + " spawned=6 spawned_mod=mobdismemberment spawned_type=mobdismemberment:gib impact=client_hitch"
                + " client_hitch_ms=1200 client_hitch_after_ms=100 client_top_mod=mobdismemberment"
                + " client_frame=EntityGib.m_8119_ client_samples=25 client_share=96% client_phase=settling"
                + " verdict=CONFIRMED cause=mobdismemberment");
        check("an explosion decided in a loading phase never turns red", SHOWN.isEmpty());

        // ---- screen limit on the single red shape
        SHOWN.clear();
        Thread.sleep(1100);
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-112 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000"
                + " max_ms=2204 phase=steady top_mod=a_very_long_mod_name_beyond_reasonable_measurements_xxxxxxxxxxxxxxxxxx"
                + " frame=com.long.A samples=40 share=80% verdict=CONFIRMED cause=a_very_long_mod_name_beyond_reasonable_measurements_xxxxxxxxxxxxxxxxxx");
        check("oversized red screen text is clipped to 55 chars", shown("RED") == 1 && last().split("\\|").length >= 4
                && last().substring(last().lastIndexOf('|') + 1).length() <= 55);

        // ---- the copy key gets the latest full red line
        String copy = WarningSystem.lastWarningLine();
        check("copy key has the full confirmed red line", copy != null && copy.startsWith("[RED WARNING]")
                && copy.contains("verdict=CONFIRMED"));

        // ---- log on disk
        List<String> lines = stopAndRead(dir, "wt");
        long yellowLines = lines.stream().filter(l -> l.contains("[YELLOW WARNING]")).count();
        long orangeLines = lines.stream().filter(l -> l.contains("[ORANGE WARNING]")).count();
        long redLines = lines.stream().filter(l -> l.contains("[RED WARNING]")).count();
        check("yellow warnings are logged as information", yellowLines >= 5);
        check("orange evidence is logged", orangeLines >= 3);
        check("confirmed reds are logged", redLines >= 5);
        check("no verdict=ATTRIBUTED anywhere", lines.stream().noneMatch(l -> l.contains("ATTRIBUTED")));
        check("no hitch-created INC ids anywhere", lines.stream().noneMatch(l -> l.contains("incident_id=INC-")));
        check("no INCIDENT_ONGOING and no status=ended chains on warning lines", lines.stream()
                .filter(l -> l.contains(" id=WRN-"))
                .noneMatch(l -> l.contains("INCIDENT_ONGOING") || l.contains("status=ended")));
        check("every red line carries verdict=CONFIRMED and an incident id", lines.stream()
                .filter(l -> l.contains("[RED WARNING]") && l.contains(" id=WRN-"))
                .allMatch(l -> l.contains("verdict=CONFIRMED") && (l.contains("incident_id=SRV-") || l.contains("incident_id=EXP-"))));
        check("unknown-cause lines are honest", lines.stream().anyMatch(l ->
                l.contains("[ORANGE WARNING]") && l.contains("note=cause_unknown_check_full_log")));
        check("the first fold line is logged (repeats=2)", lines.stream().anyMatch(l ->
                l.contains("repeats=2") && l.contains("folded=true")));
        check("repeats past the first fold line are silent for 10 s (no repeats=3 spam)",
                lines.stream().noneMatch(l -> l.contains("repeats=3")));
        List<Integer> ids = lines.stream().filter(l -> l.contains("WRN-"))
                .map(l -> Integer.parseInt(l.replaceAll(".*WRN-(\\d+).*", "$1"))).toList();
        boolean increasing = true;
        for (int i = 1; i < ids.size(); i++) if (ids.get(i) <= ids.get(i - 1)) increasing = false;
        check("WRN ids strictly increasing", increasing && ids.size() >= 15);
        check("steady measured hitches log type=real_lag", lines.stream().anyMatch(l ->
                l.contains("type=real_lag") && l.contains("stream=server_tick")));

        // ---- CME regression: two confirmed groups closing in one flush used to re-enter LogPolicy
        // mid-iteration and kill the LagSentinel-Watch thread with a ConcurrentModificationException
        Path dir2 = Files.createTempDirectory("wt-cme");
        DiagnosticsLog.start(dir2, "client");
        WarningSystem.setSettings(settings(0, 0, 0, true, true));
        WarningSystem.setDisplay("client", new Recorder());
        SHOWN.clear();
        // three attributions per mod, 1.6 s apart so each group counts 3: both incidents pass the gate
        for (int i = 0; i < 3; i++) {
            DiagnosticsLog.log("SERVER_HITCH severity=CRITICAL duration_ms=2204 tick=100 phase=steady");
            DiagnosticsLog.log("HITCH_ATTRIBUTION side=server duration_ms=2204 tick=100 phase=steady samples=30 top_mod=cmemod_a "
                    + "top_mod_share=100% top_mod_frame=com.cme.A.run(A.java:1) all_stack_mods=cmemod_a:100%");
            Thread.sleep(1600);
        }
        for (int i = 0; i < 3; i++) {
            DiagnosticsLog.log("SERVER_HITCH severity=CRITICAL duration_ms=2210 tick=101 phase=steady");
            DiagnosticsLog.log("HITCH_ATTRIBUTION side=server duration_ms=2210 tick=101 phase=steady samples=30 top_mod=cmemod_b "
                    + "top_mod_share=100% top_mod_frame=com.cme.B.run(B.java:1) all_stack_mods=cmemod_b:100%");
            Thread.sleep(1600);
        }
        List<String> cmeLines = stopAndRead(dir2, "wt-cme");
        check("two confirmed incidents closed in one flush", cmeLines.stream()
                .filter(l -> l.contains("SERVER_INCIDENT") && l.contains("verdict=CONFIRMED")).count() == 2);
        check("both confirmed reds reached the log (no CME killed the thread)", cmeLines.stream()
                .filter(l -> l.contains("[RED WARNING]") && l.contains(" id=WRN-") && l.contains("verdict=CONFIRMED")).count() == 2);
        check("one red reached the screen, the same-second twin stayed log-only", shown("RED") == 1
                && cmeLines.stream().anyMatch(l -> l.contains("screen=skipped_same_second")));
        check("no ConcurrentModificationException anywhere", cmeLines.stream().noneMatch(l -> l.contains("ConcurrentModificationException")));

        // ---- rule 6: loading work is type=loading, log-only; steady evidence is type=real_lag
        Path dir3 = Files.createTempDirectory("wt-rule6");
        DiagnosticsLog.start(dir3, "client");
        WarningSystem.setSettings(settings(0, 0, 0, true, true));
        WarningSystem.setDisplay("client", new Recorder());
        SHOWN.clear();
        long lt = System.nanoTime();
        // the immersivepetroleum start-up freeze: 16.4 s during settling, with the entity-join frame
        WarningSystem.hitch("server", lt, lt + 16_400_000_000L,
                "samples=125 top_mod=immersivepetroleum top_mod_share=3% top_mod_frame=net.minecraftforge.eventbus.CommonEventHandler.onEntityJoiningWorld(EventBus.java:1)",
                "settling");
        Thread.sleep(1100);
        // a separate small loading hitch, OUTSIDE the 16 s freeze window (it must not merge into that episode)
        WarningSystem.hitch("server", lt + 20_000_000_000L, lt + 20_700_000_000L,
                "samples=10 top_mod=none top_mod_frame=net.minecraft.world.level.chunk.ChunkMap.loadChunk(ChunkMap.java:1)", "settling");
        check("loading freezes are log-only, never shown", shown("YELLOW") == 0 && shown("RED") == 0 && shown("ORANGE") == 0);
        Thread.sleep(1100);
        // three SEPARATE steady freezes (gaps > 3 s so each is its own episode): occurrence 1 -> 2 -> 3
        for (int i = 0; i < 3; i++) {
            long start = lt + 30_000_000_000L + i * 10_000_000_000L;
            WarningSystem.hitch("server", start, start + 2_100_000_000L,
                    "samples=30 top_mod=sample_mod top_mod_frame=example.sample.World.sync(world.java:9)", "steady");
            Thread.sleep(1100);
        }
        check("steady measured hitches never show red", shown("RED") == 0);
        WarningSystem.watchdogDied("client_tick", new RuntimeException("boom"));
        check("watchdog_died is orange evidence, not a red", shown("RED") == 0);
        // a CONFIRMED-looking attribution during settling: LogPolicy must cap it below CONFIRMED
        DiagnosticsLog.log("HITCH_ATTRIBUTION side=server duration_ms=2500 phase=settling samples=96 top_mod=sample_mod "
                + "top_mod_share=94% top_mod_frame=example.sample.Work.multiply(Work.java:1)");
        DiagnosticsLog.log("HITCH_ATTRIBUTION side=server duration_ms=3025 phase=settling samples=96 top_mod=sample_mod "
                + "top_mod_share=94% top_mod_frame=example.sample.Work.multiply(Work.java:1)");
        List<String> r6 = stopAndRead(dir3, "wt-rule6");
        check("type=loading carries phase= loading= occurrence= and the will-not-repeat note", r6.stream().anyMatch(l ->
                l.contains("type=loading") && l.contains("phase=settling") && l.contains("loading=entities_joining")
                        && l.contains("occurrence=first_time")
                        && l.contains("loading_phase_freeze_expected_to_finish_will_not_repeat_during_play")));
        check("the small settling hitch names the chunk stream", r6.stream().anyMatch(l ->
                l.contains("type=loading") && l.contains("loading=chunks") && l.contains("top_mod=none")));
        check("loading work never produced a red line", r6.stream().noneMatch(l ->
                l.contains("[RED WARNING]") && l.contains("top_mod=immersivepetroleum")));
        check("real_lag carries stream= and occurrence=", r6.stream().anyMatch(l ->
                l.contains("type=real_lag") && l.contains("stream=server_tick") && l.contains("occurrence=first_time")));
        check("third steady freeze reports occurrence=recurring_x3", r6.stream().anyMatch(l ->
                l.contains("occurrence=recurring_x3")));
        check("no ATTRIBUTED verdicts and no INC ids from measured freezes", r6.stream()
                .noneMatch(l -> l.contains("verdict=ATTRIBUTED") || l.contains("incident_id=INC-")));
        check("loading-phase incidents are capped below CONFIRMED", r6.stream()
                .filter(l -> l.contains("SERVER_INCIDENT") && l.contains("phase=settling"))
                .noneMatch(l -> l.contains("verdict=CONFIRMED")));
        check("loading-phase incident still keeps its STRONG evidence", r6.stream().anyMatch(l ->
                l.contains("SERVER_INCIDENT") && l.contains("phase=settling") && l.contains("verdict=STRONG")));
        check("watchdog_died is logged with its reason", r6.stream().anyMatch(l ->
                l.contains("[ORANGE WARNING]") && l.contains("type=watchdog_died") && l.contains("reason=java.lang.RuntimeException")));

        // ---- switches on the log level: warningsEnabled / earlyWarnings
        Path dir5 = Files.createTempDirectory("wt-switch");
        DiagnosticsLog.start(dir5, "client");
        WarningSystem.setSettings(settings(0, 0, 0, false, true));
        WarningSystem.setDisplay("client", new Recorder());
        WarningSystem.glitch("client", "velocity_impossible", "x:y", "uuid=u9");
        DiagnosticsLog.log("SERVER_INCIDENT id=SRV-201 first=00:52:40.000 last=00:53:00.000 count=3 total_ms=5000 max_ms=2204"
                + " phase=steady top_mod=swm frame=com.sw.A samples=40 share=80% verdict=CONFIRMED cause=swm");
        List<String> sw = stopAndRead(dir5, "wt-switch");
        check("master switch silences even the log lines", sw.stream().noneMatch(l ->
                l.contains("_WARNING id=") || l.contains("type=near_crash")));
        Path dir5b = Files.createTempDirectory("wt-switch2");
        DiagnosticsLog.start(dir5b, "client");
        WarningSystem.setSettings(settings(0, 0, 0, true, false));
        WarningSystem.setDisplay("client", new Recorder());
        WarningSystem.glitch("client", "velocity_impossible", "x:y", "uuid=u9");
        List<String> sw2 = stopAndRead(dir5b, "wt-switch2");
        check("earlyWarnings=false silences yellow", sw2.stream().noneMatch(l -> l.contains("_WARNING id=")));

        // ---- CHUNK_LOAD/ENTITY_JOIN exist only inside a confirmed incident's window
        Path dir6 = Files.createTempDirectory("wt-context");
        DiagnosticsLog.start(dir6, "client");
        WarningSystem.setSettings(settings(0, 0, 0, true, true));
        WarningSystem.setDisplay("client", new Recorder());
        SHOWN.clear();
        long base = System.currentTimeMillis();
        DiagnosticsLog.setClock(() -> base);
        WarningSystem.setClock(() -> base);
        DiagnosticsLog.log("CHUNK_LOAD dimension=minecraft:overworld chunk_x=99 chunk_z=99"); // 30 s before the blast
        long blastMs = base + 30_000L;
        DiagnosticsLog.setClock(() -> blastMs);
        WarningSystem.setClock(() -> blastMs);
        String blast2 = LocalTime.ofInstant(java.time.Instant.ofEpochMilli(blastMs), ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS"));
        DiagnosticsLog.log("ENTITY_JOIN side=server type=mobdismemberment:gib entity=gibA pos=1,64,1");
        DiagnosticsLog.log("ENTITY_JOIN side=server type=mobdismemberment:gib entity=gibB pos=2,64,1");
        DiagnosticsLog.log("CHUNK_LOAD dimension=minecraft:overworld chunk_x=1 chunk_z=1");
        DiagnosticsLog.log("EXPLOSION_INCIDENT id=EXP-010 time=" + blast2 + " source=abc blocks=10 entities=0"
                + " spawned=6 spawned_mod=mobdismemberment spawned_type=mobdismemberment:gib impact=client_hitch"
                + " client_hitch_ms=1500 client_hitch_after_ms=100 client_top_mod=mobdismemberment"
                + " client_frame=EntityGib.m_8119_ client_samples=30 client_share=95% client_phase=steady"
                + " verdict=CONFIRMED cause=mobdismemberment");
        DiagnosticsLog.setClock(null);
        WarningSystem.setClock(null);
        List<String> ctx = stopAndRead(dir6, "wt-context");
        check("the red fired for the context test", shown("RED") == 1);
        int header = -1;
        for (int i = 0; i < ctx.size(); i++) if (ctx.get(i).contains("INCIDENT_CONTEXT_START id=EXP-010")) header = i;
        check("the context header is written under the incident id", header >= 0);
        long contextRecords = 0;
        for (String l : ctx) if (l.contains(" | CHUNK_LOAD ") || l.contains(" | ENTITY_JOIN ")) contextRecords++;
        check("only the claimed window was written (2 joins + 1 chunk)", contextRecords == 3 && header > 0);
        boolean joinsInside = false;
        for (int i = header; i < ctx.size(); i++)
            if (ctx.get(i).contains(" | ENTITY_JOIN ") && ctx.get(i).contains("gibA")) joinsInside = true;
        check("the join records sit inside the incident context block", joinsInside);
        check("the far-away context record is not written", ctx.stream().noneMatch(l -> l.contains("chunk_x=99")));

        // ---- session-11 report 2.1/2.3: render mods and libraries are never the top_mod
        StackSampler sampler = new StackSampler("client", () -> Thread.currentThread(), 50);
        StackTraceElement renderFrame = new StackTraceElement("TRANSFORMER", "embeddium", "1.0",
                "me.jellysquid.mods.sodium.client.render.Render", "draw", "Render.java", 10);
        StackTraceElement libraryFrame = new StackTraceElement("TRANSFORMER", "architectury", "9.2.14",
                "dev.architectury.event.Event", "post", "Event.java", 5);
        StackTraceElement realFrame = new StackTraceElement("TRANSFORMER", "sample_mod", "1.3.1",
                "example.sample.World", "sync", "World.java", 9);
        long st = System.nanoTime();
        sampler.add(st, new StackTraceElement[] {renderFrame, libraryFrame, realFrame}, Thread.State.RUNNABLE);
        String report = sampler.describe(st - 1, st + 1);
        check("render/library frames are skipped: the real mod is top_mod", report.contains("top_mod=sample_mod "));
        check("what was skipped stays visible in the report", report.contains("top_mod_skipped_render=embeddium")
                && report.contains("top_mod_skipped_library=architectury"));
        StackSampler libraryOnly = new StackSampler("client", () -> Thread.currentThread(), 50);
        libraryOnly.add(st, new StackTraceElement[] {libraryFrame, renderFrame}, Thread.State.RUNNABLE);
        String libraryReport = libraryOnly.describe(st - 1, st + 1);
        check("a render/library-only stack is top_mod=none and says what it skipped", libraryReport.contains("top_mod=none")
                && libraryReport.contains("top_mod_skipped_library=architectury")
                && libraryReport.contains("top_mod_skipped_render=embeddium"));

        // ---- session-11 report 4.2: the near/far top-types format of the one-second ENTITY_SNAPSHOT line
        java.util.Map<String, Integer> entityTypes = new java.util.LinkedHashMap<>();
        entityTypes.put("minecraft:bee", 20);
        entityTypes.put("mobdismemberment:gib", 6);
        entityTypes.put("minecraft:creeper", 6);
        check("entity snapshot top types format", AreaEntityMonitor.formatTopTypes(entityTypes)
                .equals("minecraft:bee:20,minecraft:creeper:6,mobdismemberment:gib:6"));
        check("empty top types read none", AreaEntityMonitor.formatTopTypes(new java.util.HashMap<>()).equals("none"));

        System.out.println("TOTAL_WARNING_CHECKS=" + checks);
        if (failed) System.exit(1);
    }
}
