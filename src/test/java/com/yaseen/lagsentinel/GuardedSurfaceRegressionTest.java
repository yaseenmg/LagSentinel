package com.yaseen.lagsentinel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * 1.0.3 audit regression: the guarded registries must refuse EVERY public mutation path, and the core
 * guardian's handler repair must be repeatable instead of latching after the first repair.
 *
 * <p>Before 1.0.3 only six of ConcurrentHashMap's mutating methods asked TamperGuard, so a reflection
 * caller could silently remove a supervised entry with {@code computeIfPresent(key, (k,v) -> null)} or
 * insert one with putAll, with no CORE_TAMPER record at all. And CoreIntegrity's {@code handlersRepaired}
 * latch made the first successful handler repair the last one for the whole process.
 */
public final class GuardedSurfaceRegressionTest {
    private static int checks;
    private static int failures;

    private GuardedSurfaceRegressionTest() {}

    public static void main(String[] args) throws Exception {
        Path gameDir = Files.createTempDirectory("lagsentinel-guarded-surface-test");
        DiagnosticsLog.start(gameDir, "guarded-surface-regression");
        long tamperedBefore = TamperGuard.refused();
        try {
            checkSupervisorRegistrySurface();
            checkFaultMapSurface();
            checkHandlerRepairRepeats();
        } finally {
            DiagnosticsLog.stop("guarded_surface_regression_complete");
        }

        // the journal must show the refused tamper attempts and both handler repairs
        Path logFile;
        try (Stream<Path> files = Files.list(gameDir.resolve(DiagnosticsLog.LOG_FOLDER))) {
            logFile = files.filter(path -> path.getFileName().toString().startsWith(DiagnosticsLog.LATEST_PREFIX))
                    .findFirst().orElseThrow();
        }
        long deadline = System.currentTimeMillis() + 3_000L;
        while (!Files.readString(logFile).contains("SESSION_END_CONFIRMED")) {
            if (System.currentTimeMillis() >= deadline) break;
            Thread.sleep(25L);
        }
        List<String> lines = Files.readAllLines(logFile);
        check("every refused mutation wrote a CORE_TAMPER record",
                lines.stream().filter(line -> line.contains("CORE_TAMPER")).count() >= 9);
        check("compute_if_present refusal is on the record",
                lines.stream().anyMatch(line -> line.contains("component=supervisor_registry")
                        && line.contains("action=compute_if_present")));
        check("put_all refusal is on the record",
                lines.stream().anyMatch(line -> line.contains("component=supervisor_registry")
                        && line.contains("action=put_all")));
        check("both handler repairs are on the record",
                lines.stream().filter(line -> line.contains("component=event_handlers")
                        && line.contains("action=re_register_handlers") && line.contains("result=recovered")).count() == 2);

        System.out.println("GUARDED_SURFACE_REGRESSION " + (failures == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " failures=" + failures
                + " tamper_refusals_delta=" + (TamperGuard.refused() - tamperedBefore));
        if (failures != 0) throw new AssertionError("Guarded surface regression failed: " + failures);
    }

    // ---------------------------------------------------------------- supervisor registry

    @SuppressWarnings("unchecked")
    private static void checkSupervisorRegistrySurface() throws Exception {
        SelfSupervisor.reset();
        SelfSupervisor.register("guarded_probe", "tracker", () -> true, 90);
        Map<String, Object> registry = registry();
        Object entry = registry.get("guarded_probe");

        registry.putAll(Map.of("guarded_probe", entry));                       // must be refused
        check("putAll is refused", registry.size() == 1);
        registry.computeIfPresent("guarded_probe", (k, v) -> null);            // the silent-remove hole
        check("computeIfPresent removal is refused", registry.containsKey("guarded_probe"));
        registry.compute("guarded_probe", (k, v) -> null);
        check("compute removal is refused", registry.containsKey("guarded_probe"));
        registry.merge("guarded_probe", entry, (a, b) -> null);
        check("merge is refused", registry.containsKey("guarded_probe"));
        check("merge left the original value", registry.get("guarded_probe") == entry);
        check("replace(K,V) is refused", registry.replace("guarded_probe", entry) == null);
        check("replace(K,V,V) is refused", !registry.replace("guarded_probe", entry, entry));
        registry.replaceAll((k, v) -> null);
        check("replaceAll is refused", registry.containsKey("guarded_probe"));
        check("put (public) is refused", registry.put("guarded_probe", entry) == null);
        check("put did not change size or value", registry.size() == 1 && registry.get("guarded_probe") == entry);

        try { registry.keySet().remove("guarded_probe"); check("keySet().remove is blocked", false); }
        catch (UnsupportedOperationException e) { check("keySet().remove is blocked", true); }
        try { registry.values().remove(entry); check("values().remove is blocked", false); }
        catch (UnsupportedOperationException e) { check("values().remove is blocked", true); }
        try {
            java.util.Iterator<java.util.Map.Entry<String, Object>> it = registry.entrySet().iterator();
            it.next(); it.remove();
            check("entrySet() iterator remove is blocked", false);
        } catch (UnsupportedOperationException e) { check("entrySet() iterator remove is blocked", true); }
        try {
            registry.entrySet().iterator().next().setValue(null);
            check("entrySet() entry setValue is blocked", false);
        } catch (UnsupportedOperationException e) { check("entrySet() entry setValue is blocked", true); }
        check("registry survived every attempted mutation", registry.containsKey("guarded_probe")
                && registry.get("guarded_probe") == entry);
        SelfSupervisor.reset();
    }

    // ---------------------------------------------------------------- fault map

    @SuppressWarnings("unchecked")
    private static void checkFaultMapSurface() throws Exception {
        Field mapField = FaultInjector.class.getDeclaredField("DISABLED_UNTIL_NS");
        mapField.setAccessible(true);
        Map<String, Long> faultMap = (Map<String, Long>) mapField.get(null);

        faultMap.putAll(Map.of("guarded_probe", Long.MAX_VALUE));
        check("fault putAll is refused", faultMap.isEmpty());
        faultMap.computeIfPresent("guarded_probe", (k, v) -> null);
        check("fault computeIfPresent is refused", faultMap.isEmpty());
        faultMap.compute("guarded_probe", (k, v) -> Long.MAX_VALUE);
        check("fault compute is refused", faultMap.isEmpty());
        faultMap.replaceAll((k, v) -> Long.MIN_VALUE);
        check("fault replaceAll is refused", faultMap.isEmpty());
        try { faultMap.keySet().remove("guarded_probe"); check("fault keySet().remove is blocked", false); }
        catch (UnsupportedOperationException e) { check("fault keySet().remove is blocked", true); }
        try { faultMap.entrySet().iterator().hasNext(); check("fault entrySet is iterable", true); }
        catch (Throwable t) { check("fault entrySet is iterable", false); }
    }

    // ---------------------------------------------------------------- handler repair repeatability

    private static void checkHandlerRepairRepeats() throws Exception {
        AtomicInteger repairs = new AtomicInteger();
        Field repairField = CoreIntegrity.class.getDeclaredField("handlerRepair");
        repairField.setAccessible(true);
        repairField.set(null, (Runnable) repairs::incrementAndGet);
        Field tickedBefore = CoreIntegrity.class.getDeclaredField("tickedBefore");
        tickedBefore.setAccessible(true);
        tickedBefore.set(null, true);
        Field serverTickField = CoreIntegrity.class.getDeclaredField("lastServerTickNs");
        serverTickField.setAccessible(true);
        AtomicLong serverLast = (AtomicLong) serverTickField.get(null);
        Method checkHandlers = CoreIntegrity.class.getDeclaredMethod("checkHandlers");
        checkHandlers.setAccessible(true);
        long gap = 120_000_000_000L; // 120 s ago: past the 90 s handler gap

        serverLast.set(System.nanoTime() - gap);
        check("first detach is repaired", (Boolean) checkHandlers.invoke(null) && repairs.get() == 1);

        serverLast.set(System.nanoTime()); // ticks resumed: the detection must re-arm
        check("no repair while ticks flow", !(Boolean) checkHandlers.invoke(null) && repairs.get() == 1);

        serverLast.set(System.nanoTime() - gap); // a SECOND detach in the same process
        check("second detach is repaired too (the old latch stopped here)",
                (Boolean) checkHandlers.invoke(null) && repairs.get() == 2);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> registry() throws ReflectiveOperationException {
        Field registryField = SelfSupervisor.class.getDeclaredField("REGISTRY");
        registryField.setAccessible(true);
        return (Map<String, Object>) registryField.get(null);
    }

    private static void check(String description, boolean passed) {
        checks++;
        failures += passed ? 0 : 1;
        System.out.println((passed ? "PASS " : "FAIL ") + description);
    }
}
