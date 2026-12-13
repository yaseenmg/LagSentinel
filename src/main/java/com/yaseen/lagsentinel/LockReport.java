package com.yaseen.lagsentinel;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;

/**
 * When a watched thread is blocked or waiting on a lock, writes which thread holds that lock and what the
 * holder is doing. This names the real cause of lock contention (the holder), not only the victim.
 */
final class LockReport {
    private static final int OWNER_FRAMES = 15;

    private LockReport() {}

    static void log(String label, String monitorName, Thread target) {
        if (target == null) return;
        Thread.State state = target.getState();
        if (state != Thread.State.BLOCKED && state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) return;
        try {
            ThreadMXBean threads = ManagementFactory.getThreadMXBean();
            ThreadInfo info = threads.getThreadInfo(target.getId(), 4);
            if (info == null || info.getLockName() == null) return;
            long ownerId = info.getLockOwnerId();
            DiagnosticsLog.log(label + "_LOCK monitor=" + DiagnosticsLog.clean(monitorName)
                    + " waiting_thread=" + DiagnosticsLog.clean(info.getThreadName())
                    + " thread_state=" + state
                    + " lock=" + DiagnosticsLog.clean(info.getLockName())
                    + " owner_thread=" + (ownerId < 0 ? "unknown_or_none" : DiagnosticsLog.clean(info.getLockOwnerName()))
                    + " owner_id=" + ownerId);
            if (ownerId < 0) return;
            ThreadInfo owner = threads.getThreadInfo(ownerId, 40);
            if (owner == null) return;
            StackTraceElement[] frames = owner.getStackTrace();
            java.util.Set<String> allOwnerMods = new java.util.TreeSet<>();
            for (StackTraceElement frame : frames) {
                String mod = ModAttribution.modOf(frame);
                if (mod != null) allOwnerMods.add(mod);
            }
            String ownerMod = "none";
            for (StackTraceElement frame : frames) {
                String mod = ModAttribution.modOf(frame);
                if (mod != null) {
                    ownerMod = mod + ":" + ModAttribution.shortFrame(frame);
                    break;
                }
            }
            DiagnosticsLog.log(label + "_LOCK_OWNER monitor=" + DiagnosticsLog.clean(monitorName)
                    + " owner_thread=" + DiagnosticsLog.clean(owner.getThreadName())
                    + " owner_state=" + owner.getThreadState()
                    + " owner_mod=" + DiagnosticsLog.clean(ownerMod)
                    + " all_owner_mods=" + (allOwnerMods.isEmpty() ? "none" : String.join(",", allOwnerMods))
                    + " causal_confidence=UNCONFIRMED frame_count=" + frames.length);
            for (int i = 0; i < frames.length && i < OWNER_FRAMES; i++) {
                DiagnosticsLog.log(label + "_LOCK_OWNER_STACK monitor=" + DiagnosticsLog.clean(monitorName)
                        + " frame=" + i + " at=" + frames[i]);
            }
        } catch (RuntimeException | LinkageError e) {
            DiagnosticsLog.log(label + "_LOCK monitor=" + DiagnosticsLog.clean(monitorName)
                    + " unavailable=" + DiagnosticsLog.clean(e.toString()));
        }
    }
}
