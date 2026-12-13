package com.yaseen.lagsentinel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

/**
 * Regression for the false "previous session did not close cleanly" report that appeared on every
 * launch, and for the guardian rebuild it caused.
 *
 * <p>The previous session is decided from the FINAL {@code latest_session-<N>.txt} generation (audit
 * H2 made generations separate files, so a superseded generation keeps its {@code pending=true}
 * placeholder summary forever), and only the confirmed end marker - written after the summary -
 * certifies a clean close. A clean previous journal must not be reported as unclean and must not make
 * the core guardian rebuild the log; a journal without the marker must still do both.
 */
public final class SessionEndStateRegressionTest {
    private static int checks;
    private static int failures;

    private SessionEndStateRegressionTest() {}

    public static void main(String[] args) throws Exception {
        // ---------------------------------------------------------------- (a) clean previous session
        Path cleanDir = Files.createTempDirectory("lagsentinel-session-end-clean-");
        writeJournal(cleanDir, 1, true);
        check("clean previous journal is recognised as CLEAN",
                DiagnosticsLog.previousSessionEnd(cleanDir) == DiagnosticsLog.PreviousSessionEnd.CLEAN);
        check("clean previous journal needs no guardian rebuild",
                DiagnosticsLog.startupRecoveryNotNeeded(cleanDir));
        check("clean previous journal produces no unclean-exit analysis",
                runStartup(cleanDir).isEmpty() && CrashAnalyzer.startupNote == null);

        // The guardian's real decision path: a clean previous journal must not open a recovery session.
        Path guardianDir = cleanDir;
        setGuardianDirectory(guardianDir);
        check("guardian does not rebuild the log after a clean close", !invokeGuardianCheckLog());
        check("guardian opened no recovery session after a clean close",
                !DiagnosticsLog.watchdogHealth().sessionOpen());

        // ---------------------------------------------------------------- (b) unclean previous session
        Path dirtyDir = Files.createTempDirectory("lagsentinel-session-end-dirty-");
        writeJournal(dirtyDir, 1, false);
        check("journal without an end marker is UNCLEAN",
                DiagnosticsLog.previousSessionEnd(dirtyDir) == DiagnosticsLog.PreviousSessionEnd.UNCLEAN);
        check("unclean previous journal still needs guardian recovery",
                !DiagnosticsLog.startupRecoveryNotNeeded(dirtyDir));
        List<String> dirtyAnalysis = runStartup(dirtyDir);
        check("unclean previous journal is still analysed as an unclean exit",
                dirtyAnalysis.stream().anyMatch(line -> line.contains("PREVIOUS SESSION ENDED WITHOUT A CLEAN END MARKER"))
                        && CrashAnalyzer.startupNote != null
                        && CrashAnalyzer.startupNote.contains("source=unclean_exit"));

        setGuardianDirectory(dirtyDir);
        check("guardian still recovers an unclean end", invokeGuardianCheckLog());
        Path recoveryJournal = DiagnosticsLog.currentFile();
        awaitLine(recoveryJournal, "CORE_GUARDIAN_RECOVERY component=log_pipeline");
        String recoveryText = Files.readString(recoveryJournal);
        check("guardian records the closed-session detection",
                recoveryText.contains("CORE_GUARDIAN_DETECTED component=log_pipeline symptom=session_closed"));
        check("guardian records a successful recovery",
                recoveryText.contains("CORE_GUARDIAN_RECOVERY component=log_pipeline")
                        && recoveryText.contains("result=recovered"));
        DiagnosticsLog.shutdown("session_end_state_recovery_complete", 3000L);
        awaitLine(recoveryJournal, "SESSION_END_CONFIRMED");

        // ---------------------------------------------------------------- (c) audit H2: final generation wins
        Path generationDir = Files.createTempDirectory("lagsentinel-session-end-generation-");
        Path superseded = writeJournal(generationDir, 1, false); // pending=true, no end marker
        writeJournal(generationDir, 2, true);                    // the final, clean generation
        Files.setLastModifiedTime(superseded, FileTime.fromMillis(System.currentTimeMillis() + 60_000L));
        check("a superseded generation with a newer mtime cannot hide the clean final one",
                DiagnosticsLog.previousSessionEnd(generationDir) == DiagnosticsLog.PreviousSessionEnd.CLEAN);
        check("no false unclean report from the superseded generation",
                runStartup(generationDir).isEmpty() && CrashAnalyzer.startupNote == null);

        // A SESSION_END line alone is not a clean close: the confirmed marker is required.
        Path endOnlyDir = Files.createTempDirectory("lagsentinel-session-end-no-confirm-");
        Path endOnly = endOnlyDir.resolve(DiagnosticsLog.LOG_FOLDER).resolve(DiagnosticsLog.LATEST_PREFIX + "1.txt");
        Files.createDirectories(endOnly.getParent());
        Files.writeString(endOnly, "2026-12-12T10:00:00Z | SESSION_START version=1.0.1 source=client file=latest_session-1.txt\n"
                + "2026-12-12T10:05:00Z | SESSION_END reason=jvm_shutdown\n");
        check("SESSION_END without the confirmed marker is not a clean close",
                DiagnosticsLog.previousSessionEnd(endOnlyDir) == DiagnosticsLog.PreviousSessionEnd.UNCLEAN);

        // A torn final line (hard kill in the middle of a write) is never trusted.
        Path tornDir = Files.createTempDirectory("lagsentinel-session-end-torn-");
        Path torn = tornDir.resolve(DiagnosticsLog.LOG_FOLDER).resolve(DiagnosticsLog.LATEST_PREFIX + "1.txt");
        Files.createDirectories(torn.getParent());
        Files.writeString(torn, "2026-12-12T10:00:00Z | SESSION_START version=1.0.1 source=client file=latest_session-1.txt\n"
                + "2026-12-12T10:05:00Z | SESSION_END_CONFIRMED appendix_lines=0");
        check("a torn end marker without a final newline is not trusted",
                DiagnosticsLog.previousSessionEnd(tornDir) == DiagnosticsLog.PreviousSessionEnd.UNCLEAN);

        // ---------------------------------------------------------------- (d) a new generation never truncates
        Path keepDir = Files.createTempDirectory("lagsentinel-session-end-keep-");
        Path kept = writeJournal(keepDir, 5, true);
        String keptText = Files.readString(kept);
        DiagnosticsLog.start(keepDir, "session-end-state-regression_next");
        Path next = DiagnosticsLog.currentFile();
        check("the next session continues above the surviving generation",
                next.getFileName().toString().equals(DiagnosticsLog.LATEST_PREFIX + "6.txt"));
        check("the previous journal is not truncated by the new session", Files.readString(kept).equals(keptText));
        DiagnosticsLog.shutdown("session_end_state_keep_complete", 3000L);
        awaitLine(next, "SESSION_END_CONFIRMED");

        // ---------------------------------------------------------------- (e) the real close order
        Path realDir = Files.createTempDirectory("lagsentinel-session-end-real-");
        DiagnosticsLog.start(realDir, "session-end-state-regression");
        DiagnosticsLog.log("SESSION_END_STATE_PROBE marker=before_stop");
        DiagnosticsLog.stop("session_end_state_regression_complete");
        Path realJournal = DiagnosticsLog.currentFile();
        awaitLine(realJournal, "SESSION_END_CONFIRMED");
        List<String> lines = Files.readAllLines(realJournal);
        String last = lastNonBlank(lines);
        check("the confirmed end marker is the last line of a cleanly closed journal",
                last != null && last.contains(" | SESSION_END_CONFIRMED"));
        check("the summary is final before the end marker",
                lines.stream().noneMatch(line -> line.contains("SESSION_SUMMARY pending=true")));
        check("a real clean close is recognised as CLEAN",
                DiagnosticsLog.previousSessionEnd(realDir) == DiagnosticsLog.PreviousSessionEnd.CLEAN);

        System.out.println("SESSION_END_STATE_REGRESSION " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) throw new AssertionError("Session end-state regression checks failed: " + failures);
    }

