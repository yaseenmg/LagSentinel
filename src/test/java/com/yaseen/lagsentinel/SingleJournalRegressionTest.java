package com.yaseen.lagsentinel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * Standalone 1.19.4 single-journal regression checks; run with ./gradlew singleJournalRegression.
 *
 * <p>Verifies the three behaviours this version exists for, all asserted on the final flushed file so no
 * async writer race can fake a pass: (1) a protection record made while no session exists is HELD and
 * replayed into the first healthy session instead of being dropped or written to a separate black box file,
 * and a blackbox.txt left by an earlier version is deleted at startup; (2) the session ends with a
 * SYSTEMS_FINAL block that says how each system stopped, how often, and whether it came back; (3)
 * SELF_SYSTEM_NEVER_RAN fires only after a server actually existed, so a client on the title screen
 * produces no false alarms.
 */
public final class SingleJournalRegressionTest {
    private static final String SYSTEM_ID = "single_journal_regression_probe";
    /** Must fire NEVER_RAN after (and only after) a server was observed. */
    private static final String NEVER_RAN_ID = "single_journal_never_ran_probe";
    /** Never ran AND never got a server: its NEVER_RAN line must never exist anywhere in the file. */
    private static final String SUPPRESSED_ID = "single_journal_suppressed_probe";
    private static final String HELD_LINE =
            "PROTECTION_TEST_RECORD id=hold_test note=this_record_was_made_while_no_session_existed";

    private SingleJournalRegressionTest() {}

