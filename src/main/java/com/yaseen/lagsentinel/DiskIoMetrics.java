package com.yaseen.lagsentinel;

import java.util.*;

/** Counter semantics and bounded rate windows. No native calls, filesystem or game access. */
final class DiskIoMetrics {
    enum Scope { PROCESS_STORAGE, PROCESS_LOGICAL, SYSTEM_DISK }
    record Sample(String id,Scope scope,long read,long write,long transfers,long transferMs,long queue) {
        Sample {Objects.requireNonNull(id);Objects.requireNonNull(scope);if(read<0||write<0)throw new IllegalArgumentException("negative_io_counter");}
    }
    record Snapshot(List<Sample> samples,String backend,boolean processAvailable,boolean physicalAvailable,String limitation) {
        Snapshot {samples=List.copyOf(samples);}
    }
    static final class Window {
        private final long windowNs,threshold;
        private final Deque<Point> points=new ArrayDeque<>();
        private record Point(long ns,Sample sample) {}
        private boolean activityReported,pressureReported;
        Window(long windowMs,long threshold){windowNs=Math.max(1,windowMs)*1_000_000L;this.threshold=Math.max(1,threshold);}
        List<String> step(long now,Sample s) {
            if(!points.isEmpty()) {
                Point last=points.peekLast();
                if(now<=last.ns || now-last.ns>Math.max(windowNs,60_000_000_000L) || !s.id().equals(last.sample.id())||s.scope()!=last.sample.scope()
                        ||s.read()<last.sample.read()||s.write()<last.sample.write()
                        ||(s.scope()==Scope.SYSTEM_DISK && (s.transfers()<last.sample.transfers()||s.transferMs()<last.sample.transferMs())))reset();
            }
            points.addLast(new Point(now,s));
            // Keep the point at/before the boundary. Dropping it can make a 10s window never mature at 6s cadence.
            while(points.size()>3) {
                Iterator<Point> iterator=points.iterator();iterator.next();Point second=iterator.next();
                if(second.ns<=now-windowNs)points.removeFirst();else break;
            }
            if(points.size()>4096){reset();points.addLast(new Point(now,s));return List.of("DISK_IO_SAMPLE_GAP reason=window_sample_budget baseline_reset=true");}
            Point first=points.peekFirst();long span=now-first.ns;
            if(span<windowNs || points.size()<2)return List.of();
            double seconds=span/1_000_000_000.0;
            double rd=(double)s.read()-first.sample.read(),wd=(double)s.write()-first.sample.write();
            double rate=(rd+wd)/seconds;boolean active=rate>=threshold;
            List<String> lines=new ArrayList<>();
            String context=" backend_scope="+s.scope()+" target="+ConflictFinding.safe(s.id())
                    +String.format(Locale.ROOT," rate_mib_s=%.2f window_s=%.2f read_mib=%.2f write_mib=%.2f",rate/1048576.0,seconds,rd/1048576.0,wd/1048576.0)
                    +" samples="+points.size()+" cause_confirmed=false culprit_mod=unknown";
            if(active && !activityReported)lines.add("DISK_IO_ACTIVITY"+context+" assessment=HIGH_THROUGHPUT_OBSERVED"
                    +" actual_disk_bytes="+(s.scope()!=Scope.PROCESS_LOGICAL)
                    +" saturation_confirmed=false note=rate_alone_does_not_establish_disk_bottleneck");
            activityReported=active;
            boolean queueKnown=s.scope()==Scope.SYSTEM_DISK && points.stream().allMatch(p->p.sample.queue()>=0);
            long minQueue=queueKnown?points.stream().mapToLong(p->p.sample.queue()).min().orElse(-1):-1;
            long transferDelta=s.transferMs()-first.sample.transferMs();
            long opsDelta=s.transfers()-first.sample.transfers();
            // Requires device-scoped accumulated service-time and repeated queue observations, not process byte rate.
            boolean candidate=points.size()>=3 && queueKnown && minQueue>=2 && transferDelta>=seconds*800.0 && opsDelta>0;
            if(candidate && !pressureReported)lines.add("DISK_IO_PRESSURE"+context
                    +String.format(Locale.ROOT," transfer_ms=%d transfer_ms_per_s=%.2f service_ms_per_operation=%.2f",transferDelta,transferDelta/seconds,transferDelta/(double)opsDelta)
                    +" min_sampled_queue="+minQueue+" assessment=DEVICE_PRESSURE_CANDIDATE evidence=service_time_and_repeated_queue_observations"
                    +" saturation_confirmed=false game_disk_mapping=unknown system_scope_not_game_attribution=true"
                    +" note=sampled_queue_not_continuous_service_time_not_request_latency");
            pressureReported=candidate;
            return List.copyOf(lines);
        }
        void reset(){points.clear();activityReported=false;pressureReported=false;}
    }
    static final class Tracker {
        private final Map<String,Window> windows=new HashMap<>();
        private final long windowMs,threshold;
        Tracker(long windowMs,long threshold){this.windowMs=windowMs;this.threshold=threshold;}
        List<String> step(long now,Snapshot snapshot) {
            Set<String> current=new HashSet<>();List<String> out=new ArrayList<>();
            for(Sample sample:snapshot.samples()) {
                String key=sample.scope()+"|"+sample.id();current.add(key);
                out.addAll(windows.computeIfAbsent(key,k->new Window(windowMs,threshold)).step(now,sample));
            }
            windows.keySet().retainAll(current);return List.copyOf(out);
        }
        void reset(){windows.clear();}
    }
}
