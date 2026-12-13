package com.yaseen.lagsentinel;

import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The warning layer on top of the session log. Since 1.8.0 every warning is a log record only: nothing is sent to chat, the
 * HUD or the console, and the in-game remarks below (chat, hotbar, title, sound) describe what 1.7.x did.
 *
 * The warning layer on top of the session log. Two texts per warning, never mixed:
 * <ul>
 * <li>{@code game_text} — English, at most 55 characters, "what happened and which mod": shown above the hotbar
 * for RED warnings only. Format: {@code [RED] Confirmed lag from mobdismemberment - check log}. No ids, no
 * frames, no lock owners, nothing in the chat (1.7.4: the red line lives above the hotbar only).</li>
 * <li>{@code log_text} — English, unlimited, "why and how and exactly where": one line per warning in the session
 * log, prefixed {@code [YELLOW WARNING]} / {@code [ORANGE WARNING]} / {@code [RED WARNING]} so any text editor
 * search finds them, followed by every detail field (id, frame, lock_owner, warning_source, verdict, incident_id).
 * </li>
 * </ul>
 *
 * Levels (1.7.4, session-1 report): YELLOW and ORANGE are LOG-ONLY information — they never reach the screen,
 * the chat or the console, whatever they say (rising entities, heap, loading freezes, measured hitches). RED is
 * the only level that shows in game, and only when the cause is certain: the five-condition gate demands
 * phase=steady, verdict=CONFIRMED, samples >= 20, share >= 70% and the same mod+frame seen >= 3 times (on the
 * incident line or across the session); explosion incidents carry their spawn evidence instead of the count.
 * The only red shape is "[RED] Confirmed lag from &lt;mod&gt;". Everything else that used to be red (measured 2 s+
 * hitches, near-crash glitches, watchdog errors) is orange evidence in the log.
 *
 * In game a RED warning appears above the hotbar for 5 s, then fades; repeats inside the 120 s cooldown update
 * the hotbar line with an {@code (xN)} counter. The chat stays quiet (session-1 report 5). Red plays one soft
 * sound (config {@code redSoundEnabled}). No full-screen title: it covers the fight.
 *
 * Anti-spam: the same cause warns at most once per its cooldown — yellow 30 s, orange 60 s, red 120 s
 * ({@code warningCooldownSeconds} / {@code orangeCooldownSeconds} / {@code redCooldownSeconds}). Fires inside the
 * cooldown still log (with {@code repeats=N folded=true}); a RED repeat updates the hotbar line with an
 * {@code (xN)} counter and counts as repeats; the LOG gets the first fold
 * ({@code repeats=N folded=true}) and then at most one fold line per 10 s per cause — everything in between
 * counts silently (session-11 report: one chunk storm used to write 617 folded lines). One ongoing freeze is one
 * incident: the watchdog reports at 5 s intervals become {@code INCIDENT_ONGOING} progress lines, and the incident
 * closes with one {@code status=ended duration_total_ms=...} line — no new warning, however long the freeze lasts.
 * If a server and a client warning land in the same second, only the more dangerous one reaches the screen
 * ({@code screen=skipped_same_second} on the other line).
 *
 * Rule 6 — loading work is not real lag (session-11 report 4.1; session-1 report 2): a freeze outside the steady
 * phase logs {@code type=loading} with {@code phase=} and {@code loading=} (what was loading, from the attribution
 * frame) and {@code occurrence=first_time}; it can never be red and never CONFIRMED. A freeze in the steady phase is
 * {@code type=real_lag} with {@code stream=server_tick|client_render} and {@code occurrence=first_time|repeat_N|recurring_xN}.
 * A CONFIRMED incident decided in a loading phase stays log evidence and never escalates to a red warning.
 *
 * Early monitors (in-memory only, no log traffic until they trip): entities_rising, heap_rising, learned entity-lifecycle
 * retention, chunk_tracker_growing, archive_growing, tick_slowing,
 * entity_glitch.
 *
 * Like {@link LogPolicy} this class has no Minecraft dependency: text goes out through the {@link Display} interface
 * (server packets / client HUD implementations live elsewhere) and settings through {@link Settings}, so the rules
 * can be tested on their own. To keep the lock order safe (DiagnosticsLog is synchronized and calls back into this
 * class), no {@link DiagnosticsLog} call is ever made while holding this class's lock: synchronized methods only
 * decide, and the caller emits outside the lock.
 */
final class WarningSystem {
    enum Level {
        YELLOW(0, "[YELLOW WARNING]"), ORANGE(1, "[ORANGE WARNING]"), RED(2, "[RED WARNING]");
        final int rank;
        final String kind;
        Level(int rank, String kind) { this.rank = rank; this.kind = kind; }
        /** The short screen tag of this level, like "[RED]". */
        final String tag() { return kind.substring(0, kind.indexOf(' ')) + "]"; }
    }

    /** Maximum characters of any in-game warning text (chat line and hotbar line). */
    static final int SCREEN_LIMIT = 55;
    /** Seconds one hotbar line stays up, per level: yellow 2, orange 3, red 5. */
    static int stayTicks(Level level) { return level == Level.YELLOW ? 40 : level == Level.ORANGE ? 60 : 100; }

    /** One rendered warning for a display implementation. Text is plain; the display adds colour and the prefix. */
    static final class Warning {
        final Level level;
        final String type, text;
        final int stayTicks;
        /** true = a repeat inside the cooldown: update the hotbar line only, no chat, no sound. */
        final boolean refresh;
        /** true = shown above the hotbar only; the chat stays quiet for every red (session-1 report 5). */
        final boolean hotbarOnly;
        Warning(Level level, String type, String text, int stayTicks, boolean refresh) {
            this(level, type, text, stayTicks, refresh, false);
        }
        Warning(Level level, String type, String text, int stayTicks, boolean refresh, boolean hotbarOnly) {
            this.level = level; this.type = type; this.text = text; this.stayTicks = stayTicks;
            this.refresh = refresh; this.hotbarOnly = hotbarOnly;
        }
    }

    /** Where a warning is shown. One implementation per side; both may be installed (single player). */
    interface Display {
        void show(Warning warning);
    }

    /** The warnings section of the config, read live. Null settings means "all defaults on". */
    interface Settings {
        boolean warningsEnabled();
        boolean earlyWarnings();
        boolean showYellow();
        boolean showOrange();
        int yellowCooldownSeconds();
        int orangeCooldownSeconds();
        /** Seconds between two red warnings for the same cause (same type + mod). */
        int redCooldownSeconds();
        boolean consoleWarnings();
    }

    // ------------------------------------------------------------------ thresholds (spec values)

    static final int ENTITY_RISE_MIN = 100;                 // entities_rising: more than this in the window
    static final long ENTITY_RISE_WINDOW_NS = 30_000_000_000L;
    static final long HEAP_RISE_BYTES = 500L * 1048576L;    // heap_rising: more than this in the window
    static final long HEAP_WINDOW_NS = 60_000_000_000L;
    static final int CHUNK_LIMIT = 500;                     // chunk_tracker_growing: loaded chunks above the expected
    static final long ARCHIVE_BYTES = 100L * 1048576L;      // archive_growing: single mod file above this
    static final int TICK_SLOW_MS = 100;                    // tick_slowing: tick above this ...
    static final long TICK_SLOW_WINDOW_NS = 5_000_000_000L; // ... continuously for this long
    static final long STRONG_HITCH_MS = 200;                // small/medium hitch warning floor
    static final long CRITICAL_HITCH_MS = 2_000;            // a hitch above this is red (with a known mod)
    static final long ARCHIVE_SCAN_INTERVAL_NS = 30_000_000_000L;
    static final long ARCHIVE_REPEAT_NS = 300_000_000_000L;
    static final int ARCHIVE_SCAN_DEPTH = 3;
    /** Hard ceiling for one walk, so a huge instance can never turn the background scan into a disk storm. */
    static final int ARCHIVE_MAX_FILES = 20_000;
    static final long LOCK_FRESH_MS = 6_000L;

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    // "Common Bugfixes" stays skipped while the renamed-from folder may still exist on disk (1.10.0):
    // its old logs must never be reported as mod-owned archives.
    // 1.10.2: "mods" is NO LONGER skipped. The rule exists to catch a single huge mod file, and skipping the
    // mods folder made that impossible while the walk still paid to stat every jar in it. Folders that can
    // never hold a mod-owned archive (worlds, logs, the loader's own libraries) are pruned before they are entered.
    private static final String[] ARCHIVE_SKIP_DIRS = {"saves", "logs", "versions", "libraries", ".gradle",
            "cache", "crash-reports", "LagSentinel", "Common Bugfixes", "Everything in this world", "run", "run-server", ".cache"};

