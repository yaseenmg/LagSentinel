package com.yaseen.lagsentinel;
public class GT {
    static int fails = 0;
    static void check(String name, Object got, Object want) { boolean ok = String.valueOf(got).equals(String.valueOf(want)); if (!ok) fails++; System.out.println((ok ? "ok   " : "FAIL ") + name + " -> " + got); }
    static String rule(EntityGlitchDetector.Glitch g) { return g == null ? "none" : g.rule(); }
    public static void main(String[] a) {
        long s = 1_000_000_000L; long t = 100 * s;
        EntityGlitchDetector.beginScan("server", 1);
        check("normal first", rule(EntityGlitchDetector.observe("server","u1","minecraft:cow",10,64,10,0.01,0,0,true,10,10,true,100,t)), "none");
        check("nan", rule(EntityGlitchDetector.observe("server","u2","x:y",Double.NaN,64,10,0,0,0,false,Double.NaN,Double.NaN,true,5,t)), "nan_position");
        check("duplicate", rule(EntityGlitchDetector.observe("server","u1","minecraft:cow",10,64,10,0,0,0,true,10,10,true,100,t)), "duplicate_uuid");
        check("fast", rule(EntityGlitchDetector.observe("server","u3","x:y",0,0,0,6,0,0,false,Double.NaN,Double.NaN,true,5,t)), "velocity_impossible");
        check("health high", rule(EntityGlitchDetector.observe("server","u4","x:y",0,0,0,0,0,0,true,99,20,true,5,t)), "health_impossible");
        check("health negative", rule(EntityGlitchDetector.observe("server","u5","x:y",0,0,0,0,0,0,true,-3,20,true,5,t)), "health_impossible");
        EntityGlitchDetector.endScan("server");
        EntityGlitchDetector.beginScan("server", 1);
        check("normal move", rule(EntityGlitchDetector.observe("server","u1","minecraft:cow",10.5,64,10,0.01,0,0,true,10,10,true,120,t+s)), "none");
        EntityGlitchDetector.endScan("server"); EntityGlitchDetector.beginScan("server", 1);
        check("jump 300 blocks in 20 ticks is fine", rule(EntityGlitchDetector.observe("server","u1","minecraft:cow",310,64,10,0.01,0,0,true,10,10,true,140,t+2*s)), "none");
        EntityGlitchDetector.endScan("server"); EntityGlitchDetector.beginScan("server", 1);
        check("jump 300 blocks in 2 ticks", rule(EntityGlitchDetector.observe("server","u1","minecraft:cow",610,64,10,0.01,0,0,true,10,10,true,142,t+3*s)), "position_jump");
        check("player teleport ignored", rule(EntityGlitchDetector.observe("server","p1","minecraft:player",0,64,0,0,0,0,true,20,20,true,10,t+3*s)), "none");
        EntityGlitchDetector.endScan("server");
        for (int i=1;i<=5;i++) { EntityGlitchDetector.beginScan("server", 1);
            String r = rule(EntityGlitchDetector.observe("server","p1","minecraft:player",i*5,64,0,0,0,0,true,20,20,true,10,t+(3+i)*s));
            EntityGlitchDetector.observe("server","fz","x:y",i*0.5,64,0,0,0,0,false,Double.NaN,Double.NaN,true,50,t+(3+i)*s);
            EntityGlitchDetector.endScan("server"); if (i==3) check("frozen after 3 scans", r, "tick_frozen"); }
        // rate limit: frozen entity keeps reporting once per 60 s
        EntityGlitchDetector.beginScan("server", 1);
        check("rate limited", rule(EntityGlitchDetector.observe("server","p1","minecraft:player",40,64,0,0,0,0,true,20,20,true,10,t+10*s)), "none");
        EntityGlitchDetector.endScan("server");
        // left the world: track forgotten
        EntityGlitchDetector.beginScan("server", 1); EntityGlitchDetector.endScan("server");
        EntityGlitchDetector.beginScan("server", 1);
        check("after leaving, fresh", rule(EntityGlitchDetector.observe("server","u1","minecraft:cow",9999,64,10,0,0,0,true,10,10,true,5,t+20*s)), "none");
        System.out.println(fails == 0 ? "ALL OK" : fails + " FAILED");
    }
}
