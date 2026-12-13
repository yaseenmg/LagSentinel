package com.yaseen.lagsentinel;

import java.util.*;

public final class LogCompactionRegressionTest {
    private static int checks;
    private static void check(String name,boolean pass){checks++;if(!pass)throw new AssertionError(name);System.out.println("PASS "+name);}
    public static void main(String[] args) {
        // 1.0.0 privacy: the LAG_AREA_ENTITY compaction checks were removed with the record
        // itself. What remains is the policy passthrough evidence that must never be folded or lost.
        LogPolicy.configure(true,500,60);LogPolicy.reset();
        String error="UNCAUGHT_EXCEPTION thread=demo exception=java.lang.IllegalStateException message=important";
        check("exception evidence unchanged",LogPolicy.process(error,1001).contains(error));
        String guard="CORE_TAMPER component=fault_stop_request outcome=refused origin_mod=demo";
        check("protection evidence unchanged",LogPolicy.process(guard,1002).contains(guard));
        String longError="UNCAUGHT_EXCEPTION message="+"x".repeat(900);
        LogPolicy.process(longError,1003);
        check("long error full evidence remains in appendix",LogPolicy.details().stream().anyMatch(s->s.contains(longError)));
        String blast="OBSERVED_EXPLOSION side=client radius=3.0 source=fixture:tnt affected_blocks=128 affected_entities=7 cancelled=false";
        check("explosion evidence kept without a position",LogPolicy.process(blast,1004).contains(blast));
        LogPolicy.configure(false,500,60);LogPolicy.reset();
        check("raw mode retains the original explosion line",LogPolicy.process(blast,1000).contains(blast));
        LogPolicy.configure(true,500,60);LogPolicy.reset();
        System.out.println("LOG_COMPACTION_REGRESSION PASS checks="+checks);
    }
}