    private static volatile Settings settings;
    private static volatile Display serverDisplay;
    private static volatile Display clientDisplay;
    /** Millisecond wall clock; replays inject the captured session time so cooldowns and gates behave exactly
     *  like they did in the recorded session. Production always runs on the real clock. (Not the CLOCK formatter
     *  below: this one only supplies numbers.) */
    static volatile java.util.function.LongSupplier MILLIS = System::currentTimeMillis;

    private static long session = -1;
    private static int warningIds;
    private static final Map<String, Long> COOLDOWN_UNTIL = new HashMap<>();
    private static final Map<String, Integer> REPEATS = new HashMap<>();
    /** Cause key -> wall clock of the last FOLD line written; folds log at most one line per 10 s (session-11 4.3). */
    private static final Map<String, Long> FOLD_LINE_MS = new HashMap<>();
    /** Side|phase-kind|mod -> how many fresh warnings this cause already produced (occurrence= field, rule 6). */
    private static final Map<String, Integer> OCCURRENCE = new HashMap<>();
    /** mod|frame -> confirmed incidents of exactly this attribution seen this session; the red gate wants >= 3. */
    private static final Map<String, Integer> CONFIRMED_SEEN = new HashMap<>();
    /** mod -> total confirmed hitches this session across ALL frames (mod-level dominance gate, 1.10.1). */
    private static final Map<String, Integer> CONFIRMED_MOD_SEEN = new HashMap<>();
    /** mod -> the frames of its confirmed incidents, so the dominance red can show how the work rotates. */
    private static final Map<String, java.util.Set<String>> CONFIRMED_MOD_FRAMES = new HashMap<>();
    /** Dimension -> chunk count of the last chunk_tracker_growing warning; a plateau never warns again. */
    private static final Map<String, Integer> LAST_CHUNKS_WARNED = new HashMap<>();
    private static final Map<String, Long> EPISODE_END_NS = new HashMap<>();
    private static final Map<String, Integer> EPISODE_WARNED_RANK = new HashMap<>();
    private static final Map<String, Incident> ACTIVE_INCIDENT = new HashMap<>();
    /** One warning per second on the screen: the wall second and the rank of what was shown in it. */
    private static long screenSecond = -1;
    private static int screenRank = -1;
    /** Written by the background walk, cleared by a session reset on a game thread: concurrent on purpose (1.10.2). */
    private static final Map<String, Long> ARCHIVE_SIZES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Long> ARCHIVE_WARNED_NS = new java.util.concurrent.ConcurrentHashMap<>();
    /** One pending directory is enough: the walk is idempotent and the 30 s gate already limits requests. */
    private static final java.util.concurrent.ArrayBlockingQueue<Path> ARCHIVE_PENDING = new java.util.concurrent.ArrayBlockingQueue<>(2);
    private static final Object ARCHIVE_WORKER_LOCK = new Object();
    private static volatile boolean archiveWorkerStarted;
    /** 10 s cache of the chunk frame owner snapshot (see chunkFrameOwners). */
    private static final long CHUNK_OWNER_TTL_NS = 10_000_000_000L;
    private static volatile String[] CHUNK_OWNER_CACHE;
    private static volatile long CHUNK_OWNER_CACHE_NS;
    private static final Deque<long[]> ENTITY_WINDOW = new ArrayDeque<>(); // {ns, total}
    private static final Deque<long[]> HEAP_WINDOW = new ArrayDeque<>();   // {ns, usedBytes}
    private static long slowSinceNs;
    private static long lastArchiveScanNs;
    private static long lastArchiveScanMs;
    private static String lockOwnerThread, lockOwnerMod;
    private static long lockOwnerMs;
    /** The full log line of the most recent warning, for the Copy Last Warning key. */
    private static volatile String lastWarningLine;

    /** One red-worthy freeze: opened with its warning, fed by INCIDENT_ONGOING, closed with status=ended. */
    private static final class Incident {
        final String id, side, type, mod; final long startNs; long lastEndNs;
        Incident(String id, String side, String type, String mod, long startNs, long lastEndNs) {
            this.id = id; this.side = side; this.type = type; this.mod = mod;
            this.startNs = startNs; this.lastEndNs = lastEndNs;
        }
    }

    private WarningSystem() {}

    // ------------------------------------------------------------------ wiring

    static void setSettings(Settings s) { settings = s; }
    static void setDisplay(String side, Display d) {
        if ("server".equals(side)) serverDisplay = d; else clientDisplay = d;
    }

    private static boolean on() { Settings s = settings; return s == null || s.warningsEnabled(); }
    private static boolean earlyOn() { Settings s = settings; return s == null || s.earlyWarnings(); }
    private static boolean showYellow() { Settings s = settings; return s == null || s.showYellow(); }
    private static boolean showOrange() { Settings s = settings; return s == null || s.showOrange(); }
    private static int yellowCooldownSeconds() { Settings s = settings; return s == null ? 30 : s.yellowCooldownSeconds(); }
    private static int orangeCooldownSeconds() { Settings s = settings; return s == null ? 60 : s.orangeCooldownSeconds(); }
    private static int redCooldownSeconds() { Settings s = settings; return s == null ? 120 : s.redCooldownSeconds(); }

    // ------------------------------------------------------------------ session

    private static synchronized void checkSession() {
        long id = DiagnosticsLog.sessionId();
        if (id == session) return;
        session = id;
        warningIds = 0;
        COOLDOWN_UNTIL.clear();
        REPEATS.clear();
        FOLD_LINE_MS.clear();
        OCCURRENCE.clear();
        CONFIRMED_SEEN.clear();
        CONFIRMED_MOD_SEEN.clear();
        CONFIRMED_MOD_FRAMES.clear();
        LAST_CHUNKS_WARNED.clear();
        EPISODE_END_NS.clear();
        EPISODE_WARNED_RANK.clear();
        ACTIVE_INCIDENT.clear();
        ARCHIVE_SIZES.clear();
        ARCHIVE_WARNED_NS.clear();
        ENTITY_WINDOW.clear();
        HEAP_WINDOW.clear();
        slowSinceNs = 0L;
        lastArchiveScanNs = 0L;
        lastArchiveScanMs = 0L;
        lockOwnerThread = null;
        lockOwnerMod = null;
        lockOwnerMs = 0L;
        screenSecond = -1;
        screenRank = -1;
        lastWarningLine = null;
    }

    /** The full log line of the most recent warning (for the Copy Last Warning key); null when there was none. */
    static String lastWarningLine() { return lastWarningLine; }

    // ------------------------------------------------------------------ decision core

    /**
     * One warning decision. {@code line} is the full English log line (never shortened); {@code text} is the
     * English screen text (never longer than {@link #SCREEN_LIMIT}); show = chat + hotbar (+ sound for red),
     * refresh = hotbar (xN) update only, log-only = the log line exists and the screen stays quiet.
     * {@code preLine} is an extra lifecycle line (INCIDENT_CLOSE status=ended) logged before the warning line.
     */
    private static final class Decision {
        final Level level; final String side, preLine, line, text; final boolean show, refresh;
        Decision(Level level, String side, String line, String text, boolean show, boolean refresh) {
            this(level, side, null, line, text, show, refresh);
        }
        Decision(Level level, String side, String preLine, String line, String text, boolean show, boolean refresh) {
            this.level = level; this.side = side; this.preLine = preLine; this.line = line; this.text = text;
            this.show = show; this.refresh = refresh;
        }
    }

