package com.yaseen.lagsentinel;

import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

/** 1.0.0 privacy regression: the near-player feature is gone and nothing about the player
 * (identity, position, world, inventory, nearby entity roster) may reach the log. Replaces the old
 * LagEntityRadiusRegressionTest, which tested the removed +/-10 block cube.
 */
public final class PlayerPrivacyRegressionTest {
    private static int checks;
    private static void check(String label,boolean pass){checks++;if(!pass)throw new AssertionError(label);System.out.println("PASS "+label);}
    private static boolean hasMethod(Class<?> cls,String name){
        for(Method m:cls.getDeclaredMethods()) if(m.getName().equals(name)) return true;
        return false;
    }
    private static boolean hasNested(Class<?> cls,String name){
        for(Class<?> c:cls.getDeclaredClasses()) if(c.getSimpleName().equals(name)) return true;
        return false;
    }
    public static void main(String[] args) throws Exception {
        Class<?> monitor=AreaEntityMonitor.class;
        // the near-player machinery is deleted, not dormant
        check("withinLagBox removed",!hasMethod(monitor,"withinLagBox"));
        check("incident emit removed",!hasMethod(monitor,"emit"));
        check("no cached Facts rows",!hasNested(monitor,"Facts"));
        check("no cached Row list",!hasNested(monitor,"Row"));
        check("no retained Frame",!hasNested(monitor,"Frame"));
        for(Field f:java.util.Arrays.stream(monitor.getDeclaredClasses()).filter(c->c.getSimpleName().equals("Observer")).findFirst().orElseThrow().getDeclaredFields()) {
            if(f.isSynthetic()) continue;
            check("observer field is not player identity: "+f.getName(),
                    !f.getName().equals("uuid")&&!f.getName().equals("x")&&!f.getName().equals("y")&&!f.getName().equals("z"));
        }
        Path dir=Files.createTempDirectory("lagsentinel-privacy-");
        try {
            DiagnosticsLog.start(dir,"privacy_regression");
            Path file=DiagnosticsLog.currentFile();
            long now=System.nanoTime();
            AreaEntityMonitor.Observer observer=new AreaEntityMonitor.Observer("demo:world",0,0,20);
            AreaEntityMonitor.begin("client",List.of(observer),now);
            AreaEntityMonitor.explosionSound("demo:world",123.5,64.0,-77.25,"minecraft:entity.generic.explode");
            AreaEntityMonitor.explosion("client","demo:world",123.5,64.0,-77.25,3.0f,"fixture:tnt",128,7,false);
            AreaEntityMonitor.explosion("server","demo:world",123.5,64.0,-77.25,Float.NaN,"fixture:tnt",128,7,false);
            AreaEntityMonitor.end("client");
            DiagnosticsLog.shutdown("privacy_complete",3000);
            String text=Files.readString(file);
            check("sound evidence kept",text.contains("OBSERVED_EXPLOSION_SOUND")&&text.contains("sound_id=minecraft:entity.generic.explode"));
            check("client blast evidence kept",text.contains("OBSERVED_EXPLOSION side=client")&&text.contains("source=fixture:tnt"));
            check("no observer identity in the log",!text.contains("observer_uuid="));
            check("no blast position in the log",!text.contains("pos=123.5"));
            check("no distance to the player in the log",!text.contains("distance_to_player="));
            check("no dimension on blast records",!text.contains("dimension=demo:world"));
            check("no player position field anywhere",!text.contains("player_pos="));
            check("no near-player census",!text.contains("near_count=")&&!text.contains("near_rows="));
            check("no LAG_AREA rows at all",text.lines().noneMatch(l -> l.contains(" | LAG_AREA_")));
            check("server blast is folded, not written",text.lines().noneMatch(l->l.contains("OBSERVED_EXPLOSION side=server")));
        } finally {
            AreaEntityMonitor.reset("client");
            DiagnosticsLog.shutdown("cleanup",3000);
            try(var paths=Files.walk(dir)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
        String redacted=PrivacyRedactor.redact("TEST player=Yaseen username=Yaseen uuid=123e4567-e89b-12d3-a456-426614174000 pos=123.5,64,-77.25 dimension=demo:world keep=true");
        check("central redactor removes identity, UUID, position and dimension",!redacted.contains("Yaseen")
                &&!redacted.contains("123e4567-e89b-12d3-a456-426614174000")&&!redacted.contains("123.5")
                &&!redacted.contains("demo:world")&&redacted.contains("keep=true"));
        check("central redactor removes an unlabelled UUID",!PrivacyRedactor.redact("uuid_in_message 123e4567-e89b-12d3-a456-426614174000").contains("123e4567-e89b-12d3-a456-426614174000"));
        // audit M5: free text (exception messages, mirrored loader errors) carries paths, not key=value fields
        String freeText=PrivacyRedactor.redact("UNCAUGHT_EXCEPTION message=java.io.FileNotFoundException: C:\\Users\\Alice\\AppData\\mods\\broken.jar and /home/bob/.minecraft/config");
        check("home directory user names are removed from free text",!freeText.contains("Alice")&&!freeText.contains("bob"));
        PrivacyRedactor.setKnownNames(List.of("Notch"));
        check("known server player name is removed from free text",
                !PrivacyRedactor.redact("player joined: Notch was here").contains("Notch"));
        PrivacyRedactor.setKnownNames(List.of());
        // audit L15: no over-redaction of ordinary fields
        String itemUse=PrivacyRedactor.redact("ITEM_USE_START user=type=minecraft:cow mod_id_guess=minecraft keep=true");
        check("non-private user= field keeps the following description",
                itemUse.contains("type=minecraft:cow")&&itemUse.contains("keep=true"));
        check("single-letter x= is not a coordinate field",PrivacyRedactor.redact("shader x=12 y=34 z=56").contains("x=12"));
        Path heldDir=Files.createTempDirectory("lagsentinel-privacy-held-");
        try {
            String privateHeld="PRIVACY_HELD player=Yaseen uuid=123e4567-e89b-12d3-a456-426614174000 pos=123.5,64,-77.25 dimension=demo:world";
            DiagnosticsLog.logOrHold(privateHeld);
            check("held private record is retained only in redacted form",DiagnosticsLog.heldRecords()>0);
            DiagnosticsLog.start(heldDir,"privacy_held_regression");
            Path heldFile=DiagnosticsLog.currentFile();
            DiagnosticsLog.shutdown("privacy_held_complete",3000);
            String heldText=Files.readString(heldFile);
            check("replayed held record contains no private values",!heldText.contains("Yaseen")
                    &&!heldText.contains("123e4567-e89b-12d3-a456-426614174000")
                    &&!heldText.contains("123.5")&&!heldText.contains("demo:world"));
        } finally {
            DiagnosticsLog.shutdown("privacy_held_cleanup",3000);
            try(var paths=Files.walk(heldDir)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
        // defense-in-depth: if a removed LAG_AREA record is ever emitted again, the log policy
        // contains it (counted, discarded) instead of publishing it (1.0.0 containment fix).
        LogPolicy.configure(true,500,60);
        LogPolicy.reset();
        String lagLine="LAG_AREA_ENTITY type=minecraft:cow rel_pos_to_player=3,0,4 distance_to_player=5";
        boolean emitted=false;
        for(String s:LogPolicy.process(lagLine,999)) if(s.contains("LAG_AREA_")) emitted=true;
        check("removed LAG_AREA record is contained by the policy",!emitted);
        // the suppression COUNTER may name the label ([POLICY_STATS]); the record CONTENT must not appear
        check("contained record content never reaches the detail appendix",
                LogPolicy.details().stream().noneMatch(s->s.contains("rel_pos_to_player")||s.contains("type=minecraft:cow")));
        LogPolicy.reset();
        System.out.println("PLAYER_PRIVACY_REGRESSION PASS checks="+checks);
    }
}
