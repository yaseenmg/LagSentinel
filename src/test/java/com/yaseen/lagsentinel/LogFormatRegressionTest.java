package com.yaseen.lagsentinel;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Standalone 1.20.2 log-format checks; run with ./gradlew logFormatRegression.
 *
 * <p>Three recording defects are pinned here, all of them visible in a real session file:
 * (1) a multi-field context was passed through clean(), which turns every blank into an underscore and
 * glues "rise_mb=900 recovered=true" into "rise_mb=900_recovered=true"; (2) the package index was repeated
 * on every allocation record although it is built once per session; (3) the roster header said count=19
 * without saying how many of those are supervised and how many sit outside the supervisor. The three
 * conflict risk classes are checked as a set, so a fourth class cannot come back unnoticed.
 */
public final class LogFormatRegressionTest {
    private static int checks;
    private static int failures;

    private LogFormatRegressionTest() {}

    public static void main(String[] args) throws Exception {
        SelfSupervisor.reset();
        Path gameDir = Files.createTempDirectory("lagsentinel-log-format-test");

        // ---- pure helpers first (no session needed)
        String context = "rise_mb=900 recovered=true window_ms=33396";
        check("field-sequence sanitiser keeps the key=value boundaries",
                DiagnosticsLog.cleanFields(context).equals(context));
        check("field-sequence sanitiser folds line breaks and repeated blanks",
                DiagnosticsLog.cleanFields(" a=1\n b=2\t\t c=3 ").equals("a=1 b=2 c=3"));
        check("name sanitiser still glues blanks (unchanged behaviour)",
                DiagnosticsLog.clean("a b").equals("a_b"));

        ConflictFinding.Risk[] risks = ConflictFinding.Risk.values();
        check("conflict risk has exactly three classes", risks.length == 3
                && risks[0] == ConflictFinding.Risk.LOW
                && risks[1] == ConflictFinding.Risk.MEDIUM
                && risks[2] == ConflictFinding.Risk.HIGH);
        check("each class owns one warning tag",
                ConflictPresentation.warning(ConflictFinding.Risk.LOW).equals("YELLOW")
                        && ConflictPresentation.warning(ConflictFinding.Risk.MEDIUM).equals("ORANGE")
                        && ConflictPresentation.warning(ConflictFinding.Risk.HIGH).equals("RED"));

        // ---- allocation index: full once, pointer afterwards (same session)
        Method indexField = AllocationProfiler.class.getDeclaredMethod("allocIndexField");
        indexField.setAccessible(true);
        String first = (String) indexField.invoke(null);
        String second = (String) indexField.invoke(null);
        check("first allocation record carries the full package index",
                first.startsWith(" alloc_index=") && !first.contains("see_first_alloc_record_of_this_session")
                        && first.length() > " alloc_index=".length());
        check("later allocation records point at the first one and keep the key",
                second.equals(" alloc_index=see_first_alloc_record_of_this_session"));

        ConflictReportLog.start(gameDir);
        DiagnosticsLog.start(gameDir, "log-format-regression");
        try {
            SelfSupervisor.register("log_format_probe", "tracker", () -> true, 90);
            SelfSupervisor.logSystemsRoster();
            ConflictDiagnostics.publishFindings(List.of(
                    new ConflictFinding("FORMAT_LOW", ConflictFinding.Risk.LOW, ConflictFinding.Confidence.OBSERVED,
                            "demo:low", List.of("a_mod"), "observed", "not_a_failure"),
                    new ConflictFinding("FORMAT_MEDIUM", ConflictFinding.Risk.MEDIUM, ConflictFinding.Confidence.OBSERVED,
                            "demo:medium", List.of("a_mod"), "observed", "not_a_failure"),
                    new ConflictFinding("FORMAT_HIGH", ConflictFinding.Risk.HIGH, ConflictFinding.Confidence.OBSERVED,
                            "demo:high", List.of("a_mod"), "observed", "not_a_failure")));
            // the exact context a churn episode closes with: it must keep its field boundaries in the file
            AllocationProfiler.stopAndParseAsync("server", "rise_mb=900 recovered=true window_ms=33396");
            awaitLine(newestSessionFile(gameDir), "MEMORY_CHURN_ALLOC side=server");
        } finally {
            DiagnosticsLog.stop("log_format_regression_complete");
            SelfSupervisor.reset();
        }

        Path logFile = newestSessionFile(gameDir);
        awaitLine(logFile, "SESSION_END_CONFIRMED");
        String text = Files.readString(logFile);

        String roster = firstLineContaining(text, "SYSTEM_ROSTER_BEGIN count=");
        check("roster header states count, supervised and external",
                roster.contains("count=") && roster.contains(" supervised=") && roster.contains(" external=2"));
        int count = intField(roster, "count=");
        int supervised = intField(roster, "supervised=");
        check("count is supervised plus the two outside components", count == supervised + 2);

        String finals = firstLineContaining(text, "SYSTEMS_FINAL_BEGIN count=");
        check("final header names its supervised total and that nothing outside is missing from it",
                finals.contains(" supervised=") && finals.contains(" external=0"));

        String conflictText=Files.readString(gameDir.resolve("LagSentinel").resolve(ConflictReportLog.FILE_NAME));
        check("severity census counts every class", conflictText.contains("CONFLICT_SEVERITY_CENSUS findings=3 low=1 medium=1 high=1"));
        check("all low findings retained in independent report", conflictText.contains("kind=FORMAT_LOW risk=LOW"));
        check("no record still calls the low class normal", !text.contains("risk=NORMAL") && !text.contains(" normal="));
        String churn = firstLineContaining(text, "MEMORY_CHURN_ALLOC side=server");
        check("allocation context keeps spaces between its fields",
                churn.contains("rise_mb=900 recovered=true window_ms=33396"));
        check("allocation context is not glued with underscores", !churn.contains("900_recovered"));
        check("leak evidence context keeps spaces between its fields after the fix", churn.contains("side=server rise_mb="));
        check("the three warning tags all appear for their own class",
                conflictText.contains("CONFLICT_FINDING warning=YELLOW kind=FORMAT_LOW")
                        && conflictText.contains("CONFLICT_FINDING warning=ORANGE kind=FORMAT_MEDIUM")
                        && conflictText.contains("CONFLICT_FINDING warning=RED kind=FORMAT_HIGH"));

        ConflictReportLog.close();
        System.out.println("LOG_FORMAT_REGRESSION " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) throw new AssertionError("Log-format regression checks failed: " + failures);
    }

    // ------------------------------------------------------------------ helpers

    private static int intField(String line, String key) {
        int at = line.indexOf(key);
        if (at < 0) return -1;
        int i = at + key.length();
        int j = i;
        while (j < line.length() && Character.isDigit(line.charAt(j))) j++;
        return j == i ? -1 : Integer.parseInt(line.substring(i, j));
    }

    private static String firstLineContaining(String text, String needle) {
        for (String line : text.split("\n")) if (line.contains(needle)) return line;
        return "";
    }

    private static Path newestSessionFile(Path gameDir) throws Exception {
        try (Stream<Path> files = Files.list(gameDir.resolve(DiagnosticsLog.LOG_FOLDER))) {
            return files.filter(path -> path.getFileName().toString().startsWith(DiagnosticsLog.LATEST_PREFIX))
                    .findFirst().orElseThrow();
        }
    }

    private static void awaitLine(Path file, String marker) throws Exception {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(file) && Files.readString(file).contains(marker)) return;
            Thread.sleep(25L);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (ok) System.out.println("PASS " + name);
        else { failures++; System.out.println("FAIL " + name); }
    }
}