    private static void fire(Level level, String side, String type, String detail, String gameText, String cause) {
        Decision d = decide(level, side, type, detail, gameText, cause);
        if (d != null) emit(d);
    }

    /**
     * The single gate for every warning: switches, then the per-cause cooldown (yellow 30 s / orange 60 s /
     * red 120 s), then the one-warning-per-second screen rule. Inside the cooldown the warning still LOGS
     * (repeats=N folded=true, aggregated=true from the third) and refreshes the hotbar line with (xN) instead
     * of sending a new chat message or playing a sound.
     */
    private static synchronized Decision decide(Level level, String side, String type, String detail,
                                                String gameText, String cause) {
        checkSession();
        if (!on()) return null;
        if (level == Level.YELLOW && (!earlyOn() || !showYellow())) return null;
        if (level == Level.ORANGE && !showOrange()) return null;
        String key = level + "|" + cause;
        long nowMs = nowMs();
        String id = String.format(Locale.ROOT, "WRN-%03d", ++warningIds);
        String time = CLOCK.format(Instant.now());
        Long until = COOLDOWN_UNTIL.get(key);
        if (until != null && nowMs < until) {
            int n = REPEATS.merge(key, 1, Integer::sum);
            // anti-spam (session-11 report 4.3): the fold used to write one log line PER repeat — one chunk
            // storm produced 617 folded lines. The (xN) hotbar counter still updates every time; the LOG gets
            // the first fold and then at most one line per 10 s per cause, everything else counts silently.
            Long lastFold = FOLD_LINE_MS.get(key);
            // 1.19.2: slow trend warnings (entities rising, heap rising, chunk tracker growing) repeat for
            // minutes with the same meaning. First repeat plus one line per MINUTE is enough; the folded line
            // carries the current value, so the trend is still visible without 17 identical records.
            boolean slowTrend = "entities_rising".equals(cause) || "heap_rising".equals(cause)
                    || "chunk_tracker_growing".equals(cause) || "archive_growing".equals(cause);
            long foldWindowMs = slowTrend ? 60_000L : 10_000L;
            boolean logFold = n == 2 || lastFold == null || nowMs - lastFold >= foldWindowMs;
            if (logFold) FOLD_LINE_MS.put(key, nowMs);
            String line = logFold
                    ? level.kind + " id=" + id + " time=" + time + " type=" + type + " repeats=" + n
                            + " folded=true" + (n >= 3 ? " aggregated=true" : "") + " " + detail
                    : null;
            // yellow/orange are log-only information (1.7.4): the screen, the chat and the sound stay quiet
            return level == Level.RED
                    ? new Decision(level, side, line, screenText(gameText, n), false, true)
                    : new Decision(level, side, line, null, false, false);
        }
        long cooldownMs = (level == Level.YELLOW ? yellowCooldownSeconds()
                : level == Level.ORANGE ? orangeCooldownSeconds() : redCooldownSeconds()) * 1000L;
        COOLDOWN_UNTIL.put(key, nowMs + cooldownMs);
        REPEATS.put(key, 1);
        // one warning per second on the screen: if what was already shown this second is at least as dangerous,
        // this one goes to the log only
        long second = nowMs / 1000L;
        if (second == screenSecond && level.rank <= screenRank) {
            String line = level.kind + " id=" + id + " time=" + time + " type=" + type + " " + detail
                    + " screen=skipped_same_second";
            return new Decision(level, side, line, null, false, false);
        }
        screenSecond = second;
        screenRank = level.rank;
        String line = level.kind + " id=" + id + " time=" + time + " type=" + type + " " + detail;
        if (level != Level.RED) return new Decision(level, side, line, null, false, false);
        return new Decision(level, side, line, screenText(gameText, 1), true, false);
    }

    /** The screen text with its repeat counter, clipped to the 55-character screen limit BEFORE it is shown;
     *  the (xN) counter is always kept visible — the base text is what gets shortened. */
    private static String screenText(String gameText, int repeats) {
        String suffix = repeats > 1 ? " (x" + repeats + ")" : "";
        String base = gameText;
        if (base.length() + suffix.length() > SCREEN_LIMIT)
            base = base.substring(0, Math.max(1, SCREEN_LIMIT - suffix.length() - 1)) + "…";
        return base + suffix;
    }

    /** Outside the class lock: the log is synchronized and must never be entered while this lock is held. */
    private static void emit(Decision d) {
        // every warning is logged even when its screen part is suppressed; without an open log session there is
        // nothing to write into and no display to address, which also keeps LogPolicy replays clean
        if (!DiagnosticsLog.isOpen()) return;
        if (d.preLine != null) DiagnosticsLog.log(d.preLine);
        // a silent fold carries no line: the repeat is counted, the hotbar refreshes, the log stays quiet
        if (d.line != null) {
            DiagnosticsLog.log(d.line);
            if (d.line.startsWith(d.level.kind)) lastWarningLine = d.line;
        }
        // Warnings are log records only (1.8.0): nothing is sent to chat, the HUD or the console. A Display can still be
        // attached by tests that want to observe what would have been shown.
        if (!d.show && !d.refresh) return;
        Warning w = new Warning(d.level, "", d.text, stayTicks(d.level), !d.show, d.level == Level.RED);
        Display display = "server".equals(d.side) ? serverDisplay : clientDisplay;
        if (display == null && "server".equals(d.side)) display = clientDisplay;
        if (display != null) {
            try {
                display.show(w);
            } catch (Throwable error) {
                DiagnosticsLog.log("WARNING_DISPLAY_FAILED side=" + d.side + " reason=" + DiagnosticsLog.clean(error.toString()));
            }
        }
    }

    // ------------------------------------------------------------------ at-lag warnings

    /**
     * A finished hitch window [startNs, endNs] measured on the game thread (server tick or client frame).
     * Under 200 ms stays log-only. 200 ms and above is orange — log-only evidence since 1.7.4: a measured hitch
     * can never be red, whatever its duration or attribution. The red comes only from confirmed incident lines
     * through {@link #confirmedIncident}. The tick report, the render report and the watchdog reports of one
     * ongoing freeze are one episode and log once; a higher level inside the episode still logs.
     */
    static void hitch(String side, long startNs, long endNs, String attribution) {
        hitch(side, startNs, endNs, attribution, "server".equals(side) ? PhaseTracker.server() : PhaseTracker.client());
    }

    /** Same with an explicit phase, so the rule-6 classification can be tested without a running game. */
    static void hitch(String side, long startNs, long endNs, String attribution, String phase) {
        long durationMs = (endNs - startNs) / 1_000_000L;
        if (durationMs < STRONG_HITCH_MS) return;
        Level level = durationMs > CRITICAL_HITCH_MS ? Level.RED : Level.ORANGE;
        Decision d = decideHitch(side, startNs, endNs, level, durationMs, attribution, false, phase);
        if (d != null) emit(d);
    }

    /**
     * A watchdog report that a thread is stalled right now (the freeze is still happening). This is the warning the
     * player sees while the game is frozen. One episode per freeze, exactly like {@link #hitch}; the follow-up
     * reports at 5 s intervals become INCIDENT_ONGOING progress lines instead of new warnings.
     */
    static void stall(String monitorName, long stalledMs, long lastProgressNanos, long detectedNs, String attribution) {
        stall(monitorName, stalledMs, lastProgressNanos, detectedNs, attribution, PhaseTracker.forMonitor(monitorName));
    }

    /** Same with an explicit phase, so the rule-6 classification can be tested without a running game. */
    static void stall(String monitorName, long stalledMs, long lastProgressNanos, long detectedNs, String attribution, String phase) {
        if (stalledMs < STRONG_HITCH_MS) return;
        String side = monitorName.startsWith("server") ? "server" : "client";
        Level level = stalledMs > CRITICAL_HITCH_MS ? Level.RED : Level.ORANGE;
        Decision d = decideHitch(side, lastProgressNanos, detectedNs, level, stalledMs, attribution, true, phase);
        if (d != null) emit(d);
    }

