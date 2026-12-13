package com.yaseen.lagsentinel;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Platform implementations selected lazily on the background scanner. */
final class DiskIoBackends {
    interface Backend {DiskIoMetrics.Snapshot read() throws Exception;}
    interface ProcessReader {long[] read() throws Exception;}
    interface DeviceReader {List<DiskIoMetrics.Sample> read() throws Exception;}
    static Backend select(String os) {
        String name=os.toLowerCase(Locale.ROOT);
        if(name.startsWith("windows"))return new Windows();
        if(name.contains("linux"))return ()->{
            long[] counters=DiskIoProbe.parseIo(Files.readString(Path.of("/proc/self/io")));
            if(counters==null)throw new IOException("linux_proc_io_missing_or_invalid_counters");
            return new DiskIoMetrics.Snapshot(List.of(new DiskIoMetrics.Sample("minecraft_jvm",DiskIoMetrics.Scope.PROCESS_STORAGE,
                    counters[0],counters[1],-1,-1,-1)),"linux_proc_self_io",true,false,
                    "process_storage_only_no_device_queue_or_latency_saturation_not_proven");
        };
        return ()->{throw new IOException("unsupported_os_"+ConflictFinding.safe(os));};
    }
    /** Factored Windows fallback semantics are testable without loading a native Windows library. */
    static DiskIoMetrics.Snapshot windowsSnapshot(ProcessReader process,DeviceReader disks) throws Exception {
        List<DiskIoMetrics.Sample> samples=new ArrayList<>();boolean p=false,d=false;List<String> limitations=new ArrayList<>();
        try {
            long[] c=process.read();if(c==null||c.length<2||c[0]<0||c[1]<0)throw new IOException("process_counters_invalid");
            samples.add(new DiskIoMetrics.Sample("minecraft_jvm",DiskIoMetrics.Scope.PROCESS_LOGICAL,c[0],c[1],-1,-1,-1));p=true;
        }catch(Exception|LinkageError e){limitations.add("process_io_unavailable:"+e.getClass().getSimpleName()+":"+Objects.toString(e.getMessage(),"unknown"));}
        try {
            List<DiskIoMetrics.Sample> devices=disks.read();
            for(var s:devices)if(s.scope()==DiskIoMetrics.Scope.SYSTEM_DISK){samples.add(s);d=true;}
            if(!d)limitations.add("physical_disk_counters_unavailable_or_no_disks");
        }catch(Exception|LinkageError e){limitations.add("physical_disk_io_unavailable:"+e.getClass().getSimpleName()+":"+Objects.toString(e.getMessage(),"unknown"));}
        if(!p&&!d)throw new IOException("windows_all_io_sources_unavailable:"+String.join(";",limitations));
        limitations.add("process_counters_include_cached_or_other_io_device_counters_system_wide_no_game_attribution");
        return new DiskIoMetrics.Snapshot(samples,"windows_kernel32_and_oshi",p,d,String.join(";",limitations));
    }
    static final class Windows implements Backend {
        private List<oshi.hardware.HWDiskStore> disks;
        private long nextRefresh;
        private final List<String> failedDevices=new ArrayList<>();
        private final Map<String,Long> timestamps=new HashMap<>();
        private List<DiskIoMetrics.Sample> devices() {
            if(disks==null||System.nanoTime()>=nextRefresh) {
                disks=new oshi.SystemInfo().getHardware().getDiskStores();nextRefresh=System.nanoTime()+60_000_000_000L;
            }
            List<DiskIoMetrics.Sample> out=new ArrayList<>();failedDevices.clear();
            for(var disk:disks) {
                if(!disk.updateAttributes()) {failedDevices.add(disk.getName());continue;}
                long stamp=disk.getTimeStamp();
                if(stamp<=0 || stamp<=timestamps.getOrDefault(disk.getName(),-1L) || disk.getReadBytes()<0 || disk.getWriteBytes()<0){failedDevices.add(disk.getName());continue;}
                timestamps.put(disk.getName(),stamp);
                out.add(new DiskIoMetrics.Sample(disk.getName(),DiskIoMetrics.Scope.SYSTEM_DISK,disk.getReadBytes(),disk.getWriteBytes(),
                        disk.getReads()+disk.getWrites(),disk.getTransferTime(),disk.getCurrentQueueLength()));
            }
            return out;
        }
        private long[] process() throws IOException {
            var kernel=com.sun.jna.platform.win32.Kernel32.INSTANCE;
            var counters=new com.sun.jna.platform.win32.WinNT.IO_COUNTERS();
            if(!kernel.GetProcessIoCounters(kernel.GetCurrentProcess(),counters))throw new IOException("GetProcessIoCounters_win32_error_"+kernel.GetLastError());
            return new long[]{counters.ReadTransferCount,counters.WriteTransferCount};
        }
        public DiskIoMetrics.Snapshot read() throws Exception {
            var snap=windowsSnapshot(this::process,this::devices);
            return new DiskIoMetrics.Snapshot(snap.samples(),snap.backend(),snap.processAvailable(),snap.physicalAvailable(),snap.limitation()
                    +";unreadable_devices="+ConflictFinding.safe(String.join(",",failedDevices))
                    +";disk_membership_refresh_s=60_no_volume_to_game_world_mapping");
        }
    }
}
