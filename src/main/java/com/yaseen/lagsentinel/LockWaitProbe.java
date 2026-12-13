package com.yaseen.lagsentinel;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-wait visibility (1.18.0): {@code ThreadMXBean.findDeadlockedThreads} only reports MONITOR
 * deadlocks and ownable-synchronizer CYCLES. A timed deadlock - {@code tryLock} with a timeout,
 * {@code wait(timeout)}, two workers that never quite form a cycle - never shows up there, so the
 * 1.5 s {@code timed_deadlock} of the 2026-12-09 session left no LOCK_OWNER at all.
 *
 * <p>This probe cheaply scans the thread dump every {@code stall.lockWaitScanMs} and remembers every
 * WAITING/TIMED_WAITING thread that waits on the SAME lock across scans. Once one wait has been seen
 * for at least {@code stall.lockWaitThresholdMs} it writes LOCK_WAIT_STUCK (once per episode) with
 * the lock identity, the measured wait, the suspected lock owner and the waiting thread's stack.
 * Idle pool workers parked forever on their own work queue are recognised by their stack shape and
 * never reported. The record is evidence, not a deadlock claim: a timed wait may be perfectly normal.
 */
final class LockWaitProbe {
    private record Wait(long firstSeenNs, String lock, String state, String threadName) {}

    private static final Map<Long, Wait> WAITING = new ConcurrentHashMap<>();
    private static final Set<Long> REPORTED = ConcurrentHashMap.newKeySet();
    private static volatile Thread worker;
    private static volatile boolean running;
    private static final java.util.concurrent.atomic.AtomicBoolean STARTED = new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Top-of-stack shapes that mean "an idle pool worker parked on its own work queue" - normal, never evidence. */
    private static final String[] IDLE_PARK_FRAMES = {
        "LinkedBlockingQueue.take(", "LinkedBlockingQueue.poll(", "SynchronousQueue.take(", "SynchronousQueue.poll(",
        "ArrayBlockingQueue.take(", "ArrayBlockingQueue.poll(", "LinkedTransferQueue.take(", "LinkedTransferQueue.poll(",
        "PriorityBlockingQueue.take(", "PriorityBlockingQueue.poll(", "DelayedWorkQueue.take(", "DelayedWorkQueue.poll(",
        "ScheduledThreadPoolExecutor$DelayedWorkQueue.take(", "ThreadQueue.poll(", "PollingThreadPool.take("
    };
    private static final String[] IDLE_LOOP_FRAMES = {
        "getTask(", "runWorker(", "scan(", "awaitWork(", "awaitRunWorker(", "pollTask(", "drainQueue(",
        "waitForNextTask(", "dequeue(", "awaitTasks(", "takeTask(", "pollFirstTask(", "runWorkerLoop("
    };

    private LockWaitProbe() {}

    /** Starts the single global scanner once per JVM (the server side starts it; the client reuses it). */
    static boolean start() {
        if (!STARTED.compareAndSet(false, true)) return false;
        if (DiagnosticsConfig.lockWaitScanMs() <= 0) {
            STARTED.set(false);
            DiagnosticsLog.log("LOCK_WAIT_PROBE_START note=disabled_by_config_stall_lockWaitScanMs_0");
            return false;
        }
        running = true;
        worker = new Thread(LockWaitProbe::loop, "LagSentinel-LockWaitProbe");
        worker.setDaemon(true);
        worker.start();
        DiagnosticsLog.log("LOCK_WAIT_PROBE_START scan_ms=" + DiagnosticsConfig.lockWaitScanMs()
                + " threshold_ms=" + DiagnosticsConfig.lockWaitThresholdMs()
                + " note=finds_stuck_timed_and_park_waits_that_findDeadlockedThreads_cannot_see_idle_parks_ignored");
        return true;
    }

    static void stop() {
        running = false;
        if (worker != null) worker.interrupt();
    }

    private static void loop() {
        while (running) {
            // supervised: an exception in one scan is recorded (SELF_SYSTEM_FAILURE) and never kills the scanner
            SelfSupervisor.run("lock_wait_probe", () -> scan(System.nanoTime()));
            long scanMs = Math.max(200, DiagnosticsConfig.lockWaitScanMs());
            try { Thread.sleep(scanMs); } catch (InterruptedException closed) { return; }
        }
    }

