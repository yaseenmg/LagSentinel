package com.yaseen.lagsentinel;

import java.nio.file.*;
import java.lang.reflect.Field;
import java.util.*;

/** Direct logger activity, honest final status and single-session roster regression. */
public final class LoggerActivityRegressionTest {
    private static int checks;
    private static void check(String name, boolean passed) {
        checks++; if (!passed) throw new AssertionError(name); System.out.println("PASS " + name);
    }
    private static long field(String name) throws Exception {
        Object entry = SelfSupervisor.REGISTRY.get("diagnostics_log");
        Field f = entry.getClass().getDeclaredField(name); f.setAccessible(true); return f.getLong(entry);
    }
    private static String finalLine(String text, String id) {
        return text.lines().filter(line -> line.contains("SYSTEM_FINAL id=" + id + " ")).findFirst().orElseThrow();
    }
    public static void main(String[] args) throws Exception {
        SelfSupervisor.reset(); FaultInjector.reset(); SubSystemGuard.reset(); OperatingMode.resetForTest();
        Path dir = Files.createTempDirectory("lagsentinel-activity-");
        try {
            SelfSupervisor.register("diagnostics_log", "logger", null, 0);
            SelfSupervisor.register("idle_probe", "tracker", () -> true, 90);
            SelfSupervisor.register("disabled_probe", "tracker", () -> false, 90);
            SelfSupervisor.register("error_probe", "tracker", () -> true, 90);
            DiagnosticsLog.log("ACTIVITY_TEST no_session=true");
            check("no session does not invent logger success", field("lastOkNs") == 0L && field("lastActivityNs") == 0L);
            DiagnosticsLog.start(dir, "logger_activity_regression");
            SelfSupervisor.sweep(System.nanoTime());
            long before = field("lastOkNs");
            DiagnosticsLog.log("ACTIVITY_TEST healthy=true");
            check("healthy direct write updates lastOkNs", field("lastOkNs") > 0L && field("lastOkNs") >= before);
            check("healthy direct write updates lastActivityNs", field("lastActivityNs") > 0L);
            check("unknown direct-success id not auto-registered", !SelfSupervisor.REGISTRY.containsKey("unknown_activity_probe"));
            SelfSupervisor.markSuccessful("unknown_activity_probe");
            check("direct-success helper leaves registry unchanged", !SelfSupervisor.REGISTRY.containsKey("unknown_activity_probe"));
            long okBeforeBlock = field("lastOkNs"), activeBeforeBlock = field("lastActivityNs");
            OperatingMode.armTest("logger_activity_regression", "direct_logger_block");
            check("logger stop request is refused even in TEST",
                    !FaultInjector.disable("diagnostics_log", 30L, "activity_regression"));
            check("refused stop request does not disable logger", !FaultInjector.isDisabled("diagnostics_log"));
            okBeforeBlock = field("lastOkNs"); activeBeforeBlock = field("lastActivityNs");
            DiagnosticsLog.log("ACTIVITY_TEST stop_refused=true");
            check("refused stop does not suppress logger activity", field("lastOkNs") >= okBeforeBlock && field("lastActivityNs") >= activeBeforeBlock);
            check("external recovery is unnecessary after refused stop",
                    !FaultInjector.forceEnableForRecovery("diagnostics_log"));
            SelfSupervisor.run("error_probe", () -> { throw new IllegalStateException("never_succeeded_probe"); });
            check("client claims shared mod roster", DiagnosticsLog.claimOnce("loaded_mod_list"));
            check("server cannot repeat same-session mod roster", !DiagnosticsLog.claimOnce("loaded_mod_list"));
            // Client title screen: truly idle systems do not produce premature never-ran alarms.
            SelfSupervisor.sweep(System.nanoTime() + 181_000_000_000L);
            Path first = DiagnosticsLog.currentFile();
            DiagnosticsLog.shutdown("activity_regression_complete", 3000L);
            String text = Files.readString(first);
            check("logger final status no longer never_ran", !finalLine(text, "diagnostics_log").contains("final_status=never_ran"));
            check("logger final status remains enabled", finalLine(text, "diagnostics_log").contains("final_status=enabled"));
            check("true idle system retains never_ran", finalLine(text, "idle_probe").contains("final_status=never_ran"));
            check("disabled system is disabled not never_ran", finalLine(text, "disabled_probe").contains("final_status=disabled"));
            check("never-successful error not hidden by never_ran", finalLine(text, "error_probe").contains("final_status=error"));
            check("title-screen alarm remains gated", !text.contains("SELF_SYSTEM_NEVER_RAN id=idle_probe"));
            check("refused protection evidence preserved", text.contains("PROTECTION_STOP_REQUEST target_system=diagnostics_log")
                    && text.contains("policy=all_stop_requests_refused")
                    && text.contains("outcome=blocked"));
            DiagnosticsLog.log("ACTIVITY_TEST after_close=true");
            long closedOk = field("lastOkNs");
            DiagnosticsLog.log("ACTIVITY_TEST still_closed=true");
            check("closed-session calls do not advance success", field("lastOkNs") == closedOk);
            DiagnosticsLog.start(dir, "logger_second_session");
            check("new session can list mods again", DiagnosticsLog.claimOnce("loaded_mod_list"));
            check("new session roster still once only", !DiagnosticsLog.claimOnce("loaded_mod_list"));
            DiagnosticsLog.shutdown("second_complete", 3000L);
        } finally {
            DiagnosticsLog.shutdown("test_cleanup", 3000L);
            SelfSupervisor.reset(); FaultInjector.reset(); SubSystemGuard.reset(); OperatingMode.resetForTest();
            try (var files = Files.walk(dir)) { for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
        }
        System.out.println("LOGGER_ACTIVITY_REGRESSION PASS checks=" + checks);
    }
}
