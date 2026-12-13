package com.yaseen.lagsentinel;
import java.nio.file.*;
import java.util.*;
public final class ConflictSeparateReportRegressionTest {
    static int checks;
    static void check(String name,boolean pass){checks++;if(!pass)throw new AssertionError(name);System.out.println("PASS "+name);}
    public static void main(String[] args)throws Exception {
        Path dir=Files.createTempDirectory("separate-conflict-");
        ConflictReportLog.start(dir);
        Path report=dir.resolve("LagSentinel").resolve(ConflictReportLog.FILE_NAME);
        String repeated="CONFLICT_FUNCTION kind=MIXIN_OVERLAP function=demo.C#tick()V mod_a=alpha mod_b=beta repetition_type=identical_function";
        for(int i=0;i<31;i++)ConflictDiagnostics.emit(repeated);
        check("early report available before main session",Files.readString(report).contains("demo.C#tick()V"));
        ConflictReportLog.flushCounters();
        String early=Files.readString(report);
        check("31 repetitions are one line with X 31",early.lines().filter(l->l.contains("CONFLICT_FUNCTION")).count()==1 && early.contains("X 31 "));
        String unicode="CONFLICT_UNICODE function=مود.دالة#tick()V repetition_type=identical";
        List<Thread> threads=new ArrayList<>();
        for(int i=0;i<4;i++){Thread thread=new Thread(()->{for(int j=0;j<100;j++)ConflictDiagnostics.emit(unicode);});threads.add(thread);thread.start();}
        for(Thread thread:threads)thread.join();
        ConflictReportLog.flushCounters();
        String concurrent=Files.readString(report);
        check("UTF8 counter offsets and concurrent 400 repeats",concurrent.lines().anyMatch(l->l.contains("CONFLICT_UNICODE")&&l.contains("X 400 ")&&l.contains("مود.دالة")));
        ConflictDiagnostics.emit("CONFLICT_FUNCTION kind=MIXIN_OVERLAP function=demo.C#tick()V mod_a=alpha mod_b=gamma repetition_type=identical_function");
        check("different participating mod not merged",Files.readString(report).lines().filter(l->l.contains("CONFLICT_FUNCTION")).count()==2);
        List<ConflictFinding> findings=new ArrayList<>();
        for(int i=0;i<50;i++)findings.add(new ConflictFinding("TEXTURE_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                "assets/alpha/textures/missing_"+i+".png",List.of("alpha"),"referencing_pack=alpha referring_model=alpha:block/model_"+i,"missing_file_not_two_mod_conflict"));
        findings.add(new ConflictFinding("MIXIN_OVERLAP",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.POTENTIAL,"net/minecraft/client/Minecraft#tick()V",
                List.of("alpha","beta"),"Inject+Redirect handler_a=alpha.Mixin#go()V handler_b=beta.Mixin#go()V runtime_applied=unknown","not_proof_of_runtime_conflict"));
        findings.add(new ConflictFinding("DEAD_CODE_CANDIDATE",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.POTENTIAL,"alpha.Code#unused()V",List.of("alpha"),
                "source_file=Code.java source_line=21 caller=none_in_scanned_bytecode invocation_type=unknown","reflection_entry_points_unresolved"));
        findings.add(new ConflictFinding("BROKEN_METHOD_CANDIDATE",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.POTENTIAL,"alpha.Code#broken()V",List.of("alpha"),
                "source_file=Code.java source_line=44 caller=none_in_scanned_bytecode","static_candidate_only"));
        org.objectweb.asm.ClassWriter cw=new org.objectweb.asm.ClassWriter(0);
        cw.visit(org.objectweb.asm.Opcodes.V17,org.objectweb.asm.Opcodes.ACC_PUBLIC,"alpha/RealCode",null,"java/lang/Object",null);
        cw.visitSource("RealCode.java",null);
        var unused=cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PRIVATE|org.objectweb.asm.Opcodes.ACC_STATIC,"unused","()V",null,null);
        unused.visitCode();var line=new org.objectweb.asm.Label();unused.visitLabel(line);unused.visitLineNumber(71,line);
        unused.visitInsn(org.objectweb.asm.Opcodes.RETURN);unused.visitMaxs(0,0);unused.visitEnd();
        var broken=cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PRIVATE|org.objectweb.asm.Opcodes.ACC_STATIC,"broken","()V",null,null);
        broken.visitCode();var brokenLine=new org.objectweb.asm.Label();broken.visitLabel(brokenLine);broken.visitLineNumber(81,brokenLine);
        broken.visitTypeInsn(org.objectweb.asm.Opcodes.NEW,"java/lang/NoSuchMethodError");broken.visitInsn(org.objectweb.asm.Opcodes.DUP);
        broken.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL,"java/lang/NoSuchMethodError","<init>","()V",false);
        broken.visitInsn(org.objectweb.asm.Opcodes.ATHROW);broken.visitMaxs(2,0);broken.visitEnd();cw.visitEnd();
        Path fixture=dir.resolve("alpha-fixture.jar");
        try(var zip=new java.util.zip.ZipOutputStream(Files.newOutputStream(fixture))){zip.putNextEntry(new java.util.zip.ZipEntry("alpha/RealCode.class"));zip.write(cw.toByteArray());zip.closeEntry();}
        var scanner=new ConflictScanner(x->{});var scanned=scanner.scan(List.of(new ConflictScanner.ModArchive(fixture,List.of("alpha"))));
        check("real dead bytecode source line and owner",scanned.findings().stream().anyMatch(x->x.kind().equals("DEAD_CODE_CANDIDATE")&&x.target().equals("alpha.RealCode#unused()V")&&x.sources().contains("alpha")&&x.evidence().contains("source_line=71")));
        check("real broken bytecode source line and unknown invocation",scanned.findings().stream().anyMatch(x->x.kind().equals("BROKEN_METHOD_CANDIDATE")&&x.evidence().contains("source_line=81")&&x.evidence().contains("invocation_type=unknown")));
        findings.addAll(scanned.findings());ConflictDiagnostics.installRuntimeIndex(scanner.runtimeIndex());
        ConflictDiagnostics.publishFindings(findings);
        DiagnosticsLog.start(dir,"regression");ConflictDiagnostics.sessionOpened();
        NoSuchMethodError error=new NoSuchMethodError("beta.Api.work()V");
        error.setStackTrace(new StackTraceElement[]{new StackTraceElement("alpha.Caller","run","Caller.java",42)});
        var snap=ConflictEvidenceDetails.snapshot("broken call "+"Z".repeat(2400),error);
        for(int i=0;i<12;i++)ConflictDiagnostics.runtimeObservation("RUNTIME_LINKAGE_FAILURE","alpha.Caller",snap,org.apache.logging.log4j.Level.ERROR);
        ConflictDiagnostics.emit("CONFLICT_PRIVACY username=private_name uuid=12345678-1234-1234-1234-123456789abc");
        Path main=DiagnosticsLog.currentFile();DiagnosticsLog.shutdown("test",3000);
        ConflictReportLog.flushCounters();
        String all=Files.readString(report),journal=Files.readString(main);
        for(int i=0;i<50;i++)check("unique missing texture "+i+" retained",all.contains("assets/alpha/textures/missing_"+i+".png") && all.contains("referring_model=alpha:block/model_"+i));
        check("mod pair target origin and confidence",all.contains("mod_a=alpha mod_b=beta kind=MIXIN_OVERLAP")&&all.contains("target_origin=minecraft")&&all.contains("evidence_confidence=POTENTIAL"));
        check("no ordinary conflicts in main",!journal.contains("kind=TEXTURE_REFERENCE_MISSING")&&!journal.contains("CONFLICT_FUNCTION")&&!journal.contains("kind=MIXIN_OVERLAP"));
        for(String kind:List.of("DEAD_CODE_CANDIDATE","BROKEN_METHOD_CANDIDATE","RUNTIME_LINKAGE_FAILURE"))check(kind+" mirrored",journal.contains("kind="+kind)&&all.contains("kind="+kind));
        check("dead method owners file line and honest caller retained",journal.contains("declaring_sources=alpha")&&journal.contains("source_file=Code.java source_line=21 caller=none_in_scanned_bytecode"));
        check("full runtime message in both",journal.contains("Z".repeat(2400))&&all.contains("Z".repeat(2400)));
        check("full caller stack in both",journal.contains("alpha.Caller#run")&&all.contains("source_file=Caller.java source_line=42"));
        check("main repeated code counted once at session end",journal.contains("CONFLICT_CODE_REPETITION X 12"));
        check("runtime duplicate snapshot counted not replayed",all.lines().filter(l->l.contains("CONFLICT_OCCURRENCE")).count()==1&&all.lines().anyMatch(l->l.contains("CONFLICT_OCCURRENCE")&&l.contains("X 12 ")));
        check("no private data in independent writer",!all.contains("private_name")&&!all.contains("12345678-1234-1234-1234-123456789abc"));
        long before=Files.size(report);ConflictReportLog.close();
        check("closed report readable and intact",Files.size(report)==before&&Files.readString(report).contains("missing_49.png"));
        try(var walk=Files.walk(dir)){for(Path x:walk.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(x);}
        System.out.println("CONFLICT_SEPARATE_REPORT PASS checks="+checks);
    }
}