    public static void main(String[] args) throws Exception {
        SelfSupervisor.reset();
        Path gameDir = Files.createTempDirectory("lagsentinel-single-journal-test");

        // a blackbox.txt left by a version before 1.19.4 sits in the folder
        Path logDir = gameDir.resolve(DiagnosticsLog.LOG_FOLDER);
        Files.createDirectories(logDir);
        Files.writeString(logDir.resolve("blackbox.txt"), "OLD_CORE_GUARDIAN_RECORD from 1.19.3\n");

        // (1) a protection record made while NO session exists is held in memory, not dropped
        DiagnosticsLog.logOrHold(HELD_LINE);
        check("record made with no session is held", DiagnosticsLog.heldRecords() == 1);

        DiagnosticsLog.start(gameDir, "single-journal-regression");
        try {
            SelfSupervisor.register(SYSTEM_ID, "tracker", () -> true, 90);
            SelfSupervisor.register(NEVER_RAN_ID, "tracker", () -> true, 90);
            SelfSupervisor.register(SUPPRESSED_ID, "tracker", () -> true, 90);
            long registeredAt = System.nanoTime();
            SelfSupervisor.sweep(registeredAt); // seeds the first statuses
            SelfSupervisor.logSystemsRoster();

            // (3) before any server exists, "never ran" must NOT fire even past double the interval
            SelfSupervisor.sweep(registeredAt + 181L * 1_000_000_000L);

            // the suppressed probe gets one successful run now, so a later sweep can never fire its alarm:
            // if the gate were broken the line would already be in the file, and stays there for the end check
            SelfSupervisor.run(SUPPRESSED_ID, () -> { });

            // the first server tick arms the alarm clock; 181 s later the alarm is a real finding
            SelfSupervisor.markServerObserved();
            SelfSupervisor.sweep(System.nanoTime() + 181L * 1_000_000_000L);

            // (2) a real stop with a cause (the exception), then recovery
            SelfSupervisor.run(SYSTEM_ID, () -> { throw new IllegalStateException("stopped_by_regression"); });
            SelfSupervisor.run(SYSTEM_ID, () -> { });
            SelfSupervisor.sweep(System.nanoTime());
        } finally {
            DiagnosticsLog.stop("single_journal_regression_complete");
            SelfSupervisor.reset();
        }

        // wait for the async writer to finish the file (STOP drain + summary + appendix)
        Path logFile = newestSessionFile(gameDir);
        awaitLine(logFile, "SESSION_END_CONFIRMED");
        String text = Files.readString(logFile);

        // (1) the held record reached the session file behind a replay marker, and the blackbox was removed
        check("held record was replayed into the session log",
                text.contains("LOG_RECOVERY_REPLAY held=1 dropped_overflow=0") && text.contains(HELD_LINE));
        check("the leftover blackbox.txt was deleted at startup",
                !Files.exists(logDir.resolve("blackbox.txt"))
                        && text.contains("blackbox_removed=1 blackbox_failed=0"));
        check("no blackbox file was ever created this session", countFiles(gameDir, "blackbox") == 0);
        check("the session uses exactly one physical journal file", countFiles(gameDir, "latest_session-") == 1);
        check("the journal is not split into overflow parts", !text.contains("LOG_SEGMENT_ROTATE")
                && !Files.exists(logDir.resolve("latest_session-1_part-002.txt")));

        // (2) the session ends with the state of every system
        check("startup roster lists every system", text.contains("SYSTEM_ROSTER system=" + SYSTEM_ID + " state=ENABLED"));
        check("failure line names the exception that stopped the system",
                text.contains("SELF_SYSTEM_FAILURE id=" + SYSTEM_ID)
                        && text.contains("reason=IllegalStateException:_stopped_by_regression"));
        check("recovered line says how long it was down",
                text.contains("SELF_SYSTEM_RECOVERED id=" + SYSTEM_ID)
                        && text.contains("was=error down_for_s="));
        check("session ends with a SYSTEMS_FINAL block",
                text.contains("SYSTEMS_FINAL_BEGIN count=3") && text.contains("SYSTEMS_FINAL_END"));
        check("final line says how it stopped and that it recovered",
                text.contains("SYSTEM_FINAL id=" + SYSTEM_ID + " kind=tracker")
                        && text.contains("failures=1")
                        && text.contains("recovers=1")
                        && text.contains("recovered=true")
                        && text.contains("last_stop_cause=IllegalStateException:_stopped_by_regression"));

        // (3) the never-ran alarm is gated by the existence of a server
        check("never_ran fires once a server existed (and only then)",
                text.contains("SELF_SYSTEM_NEVER_RAN id=" + NEVER_RAN_ID));
        check("never_ran stayed silent for a system with no server ever observed",
                !text.contains("SELF_SYSTEM_NEVER_RAN id=" + SUPPRESSED_ID));
        check("final line for the never-ran probe still says never_ran",
                text.contains("SYSTEM_FINAL id=" + NEVER_RAN_ID)
                        && text.contains("final_status=never_ran")
                        && text.contains("last_stop_cause=none"));

        System.out.println("SINGLE_JOURNAL_REGRESSION " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) throw new AssertionError("Single-journal regression checks failed: " + failures);
    }

    // ------------------------------------------------------------------ helpers

    private static Path newestSessionFile(Path gameDir) throws Exception {
        try (Stream<Path> files = Files.list(gameDir.resolve(DiagnosticsLog.LOG_FOLDER))) {
            return files.filter(path -> path.getFileName().toString().startsWith(DiagnosticsLog.LATEST_PREFIX))
                    .findFirst().orElseThrow();
        }
    }

    /** Polls for the writer to have written a given line, up to three seconds. */
    private static void awaitLine(Path file, String marker) throws Exception {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(file) && Files.readString(file).contains(marker)) return;
            Thread.sleep(25L);
        }
    }

    private static int countFiles(Path gameDir, String contains) throws Exception {
        try (Stream<Path> walk = Files.walk(gameDir)) {
            return (int) walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().contains(contains))
                    .count();
        }
    }

    private static int checks;
    private static int failures;

    private static void check(String description, boolean passed) {
        checks++;
        if (!passed) failures++;
        System.out.println((passed ? "PASS " : "FAIL ") + description);
    }
}
