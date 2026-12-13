package com.yaseen.lagsentinel;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** One launch, one independent report. Exact records keep a counter in-place, not repeat lines.
 * No sampling, truncation, or global LogPolicy. Privacy redaction still applies before retention.
 * Counter offsets use UTF-8 bytes; a restart truncates only this report, never the main journal. */
final class ConflictReportLog {
    static final String FILE_NAME="conflict_detector.txt";
    /** Audit M13: the dedup map is capped (LRU); beyond it lines are written but no longer deduped. */
    static final int MAX_TRACKED_ENTRIES=65_536;
    private static RandomAccessFile file;
    private static final Map<String,Entry> entries=new java.util.LinkedHashMap<>(1024,0.75f,true);
    private static long evictedEntries;
    private static long reportedEvictions;
    private static boolean failed, started;
    private static final Set<Entry> dirty = new HashSet<>();
    private static java.util.concurrent.ScheduledExecutorService counterWriter;
    private static long appendOffset;
    private static long counterWrites;
    private static final class Entry {
        final long offset; long count=1;
        Entry(long offset) {this.offset=offset;}
    }
    private ConflictReportLog() {}
    static synchronized void start(Path gameDirectory) {
        if(started)return;
        started=true;
        try {
            Path folder=gameDirectory.resolve("LagSentinel");Files.createDirectories(folder);
            file=new RandomAccessFile(folder.resolve(FILE_NAME).toFile(),"rw");file.setLength(0);
            counterWriter=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t=new Thread(r,"LagSentinel-ConflictCounters");t.setDaemon(true);return t;
            });
            counterWriter.scheduleWithFixedDelay(ConflictReportLog::flushCounters,250,250,java.util.concurrent.TimeUnit.MILLISECONDS);
            write("CONFLICT_REPORT_START format=unique_records_with_in_place_counters scope=current_process"
                    +" repetition=exact_same_record_only risk_is_not_confidence=true counter_flush_ms=250 counters_final_on_clean_close=true");

        } catch(IOException | SecurityException e) {fail(e);}
    }
    static synchronized boolean write(String raw) {
        if(file==null || failed)return false;
        String line=PrivacyRedactor.redact(raw.replace("\r","\\r").replace("\n","\\n"));
        Entry prior=entries.get(line);
        try {
            if(prior!=null) {
                prior.count++;
                dirty.add(prior);
                return false;
            }
            byte[] prefix=(Instant.now()+" | X ").getBytes(StandardCharsets.UTF_8);
            byte[] payload=(" | "+line+"\n").getBytes(StandardCharsets.UTF_8);
            byte[] record=new byte[prefix.length+20+payload.length];
            System.arraycopy(prefix,0,record,0,prefix.length);
            System.arraycopy(counter(1),0,record,prefix.length,20);
            System.arraycopy(payload,0,record,prefix.length+20,payload.length);
            long offset=appendOffset+prefix.length;
            long start=SelfCost.begin();
            try {file.seek(appendOffset);file.write(record);appendOffset+=record.length;}
            finally {SelfCost.end(SelfCost.REPORT_IO,start);}
            entries.put(line,new Entry(offset));
            while(entries.size()>MAX_TRACKED_ENTRIES) {
                java.util.Iterator<String> oldest=entries.keySet().iterator();
                if(!oldest.hasNext())break;
                oldest.next();oldest.remove();evictedEntries++;
            }
            return true;
        } catch(IOException e) {fail(e);return false;}
    }
    private static byte[] counter(long n) {
        byte[] out=new byte[20];Arrays.fill(out,(byte)' ');
        byte[] digits=Long.toString(n).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(digits,0,out,0,digits.length);return out;
    }
    static synchronized void flushCounters() {
        if(file==null || failed)return;
        long start=SelfCost.begin();
        try {
            for(Entry e:dirty){file.seek(e.offset);file.write(counter(e.count));counterWrites++;}
            dirty.clear();
            if (evictedEntries > reportedEvictions) {
                long total = evictedEntries;
                reportedEvictions = total;
                String line="CONFLICT_REPORT_LIMIT dedup_entries_capped=true cap="+MAX_TRACKED_ENTRIES
                        +" evicted_total="+total
                        +" note=an_evicted_line_is_appended_again_if_it_repeats_instead_of_getting_an_in_place_counter";
                byte[] prefix=(Instant.now()+" | X ").getBytes(StandardCharsets.UTF_8);
                byte[] payload=(" | "+line+"\n").getBytes(StandardCharsets.UTF_8);
                byte[] record=new byte[prefix.length+20+payload.length];
                System.arraycopy(prefix,0,record,0,prefix.length);
                System.arraycopy(counter(1),0,record,prefix.length,20);
                System.arraycopy(payload,0,record,prefix.length+20,payload.length);
                file.seek(appendOffset);file.write(record);appendOffset+=record.length;
            }
        } catch(IOException e){fail(e);}
        finally {SelfCost.end(SelfCost.REPORT_IO,start);}
    }
    static synchronized long counterWritesForTest(){return counterWrites;}
    static synchronized void close() {
        if(counterWriter!=null){counterWriter.shutdown();counterWriter=null;}
        if(file==null)return;
        flushCounters();
        try {file.getFD().sync();file.close();}catch(IOException e){fail(e);}finally {file=null;}
    }
    private static void fail(Exception e) {
        if(!failed)System.err.println("[LagSentinel] Conflict report unavailable: "+e.getClass().getSimpleName()
                +". Check disk space and permissions; conflict details may be missing.");
        failed=true;
    }
}
