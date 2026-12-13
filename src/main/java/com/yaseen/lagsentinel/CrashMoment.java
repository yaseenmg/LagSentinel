package com.yaseen.lagsentinel;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes a crash into the live session log at the moment it happens: the exact time, the thread, the exception, the
 * mods found in the stack (the first one outside Minecraft/the loader/the JDK is the primary suspect), the memory state and
 * the last important records. Two entry points: an uncaught exception on any thread, and the JVM shutdown hook, which
 * reads the crash report that Minecraft has just written (a game-thread crash is caught by the game and never reaches
 * the uncaught-exception handler). Every record starts with CRASH_ so the next launch can carry the block over.
 */
final class CrashMoment {
    private static boolean reportLogged;
    private static int throwableCount;
    private static Path gameDirectory;

    private CrashMoment() {}

    static void setGameDirectory(Path dir) { gameDirectory = dir; }

    /** An exception that no code handled. Called from the default uncaught-exception handler. */
    static synchronized void uncaught(Thread thread, Throwable error) {
        if (++throwableCount > 5) return; // a storm of dying threads is already described by UNCAUGHT_EXCEPTION lines
        List<String> mods = suspects(error);
        DiagnosticsLog.logOrHold("CRASH_MOMENT source=uncaught_exception time=" + Instant.now() + " thread=" + DiagnosticsLog.clean(thread.getName())
                + " exception=" + DiagnosticsLog.clean(error.getClass().getName())
                + " message=" + DiagnosticsLog.clean(String.valueOf(error.getMessage()))
                + " primary_suspect=" + (mods.isEmpty() ? "none_found_in_stack" : mods.get(0))
                + " suspects=" + (mods.isEmpty() ? "none" : String.join(",", mods))
                + " game_thread=" + isGameThread(thread.getName()));
        context();
    }

    /** JVM shutdown: if the game wrote a crash report during this run, record its analysis now, with the crash time. */
    static synchronized void shutdown() {
        if (reportLogged || gameDirectory == null) return;
        try {
            long jvmStart = ManagementFactory.getRuntimeMXBean().getStartTime();
            Path report = null;
            long best = 0L;
            Path dir = gameDirectory.resolve("crash-reports");
            if (Files.isDirectory(dir)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "crash-*.txt")) {
                    for (Path file : files) {
                        long m = Files.getLastModifiedTime(file).toMillis();
                        if (m >= jvmStart && m > best) { best = m; report = file; }
                    }
                }
            }
            if (report == null) return;
            reportLogged = true;
            CrashAnalyzer.Result result = CrashAnalyzer.analyzeCrashReport(CrashAnalyzer.readText(report));
            DiagnosticsLog.logOrHold("CRASH_MOMENT source=crash_report time=" + Instant.ofEpochMilli(best)
                    + " file=" + DiagnosticsLog.clean(report.getFileName().toString())
                    + " seconds_before_exit=" + Math.max(0L, (System.currentTimeMillis() - best) / 1000L)
                    + " headline=" + DiagnosticsLog.clean(result.headline));
            int shown = 0;
            for (String line : result.lines) {
                if (line.isBlank()) continue;
                DiagnosticsLog.logOrHold("CRASH_ANALYSIS " + line.trim());
                if (++shown >= 60) break;
            }
            context();
        } catch (Throwable ignored) {
            // the shutdown path must never throw
        }
    }

    private static void context() {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        DiagnosticsLog.logOrHold("CRASH_CONTEXT heap_used_mib=" + heap.getUsed() / 1_048_576L + " heap_max_mib=" + heap.getMax() / 1_048_576L
                + " threads=" + Thread.getAllStackTraces().size()
                + " uptime_s=" + ManagementFactory.getRuntimeMXBean().getUptime() / 1000L);
        List<String> recent = DiagnosticsLog.recentEvidence(25);
        for (String line : recent) DiagnosticsLog.logOrHold("CRASH_RECENT " + line);
    }

    /** Mods found in the stack of the exception and its causes, in stack order, without duplicates. */
    static List<String> suspects(Throwable error) {
        Map<String, Boolean> found = new LinkedHashMap<>();
        Throwable t = error;
        for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
            for (StackTraceElement frame : t.getStackTrace()) {
                String mod = ModAttribution.modOf(frame);
                if (mod != null) found.put(mod, Boolean.TRUE);
            }
        }
        return new ArrayList<>(found.keySet());
    }

    private static boolean isGameThread(String name) {
        return name.equals("Server thread") || name.equals("Render thread") || name.equals("main");
    }

    static void ignoreIo(IOException e) {}
}
