package com.yaseen.lagsentinel;

import java.util.*;

/** Hybrid join/leave events + full-census observations. No names, class heuristics or Entity references.
 * Repeated short DISCARDED lifetimes are evidence of a removal pattern, never proof of natural expiry.
 * Kills, unloads, unknown reasons and scan-only/reloaded entities do not train expiry expectations.
 */
final class EntityLifecycleMonitor {
    static final int MIN_COMPLETED_LIFETIMES = 8;
    static final int MIN_ACTIVE_FOR_ALERT = 10;
    static final int MAX_ACTIVE_PER_SIDE = 20_000;
    static final int MAX_TYPES = 4_096;
    static final int LIFETIME_SAMPLE_CAP = 64;
    static final long REPORT_COOLDOWN_NS = 60_000_000_000L;
    static final int REQUIRED_SCANS = 3;
    static final long MAX_SHORT_LIFETIME_TICKS = 12_000;
    record Key(String side, String dimension, String type) {}
    record Id(String dimension, Object uuid) {}
    record Anomaly(String side, String dimension, String type, int active, int overdue,
                   long expectedTicks, long oldestTicks, int completedSamples, boolean severe,
                   long p90Ticks, int sustainedScans) {}
    record Coverage(int active, long rejected, long censored, long killed, long unobservedRemovals,
                    int learnedContexts, long percentileComputations) {}
    private static final class Track {
        final Key key;
        final boolean freshJoin;
        int age, observations;
        long epoch;
        Track(Key key, int age, boolean freshJoin, long epoch) {
            this.key=key; this.age=Math.max(0,age); this.freshJoin=freshJoin; this.epoch=epoch;
        }
    }
    private static final class Cohort {
        final long[] samples=new long[LIFETIME_SAMPLE_CAP];
        int size,cursor,sustained; long p90,p10,lastReport,lastEpoch;
        boolean dirty=true,reported;
        final Set<Id> previousOverdue=new HashSet<>();
        void add(long age) {samples[cursor]=age;cursor=(cursor+1)%samples.length;
            size=Math.min(size+1,samples.length);dirty=true;}
    }
    private static final Map<String,Map<Id,Track>> ACTIVE=new HashMap<>();
    private static final Map<Key,Cohort> COHORTS=new LinkedHashMap<>();
    private static final Map<String,Long> EPOCHS=new HashMap<>();
    private static long session=Long.MIN_VALUE,rejected,censored,killed,unobservedRemovals,percentileComputations;
    private EntityLifecycleMonitor() {}
    static synchronized void reset() {
        ACTIVE.clear();COHORTS.clear();EPOCHS.clear();rejected=censored=killed=unobservedRemovals=percentileComputations=0;
        session=DiagnosticsLog.sessionId();
    }
    private static void ensureSession(){if(session!=DiagnosticsLog.sessionId())reset();}
    static synchronized void beginScan(String side){ensureSession();EPOCHS.merge(side,1L,Long::sum);}
    static void joined(String side,String type,Object uuid,int age,long now){joined(side,"unknown",type,uuid,age,now);}
    static synchronized void joined(String side,String dimension,String type,Object uuid,int age,long now){
        ensureSession();if(uuid==null||type==null)return;
        Map<Id,Track> tracks=ACTIVE.computeIfAbsent(side,k->new HashMap<>());Id id=new Id(dimension,uuid);
        if(!tracks.containsKey(id)&&tracks.size()>=MAX_ACTIVE_PER_SIDE){rejected++;return;}
        // Duplicate join must not reset a known entity's lifecycle. A genuine leave removes the old track.
        tracks.putIfAbsent(id,new Track(new Key(side,dimension,type),age,age==0,EPOCHS.getOrDefault(side,0L)));
    }
    static void observed(String side,String type,Object uuid,int age,long now){observed(side,"unknown",type,uuid,age,now);}
    static synchronized void observed(String side,String dimension,String type,Object uuid,int age,long now){
        ensureSession();if(uuid==null||type==null)return;
        Map<Id,Track> tracks=ACTIVE.computeIfAbsent(side,k->new HashMap<>());Id id=new Id(dimension,uuid);
        Track t=tracks.get(id);
        if(t==null){if(tracks.size()>=MAX_ACTIVE_PER_SIDE){rejected++;return;}
            t=new Track(new Key(side,dimension,type),age,false,0);tracks.put(id,t);}
        if(age<t.age||!t.key.type().equals(type)){
            censored++;t=new Track(new Key(side,dimension,type),age,false,0);tracks.put(id,t);
        }
        t.age=Math.max(0,age);t.observations++;t.epoch=EPOCHS.getOrDefault(side,0L);
    }
    static void removed(String side,Object uuid,int age,String reason,long now){removed(side,"unknown",uuid,age,reason,now);}
    static synchronized void removed(String side,String dimension,Object uuid,int age,String reason,long now){
        ensureSession();Map<Id,Track> tracks=ACTIVE.get(side);if(tracks==null||uuid==null)return;
        Track t=tracks.remove(new Id(dimension,uuid));if(t==null){unobservedRemovals++;return;}
        if("KILLED".equals(reason)){killed++;return;}
        // A terminal discard can be scripted cleanup, not expiry. The output explicitly preserves this uncertainty.
        if(!"DISCARDED".equals(reason)||!t.freshJoin||t.observations==0||age<t.age||age<=0||age>MAX_SHORT_LIFETIME_TICKS){censored++;return;}
        Cohort c=COHORTS.get(t.key);
        if(c==null){if(COHORTS.size()>=MAX_TYPES){rejected++;return;}c=new Cohort();COHORTS.put(t.key,c);}
        c.add(age);
    }
    private static void percentiles(Cohort c){
        if(!c.dirty)return;long[] copy=Arrays.copyOf(c.samples,c.size);Arrays.sort(copy);
        c.p90=copy[Math.min(c.size-1,(int)Math.ceil(c.size*.9)-1)];
        c.p10=copy[Math.max(0,(int)Math.ceil(c.size*.1)-1)];c.dirty=false;percentileComputations++;
    }
    private static final class Count {int active,oldest;final Set<Id> overdue=new HashSet<>();}
    /** Call only after a complete census. Missing observations are censored, never trained as deaths. */
    static synchronized List<Anomaly> scanEnd(String side,long now){
        ensureSession();Map<Id,Track> tracks=ACTIVE.get(side);if(tracks==null)return List.of();
        long epoch=EPOCHS.getOrDefault(side,0L);
        Iterator<Track> it=tracks.values().iterator();while(it.hasNext()){
            if(it.next().epoch!=epoch){it.remove();censored++;}
        }
        Map<Key,Count> counts=new HashMap<>();
        for(var e:tracks.entrySet()){
            Track t=e.getValue();Cohort c=COHORTS.get(t.key);
            if(c==null||c.size<MIN_COMPLETED_LIFETIMES)continue;
            percentiles(c);
            // Highly variable removal ages cannot support an automatic short-lifetime expectation.
            if(c.p10<=0||c.p90>c.p10*3)continue;
            Count n=counts.computeIfAbsent(t.key,k->new Count());n.active++;n.oldest=Math.max(n.oldest,t.age);
            if(t.freshJoin&&t.age>c.p90*5/2+40)n.overdue.add(e.getKey());
        }
        List<Anomaly> result=new ArrayList<>();
        for(var entry:COHORTS.entrySet()){
            Key key=entry.getKey();if(!key.side().equals(side))continue;Cohort c=entry.getValue();Count n=counts.get(key);
            boolean supported=n!=null&&n.active>=MIN_ACTIVE_FOR_ALERT&&n.overdue.size()>=3&&n.overdue.size()*4>=n.active;
            if(!supported){c.sustained=0;c.previousOverdue.clear();c.lastEpoch=epoch;continue;}
            int survivors=0;for(Id id:n.overdue)if(c.previousOverdue.contains(id))survivors++;
            if(c.lastEpoch!=epoch){c.sustained=(c.lastEpoch==epoch-1&&survivors>=3)?c.sustained+1:1;c.lastEpoch=epoch;}
            c.previousOverdue.clear();c.previousOverdue.addAll(n.overdue);
            if(c.sustained<REQUIRED_SCANS||(c.reported&&now-c.lastReport<REPORT_COOLDOWN_NS))continue;
            c.reported=true;c.lastReport=now;
            result.add(new Anomaly(side,key.dimension(),key.type(),n.active,n.overdue.size(),c.p90*5/2+40,
                n.oldest,c.size,n.overdue.size()>=25&&n.active>=50,c.p90,c.sustained));
        }
        return result;
    }
    static synchronized Coverage coverage(String side){ensureSession();return new Coverage(ACTIVE.getOrDefault(side,Map.of()).size(),
        rejected,censored,killed,unobservedRemovals,COHORTS.size(),percentileComputations);}
    static synchronized int activeCount(String side,String type){ensureSession();int n=0;
        for(Track t:ACTIVE.getOrDefault(side,Map.of()).values())if(t.key.type().equals(type))n++;return n;}
    static synchronized int completedSamples(String type){ensureSession();int n=0;
        for(var e:COHORTS.entrySet())if(e.getKey().type().equals(type))n+=e.getValue().size;return n;}
    static synchronized int completedSamples(String side,String dimension,String type){ensureSession();
        Cohort c=COHORTS.get(new Key(side,dimension,type));return c==null?0:c.size;}
}