    private static synchronized Decision decideHitch(String side, long startNs, long endNs, Level level,
                                                     long durationMs, String attribution, boolean ongoing, String phase) {
        checkSession();
        if (!on()) return null;
        // rule 6 (session-11 report 4.1): a freeze outside the steady phase is loading work — world generation,
        // recipe setup, entity joining — not real lag. It warns yellow as normal_load and can NEVER be red or
        // orange: the 16 s immersivepetroleum start-up freeze and a confirmed steady lag used to look identical.
        boolean loadingPhase = !"steady".equals(phase);
        if (loadingPhase) level = Level.YELLOW;
        if (level == Level.ORANGE && !showOrange()) return null;
        // one ongoing freeze is one episode no matter how long it lasts: its start stays before the last
        // report's end, so the watchdog reports at 5 s intervals all fold into the same episode
        Long episodeEnd = EPISODE_END_NS.get(side);
        Integer warnedRank = EPISODE_WARNED_RANK.get(side);
        boolean sameEpisode = episodeEnd != null && startNs <= episodeEnd + 3_000_000_000L;
        if (sameEpisode && warnedRank != null && level.rank <= warnedRank) {
            if (endNs > episodeEnd) EPISODE_END_NS.put(side, endNs);
            Incident incident = ACTIVE_INCIDENT.get(side);
            if (incident != null) incident.lastEndNs = Math.max(incident.lastEndNs, endNs);
            if (incident != null && ongoing) {
                // the freeze is still going: progress line, no new warning (one incident, one warning)
                return new Decision(level, side, "INCIDENT_ONGOING id=" + incident.id + " side=" + side
                        + " current_duration_ms=" + durationMs, null, false, false);
            }
            if (incident != null) {
                // a measured hitch with the same start means the freeze just completed: close the incident
                return new Decision(level, side, closeLine(incident, endNs), null, false, false);
            }
            return null;
        }
        String preLine = sameEpisode ? null : closeLine(ACTIVE_INCIDENT.get(side), episodeEnd);

        String topMod = "none";
        String frame = null;
        if (attribution != null) {
            String parsed = kvValue(attribution, "top_mod");
            if (parsed != null && !parsed.isEmpty()) topMod = parsed;
            frame = kvValue(attribution, "top_mod_frame");
        }
        // red is reserved for CONFIRMED incidents (session-1 report 3/4): a measured hitch is orange evidence,
        // with or without a known mod
        if (level == Level.RED) level = Level.ORANGE;
        EPISODE_END_NS.put(side, endNs);
        EPISODE_WARNED_RANK.put(side, level.rank);
        String stream = "server".equals(side) ? "server_tick" : "client_render";
        String type = loadingPhase ? "loading" : "real_lag";
        // incidents exist only as confirmed incident lines from LogPolicy (session-1 report 5): a measured hitch
        // never opens one, and no status=ended chain hangs off it
        ACTIVE_INCIDENT.remove(side);
        // occurrence (rule 6): first_and_only loading work is normal; the same cause repeating in the steady
        // phase is what makes it a recurring real lag. Loading and steady occurrences are counted separately.
        int occurrence = OCCURRENCE.merge("hitch|" + side + "|" + topMod + "|" + (loadingPhase ? "load" : "steady"),
                1, Integer::sum);
        String occurrenceField = occurrence == 1 ? "first_time"
                : occurrence < 3 ? "repeat_" + occurrence : "recurring_x" + occurrence;

        String owner = freshLockOwner(nowMs());
        String ownerMod = owner == null ? null : peekLockOwnerMod();
        String frameClass = frameClass(frame);
        boolean knownMod = !"none".equals(topMod);
        String gameText = loadingPhase
                ? (knownMod ? Level.YELLOW.tag() + " Loading work: " + seconds(durationMs) + " - " + topMod
                            : Level.YELLOW.tag() + " Loading work: " + seconds(durationMs))
                : (knownMod ? level.tag() + " " + ("server".equals(side) ? "Server lag" : "Client lag")
                                        + " " + seconds(durationMs) + " - " + topMod
                            : Level.ORANGE.tag() + " Big lag, cause unknown - check log");
        String detail = "duration_ms=" + durationMs + " top_mod=" + topMod
                + (frameClass == null ? "" : " frame=" + frameClass)
                + (loadingPhase
                        ? " phase=" + phase + " loading=" + loadingStream(frame)
                          + " note=loading_phase_freeze_expected_to_finish_will_not_repeat_during_play"
                        : " stream=" + stream)
                + " occurrence=" + occurrenceField
                + (owner == null ? "" : " lock_owner=" + DiagnosticsLog.clean(owner))
                + (ownerMod == null ? "" : " lock_owner_mod=" + DiagnosticsLog.clean(ownerMod))
                + " warning_source=" + (ongoing ? "watchdog_during_freeze" : "measured_after") + " cause_confidence=attribution"
                // 1.10.2: the loading branch already carries note=, so a second note= made the line unparseable
                + (knownMod || loadingPhase ? "" : " note=cause_unknown_check_full_log");
        ModImpactTracker.recordHitch(topMod, frameClass, durationMs, side);
        // hardware versus mod (1.10.0): the capacity field says whether the device looked overwhelmed
        // (heavy scene, degraded baseline, GC pressure) or whether one mod owned the samples
        if (DiagnosticsConfig.capacityAssessment()) {
            String capacity = CapacityAssessor.hitchVerdict(side, durationMs, topMod, attribution, phase);
            if (capacity != null) detail += " " + capacity;
        }
        Decision d = decide(level, side, type, detail, gameText, "hitch|" + topMod);
        if (d == null) return preLine == null ? null : new Decision(level, side, preLine, null, false, false);
        return preLine == null ? d : new Decision(d.level, d.side, preLine, d.line, d.text, d.show, d.refresh);
    }

    /** What was loading during a normal_load freeze, read out of the attribution frame (session-11 report 4.1). */
    private static String loadingStream(String frame) {
        if (frame == null) return "unknown_startup_work";
        String f = frame.toLowerCase(Locale.ROOT);
        if (f.contains("chunkserializer") || f.contains("save")) return "world_save_or_serialize";
        if (f.contains("recipe")) return "recipes";
        if (f.contains("regist") || f.contains("commonsetup") || f.contains("modconstruct")) return "mod_registration";
        if (f.contains("classloader") || f.contains("defineclass")) return "class_loading";
        if (f.contains("entityjoin") || f.contains("onentityjoiningworld")) return "entities_joining";
        if (f.contains("ticket")) return "chunk_tickets";
        if (f.contains("chunk") || f.contains("levelchunk")) return "chunks";
        if (f.contains("network") || f.contains("channel")) return "network_setup";
        if (f.contains("world") || f.contains("serverlevel")) return "world_load";
        return "mod_tasks";
    }

    /** The one-line closure of an incident: "[RED WARNING] ... incident_id=INC-SRV-001 duration_total_ms=... status=ended". */
    private static String closeLine(Incident incident, Long episodeEnd) {
        if (incident == null) return null;
        ACTIVE_INCIDENT.remove(incident.side);
        long endNs = incident.lastEndNs;
        if (episodeEnd != null && episodeEnd > endNs && episodeEnd - incident.startNs < 300_000_000_000L) endNs = episodeEnd;
        return Level.RED.kind + " time=" + CLOCK.format(Instant.now()) + " type=" + incident.type
                + " top_mod=" + incident.mod + " incident_id=" + incident.id
                + " duration_total_ms=" + Math.max(0, (endNs - incident.startNs) / 1_000_000L) + " status=ended";
    }

    /** Closes every open incident with a status=ended line (session end). Returns the lines to log. */
    static synchronized java.util.List<String> flushIncidents() {
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (Incident incident : new java.util.ArrayList<>(ACTIVE_INCIDENT.values()))
            lines.add(closeLine(incident, null));
        return lines;
    }

