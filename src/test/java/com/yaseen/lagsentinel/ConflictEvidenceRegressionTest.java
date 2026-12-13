package com.yaseen.lagsentinel;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import org.objectweb.asm.*;
import org.apache.logging.log4j.Level;

public final class ConflictEvidenceRegressionTest {
    private static int checks;private static Path root;
    private static void check(String name,boolean pass){checks++;if(!pass)throw new AssertionError(name);System.out.println("PASS "+name);}
    private static byte[] text(String v){return v.getBytes(StandardCharsets.UTF_8);}
    private static ConflictScanner.ModArchive jar(String name,Map<String,byte[]> files)throws Exception{
        Path p=root.resolve(name+".jar");try(var z=new ZipOutputStream(Files.newOutputStream(p))){for(var e:files.entrySet()){z.putNextEntry(new ZipEntry(e.getKey()));z.write(e.getValue());z.closeEntry();}}return new ConflictScanner.ModArchive(p,List.of(name));
    }
    private static byte[] caller(int opcode){
        ClassWriter w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"demo/Caller",null,"java/lang/Object",null);w.visitSource("Caller.java",null);
        MethodVisitor m=w.visitMethod(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"run","()V",null,null);m.visitCode();Label l=new Label();m.visitLabel(l);m.visitLineNumber(42,l);
        if(opcode!=Opcodes.INVOKESTATIC)m.visitInsn(Opcodes.ACONST_NULL);
        m.visitMethodInsn(opcode,"demo/Target","tick","()V",opcode==Opcodes.INVOKEINTERFACE);m.visitInsn(Opcodes.RETURN);m.visitMaxs(1,0);m.visitEnd();w.visitEnd();return w.toByteArray();
    }
    private static byte[] target(){ClassWriter w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"demo/Target",null,"java/lang/Object",null);w.visitEnd();return w.toByteArray();}
    private static void policy(){
        check("warn optional Mixin class probe downgraded",ConflictEvidenceDetails.kind("RUNTIME_LINKAGE_FAILURE","mixin","Error loading class: missing.X",Level.WARN).equals("RUNTIME_OPTIONAL_CLASS_PROBE"));
        check("error Mixin class load not automatically optional",ConflictEvidenceDetails.kind("RUNTIME_LINKAGE_FAILURE","mixin","Error loading class: missing.X",Level.ERROR).equals("RUNTIME_LINKAGE_FAILURE"));
        check("optional probe normal risk",ConflictEvidenceDetails.risk("RUNTIME_OPTIONAL_CLASS_PROBE",Level.WARN)==ConflictFinding.Risk.LOW);
        check("caught plugin linkage error high not critical",ConflictEvidenceDetails.risk("RUNTIME_LINKAGE_FAILURE",Level.ERROR)==ConflictFinding.Risk.HIGH);
        check("warning linkage medium not critical",ConflictEvidenceDetails.risk("RUNTIME_LINKAGE_FAILURE",Level.WARN)==ConflictFinding.Risk.MEDIUM);
        check("fatal logger event distinctly retained",ConflictEvidenceDetails.risk("RUNTIME_LINKAGE_FAILURE",Level.FATAL)==ConflictFinding.Risk.HIGH);
        check("fatal does not fabricate whole game crash",ConflictEvidenceDetails.assessment("RUNTIME_LINKAGE_FAILURE",Level.FATAL).contains("whole_game_failure_confirmed=false"));
        check("observed failure separate from two-mod conflict",ConflictEvidenceDetails.assessment("RUNTIME_LINKAGE_FAILURE",Level.ERROR).contains("two_mod_conflict_confirmed=false"));
        var f=new ConflictFinding("MIXIN_OVERLAP",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.POTENTIAL,"T",List.of("a","b"),"test","unproven");
        check("static overlap explicitly potential",f.line().contains("assessment=POTENTIAL_INTERACTION")&&f.line().contains("observation_confirmed=false"));
        check("declarations not relabelled failure",new ConflictFinding("SHADOW_DECLARATION",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.DECLARED,"T",List.of(),"","unknown").assessment().equals("DECLARATION_ONLY"));
    }
    private static void snapshots(){
        Throwable cause=new ClassNotFoundException("missing.Target");Throwable error=new RuntimeException("wrapper",cause);
        StackTraceElement[] stack=new StackTraceElement[12];for(int i=0;i<12;i++)stack[i]=new StackTraceElement("demo.Caller","method"+i,"Caller.java",40+i);error.setStackTrace(stack);
        var snap=ConflictEvidenceDetails.snapshot("message",error);
        check("all twelve caller frames not only first four retained",snap.frames().stream().filter(f->f.cause()==0).count()==12);
        check("cause chain retained",snap.causes().size()==2&&snap.causes().get(1).contains("ClassNotFoundException"));
        String frame=ConflictEvidenceDetails.frame(snap.frames().get(0),c->"moda ownership_basis=exact_archive_class");
        check("frame carries source file and line",frame.contains("source_file=Caller.java")&&frame.contains("source_line=40"));
        check("frame carries class method and mod",frame.contains("class=demo.Caller")&&frame.contains("method=method0")&&frame.contains("mod=moda"));
        check("stack alone cannot prove invocation opcode",frame.contains("invocation_type=unknown_from_stack_only"));
        error.setStackTrace(new StackTraceElement[0]);check("snapshot independent of mutable throwable",snap.frames().stream().filter(f->f.cause()==0).count()==12);
        Throwable huge=new RuntimeException("X".repeat(40000));StackTraceElement[] many=new StackTraceElement[300];Arrays.fill(many,stack[0]);huge.setStackTrace(many);huge.addSuppressed(new Exception("extra"));
        snap=ConflictEvidenceDetails.snapshot("M".repeat(70000),huge);
        check("frame budget explicit omitted count",snap.frames().size()==256&&snap.omittedFrames()==44);
        check("large message budget explicit character omission",snap.omittedCharacters()>0);
        check("suppressed omission explicitly counted",snap.omittedCauses()==1);
        String raw="C:\\mods\\fixture.jar\nline=2| class=demo.Caller#tick()V "+"x".repeat(900);List<String> chunks=ConflictEvidenceDetails.chunks("R1","message",raw);
        String rebuilt=String.join("",chunks.stream().map(l->l.substring(l.indexOf(" text=")+6)).toList());
        check("details chunk reconstruction preserves punctuation",rebuilt.contains("line=2| class=demo.Caller#tick()V"));
        check("controls escaped prevent multiline injection",chunks.stream().noneMatch(l->l.contains("\n"))&&rebuilt.contains("\\n"));
        LogPolicy.reset();LogPolicy.configure(true,200,60);List<String> written=new ArrayList<>();for(String c:chunks)written.addAll(LogPolicy.process(c,1000));
        check("all detail chunks visible before appendix despite small line limit",written.equals(chunks));
    }
    private static void resources()throws Exception{
        var refs=ConflictEvidenceDetails.resources("Unable to load model: 'mekanismscience:block/radiation_irradiator_active' referenced from: mekanismelements:radiation_irradiator#active=true: java.io.FileNotFoundException: mekanismscience:models/block/radiation_irradiator_active.json");
        check("failed model ID explicit",refs.stream().anyMatch(r->r.role().equals("failed_model")&&r.id().equals("mekanismscience:block/radiation_irradiator_active")));
        check("failed model archive path explicit",refs.stream().anyMatch(r->r.path().equals("assets/mekanismscience/models/block/radiation_irradiator_active.json")));
        check("referring namespace distinct from missing namespace",refs.stream().anyMatch(r->r.namespace().equals("mekanismelements")&&r.role().equals("referencing_model_or_blockstate")));
        refs=ConflictEvidenceDetails.resources("Unable to load model: 'refinedstorage:cover#inventory' referenced from: refinedstorage:cover#inventory: java.io.FileNotFoundException: refinedstorage:models/item/cover.json");
        check("inventory model path resolves item directory",refs.stream().anyMatch(r->r.role().equals("failed_model")&&r.path().equals("assets/refinedstorage/models/item/cover.json")));
        refs=ConflictEvidenceDetails.resources("Missing textures in model enderio:chemical_conduit#inventory: minecraft:textures/atlas/blocks.png:enderio:block/conduit/power1");
        check("missing texture ID distinguished from affected model",refs.stream().anyMatch(r->r.role().equals("missing_texture")&&r.id().equals("enderio:block/conduit/power1")));
        check("missing texture path resolved",refs.stream().anyMatch(r->r.path().equals("assets/enderio/textures/block/conduit/power1.png")));
        check("atlas path separately retained",refs.stream().anyMatch(r->r.role().equals("atlas")));
        var a=jar("a",Map.of("assets/minecraft/sounds.json",text("{\"a\":{}}"),"assets/minecraft/atlases/blocks.json",text("{\"sources\":[]}")));
        var b=jar("b",Map.of("assets/minecraft/sounds.json",text("{\"b\":{}}"),"assets/minecraft/atlases/blocks.json",text("{\"sources\":[{}]}")));
        var scanner=new ConflictScanner(x->{},Map.of("a","1","b","2"));var result=scanner.scan(List.of(a,b));
        check("sounds and atlas overlap mergeable normal",result.findings().size()==2&&result.findings().stream().allMatch(f->f.kind().equals("MERGEABLE_RESOURCE_OVERLAP")&&f.risk()==ConflictFinding.Risk.LOW));
        String fields=scanner.runtimeIndex().resourceFields("assets/minecraft/sounds.json","minecraft");
        check("resource archive owners exact not namespace guess",fields.contains("archive_providers=a,b"));
        check("provider JAR filenames retained",fields.contains("provider_archive_files=a.jar,b.jar"));
        check("namespace explicitly not ownership proof",fields.contains("namespace_is_not_ownership_proof=true"));
        List<ConflictFinding> failures=new ArrayList<>();for(int i=0;i<20;i++)failures.add(new ConflictFinding("INVALID_JSON",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,"assets/demo/lang/"+i+".json",List.of("a"),"parse","not_runtime"));
        List<String> summarized=ConflictPresentation.lines(failures);
        check("all invalid JSON resources retained individually",summarized.stream().filter(l->l.startsWith("CONFLICT_FINDING ")&&l.contains("kind=INVALID_JSON")).count()==20);
        check("last resource path and owner retained",summarized.stream().anyMatch(l->l.startsWith("CONFLICT_FINDING ")&&l.contains("target=assets/demo/lang/19.json")&&l.contains("owner=a")));
    }
    private static void calls()throws Exception{
        for(int op:new int[]{Opcodes.INVOKESTATIC,Opcodes.INVOKEVIRTUAL,Opcodes.INVOKEINTERFACE,Opcodes.INVOKESPECIAL}){
            var a=jar("caller"+op,Map.of("demo/Caller.class",caller(op)));var b=jar("target"+op,Map.of("demo/Target.class",target()));
            var scanner=new ConflictScanner(x->{});scanner.scan(List.of(a,b));var index=scanner.runtimeIndex();
            var frames=List.of(new ConflictEvidenceDetails.Frame(0,0,new StackTraceElement("demo.Target","tick","Target.java",7)),new ConflictEvidenceDetails.Frame(0,1,new StackTraceElement("demo.Caller","run","Caller.java",42)));
            String details=String.join(" ",index.callDetails(frames));String expected=switch(op){case Opcodes.INVOKESTATIC->"INVOKESTATIC";case Opcodes.INVOKEINTERFACE->"INVOKEINTERFACE";case Opcodes.INVOKESPECIAL->"INVOKESPECIAL";default->"INVOKEVIRTUAL";};
            check(expected+" exact line opcode candidate retained",details.contains("invocation_type="+expected));
            check(expected+" caller descriptor and source retained",details.contains("demo.Caller#run()V")&&details.contains("source_file=Caller.java")&&details.contains("source_line=42"));
            check(expected+" candidate not actual dispatch proof",details.contains("dispatched_target_confirmed=false"));
            var wrong=List.of(frames.get(0),new ConflictEvidenceDetails.Frame(0,1,new StackTraceElement("demo.Caller","run","Caller.java",43)));
            check(expected+" wrong line never claims opcode",index.callDetails(wrong).stream().noneMatch(l->l.contains("invocation_type=")));
            Throwable e=new NoSuchMethodError("'void demo.Target.tick()'");e.setStackTrace(new StackTraceElement[]{frames.get(1).location()});
            check(expected+" missing method at caller line resolves candidate",index.failedCallDetails(ConflictEvidenceDetails.snapshot("failed",e)).stream().anyMatch(l->l.contains("invocation_type="+expected)));
        }
    }
    public static void main(String[] args)throws Exception{root=Files.createTempDirectory("lagsentinel-evidence-");try{policy();snapshots();resources();calls();}finally{try(var w=Files.walk(root)){for(Path p:w.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}System.out.println("CONFLICT_EVIDENCE_REGRESSION PASS checks="+checks);}
}
