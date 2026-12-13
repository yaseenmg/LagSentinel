package com.yaseen.lagsentinel;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.*;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Copies only relevant loader failures. Never changes logging thresholds or swallows the original error. */
final class ConflictLogObserver extends AbstractAppender {
    private static final AtomicBoolean INSTALLED=new AtomicBoolean();
    private static final ArrayBlockingQueue<Observation> QUEUE=new ArrayBlockingQueue<>(512);
    private static volatile Thread worker;
    private static volatile boolean accepting=true;
    private static final java.util.regex.Pattern CLASS_SYMBOL = java.util.regex.Pattern.compile("[a-zA-Z_$][a-zA-Z0-9_$]*(?:\\.[a-zA-Z_$][a-zA-Z0-9_$]*){2,}");
    private static final java.util.regex.Pattern LINKAGE_TEXT = java.util.regex.Pattern.compile("(?:java\\.lang\\.)?(?:NoClassDefFoundError|NoSuchMethodError|NoSuchFieldError|AbstractMethodError|IncompatibleClassChangeError|ClassNotFoundException):");
    private record Observation(String kind,String logger,ConflictEvidenceDetails.Snapshot snapshot,Level level) {}
    private ConflictLogObserver(){super("LagSentinelConflictEvidence",null,null,true,Property.EMPTY_ARRAY);}
    static void install() {
        if(!INSTALLED.compareAndSet(false,true))return;
        SelfSupervisor.register("conflict_runtime_capture", "diagnostics", DiagnosticsConfig::conflictDetection, 0);
        try {
            if(!(LogManager.getContext(false) instanceof LoggerContext context))return;
            ConflictLogObserver observer=new ConflictLogObserver();observer.start();
            context.getConfiguration().addAppender(observer);
            context.getConfiguration().getRootLogger().addAppender(observer,Level.DEBUG,null);
            context.updateLoggers();
            startWorker();
        }catch(Exception | LinkageError e) {
            ConflictDiagnostics.emit("CONFLICT_RUNTIME_CAPTURE_UNAVAILABLE complete=false error="+ConflictFinding.safe(e.toString()));
        }
    }
    private static synchronized void startWorker() {
        Thread current = worker;
        if (current != null && current.isAlive()) return;
        Thread t=new Thread(()->{
            long lost=0;
            while(accepting || !QUEUE.isEmpty()) {
                Observation o;
                try {
                    o=QUEUE.poll(100L,TimeUnit.MILLISECONDS);
                }catch(InterruptedException e) {
                    // 1.0.3 audit fix: with the interrupt flag left set, poll() throws again IMMEDIATELY,
                    // and the old loop turned that into a 100% CPU spin that also made the shutdown drain
                    // impossible. Clear the flag so the next poll can block again; while shutting down,
                    // stop waiting and fall through to the non-blocking drain below.
                    if(!accepting)break;
                    Thread.interrupted();
                    continue;
                }
                if(o==null)continue;
                process(o);
                if(dropped.get()>lost){lost=dropped.get();ConflictDiagnostics.emit("CONFLICT_RUNTIME_CAPTURE_DROPPED count="+lost+" complete=false");}
            }
            while(!QUEUE.isEmpty()) { // shutdown drain: non-blocking calls only, safe with the flag set
                Observation o=QUEUE.poll();
                if(o==null)break;
                process(o);
            }
        },"LagSentinel-ConflictErrors");t.setDaemon(true);worker=t;t.start();
    }
    /** One observed loader error, with the same bounded error accounting on both loops. */
    private static void process(Observation o) {
        try {
            SelfSupervisor.run("conflict_runtime_capture", () -> ConflictDiagnostics.runtimeObservation(o.kind(),o.logger(),o.snapshot(),o.level()));
            SelfSupervisor.markActive("conflict_runtime_capture");
        }catch(Exception | LinkageError e){
            // A diagnostic failure must never reach the game logger, but it must not vanish either (1.20.2):
            // the first failure and then every 64th are written - bounded, visible.
            long failures = workerErrors.incrementAndGet();
            if (failures == 1L || failures % 64L == 0L) {
                try {
                    ConflictDiagnostics.emit("CONFLICT_CAPTURE_ERROR count=" + failures
                            + " error=" + ConflictFinding.safe(String.valueOf(e)) + " complete=false"
                            + " note=loader_error_capture_loop_failed_once_and_continued");
                } catch (Throwable ignored) { }
            }
        }
    }
    /** Called from {@link CoreIntegrity}'s own repair pass, exactly like {@code ExternalWatchdog.ensureRunning()}:
     *  if this capture thread has died (killed, not merely idle), it is restarted, and the restart is itself
     *  the honest evidence that it had stopped. */
    static boolean ensureRunning() {
        if(!INSTALLED.get())return false;
        Thread current=worker;
        if(current!=null && current.isAlive())return false;
        startWorker();
        return true;
    }
    static boolean isRunning() {
        Thread current=worker;
        return current!=null && current.isAlive();
    }
    private static final java.util.concurrent.atomic.AtomicLong dropped=new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong workerErrors=new java.util.concurrent.atomic.AtomicLong();
    @Override public void append(LogEvent event) {
        if(!accepting || !DiagnosticsConfig.conflictDetection() || !DiagnosticsConfig.conflictRuntimeErrors())return;
        String logger=event.getLoggerName()==null?"unknown":event.getLoggerName();
        if(logger.toLowerCase(Locale.ROOT).contains("lagsentinel") || event.getThreadName()!=null && event.getThreadName().startsWith("LagSentinel-Conflict"))return;
        String message=event.getMessage()==null?"":event.getMessage().getFormattedMessage();
        // audit L24: cap BEFORE the lower-casing/regex classification, so a huge message cannot cost a
        // large temporary copy and regex work on the logging thread.
        if(message.length()>65536)message=message.substring(0,65536);
        String kind=classify(logger,message,event.getThrown());if(kind==null)return;
        kind=ConflictEvidenceDetails.kind(kind,logger,message,event.getLevel());

        if(kind.equals("RUNTIME_REGISTRY_REJECTION") && !event.getLevel().isMoreSpecificThan(Level.ERROR))return;
        var snapshot=ConflictEvidenceDetails.snapshot(message,event.getThrown());
        if(!QUEUE.offer(new Observation(kind,logger,snapshot,event.getLevel())))dropped.incrementAndGet();
    }
    static void shutdown(long waitMs) {
        accepting=false;
        Thread t=worker;
        if(t!=null && t!=Thread.currentThread())try {t.join(waitMs);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        if(t!=null && t.isAlive())ConflictDiagnostics.emit("CONFLICT_RUNTIME_SHUTDOWN complete=false queued="+QUEUE.size()+" reason=worker_drain_timeout");
    }
    private static void addOwner(Set<String> sources, String cls) {
        String owner = ModPackageIndex.modOfClassName(cls);
        if (owner != null && !owner.equals("lagsentinel") && !owner.equals("minecraft") && !owner.equals("forge")
                && !owner.equals("fabric") && !owner.equals("fabricloader")) sources.add(owner);
    }
    static String classify(String logger,String message,Throwable error) {
        int depth=0;Throwable t=error;
        while(t!=null && depth++<16) {
            if(t instanceof NoSuchMethodError || t instanceof NoSuchFieldError || t instanceof AbstractMethodError
                    || t instanceof IncompatibleClassChangeError || t instanceof NoClassDefFoundError || t instanceof ClassNotFoundException)
                return "RUNTIME_LINKAGE_FAILURE";
            String cls=t.getClass().getName();
            if(cls.startsWith("org.spongepowered.asm.mixin.") && (cls.endsWith("Error")||cls.endsWith("Exception")))return "RUNTIME_MIXIN_FAILURE";
            if(t.getCause()==t)break;t=t.getCause();
        }
        String log=logger.toLowerCase(Locale.ROOT),m=message.toLowerCase(Locale.ROOT);
        if (LINKAGE_TEXT.matcher(message).find())
            return "RUNTIME_LINKAGE_FAILURE";
        if(log.contains("registr") && (m.contains("duplicate registration")||m.contains("duplicate key")||m.contains("already registered")))return "RUNTIME_REGISTRY_REJECTION";
        if((log.contains("texture")||log.contains("modelbakery")||log.contains("modelmanager")||log.contains("sprite"))
                && (m.contains("missing texture")||m.contains("unable to load")||m.contains("using missing texture")||m.contains("invalid texture")||m.contains("unable to resolve texture")))return "RUNTIME_RESOURCE_FAILURE";
        if(log.contains("sound") && (m.contains("unable to play unknown")||m.contains("missing sound")||m.contains("failed to load sound")||m.contains("unable to load sound")))return "RUNTIME_RESOURCE_FAILURE";
        if(log.contains("mixin") && (m.contains("injection failed")||m.contains("critical injection failure")||m.contains("mixin apply failed")))return "RUNTIME_MIXIN_FAILURE";
        if(log.contains("mixin") && (m.contains("mixing ") && m.contains(" into ") || m.contains("applying mixin")))return "RUNTIME_MIXIN_APPLICATION_OBSERVED";
        return null;
    }
}