    /**
     * A closed incident with verdict=CONFIRMED (fed from LogPolicy's drained taps). The red warning fires only
     * when ALL five conditions hold (session-1 report 3): phase=steady, verdict=CONFIRMED, samples >= 20,
     * share >= 70%, and the same mod+frame seen >= 3 times — counted on the incident line itself or across the
     * session's confirmed incidents. Explosion incidents carry their spawn evidence (the blamed mod spawned the
     * entities of the blast) instead of the count, so their client hit proves samples+share on its own.
     *
     * <p>Mod-level dominance red (1.10.1): a mod that rotates its work across many task classes never satisfies
     * "same mod+frame >= 3" — the 2026-12-08 session recorded ten confirmed incidents of one mod across nine
     * different frames and escalated none of them. When ONE mod collects three or more confirmed hitches across
     * two or more different frames, the third and later confirmed incident of that mod fires a
     * {@code type=multi_task_dominance} red instead, listing the frames: the same evidence, read at mod
     * granularity. Per-frame reds keep their priority (a single repeating frame is the stronger single-cause
     * claim); explosions keep their own one-blast-one-red path and never feed the dominance counter.
     * Everything that passes is ONE incident and ONE red: "[RED] Confirmed lag from &lt;mod&gt;", hotbar only,
     * 120 s cooldown per cause with an (xN) repeat counter. The CHUNK_LOAD/ENTITY_JOIN context records around
     * the incident's window are written now — that is the only thing that spends log lines on them (1.7.4).
     */
    /** A red that the state phase decided; everything that logs or re-enters other subsystems happens outside the lock. */
    private record ConfirmedRed(String side, String type, String detail, String text, String cause,
                                String incidentId, String firstClock, String lastClock) {}

    static void confirmedIncident(String line, long nowMs) {
        ConfirmedRed red = planConfirmedIncident(line, nowMs);
        if (red == null) return;
        // Lock order (audit H3): the state change above ran under the WarningSystem monitor; the context
        // flush (LogPolicy monitor) and the warning emission run outside it, so LogPolicy -> WarningSystem
        // (drainTaps) and WarningSystem -> LogPolicy can never deadlock against each other.
        java.util.List<String> context = LogPolicy.flushContext(red.incidentId(), red.firstClock(), red.lastClock());
        for (String record : context) DiagnosticsLog.log(record);
        fire(Level.RED, red.side(), red.type(), red.detail(), red.text(), red.cause());
    }

    /**
     * The state half of {@link #confirmedIncident}, under the one WarningSystem monitor all of these maps
     * are written through (audit H3: it used to run unsynchronized while decideHitch/checkSession wrote the
     * same maps from other threads). Never logs, never calls LogPolicy or DiagnosticsLog.
     */
    private static synchronized ConfirmedRed planConfirmedIncident(String line, long nowMs) {
        checkSession();
        if (!on()) return null;
        boolean render = line.startsWith("RENDER_INCIDENT");
        boolean explosion = line.startsWith("EXPLOSION_INCIDENT");
        long durationMs = parseLong(kvValue(line, explosion ? "client_hitch_ms" : "max_ms"), 0L);
        String mod = kvValue(line, explosion ? "client_top_mod" : "cause");
        String frame = kvValue(line, explosion ? "client_frame" : "frame");
        if (mod == null || "none".equals(mod)) mod = kvValue(line, explosion ? "cause" : "top_mod");
        if (durationMs < 1000L || mod == null || "none".equals(mod)) return null;
        // rule 6 (session-11 report 2.4): an incident decided in a loading phase is loading work, not real
        // lag — it stays in the log as STRONG/WEAK evidence but never escalates to a red warning
        String phase = kvValue(line, explosion ? "client_phase" : "phase");
        if (phase != null && !"steady".equals(phase)) return null;
        long samples = parseLong(kvValue(line, explosion ? "client_samples" : "samples"), 0L);
        int share = parseInt(stripPercent(kvValue(line, explosion ? "client_share" : "share")), 0);
        int count = parseInt(kvValue(line, "count"), 1);
        String frameKey = frameClass(frame);
        int seen = CONFIRMED_SEEN.merge(mod + "|" + (frameKey == null ? "unknown" : frameKey), 1, Integer::sum);
        boolean countOk = explosion || count >= 3 || seen >= 3;
        boolean evidenceOk = samples >= 20 && share >= 70;
        String side = render || explosion ? "client" : "server";
        String type = explosion ? "explosion" : ("server".equals(side) ? "server_hitch" : "client_hitch");
        String frameClass = frameClass(frame);
        // mod-level dominance bookkeeping (1.10.1): counted whenever the incident's EVIDENCE is confirmed,
        // even while the per-frame counter has not unlocked yet — a mod that rotates its work across many
        // task classes never satisfies "same mod+frame >= 3", which is exactly the case this counter exists
        // for. It must therefore count BEFORE the countOk gate, or it would never reach three.
        int modSeen = 0;
        java.util.Set<String> modFrames = null;
        if (!explosion && evidenceOk) {
            modSeen = CONFIRMED_MOD_SEEN.merge(mod, Math.max(count, 1), Integer::sum);
            modFrames = CONFIRMED_MOD_FRAMES.computeIfAbsent(mod, k -> new java.util.LinkedHashSet<>());
            if (frameClass != null) modFrames.add(frameClass);
        }
        // both red paths need the evidence gate (samples >= 20 AND share >= 70); countOk alone never fires
        boolean perFrameRed = countOk && evidenceOk;
        boolean dominanceRed = !perFrameRed && evidenceOk && modSeen >= 3 && modFrames != null && modFrames.size() >= 2;
        if (!perFrameRed && !dominanceRed) return null; // confirmed evidence, but no red unlocked yet: log-only
        String owner = kvValue(line, "lock_owner");
        String detail = "duration_ms=" + durationMs + " top_mod=" + mod
                + (frameClass == null ? "" : " frame=" + frameClass)
                + (owner == null || "none".equals(owner) ? "" : " lock_owner=" + DiagnosticsLog.clean(owner))
                + " samples=" + samples + " share=" + share + "% count=" + Math.max(count, seen)
                + " verdict=CONFIRMED incident_id=" + kvValue(line, "id")
                + ConflictDiagnostics.crossReferenceFields(mod);
        String redType = type;
        String redDetail = detail;
        String redText = Level.RED.tag() + " Confirmed lag from " + mod;
        String redCause = "hitch|" + mod;
        if (dominanceRed) {
            StringBuilder frames = new StringBuilder();
            int listed = 0;
            for (String dominantFrame : modFrames) {
                if (listed >= 4) break;
                if (listed++ > 0) frames.append(',');
                frames.append(dominantFrame);
            }
            redType = "multi_task_dominance";
            redDetail = "duration_ms=" + durationMs + " top_mod=" + mod
                    + " confirmed_hitches=" + modSeen + " distinct_frames=" + modFrames.size()
                    + " frames=" + frames
                    + " samples=" + samples + " share=" + share + "%"
                    + " verdict=CONFIRMED incident_id=" + kvValue(line, "id")
                    + " evidence=three_or_more_confirmed_incidents_of_one_mod"
                    + " note=same_mod_rotating_tasks_each_incident_confirmed_independently";
            redText = Level.RED.tag() + " Confirmed lag from " + mod + " (" + modFrames.size() + " tasks)";
            redCause = "hitch|" + mod + "|dominance";
        } else if (!perFrameRed) {
            return null; // the incident passes the evidence gate but neither counter unlocked a red yet: log-only
        }
        // one explosion is one incident and one red (session-1 report 5): the measured hitches of the same
        // freeze fold into this episode instead of warning again, and nothing opens a second incident for it
        EPISODE_END_NS.put(side, System.nanoTime());
        EPISODE_WARNED_RANK.put(side, Level.RED.rank);
        return new ConfirmedRed(side, redType, redDetail, redText, redCause, String.valueOf(kvValue(line, "id")),
                explosion ? kvValue(line, "time") : kvValue(line, "first"),
                explosion ? kvValue(line, "time") : kvValue(line, "last"));
    }

