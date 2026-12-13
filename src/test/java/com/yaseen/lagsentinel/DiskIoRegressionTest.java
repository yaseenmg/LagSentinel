package com.yaseen.lagsentinel;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Windows adapters use injected readers; no native Windows execution on the Linux build host. */
public final class DiskIoRegressionTest {
    private static int checks;
    private static void check(String label,boolean ok){checks++;if(!ok)throw new AssertionError(label);System.out.println("PASS "+label);}
    private static final long MIB=1048576L;
    private static DiskIoMetrics.Sample s(DiskIoMetrics.Scope scope,long bytes,long ops,long ms,long queue){return new DiskIoMetrics.Sample("disk0",scope,bytes,bytes,ops,ms,queue);}
    private static void parser(){
        check("Linux storage fields parsed",Arrays.equals(DiskIoProbe.parseIo("read_bytes: 42\nwrite_bytes: 84\nrchar: 999999\nwchar: 999999\n"),new long[]{42,84}));
        check("Linux cached logical fields alone rejected",DiskIoProbe.parseIo("rchar: 99\nwchar: 100\n")==null);
        check("Linux zero legitimate counter accepted",Arrays.equals(DiskIoProbe.parseIo("read_bytes: 0\nwrite_bytes: 0"),new long[]{0,0}));
        check("Linux missing counter not zero-filled",DiskIoProbe.parseIo("read_bytes: 5")==null);
        check("negative counter rejected",DiskIoProbe.parseIo("read_bytes: -1\nwrite_bytes: 2")==null);
        check("overflow counter rejected",DiskIoProbe.parseIo("read_bytes: 999999999999999999999\nwrite_bytes: 2")==null);
        check("Windows selects Windows backend without reading proc",DiskIoBackends.select("Windows 11") instanceof DiskIoBackends.Windows);
        boolean unsupported=false;try{DiskIoBackends.select("unsupported-platform").read();}catch(Exception e){unsupported=e.getMessage().contains("unsupported_os");}
        check("unsupported platform explicit reason",unsupported);
    }
    private static void adapters()throws Exception{
        var physical=s(DiskIoMetrics.Scope.SYSTEM_DISK,100,10,50,1);
        var result=DiskIoBackends.windowsSnapshot(()->new long[]{20,40},()->List.of(physical));
        check("Windows process and disk both available",result.processAvailable()&&result.physicalAvailable()&&result.samples().size()==2);
        check("Windows process counters explicitly logical",result.samples().get(0).scope()==DiskIoMetrics.Scope.PROCESS_LOGICAL);
        check("Windows physical counters system-wide",result.samples().get(1).scope()==DiskIoMetrics.Scope.SYSTEM_DISK);
        check("Windows cached and non-game caveats explicit",result.limitation().contains("cached_or_other_io")&&result.limitation().contains("no_game_attribution"));
        result=DiskIoBackends.windowsSnapshot(()->new long[]{0,0},()->{throw new IOException("access_denied");});
        check("Windows process-only fallback remains available",result.processAvailable()&&!result.physicalAvailable());
        check("physical failure reason preserved",result.limitation().contains("access_denied"));
        result=DiskIoBackends.windowsSnapshot(()->{throw new IOException("GetProcessIoCounters_error_5");},()->List.of(physical));
        check("Windows disk-only fallback remains available",!result.processAvailable()&&result.physicalAvailable());
        check("process API error preserved",result.limitation().contains("GetProcessIoCounters_error_5"));
        result=DiskIoBackends.windowsSnapshot(()->new long[]{1,2},List::of);
        check("empty physical collection explicitly unavailable",!result.physicalAvailable()&&result.limitation().contains("no_disks"));
        boolean allFail=false;try{DiskIoBackends.windowsSnapshot(()->{throw new IOException("process");},()->{throw new IOException("devices");});}catch(IOException e){allFail=e.getMessage().contains("windows_all_io_sources_unavailable");}
        check("both sources unavailable cannot report enabled",allFail);
        boolean invalid=false;try{DiskIoBackends.windowsSnapshot(()->new long[]{-1,2},List::of);}catch(IOException e){invalid=true;}
        check("invalid process counters not fabricated",invalid);
    }
    private static void windows(){
        for(var scope:new DiskIoMetrics.Scope[]{DiskIoMetrics.Scope.PROCESS_STORAGE,DiskIoMetrics.Scope.PROCESS_LOGICAL,DiskIoMetrics.Scope.SYSTEM_DISK}){
            var w=new DiskIoMetrics.Window(10000,25*MIB);
            check(scope+" no premature activity",w.step(1,s(scope,0,0,0,0)).isEmpty());w.step(5_000_000_001L,s(scope,100*MIB,100,100,0));
            var out=w.step(10_000_000_001L,s(scope,200*MIB,200,200,0));
            check(scope+" high byte rate never pressure alone",out.size()==1&&out.get(0).startsWith("DISK_IO_ACTIVITY")&&out.get(0).contains("saturation_confirmed=false"));
            check(scope+" correct physical/logical semantics",out.get(0).contains("actual_disk_bytes="+(scope!=DiskIoMetrics.Scope.PROCESS_LOGICAL)));
            check(scope+" repeated activity episode not spammed",w.step(15_000_000_001L,s(scope,300*MIB,300,300,0)).isEmpty());
        }
        var w=new DiskIoMetrics.Window(10000,25*MIB);w.step(1,s(DiskIoMetrics.Scope.SYSTEM_DISK,0,0,0,2));w.step(5_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,10*MIB,50,5000,3));
        var out=w.step(10_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,20*MIB,100,10000,2));
        check("queue plus service-time evidence emits candidate even below byte threshold",out.size()==1&&out.get(0).startsWith("DISK_IO_PRESSURE"));
        check("candidate never confirms saturation or game blame",out.get(0).contains("DEVICE_PRESSURE_CANDIDATE")&&out.get(0).contains("saturation_confirmed=false")&&out.get(0).contains("system_scope_not_game_attribution=true"));
        check("sampled queue and operation timing detailed",out.get(0).contains("min_sampled_queue=2")&&out.get(0).contains("service_ms_per_operation=100.00"));
        check("candidate episode suppressed on repeated window",w.step(15_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,30*MIB,150,15000,2)).isEmpty());
        w.step(20_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,30*MIB,150,15000,0));w.step(25_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,30*MIB,150,15000,0));w.step(30_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,40*MIB,200,20000,2));w.step(35_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,50*MIB,250,25000,2));
        check("candidate rearmed after quiet interval",w.step(40_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,60*MIB,300,30000,2)).stream().anyMatch(l->l.startsWith("DISK_IO_PRESSURE")));
        w=new DiskIoMetrics.Window(10000,MIB);w.step(1,s(DiskIoMetrics.Scope.SYSTEM_DISK,0,0,0,-1));w.step(5_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,100*MIB,100,5000,-1));
        check("unknown queue does not confirm pressure",w.step(10_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,200*MIB,200,10000,-1)).stream().noneMatch(l->l.startsWith("DISK_IO_PRESSURE")));
        w=new DiskIoMetrics.Window(10000,MIB);w.step(1,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,0,0,0,-1));w.step(6_000_000_001L,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,100*MIB,0,0,-1));
        check("non-divisible cadence window matures",w.step(12_000_000_001L,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,200*MIB,0,0,-1)).stream().anyMatch(l->l.startsWith("DISK_IO_ACTIVITY")));
        check("counter reset starts new baseline",w.step(13_000_000_001L,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,0,0,0,-1)).isEmpty());
        check("clock rollback starts new baseline",w.step(1,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,300*MIB,0,0,-1)).isEmpty());
        check("long sampling gap never averages across missing minute",w.step(120_000_000_001L,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,999*MIB,0,0,-1)).isEmpty());
        w=new DiskIoMetrics.Window(1000,MIB);w.step(1,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,0,0,0,-1));
        check("scan longer than window still reports activity",w.step(5_000_000_001L,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,100*MIB,0,0,-1)).stream().anyMatch(l->l.startsWith("DISK_IO_ACTIVITY")));
        w=new DiskIoMetrics.Window(1000,MIB);w.step(1,s(DiskIoMetrics.Scope.SYSTEM_DISK,0,0,0,2));
        check("two samples insufficient for pressure candidate",w.step(5_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,100*MIB,50,5000,2)).stream().noneMatch(l->l.startsWith("DISK_IO_PRESSURE")));
        check("three slow-cadence queue samples produce candidate",w.step(10_000_000_001L,s(DiskIoMetrics.Scope.SYSTEM_DISK,200*MIB,100,10000,2)).stream().anyMatch(l->l.startsWith("DISK_IO_PRESSURE")));
        var tracker=new DiskIoMetrics.Tracker(10000,MIB);
        tracker.step(1,new DiskIoMetrics.Snapshot(List.of(s(DiskIoMetrics.Scope.SYSTEM_DISK,0,0,0,2)),"fake",false,true,"test"));
        tracker.step(5_000_000_001L,new DiskIoMetrics.Snapshot(List.of(),"fake",true,false,"device_unavailable"));
        check("removed device loses stale baseline",tracker.step(10_000_000_001L,new DiskIoMetrics.Snapshot(List.of(s(DiskIoMetrics.Scope.SYSTEM_DISK,100*MIB,50,10000,2)),"fake",false,true,"test")).isEmpty());
    }
    private static void journal()throws Exception{
        Path root=Files.createTempDirectory("lagsentinel-disk-journal-");
        try {
            SelfSupervisor.register("disk_io_probe","detector",()->true,90);
            com.yaseen.lagsentinel.DiagnosticsLog.start(root,"disk_io_fixture");Path file=DiagnosticsLog.currentFile();
            SelfSupervisor.logSystemsRoster();SelfSupervisor.markUnavailable("disk_io_probe","injected_platform_api_unavailable");SelfSupervisor.logSystemsRoster();SelfSupervisor.markAvailable("disk_io_probe");SelfSupervisor.markActive("disk_io_probe");
            DiagnosticsLog.log("DISK_IO_CAPABILITY state=ENABLED backend=windows_kernel32_and_oshi process_io_available=true physical_disk_io_available=false limitation=fixture_not_live_windows");
            var tracker=new DiskIoMetrics.Window(10000,MIB);tracker.step(1,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,0,0,0,-1));tracker.step(5_000_000_001L,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,100*MIB,0,0,-1));for(String l:tracker.step(10_000_000_001L,s(DiskIoMetrics.Scope.PROCESS_LOGICAL,200*MIB,0,0,-1)))DiagnosticsLog.log(l);
            DiagnosticsLog.shutdown("disk_fixture_complete",3000);String log=Files.readString(file);
            check("startup capability pending not falsely enabled",log.contains("system=disk_io_probe state=PENDING config_enabled=true"));
            check("known unavailable roster no longer says enabled",log.contains("system=disk_io_probe state=UNAVAILABLE config_enabled=true"));
            check("unavailability logged without failure recovery",log.contains("SELF_SYSTEM_AVAILABLE")&&log.contains("capability_transition_not_error_recovery"));
            check("capability flags reach single journal",log.contains("DISK_IO_CAPABILITY state=ENABLED")&&log.contains("physical_disk_io_available=false"));
            check("activity preserved by compact policy",log.contains("DISK_IO_ACTIVITY")&&log.contains("saturation_confirmed=false"));
            check("available transition does not add failure count",log.contains("SYSTEM_FINAL id=disk_io_probe")&&log.contains("failures=0 recovers=0"));
            try(var files=Files.list(root.resolve(DiagnosticsLog.LOG_FOLDER))){check("no extra disk log file",files.filter(Files::isRegularFile).count()==1);}
        }finally{try(var all=Files.walk(root)){for(Path p:all.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
    }
    public static void main(String[] args)throws Exception{parser();adapters();windows();journal();System.out.println("DISK_IO_REGRESSION PASS checks="+checks);}
}