    // ------------------------------------------------------------------ helpers

    /** One synthetic journal; clean writes the confirmed marker, unclean stops after the last record. */
    private static Path writeJournal(Path gameDir, int generation, boolean clean) throws Exception {
        Path dir = gameDir.resolve(DiagnosticsLog.LOG_FOLDER);
        Files.createDirectories(dir);
        Path file = dir.resolve(DiagnosticsLog.LATEST_PREFIX + generation + ".txt");
        StringBuilder text = new StringBuilder();
        text.append("2026-12-12T10:00:").append(String.format("%02d", generation))
                .append("Z | SESSION_START version=1.0.1 source=client file=").append(file.getFileName()).append('\n');
        text.append("2026-12-12T10:05:00Z | SESSION_SUMMARY ")
                .append(clean ? "incidents_total=0 confirmed=0 strong=0 weak=0 unknown=0"
                        : "pending=true reason=session_not_closed_cleanly").append('\n');
        text.append("2026-12-12T10:04:00Z | SERVER_HITCH severity=NOTICE duration_ms=107 tick=555 tps_est=9.3 phase=steady\n");
        if (clean) {
            text.append("2026-12-12T10:05:00Z | SESSION_END reason=jvm_shutdown\n");
            text.append("--- DETAIL_APPENDIX ---\n");
            text.append("2026-12-12T10:05:00Z | SESSION_END_CONFIRMED appendix_lines=0\n");
        }
        Files.writeString(file, text.toString());
        return file;
    }

    /** Runs the startup analysis and returns its lines, after clearing the previous run's static results. */
    private static List<String> runStartup(Path gameDir) {
        CrashAnalyzer.startupNote = null;
        CrashAnalyzer.previousSessionLines = List.of();
        CrashAnalyzer.runStartup(gameDir, 0);
        return CrashAnalyzer.previousSessionLines;
    }

    private static void setGuardianDirectory(Path directory) throws Exception {
        Field field = CoreIntegrity.class.getDeclaredField("gameDirectory");
        field.setAccessible(true);
        field.set(null, directory);
    }

    private static boolean invokeGuardianCheckLog() throws Exception {
        Method checkLog = CoreIntegrity.class.getDeclaredMethod("checkLog");
        checkLog.setAccessible(true);
        return (Boolean) checkLog.invoke(null);
    }

    private static String lastNonBlank(List<String> lines) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (!lines.get(i).isBlank()) return lines.get(i);
        }
        return null;
    }

    private static void awaitLine(Path file, String marker) throws Exception {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline) {
            if (file != null && Files.exists(file) && Files.readString(file).contains(marker)) return;
            Thread.sleep(25L);
        }
    }

    private static void check(String description, boolean passed) {
        checks++;
        failures += passed ? 0 : 1;
        System.out.println((passed ? "PASS " : "FAIL ") + description);
    }
}