    /** Namespace/mod prefix for an entity type; used only for concise attribution. */
    private static String modIdOf(String entityTypeOrMod) {
        if (entityTypeOrMod == null) return "none";
        int colon = entityTypeOrMod.indexOf(':');
        return colon > 0 ? entityTypeOrMod.substring(0, colon) : entityTypeOrMod;
    }

    /**
     * The watchdog caught an error and SURVIVED (the 1.7.0 try/catch guards). The player must know that the
     * watcher itself hit a problem: monitoring continues, but log lines right after this moment deserve less
     * trust. The red cooldown per cause keeps a crashing loop from spamming.
     */
    static void watchdogDied(String monitorName, Throwable error) {
        String side = monitorName != null && monitorName.startsWith("server") ? "server" : "client";
        fire(Level.ORANGE, side, "watchdog_died",
                "monitor=" + DiagnosticsLog.clean(monitorName)
                        + " reason=" + DiagnosticsLog.clean(error == null ? "unknown" : error.toString())
                        + " note=watchdog_survived_monitoring_continues",
                Level.RED.tag() + " Monitor error - still watching", "watchdog_died");
    }

    /**
     * An entity that broke a glitch rule. Most rules are a yellow early warning; nan_position and duplicate_uuid
     * crash the game or corrupt the world, so they warn red as a near-crash. Near-crash reds obey the red cooldown
     * per mod like every other red; the log line records every observation.
     */
    static void glitch(String side, String rule, String type, String detail) {
        boolean nearCrash = "nan_position".equals(rule) || "duplicate_uuid".equals(rule);
        if (nearCrash) {
            // red is reserved for confirmed incidents (1.7.4): a near-crash glitch is orange evidence in the log
            fire(Level.ORANGE, side, "near_crash",
                    "rule=" + rule + " side=" + side + " entity_type=" + type + " " + detail + " verdict=MEASURED",
                    Level.ORANGE.tag() + " Crash risk - " + type, "near_crash|" + modIdOf(type));
        } else {
            fire(Level.YELLOW, side, "entity_glitch",
                    "rule=" + rule + " side=" + side + " entity_type=" + type + " " + detail,
                    Level.YELLOW.tag() + " Glitch: " + rule + " - " + type, "entity_glitch|" + rule);
        }
    }

    /** A retention candidate requires fresh join/discard evidence and persistent same-entity observations; never proof of a leak. */
    static void lifecycleRetention(String side, String type, String detail, boolean severe) {
        Level level = severe ? Level.ORANGE : Level.YELLOW;
        fire(level, side, "entity_lifecycle_retention", detail,
                (severe ? Level.ORANGE.tag() : Level.YELLOW.tag()) + " Entity retention - " + type,
                "entity_lifecycle_retention|" + side + "|" + type);
    }

    // ------------------------------------------------------------------ early monitors

    /** Once per second with the total number of loaded server entities; warns when it rose by more than 100 in 30 s. */
    static void observeEntityCount(long total, long nowNs) {
        Decision d = decideEntityCount(total, nowNs);
        if (d != null) emit(d);
    }

    private static synchronized Decision decideEntityCount(long total, long nowNs) {
        checkSession();
        ENTITY_WINDOW.addLast(new long[] {nowNs, total});
        while (ENTITY_WINDOW.size() > 64 || (ENTITY_WINDOW.peekFirst() != null && nowNs - ENTITY_WINDOW.peekFirst()[0] > ENTITY_RISE_WINDOW_NS + 2_000_000_000L))
            ENTITY_WINDOW.removeFirst();
        long[] oldest = ENTITY_WINDOW.peekFirst();
        if (oldest == null || nowNs - oldest[0] < ENTITY_RISE_WINDOW_NS) return null;
        long rise = total - oldest[1];
        if (rise <= ENTITY_RISE_MIN) return null;
        return decide(Level.YELLOW, "server", "entities_rising",
                "old=" + oldest[1] + " new=" + total + " rise=" + rise + " window_s=30 threshold=" + ENTITY_RISE_MIN,
                Level.YELLOW.tag() + " Entities rising: " + oldest[1] + " -> " + total, "entities_rising");
    }

    /** Once per second from DiagnosticsLog.checkMemory; warns when the used heap rose by more than 500 MB in a minute. */
    static void observeHeap(long usedBytes, long nowNs) {
        Decision d = decideHeap(usedBytes, nowNs);
        if (d != null) emit(d);
    }

    private static synchronized Decision decideHeap(long usedBytes, long nowNs) {
        checkSession();
        HEAP_WINDOW.addLast(new long[] {nowNs, usedBytes});
        while (HEAP_WINDOW.size() > 80 || (HEAP_WINDOW.peekFirst() != null && nowNs - HEAP_WINDOW.peekFirst()[0] > HEAP_WINDOW_NS + 2_000_000_000L))
            HEAP_WINDOW.removeFirst();
        long[] oldest = HEAP_WINDOW.peekFirst();
        if (oldest == null || nowNs - oldest[0] < HEAP_WINDOW_NS) return null;
        long rise = usedBytes - oldest[1];
        if (rise <= HEAP_RISE_BYTES) return null;
        return decide(Level.YELLOW, "server", "heap_rising",
                "old_mb=" + oldest[1] / 1048576L + " new_mb=" + usedBytes / 1048576L + " rise_mb=" + rise / 1048576L
                        + " window_s=60 threshold_mb=" + HEAP_RISE_BYTES / 1048576L + " " + ModImpactTracker.heapAttributionNote(nowNs, rise)
                        + ' ' + RetentionTrend.summary("server")
                        + ' ' + AdaptiveSensitivity.evidence(),
                Level.YELLOW.tag() + " Heap rising: +" + rise / 1048576L + " MB in 60s", "heap_rising");
    }

    /**
     * Once per second per dimension with the loaded chunk count. A chunk-tracking mod that keeps far chunks loaded
     * shows up as loaded chunks far above what the players' view distance explains.
     */
    static void observeChunks(String dimension, int loadedChunks, int expectedForPlayers, long nowNs) {
        Decision d = decideChunks(dimension, loadedChunks, expectedForPlayers, nowNs);
        if (d != null) emit(d);
    }

