package com.yaseen.lagsentinel;
import java.util.*;
/** Standalone regression fixtures. No Minecraft runtime. */
public final class EntityLifecycleMonitorRegressionTest {
    private static int checks;
    private static long now=100_000_000_000L;
    private static final String SIDE="server",DIM="world",TYPE="anything:temporary_effect";
    private static final List<String> live=new ArrayList<>();
    private static void check(String label,boolean ok){checks++;if(!ok)throw new AssertionError(label);System.out.println("PASS "+label);}
    private static void reset(){EntityLifecycleMonitor.reset();live.clear();now+=100_000_000_000L;}
    private static void train(String side,String dim,String type,String reason,int... ages){
        for(int i=0;i<ages.length;i++){
            String id="dead"+i;EntityLifecycleMonitor.joined(side,dim,type,id,0,now);
            EntityLifecycleMonitor.observed(side,dim,type,id,ages[i],now);
            EntityLifecycleMonitor.removed(side,dim,id,ages[i],reason,now);
        }
    }
    private static int[] ages(int n,int age){int[] a=new int[n];Arrays.fill(a,age);return a;}
    private static void spawn(String side,String dim,String type,int n){live.clear();for(int i=0;i<n;i++){
        String id="live"+i;live.add(id);EntityLifecycleMonitor.joined(side,dim,type,id,0,now);}}
    private static List<EntityLifecycleMonitor.Anomaly> census(String side,String dim,String type,int age){
        now+=1_000_000_000L;EntityLifecycleMonitor.beginScan(side);
        for(String id:live)EntityLifecycleMonitor.observed(side,dim,type,id,age,now);
        return EntityLifecycleMonitor.scanEnd(side,now);
    }
    private static List<EntityLifecycleMonitor.Anomaly> three(String side,String dim,String type,int age){
        census(side,dim,type,age);census(side,dim,type,age);return census(side,dim,type,age);}
    public static void main(String[] args){
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        check("fresh discarded events train baseline",EntityLifecycleMonitor.completedSamples(SIDE,DIM,TYPE)==8);
        check("first overdue observation is not sufficient",census(SIDE,DIM,TYPE,500).isEmpty());
        check("second observation is not sufficient",census(SIDE,DIM,TYPE,500).isEmpty());
        var result=census(SIDE,DIM,TYPE,500);
        check("same overdue cohort sustained for three scans becomes candidate",result.size()==1&&result.get(0).overdue()==12);
        check("raw percentile and threshold are distinct",result.get(0).p90Ticks()==20&&result.get(0).expectedTicks()==90);
        check("actual type and dimension preserved",result.get(0).type().equals(TYPE)&&result.get(0).dimension().equals(DIM));
        check("cooldown suppresses repeat",census(SIDE,DIM,TYPE,500).isEmpty());
        check("percentile is calculated once per changed cohort",EntityLifecycleMonitor.coverage(SIDE).percentileComputations()==1);
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        check("normal temporary population never triggers",three(SIDE,DIM,TYPE,30).isEmpty());
        reset();spawn(SIDE,DIM,TYPE,12);check("unknown lifetime never declared a leak",three(SIDE,DIM,TYPE,1000).isEmpty());
        reset();train(SIDE,DIM,"minecraft:cow","KILLED",ages(8,20));spawn(SIDE,DIM,"minecraft:cow",12);
        check("early kills never train expiry",EntityLifecycleMonitor.completedSamples("minecraft:cow")==0);
        check("healthy cows are not flagged from kill ages",three(SIDE,DIM,"minecraft:cow",1000).isEmpty());
        check("kills retained as excluded coverage evidence",EntityLifecycleMonitor.coverage(SIDE).killed()==8);
        for(String reason:List.of("UNLOADED_TO_CHUNK","UNLOADED_WITH_PLAYER","CHANGED_DIMENSION","UNKNOWN")){
            reset();train(SIDE,DIM,TYPE,reason,ages(8,20));check(reason+" never trains lifetime",EntityLifecycleMonitor.completedSamples(TYPE)==0);
        }
        reset();train("client",DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        check("client baseline cannot contaminate server",three(SIDE,DIM,TYPE,1000).isEmpty());
        reset();train(SIDE,"other_dimension",TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        check("different dimensions have isolated baselines",three(SIDE,DIM,TYPE,1000).isEmpty());
        reset();train(SIDE,DIM,"other:effect","DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        check("types and mods have isolated baselines",three(SIDE,DIM,TYPE,1000).isEmpty());
        reset();for(int i=0;i<8;i++){
            EntityLifecycleMonitor.observed(SIDE,DIM,TYPE,"reload"+i,20,now);
            EntityLifecycleMonitor.removed(SIDE,DIM,"reload"+i,20,"DISCARDED",now);
        }
        check("scan-only or reloaded entities do not train full lifetimes",EntityLifecycleMonitor.completedSamples(TYPE)==0);
        reset();for(int i=0;i<8;i++){
            EntityLifecycleMonitor.joined(SIDE,DIM,TYPE,"reload"+i,10,now);
            EntityLifecycleMonitor.observed(SIDE,DIM,TYPE,"reload"+i,20,now);
            EntityLifecycleMonitor.removed(SIDE,DIM,"reload"+i,20,"DISCARDED",now);
        }
        check("join with existing age cannot train expiry",EntityLifecycleMonitor.completedSamples(TYPE)==0);
        reset();train(SIDE,DIM,TYPE,"DISCARDED",10,10,10,10,1000,1000,1000,1000);spawn(SIDE,DIM,TYPE,12);
        check("variable removal ages do not define temporary expiry",three(SIDE,DIM,TYPE,5000).isEmpty());
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,13000));
        check("long lived populations do not train short expiry",EntityLifecycleMonitor.completedSamples(TYPE)==0);
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        census(SIDE,DIM,TYPE,500);live.clear();EntityLifecycleMonitor.beginScan(SIDE);EntityLifecycleMonitor.scanEnd(SIDE,now);
        check("missing census censors without learning deaths",EntityLifecycleMonitor.activeCount(SIDE,TYPE)==0&&EntityLifecycleMonitor.completedSamples(TYPE)==8);
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        census(SIDE,DIM,TYPE,30);now+=300_000_000_000L;
        check("pause or stall does not increase entity age",three(SIDE,DIM,TYPE,30).isEmpty());
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        census(SIDE,DIM,TYPE,500);check("age reset discards old overdue state",three(SIDE,DIM,TYPE,5).isEmpty());
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        census(SIDE,DIM,TYPE,500);census(SIDE,DIM,TYPE,500);
        live.clear();for(int i=0;i<12;i++){String id="replacement"+i;live.add(id);EntityLifecycleMonitor.joined(SIDE,DIM,TYPE,id,0,now);}
        check("same count with different entities restarts persistence",census(SIDE,DIM,TYPE,500).isEmpty());
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        check("only scan-known old survivors are not marked overdue",three(SIDE,DIM,TYPE,30).isEmpty());
        reset();for(int i=0;i<EntityLifecycleMonitor.MAX_ACTIVE_PER_SIDE+1;i++)EntityLifecycleMonitor.joined(SIDE,DIM,TYPE,"cap"+i,0,now);
        check("hard cap bounds tracks",EntityLifecycleMonitor.activeCount(SIDE,TYPE)==EntityLifecycleMonitor.MAX_ACTIVE_PER_SIDE);
        check("cap loss is explicitly counted",EntityLifecycleMonitor.coverage(SIDE).rejected()==1);
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));live.clear();
        for(int i=0;i<12;i++){String id="oldscan"+i;live.add(id);EntityLifecycleMonitor.observed(SIDE,DIM,TYPE,id,1000,now);}
        check("scan-only old population cannot become expiry candidate",three(SIDE,DIM,TYPE,1000).isEmpty());
        reset();train(SIDE,DIM,TYPE,"DISCARDED",ages(8,20));spawn(SIDE,DIM,TYPE,12);
        census(SIDE,DIM,TYPE,500);census(SIDE,DIM,TYPE,500);
        EntityLifecycleMonitor.joined(SIDE,DIM,TYPE,live.get(0),0,now);
        check("duplicate join does not reset known lifecycle",census(SIDE,DIM,TYPE,500).size()==1);
        reset();for(int i=0;i<8;i++){
            EntityLifecycleMonitor.joined(SIDE,DIM,TYPE,"unobserved"+i,0,now);
            EntityLifecycleMonitor.removed(SIDE,DIM,"unobserved"+i,20,"DISCARDED",now);
        }
        check("join and discard without census does not train hybrid baseline",EntityLifecycleMonitor.completedSamples(TYPE)==0);
        reset();check("reset clears all contexts and counters",EntityLifecycleMonitor.completedSamples(TYPE)==0&&EntityLifecycleMonitor.coverage(SIDE).rejected()==0);
        System.out.println("ALL "+checks+" ENTITY LIFECYCLE CHECKS PASSED");
    }
}
