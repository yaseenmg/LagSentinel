package com.yaseen.lagsentinel;
import java.nio.file.*; import java.util.*;
public class LeakTest {
  static int fails=0;
  static void check(String w, boolean c){ if(!c)fails++; System.out.println((c?"PASS ":"FAIL ")+w); }
  static LeakEvidence.ClassStat cs(long i,long b){return new LeakEvidence.ClassStat(i,b);}
  public static void main(String[] a) throws Exception {
    ModAttribution.setKnownMods(List.of("testmod","other","alpha","beta"));
    ModPackageIndex.build(List.of(new ModPackageIndex.ModFile(Paths.get(a[0]),List.of("testmod"))));
    // synthetic: histogram + field agree
    Map<String,LeakEvidence.ClassStat> b=new HashMap<>(), af=new HashMap<>();
    b.put("com.testmod.leak.Leaky",cs(100,4000)); af.put("com.testmod.leak.Leaky",cs(60000,2_400_000));
    b.put("java.util.HashMap$Node",cs(1000,32000)); af.put("java.util.HashMap$Node",cs(90000,2_880_000));
    Map<String,Long> fb=Map.of("testmod|com.testmod.leak.Leaky.CACHE",10L), fa=Map.of("testmod|com.testmod.leak.Leaky.CACHE",59000L);
    String l=LeakEvidence.analyze(b,af,fb,fa,90000,120,"server","detector=x"); System.out.println(l);
    check("both sources agree -> owner named", l.contains("leak_owner=testmod") && l.contains("confidence=corroborated"));
    l=LeakEvidence.analyze(b,af,Map.of(),Map.of(),90000,0,"server","");
    check("histogram only -> owner unknown, suspect named", l.contains("leak_owner=unknown") && l.contains("suspect=testmod") && l.contains("single_source"));
    l=LeakEvidence.analyze(b,b,fb,fa,90000,0,"server","");
    check("field only -> owner unknown", l.contains("leak_owner=unknown") && l.contains("suspect=testmod"));
    l=LeakEvidence.analyze(b,b,fb,fb,90000,0,"server","");
    check("nothing grew -> unknown, no suspect", l.contains("leak_owner=unknown") && l.contains("suspect=none") && l.contains("no_mod_class"));
    Map<String,LeakEvidence.ClassStat> af2=new HashMap<>(af); af2.put("com.other.Other",cs(70000,2_800_000)); Map<String,LeakEvidence.ClassStat> b2=new HashMap<>(b); b2.put("com.other.Other",cs(10,400));
    ModPackageIndex.build(List.of(new ModPackageIndex.ModFile(Paths.get(a[0]),List.of("testmod"))));
    // generic-only growth (byte[]-like) never names a mod
    Map<String,LeakEvidence.ClassStat> g1=Map.of("java.util.HashMap$Node",cs(1000,32000)), g2=Map.of("java.util.HashMap$Node",cs(900000,28_800_000));
    l=LeakEvidence.analyze(g1,g2,Map.of(),Map.of(),90000,0,"server","");
    check("generic growth -> unknown", l.contains("leak_owner=unknown") && l.contains("suspect=none"));
    // disagreement
    Map<String,Long> fb3=Map.of("other|com.other.Other.L",5L), fa3=Map.of("other|com.other.Other.L",50000L);
    l=LeakEvidence.analyze(b,af,fb3,fa3,90000,0,"server","");
    check("sources name different mods -> unknown", l.contains("leak_owner=unknown") && l.contains("different_mods"));
    // histogram parsing
    String h=" num     #instances         #bytes  class name (module)\n-------------------------------------------------------\n   1:        123456       9876543  [B (java.base@17.0.1)\n   2:         5000        160000  com.testmod.leak.Leaky (app)\nTotal 1 2\n";
    Map<String,LeakEvidence.ClassStat> p=LeakEvidence.parseHistogram(h);
    check("parse skips arrays/header/total", p.size()==1 && p.get("com.testmod.leak.Leaky").instances()==5000);
    // real: this JVM histogram + real static scan
    Map<String,LeakEvidence.ClassStat> r1=null;
    try { r1=LeakEvidence.histogram(); check("real histogram has classes ("+r1.size()+")", r1.size()>100); } catch(Throwable t){ System.out.println("histogram unavailable: "+t); fails++; }
    Class<?> c=Class.forName("com.testmod.leak.Leaky"); Object keep=c.getDeclaredConstructor().newInstance();
    @SuppressWarnings("unchecked") List<byte[]> cache=(List<byte[]>)c.getField("CACHE").get(null);
    Class<?> oc=Class.forName("com.other.Other"); Object ok=oc.getDeclaredConstructor().newInstance();
    Map<String,Long> s1=LeakEvidence.scanFields(List.of("com.testmod.leak.Leaky","com.other.Other","java.util.ArrayList"));
    for(int i=0;i<5000;i++) cache.add(new byte[10]);
    Map<String,Long> s2=LeakEvidence.scanFields(List.of("com.testmod.leak.Leaky","com.other.Other","java.util.ArrayList"));
    System.out.println(s1+" -> "+s2);
    check("scan sees only indexed mod's static collection", s1.containsKey("testmod|com.testmod.leak.Leaky.CACHE") && s1.size()==3 && !s1.keySet().stream().anyMatch(k->k.contains("ArrayList")));
    check("scan sees growth", s2.get("testmod|com.testmod.leak.Leaky.CACHE")==5000L);
    Map<String,LeakEvidence.ClassStat> r2=LeakEvidence.histogram();
    for(int i=0;i<200000;i++) cache.add(new byte[16]);
    r2=LeakEvidence.histogram();
    System.out.println(LeakEvidence.analyze(r1,r2,s1,LeakEvidence.scanFields(r2.keySet()),1000,0,"server","real"));
    System.out.println(fails==0?"ALL PASS":"FAILS="+fails);
  }
}