    private static synchronized Decision decideChunks(String dimension, int loadedChunks, int expectedForPlayers, long nowNs) {
        checkSession();
        // with no players there is no view distance to compare against; a big loaded count is still a hint
        // (something keeps chunks loaded), but the note says so honestly (was expected_for_players=0)
        int floor = expectedForPlayers > 0 ? Math.max(CHUNK_LIMIT, (int) (expectedForPlayers * 1.5)) : CHUNK_LIMIT;
        if (loadedChunks <= floor) return null;
        // report GROWTH, not a plateau (session-11: the same 2777 chunks warned 15 lines in a row)
        Integer lastWarned = LAST_CHUNKS_WARNED.get(dimension);
        if (lastWarned != null && loadedChunks <= lastWarned) return null;
        LAST_CHUNKS_WARNED.put(dimension, loadedChunks);
        // rule (session-11 report 2.1 / 2.2): chunk_tracker_growing never names a mod. Stack presence is not
        // request evidence — the renderer was blamed 617 times for chunks it only drew. The observed chunk-frame
        // owners stay in chunk_frame_candidates for investigation; render mods (embeddium/oculus/sodium) are
        // excluded entirely, and during world generation there is no single owner to name at all.
        String[] owners = chunkFrameOwners();
        String eventOwners = ChunkProvenanceTracker.candidates(dimension);
        // tickets are the request itself (1.10.1): a mod-owned ticket names the mod that asked for the chunks
        String modTickets = ChunkTicketProbe.modTicketsSummary(dimension);
        String ownerPresence = ChunkTicketProbe.ownerPresenceSummary(dimension, nowNs);
        String ticketTypes = ChunkTicketProbe.typesSummary(dimension);
        // Live server-side stack candidates during the growth window (investigation lead only).
        String growthStacks = StackSampler.recentModCandidates("server", nowNs - 30_000_000_000L, nowNs);
        String phase = PhaseTracker.server();
        String note;
        if (!"steady".equals(phase)) note = "world_generating_no_single_owner";
        else if (owners[0].isEmpty() && !owners[1].isEmpty()) note = "render_only_no_chunk_request_owner_found";
        else if (owners[0].isEmpty()) note = "no_chunk_request_owner_traced_no_mod_blamed";
        else note = "stack_presence_is_not_request_evidence_no_mod_blamed";
        // Vanilla "forced" tickets do not carry a mod owner; surface them so the log can show that
        // chunks are held by force-load rather than by player view distance alone.
        if (ticketTypes != null && ticketTypes.contains("forced")) {
            note = note + ";forced_tickets_present_no_mod_owner_on_vanilla_forced_type";
        }
        return decide(Level.YELLOW, "server", "chunk_tracker_growing",
                DiagnosticsLog.clean("dimension=" + dimension) + " loaded_chunks=" + loadedChunks
                        + " expected_for_players=" + expectedForPlayers + " threshold=" + floor
                        + " top_mod=none"
                        + " chunk_lifecycle=" + ChunkLifecycleTracker.summary(dimension, nowNs)
                        + (owners[0].isEmpty() ? "" : " chunk_frame_candidates=" + owners[0])
                        + ("none".equals(eventOwners) ? "" : " chunk_load_event_candidates=" + eventOwners
                                + " chunk_load_event_evidence=event_stack_presence_not_request_proof")
                        + ("none".equals(modTickets) ? "" : " mod_tickets=" + modTickets
                                + " mod_ticket_presence=" + ownerPresence
                                + " ticket_evidence=tickets_name_the_forcing_source_owner_age_is_across_scans_not_individual_ticket_age")
                        + ("none".equals(ticketTypes) || ticketTypes == null || ticketTypes.isEmpty()
                                ? "" : " ticket_types=" + ticketTypes)
                        + ("none".equals(growthStacks) ? "" : " server_stack_candidates=" + growthStacks
                                + " stack_evidence=presence_during_growth_not_proof_of_chunk_request")
                        + " ticket_probe_state=" + ChunkTicketProbe.probeState(dimension)
                        + " tickets_scanned=" + ChunkTicketProbe.scannedCount(dimension)
                        + " tickets_scan_truncated=" + ChunkTicketProbe.scanTruncated(dimension)
                        + " ticket_types_truncated=" + ChunkTicketProbe.typesTruncated(dimension)
                        + " ticket_owners_truncated=" + ChunkTicketProbe.ownersTruncated(dimension)
                        + " phase=" + phase + " note=" + note + " "
                        + HybridEvidenceEngine.chunkAssessment(phase,
                                owners[0].isEmpty() ? eventOwners : owners[0], !owners[1].isEmpty()),
                Level.YELLOW.tag() + " Chunks tracked: " + loadedChunks + " loaded",
                "chunk_tracker_growing|" + dimension);
    }

