package com.yaseen.lagsentinel;

import java.nio.file.*;
import java.util.*;

/** Cross-platform, background-only I/O observations. Throughput never confirms disk saturation. */
final class DiskIoProbe {
    private static volatile Thread worker;
    private static volatile boolean running;
    private static volatile String capability="PENDING",backendName="not_checked",lastLimitation="not_checked";
    private static final java.util.concurrent.atomic.AtomicBoolean STARTED=new java.util.concurrent.atomic.AtomicBoolean();
    private DiskIoProbe() {}
    static String rosterFields() {
        return " runtime_capability="+capability+" io_backend="+ConflictFinding.safe(backendName)+" capability_note="+ConflictFinding.safe(lastLimitation);
    }
    static String capabilityState(){return capability;}
    static boolean start() {
        if(!STARTED.compareAndSet(false,true))return false;
        if(DiagnosticsConfig.diskIoScanMs()<=0){STARTED.set(false);capability="DISABLED";return false;}
        // Native initialization and all measurements are done by this daemon, never the server/render thread.
        capability="PENDING";running=true;
        worker=new Thread(DiskIoProbe::loop,"LagSentinel-DiskIoProbe");worker.setDaemon(true);worker.start();
        DiagnosticsLog.log("DISK_IO_PROBE_START state=PENDING initialization=background scan_ms="+DiagnosticsConfig.diskIoScanMs()
                +" threshold_mib_s="+DiagnosticsConfig.diskIoPressureMiBps()+" window_ms="+DiagnosticsConfig.diskIoPressureWindowMs()
                +" note=platform_backend_not_proc_only_high_rate_does_not_confirm_bottleneck");return true;
    }
    static void stop(){running=false;if(worker!=null)worker.interrupt();}
    private static void loop() {
        DiskIoBackends.Backend backend=null;
        boolean measured=false;
        DiskIoMetrics.Tracker tracker=null;int lastWindow=-1,lastThreshold=-1;String lastCapability="";
        while(running) {
            long scanMs=Math.max(1000L,DiagnosticsConfig.diskIoScanMs());
            if(FaultInjector.isDisabled("disk_io_probe")){if(tracker!=null)tracker.reset();sleep(scanMs);continue;}
            if(DiagnosticsConfig.diskIoScanMs()<=0){capability="DISABLED";tracker=null;sleep(scanMs);continue;}
            try {
                if(backend==null)backend=DiskIoBackends.select(System.getProperty("os.name","unknown"));
                int window=DiagnosticsConfig.diskIoPressureWindowMs(),threshold=DiagnosticsConfig.diskIoPressureMiBps();
                if(tracker==null||window!=lastWindow||threshold!=lastThreshold) {
                    tracker=new DiskIoMetrics.Tracker(window,(long)threshold*1048576L);lastWindow=window;lastThreshold=threshold;
                }
                DiskIoMetrics.Snapshot sample;
                if(!measured) {
                    // Initial lack of platform capability is not a subsystem failure; retry periodically.
                    try {sample=backend.read();}
                    catch(Exception|LinkageError unavailable) {
                        capability="UNAVAILABLE";lastLimitation=unavailable.getClass().getSimpleName()+":"+Objects.toString(unavailable.getMessage(),"unknown");
                        SelfSupervisor.markUnavailable("disk_io_probe",lastLimitation);
                        String signature="unavailable|"+lastLimitation;
                        if(!signature.equals(lastCapability)){DiagnosticsLog.log("DISK_IO_CAPABILITY state=UNAVAILABLE reason="+ConflictFinding.safe(lastLimitation)+" retry_s=30 not_a_stall=true");lastCapability=signature;}
                        tracker.reset();sleep(30000L);continue;
                    }
                }else {
                    DiskIoBackends.Backend current=backend;
                    sample=SelfSupervisor.get("disk_io_probe",current::read);
                    if(sample==null){
                        tracker.reset();capability="DEGRADED";lastLimitation="latest_measurement_failed_no_current_counters";
                        if(!lastCapability.equals("measurement_failed")){DiagnosticsLog.log("DISK_IO_CAPABILITY state=DEGRADED reason=latest_measurement_failed retry_next_scan=true no_zero_sample=true");lastCapability="measurement_failed";}
                        sleep(scanMs);continue;
                    }
                }
                measured=true;capability="ENABLED";backendName=sample.backend();lastLimitation=sample.limitation();
                SelfSupervisor.markAvailable("disk_io_probe");SelfSupervisor.markActive("disk_io_probe");
                String signature=sample.backend()+"|"+sample.processAvailable()+"|"+sample.physicalAvailable()+"|"+sample.limitation();
                if(!signature.equals(lastCapability)) {
                    DiagnosticsLog.log("DISK_IO_CAPABILITY state=ENABLED backend="+sample.backend()+" process_io_available="+sample.processAvailable()
                            +" physical_disk_io_available="+sample.physicalAvailable()+" physical_disk_count="+sample.samples().stream().filter(s->s.scope()==DiskIoMetrics.Scope.SYSTEM_DISK).count()
                            +" limitation="+ConflictFinding.safe(sample.limitation())+" no_saturation_or_mod_guilt_inferred=true");lastCapability=signature;
                }
                long now=System.nanoTime();for(String line:tracker.step(now,sample))DiagnosticsLog.log(line);
            }catch(Exception|LinkageError e) {
                if(tracker!=null)tracker.reset();
                DiagnosticsLog.log("DISK_IO_PROBE_ERROR error="+ConflictFinding.safe(e.toString())+" retry_next_scan=true no_missing_sample_treated_as_zero=true");
            }
            sleep(scanMs);
        }
        STARTED.set(false);
    }
    private static void sleep(long ms){try{Thread.sleep(ms);}catch(InterruptedException stop){running=false;Thread.currentThread().interrupt();}}
    /** Legacy pure parser: only real process storage byte fields, never cached rchar/wchar. */
    static long[] parseIo(String text) {
        if(text==null||text.isEmpty())return null;long read=-1,write=-1;
        for(String line:text.split("\n")) {
            int colon=line.indexOf(':');if(colon<=0)continue;
            String key=line.substring(0,colon).trim();long value;
            try{value=Long.parseLong(line.substring(colon+1).trim());}catch(NumberFormatException invalid){continue;}
            if(key.equals("read_bytes"))read=value;else if(key.equals("write_bytes"))write=value;
        }
        return read<0||write<0?null:new long[]{read,write};
    }
    static long[] readCounters(){try{return parseIo(Files.readString(Path.of("/proc/self/io")));}catch(Exception unavailable){return null;}}
    /** Compatibility entry for old pure harnesses; high process rate now means activity, not pressure. */
    static final class Tracker {
        private final DiskIoMetrics.Window window;
        Tracker(long windowMs,long threshold){window=new DiskIoMetrics.Window(windowMs,threshold);}
        String step(long now,long read,long write){var lines=window.step(now,new DiskIoMetrics.Sample("minecraft_jvm",DiskIoMetrics.Scope.PROCESS_STORAGE,read,write,-1,-1,-1));return lines.isEmpty()?null:lines.get(0);}
    }
}