    /** One scan. Package-visible so the rehearsal harness can drive it deterministically. */
    static void scan(long nowNs) {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        ThreadInfo[] dump;
        try { dump = mx.dumpAllThreads(false, false); } catch (Throwable t) { return; }
        long thresholdNs = Math.max(200L, DiagnosticsConfig.lockWaitThresholdMs()) * 1_000_000L;
        Set<Long> seenNow = new HashSet<>();
        for (ThreadInfo info : dump) {
            if (info == null) continue;
            Thread.State state = info.getThreadState();
            String lock = info.getLockName();
            boolean candidate = (state == Thread.State.TIMED_WAITING || state == Thread.State.WAITING) && lock != null;
            if (!candidate) continue;
            long threadId = info.getThreadId();
            seenNow.add(threadId);
            String topFrame = topStackFrame(mx, threadId);
            String belowFrame = belowStackFrame(mx, threadId);
            if (isIdleQueueWait(topFrame, belowFrame)) {
                WAITING.remove(threadId);
                REPORTED.remove(threadId);
                continue;
            }
            String lockKey = DiagnosticsLog.clean(lock);
            Wait prev = WAITING.get(threadId);
            if (prev == null || !prev.lock().equals(lockKey)) {
                WAITING.put(threadId, new Wait(nowNs, lockKey, state.name().toLowerCase(Locale.ROOT),
                        DiagnosticsLog.clean(info.getThreadName())));
                REPORTED.remove(threadId);
                continue;
            }
            long waitedNs = nowNs - prev.firstSeenNs();
            if (waitedNs >= thresholdNs && REPORTED.add(threadId)) {
                String owner = info.getLockOwnerName();
                DiagnosticsLog.log("LOCK_WAIT_STUCK thread=" + prev.threadName()
                        + " thread_id=" + threadId
                        + " state=" + prev.state()
                        + " lock=" + lockKey
                        + " waited_ms=" + waitedNs / 1_000_000L
                        + " owner=" + (owner == null ? "unknown_or_none" : DiagnosticsLog.clean(owner))
                        + " top_frame=" + DiagnosticsLog.clean(topFrame)
                        + " note=same_wait_seen_across_scans_not_a_deadlock_claim_timed_waits_may_be_normal");
                dumpStack(info.getThreadName(), threadId);
            }
        }
        WAITING.keySet().retainAll(seenNow);
        REPORTED.retainAll(seenNow);
    }

    private static boolean isIdleQueueWait(String topFrame, String belowFrame) {
        if (topFrame == null) return false;
        boolean idlePark = false;
        for (String shape : IDLE_PARK_FRAMES) if (topFrame.contains(shape)) { idlePark = true; break; }
        if (!idlePark) return false;
        if (belowFrame == null) return true;
        for (String shape : IDLE_LOOP_FRAMES) if (belowFrame.contains(shape)) return true;
        return false;
    }

    private static String topStackFrame(ThreadMXBean mx, long threadId) {
        ThreadInfo deep = getDeep(mx, threadId);
        if (deep == null || deep.getStackTrace().length == 0) return "unknown";
        StackTraceElement top = deep.getStackTrace()[0];
        return top.getClassName().substring(top.getClassName().lastIndexOf('.') + 1) + "." + top.getMethodName();
    }

    private static String belowStackFrame(ThreadMXBean mx, long threadId) {
        ThreadInfo deep = getDeep(mx, threadId);
        if (deep == null || deep.getStackTrace().length < 2) return null;
        StackTraceElement below = deep.getStackTrace()[1];
        return below.getClassName().substring(below.getClassName().lastIndexOf('.') + 1) + "." + below.getMethodName();
    }

    private static ThreadInfo getDeep(ThreadMXBean mx, long threadId) {
        try { return mx.getThreadInfo(threadId, 2); } catch (Throwable t) { return null; }
    }

    private static void dumpStack(String threadName, long threadId) {
        ThreadInfo deep;
        try { deep = ManagementFactory.getThreadMXBean().getThreadInfo(threadId, 10); } catch (Throwable t) { return; }
        if (deep == null) return;
        String clean = DiagnosticsLog.clean(threadName);
        StackTraceElement[] stack = deep.getStackTrace();
        for (int i = 0; i < Math.min(10, stack.length); i++) {
            DiagnosticsLog.log("LOCK_WAIT_STUCK_STACK thread=" + clean + " frame=" + i + " at=" + stack[i]);
        }
    }
}