    /** Live-thread scan for chunk frames: {non-render owners "mod:count,...", first render-only mod or ""}.
     *  1.10.2: Thread.getAllStackTraces() stops every thread at a safepoint, and this used to run on the server
     *  thread for every chunk warning. The snapshot is now reused for 10 s — it is an investigation hint, not a
     *  measurement, so ten seconds of age changes nothing but removes the repeated pause. */
    private static String[] chunkFrameOwners() {
        long now = System.nanoTime();
        String[] cached = CHUNK_OWNER_CACHE;
        if (cached != null && now - CHUNK_OWNER_CACHE_NS < CHUNK_OWNER_TTL_NS) return cached;
        Map<String, Integer> owners = new HashMap<>();
        String renderSeen = "";
        // audit L11: one dump, and the map's own stack arrays are walked - the old code called
        // thread.getStackTrace() again for every thread after already paying for getAllStackTraces().
        for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            StackTraceElement[] stack = entry.getValue();
            if (stack == null) continue;
            for (int i = 0; i < stack.length && i < 128; i++) {
                StackTraceElement frame = stack[i];
                String name = (frame.getClassName() + "." + frame.getMethodName()).toLowerCase(Locale.ROOT);
                if (!name.contains("chunk")) continue;
                String mod = ModAttribution.modOf(frame);
                if (mod == null) continue;
                if (ModAttribution.isRenderMod(mod)) {
                    if (renderSeen.isEmpty()) renderSeen = mod;
                    continue;
                }
                owners.merge(mod, 1, Integer::sum);
            }
        }
        StringBuilder csv = new StringBuilder();
        owners.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(3)
                .forEach(e -> {
                    if (csv.length() > 0) csv.append(',');
                    csv.append(e.getKey()).append(':').append(e.getValue());
                });
        String[] result = new String[] {csv.toString(), renderSeen};
        CHUNK_OWNER_CACHE = result;
        CHUNK_OWNER_CACHE_NS = System.nanoTime();
        return result;
    }

    /**
     * Called once per second from the game thread with the game directory. It only decides *whether* a walk is
     * due (30 s gate) and hands the directory to one background worker — the walk itself never touches a game
     * thread any more. 1.10.1 walked the tree and stat-ed every file on the server/render thread, which is what
     * produced the 200-650 ms hitches every 30 s in the session log.
     */
    static void scanArchives(Path gameDirectory, long nowNs) {
        if (gameDirectory == null) return;
        synchronized (ARCHIVE_WORKER_LOCK) {
            if (lastArchiveScanNs != 0L && nowNs - lastArchiveScanNs < ARCHIVE_SCAN_INTERVAL_NS) return;
            lastArchiveScanNs = nowNs;
        }
        ensureArchiveWorker();
        // bounded queue: if the worker is still busy the older request is just as good, dropping is safe
        ARCHIVE_PENDING.offer(gameDirectory);
    }

    /** One daemon thread for the whole JVM: the walk is read-only and its results are published through
     *  concurrent maps, so a session reset on a game thread can never corrupt it. */
    private static void ensureArchiveWorker() {
        if (archiveWorkerStarted) return;
        synchronized (ARCHIVE_WORKER_LOCK) {
            if (archiveWorkerStarted) return;
            archiveWorkerStarted = true;
            Thread worker = new Thread(() -> {
                while (true) {
                    Path dir;
                    try {
                        dir = ARCHIVE_PENDING.take();
                    } catch (InterruptedException stop) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    try {
                        scanArchivesNow(dir);
                    } catch (Throwable broken) {
                        // a broken walk must never kill the monitor or print a stack trace into the log
                    }
                }
            }, "LagSentinel-ArchiveScan");
            worker.setDaemon(true);
            worker.setPriority(Thread.MIN_PRIORITY + 1);
            worker.start();
        }
    }

    /** The actual walk, on the worker thread: prunes whole folders, stops after ARCHIVE_MAX_FILES, reports only
     *  the single biggest candidate, and writes its own cost as scan_ms so the log shows it is cheap now. */
    private static void scanArchivesNow(Path gameDir) {
        if (!on() || !earlyOn()) return;
        long started = System.nanoTime();
        final Path[] biggest = new Path[1];
        final long[] biggestSize = new long[1];
        final long[] biggestGrownBytes = new long[1];
        final int[] visited = new int[1];
        final boolean[] capped = new boolean[1];
        try {
            Files.walkFileTree(gameDir, java.util.EnumSet.noneOf(FileVisitOption.class), ARCHIVE_SCAN_DEPTH,
                    new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (++visited[0] > ARCHIVE_MAX_FILES) { capped[0] = true; return FileVisitResult.TERMINATE; }
                    if (!dir.equals(gameDir) && skipDirectory(dir)) return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (++visited[0] > ARCHIVE_MAX_FILES) { capped[0] = true; return FileVisitResult.TERMINATE; }
                    long size = attrs.size();
                    if (!attrs.isRegularFile() || size < ARCHIVE_BYTES) return FileVisitResult.CONTINUE;
                    Path relative;
                    try {
                        relative = gameDir.relativize(file);
                    } catch (IllegalArgumentException outsideGameDir) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (skipPath(relative)) return FileVisitResult.CONTINUE;
                    Long known = ARCHIVE_SIZES.put(relative.toString(), size);
                    long grownBytes = known == null ? 0L : size - known;
                    if (size > biggestSize[0]) {
                        biggestSize[0] = size;
                        biggestGrownBytes[0] = Math.max(0L, grownBytes);
                        biggest[0] = file;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, java.io.IOException failure) {
                    return FileVisitResult.CONTINUE; // a locked or vanished file is not a warning
                }
            });
        } catch (Throwable walkError) {
            return;
        }
        lastArchiveScanMs = (System.nanoTime() - started) / 1_000_000L;
        if (biggest[0] == null) return;
        String relative;
        try {
            relative = gameDir.relativize(biggest[0]).toString();
        } catch (IllegalArgumentException outsideGameDir) {
            return;
        }
        long nowNs = System.nanoTime();
        boolean grew = biggestGrownBytes[0] > 50L * 1048576L;
        Long warned = ARCHIVE_WARNED_NS.get(relative);
        if (warned != null && !grew && nowNs - warned < ARCHIVE_REPEAT_NS) return;
        ARCHIVE_WARNED_NS.put(relative, nowNs);
        Decision d = decideArchive(relative, biggestSize[0], biggestGrownBytes[0], lastArchiveScanMs, capped[0]);
        if (d != null) emit(d);
    }

    /** Folder pruning before the children are listed: game-managed names and dot folders are never entered. */
    private static boolean skipDirectory(Path dir) {
        Path name = dir.getFileName();
        if (name == null) return false;
        String folder = name.toString();
        if (folder.isEmpty() || folder.indexOf('.') == 0) return true;
        for (String skip : ARCHIVE_SKIP_DIRS) if (folder.equalsIgnoreCase(skip)) return true;
        return false;
    }

    /** True when any path component is a game-managed folder or a dot directory; only mod-owned files can warn. */
    private static boolean skipPath(Path relative) {
        for (Path part : relative) {
            String name = part.toString();
            if (name.isEmpty() || name.indexOf('.') == 0) return true;
            for (String skip : ARCHIVE_SKIP_DIRS) if (name.equalsIgnoreCase(skip)) return true;
        }
        return false;
    }

    private static Decision decideArchive(String relative, long size, long grownBytes, long scanMs, boolean capped) {
        long grownMb = grownBytes / 1048576L;
        return decide(Level.YELLOW, "server", "archive_growing",
                DiagnosticsLog.clean("file=" + relative) + " size_mb=" + size / 1048576L
                        + (grownMb > 0 ? " grown_mb=" + grownMb : "") + " threshold_mb=" + ARCHIVE_BYTES / 1048576L
                        + " scan_ms=" + scanMs + (capped ? " scan_capped=true" : ""),
                Level.YELLOW.tag() + " Big archive: " + relative + " " + size / 1048576L + "MB",
                "archive_growing");
    }

    /** Once per server tick with the finished tick duration; warns when ticks stay above 100 ms for 5 s straight. */
    static void observeTick(long tickMs, long nowNs) {
        Decision d = decideTick(tickMs, nowNs);
        if (d != null) emit(d);
    }

    private static synchronized Decision decideTick(long tickMs, long nowNs) {
        checkSession();
        if (tickMs <= TICK_SLOW_MS) {
            slowSinceNs = 0L;
            return null;
        }
        if (slowSinceNs == 0L) slowSinceNs = nowNs;
        if (nowNs - slowSinceNs < TICK_SLOW_WINDOW_NS) return null;
        return decide(Level.YELLOW, "server", "tick_slowing",
                "tick_ms=" + tickMs + " slow_for_ms=" + (nowNs - slowSinceNs) / 1_000_000L
                        + " threshold_ms=" + TICK_SLOW_MS + " window_ms=" + TICK_SLOW_WINDOW_NS / 1_000_000L,
                Level.YELLOW.tag() + " Tick slowing: " + tickMs + "ms for 5s+", "tick_slowing");
    }

    // ------------------------------------------------------------------ taps from DiagnosticsLog (emitted lines only)

    /**
     * Called by LogPolicy.emit for every line it keeps, with the FULL text before the length cap. Feeds the
     * CONFIRMED verdict warnings and remembers lock owners for hitch subtitles. Suppressed lines never reach
     * here, and this class's own warning lines match nothing, so there is no recursion.
     */
    static void onEmittedLine(String line) {
        if (line.startsWith("SERVER_INCIDENT") || line.startsWith("RENDER_INCIDENT") || line.startsWith("EXPLOSION_INCIDENT")) {
            if (line.contains("verdict=CONFIRMED")) confirmedIncident(line, nowMs());
        } else if (line.startsWith("THREAD_STALL_LOCK_OWNER ") || line.startsWith("SLOW_TICK_LOCK_OWNER ")) {
            noteLockOwner(line, nowMs());
        }
    }

    private static synchronized void noteLockOwner(String line, long nowMs) {
        String thread = kvValue(line, "owner_thread");
        if (thread == null || "unknown_or_none".equals(thread)) return;
        String ownerMod = kvValue(line, "owner_mod");
        int colon = ownerMod == null ? -1 : ownerMod.indexOf(':');
        lockOwnerThread = thread;
        lockOwnerMod = colon > 0 ? ownerMod.substring(0, colon) : ownerMod;
        lockOwnerMs = nowMs;
    }

    private static synchronized String freshLockOwner(long nowMs) {
        if (lockOwnerThread == null || nowMs - lockOwnerMs > LOCK_FRESH_MS) return null;
        return lockOwnerThread;
    }

    private static synchronized String peekLockOwnerMod() {
        return lockOwnerMod;
    }

    // ------------------------------------------------------------------ helpers

    private static long nowMs() { return MILLIS.getAsLong(); }

    /** Test hook: replays run on the captured session clock. Pass null to restore the real clock. */
    static void setClock(java.util.function.LongSupplier clock) {
        MILLIS = clock == null ? (java.util.function.LongSupplier) System::currentTimeMillis : clock;
    }

    /** Value of " key=value" in a key=value line, without touching the following fields. */
    private static String kvValue(String text, String key) {
        int i = text.indexOf(' ' + key + '=');
        if (i < 0) return null;
        int start = i + key.length() + 2;
        int end = text.indexOf(' ', start);
        return end < 0 ? text.substring(start) : text.substring(start, end);
    }

    private static long parseLong(String s, long fallback) {
        try { return s == null ? fallback : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static int parseInt(String s, int fallback) {
        try { return s == null ? fallback : Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static String stripPercent(String s) { return s == null ? null : s.replace("%", ""); }

    /** The short class name of an attribution frame like "a.b.SomeClass.method" (no brackets). */
    static String frameClass(String frame) {
        if (frame == null) return null;
        String f = frame;
        int paren = f.indexOf('(');
        if (paren >= 0) f = f.substring(0, paren);
        int lastDot = f.lastIndexOf('.');
        if (lastDot < 0) return f.isEmpty() ? null : DiagnosticsLog.clean(f);
        String className = f.substring(0, lastDot);
        int classDot = className.lastIndexOf('.');
        String simple = classDot < 0 ? className : className.substring(classDot + 1);
        return simple.isEmpty() ? null : DiagnosticsLog.clean(simple);
    }

    /** 720 -> "720ms", 2204 -> "2.2s", 23607 -> "23s". */
    static String seconds(long ms) {
        if (ms < 1000L) return ms + "ms";
        double s = ms / 1000.0;
        if (s >= 10.0) return (long) s + "s"; // truncate, never round a 23.6 s freeze up to 24
        boolean whole = s == Math.floor(s);
        return (whole ? String.format(Locale.ROOT, "%.0f", s) : String.format(Locale.ROOT, "%.1f", s)) + "s";
    }

    private static String gb(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / 1073741824.0) + "GB";
    }
}
