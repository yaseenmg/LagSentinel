package com.yaseen.lagsentinel;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Standalone regression checks; run with ./gradlew selfSupervisorRegression. */
public final class SelfSupervisorRegressionTest {
    private static final long SECOND = 1_000_000_000L;
    private static final String SYSTEM_ID = "self_supervisor_regression_probe";

    private SelfSupervisorRegressionTest() {}

    public static void main(String[] args) throws Exception {
        SelfSupervisor.reset();
        Path gameDir = Files.createTempDirectory("lagsentinel-self-supervisor-test");
        DiagnosticsLog.start(gameDir, "self-supervisor-regression");
        try {
            SelfSupervisor.register(SYSTEM_ID, "tracker", () -> true, 90);

            long registeredAt = System.nanoTime();
            SelfSupervisor.sweep(registeredAt);
            check("first sweep initializes enabled state", status(SYSTEM_ID) == SelfSupervisor.Status.ENABLED);

            SelfSupervisor.sweep(registeredAt + 91L * SECOND);
            check("no idle failure before first observed activity", status(SYSTEM_ID) == SelfSupervisor.Status.ENABLED);

            SelfSupervisor.run(SYSTEM_ID, () -> {});
            long firstSuccessfulRun = System.nanoTime();
            SelfSupervisor.sweep(firstSuccessfulRun + 89L * SECOND);
            check("silence shorter than expected interval stays enabled", status(SYSTEM_ID) == SelfSupervisor.Status.ENABLED);

            SelfSupervisor.sweep(firstSuccessfulRun + 91L * SECOND);
            // audit L18: a silent subsystem is STALLED (its own state and SELF_SYSTEM_STALLED record),
            // not ERROR - this check used to encode the old unreachable-Status.STALLED behaviour.
            check("silence after first run is detected as a stall", status(SYSTEM_ID) == SelfSupervisor.Status.STALLED);
        } finally {
            SelfSupervisor.reset();
            DiagnosticsLog.stop("self_supervisor_regression_complete");
        }

        Path logFile;
        try (Stream<Path> files = Files.list(gameDir.resolve(DiagnosticsLog.LOG_FOLDER))) {
            logFile = files.filter(path -> path.getFileName().toString().startsWith(DiagnosticsLog.LATEST_PREFIX))
                    .findFirst().orElseThrow();
        }
        // stop() only enqueues the STOP item: the async writer still has to drain the queue and write the
        // summary. Poll for the last line of the file instead of reading immediately after stop(), which
        // raced the writer and intermittently saw a file without the records under test.
        long deadline = System.currentTimeMillis() + 3_000L;
        while (!Files.readString(logFile).contains("SESSION_END_CONFIRMED")) {
            if (System.currentTimeMillis() >= deadline) break;
            Thread.sleep(25L);
        }
        List<String> lines = Files.readAllLines(logFile);
        List<String> statusLines = lines.stream()
                .filter(line -> line.contains("SELF_SYSTEM_STATUS id=" + SYSTEM_ID + " "))
                .toList();
        check("startup emits exactly one initialized status", statusLines.size() == 1
                && statusLines.get(0).contains("status=enabled"));
        check("failure reason is logged after observed activity", lines.stream().anyMatch(line ->
                line.contains("SELF_SYSTEM_STALLED id=" + SYSTEM_ID)
                        && line.contains("reason=no_activity_observed_in_")));

        System.out.println("SELF_SUPERVISOR_REGRESSION " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures);
        if (failures != 0) throw new AssertionError("SelfSupervisor regression checks failed: " + failures);
    }

    private static int checks;
    private static int failures;

    private static void check(String description, boolean passed) {
        checks++;
        if (!passed) failures++;
        System.out.println((passed ? "PASS " : "FAIL ") + description);
    }

    @SuppressWarnings("unchecked")
    private static SelfSupervisor.Status status(String id) throws ReflectiveOperationException {
        Field registryField = SelfSupervisor.class.getDeclaredField("REGISTRY");
        registryField.setAccessible(true);
        Map<String, Object> registry = (Map<String, Object>) registryField.get(null);
        Object entry = registry.get(id);
        if (entry == null) throw new IllegalStateException("missing registered system: " + id);
        Field statusField = entry.getClass().getDeclaredField("status");
        statusField.setAccessible(true);
        return (SelfSupervisor.Status) statusField.get(entry);
    }
}
