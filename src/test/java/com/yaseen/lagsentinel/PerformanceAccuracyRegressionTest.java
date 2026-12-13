package com.yaseen.lagsentinel;
import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;

/** Real bytecode fixtures and exact final report checks; no Minecraft launch is needed. */
public final class PerformanceAccuracyRegressionTest {
    private static int checks;
    private static void check(String name,boolean pass){checks++;if(!pass)throw new AssertionError(name);System.out.println("PASS "+name);}
    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("performance-accuracy-");
        try {
            String evidence="referencing_pack=mod:alpha source_file=Asset.java source_line=19 marker="+"Q".repeat(3000);
            var f=new ConflictFinding("TEXTURE_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                    "alpha:textures/missing.png",List.of("mod:alpha"),evidence,"missing_file_not_runtime_guilt");
            List<String> lines=ConflictPresentation.lines(List.of(f));
            check("one complete record replaces duplicate finding and evidence",lines.size()==1);
            check("entire 3000-character evidence preserved",lines.get(0).contains(evidence));
            check("owner confidence limitation and resource type preserved",lines.get(0).contains("owner=mod:alpha") && lines.get(0).contains("evidence_confidence=OBSERVED")
                    && lines.get(0).contains("limitation_raw=missing_file_not_runtime_guilt")&&lines.get(0).contains("resource_type=texture_png"));
            var runtime=new ConflictFinding("RUNTIME_LINKAGE_FAILURE",ConflictFinding.Risk.HIGH,ConflictFinding.Confidence.OBSERVED,
                    "alpha.Caller",List.of("alpha","beta"),"stack_participants_only","not_guilt");
            check("runtime stack participants are not a mod-conflict pair",ConflictPresentation.lines(List.of(runtime)).stream().noneMatch(l->l.startsWith("CONFLICT_BETWEEN_MODS")));
            ClassWriter cw=new ClassWriter(0);cw.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"fixture/Callbacks",null,"java/lang/Object",null);cw.visitSource("Callbacks.java",null);
            for(String name:List.of("readResolve","writeReplace","unused","handleTarget")) {
                var m=cw.visitMethod(Opcodes.ACC_PRIVATE|Opcodes.ACC_STATIC,name,name.equals("readResolve")||name.equals("writeReplace")?"()Ljava/lang/Object;":"()V",null,null);
                m.visitCode();Label l=new Label();m.visitLabel(l);m.visitLineNumber(10,l);
                if(name.equals("readResolve")||name.equals("writeReplace")){m.visitInsn(Opcodes.ACONST_NULL);m.visitInsn(Opcodes.ARETURN);}else m.visitInsn(Opcodes.RETURN);
                m.visitMaxs(1,0);m.visitEnd();
            }
            var m=cw.visitMethod(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"caller","()V",null,null);m.visitCode();
            m.visitLdcInsn(new Handle(Opcodes.H_INVOKESTATIC,"fixture/Callbacks","handleTarget","()V",false));m.visitInsn(Opcodes.POP);m.visitInsn(Opcodes.RETURN);m.visitMaxs(1,0);m.visitEnd();cw.visitEnd();
            Path jar=root.resolve("fixture.jar");
            try(var out=new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))){out.putNextEntry(new java.util.zip.ZipEntry("fixture/Callbacks.class"));out.write(cw.toByteArray());out.closeEntry();}
            var scanner=new ConflictScanner(x->{});var result=scanner.scan(List.of(new ConflictScanner.ModArchive(jar,List.of("alpha"))));
            check("valid private unused method still diagnosed",result.findings().stream().anyMatch(x->x.kind().equals("DEAD_CODE_CANDIDATE")&&x.target().contains("#unused()V")));
            check("serialization hooks never called dead",result.findings().stream().noneMatch(x->x.target().contains("#readResolve")||x.target().contains("#writeReplace")));
            check("constant method handle counts as real bytecode reference",result.findings().stream().noneMatch(x->x.kind().equals("DEAD_CODE_CANDIDATE")&&x.target().contains("#handleTarget")));
            for(String[] hook:new String[][]{{"readObject","(Ljava/io/ObjectInputStream;)V"},{"writeObject","(Ljava/io/ObjectOutputStream;)V"},{"readObjectNoData","()V"}})
                check("special Java callback "+hook[0],ConflictScanner.implicitJavaEntryPoint(hook[0],hook[1]));
            check("same name with unrelated descriptor not exempt",!ConflictScanner.implicitJavaEntryPoint("readObject","()V"));
            List<String> progress=new ArrayList<>();scanner=new ConflictScanner(progress::add);
            result=scanner.scan(List.of(new ConflictScanner.ModArchive(jar,List.of("alpha")),new ConflictScanner.ModArchive(root.resolve("absent.jar"),List.of("missing"))));
            check("incomplete index never infers absent callers",!result.complete()&&result.findings().stream().noneMatch(x->x.kind().equals("DEAD_CODE_CANDIDATE")));
            check("incomplete caller analysis explicitly reported",progress.stream().anyMatch(x->x.contains("candidate_analysis_skipped=true")));
            var index=new ConflictRuntimeIndex(Map.of(),Set.of(),Map.of()).withResourceFingerprints(Map.of("assets/alpha/models/x.json|abc",List.of("beta")));
            check("content provenance uses path and exact hash",index.matchingResourceFields("assets/alpha/models/x.json","abc").contains("content_archive_candidates=beta"));
            check("wrong content never attributed",!index.matchingResourceFields("assets/alpha/models/x.json","other").contains("content_archive_candidates=beta"));
            check("namespace never treated as ownership proof",index.matchingResourceFields("assets/alpha/models/x.json","abc").contains("content_match_is_not_pack_identity_proof=true"));
            ConflictReportLog.start(root);Path report=root.resolve("LagSentinel/conflict_detector.txt");
            String repeated="CONFLICT_TEST message=مود_اختبار evidence="+"R".repeat(3000);
            ConflictReportLog.write(repeated);
            check("unique evidence immediately available",Files.readString(report).contains(repeated));
            long before=ConflictReportLog.counterWritesForTest();
            for(int i=1;i<10000;i++)ConflictReportLog.write(repeated);
            ConflictReportLog.flushCounters();
            check("10000 exact repeats retain exact final counter",Files.readString(report).lines().anyMatch(l->l.contains("X 10000 ")&&l.contains(repeated)));
            check("counter writes coalesced, not per repeat",ConflictReportLog.counterWritesForTest()-before<500);
            ConflictReportLog.write("CONFLICT_TEST message=unique_second evidence="+"T".repeat(3000));
            check("counter updates do not overwrite appended evidence",Files.readString(report).contains("T".repeat(3000)));
            ConflictReportLog.write("CONFLICT_PRIVACY username=secret dimension=minecraft:overworld pos=1,2,3 uuid=12345678-1234-1234-1234-123456789abc");
            ConflictReportLog.close();String all=Files.readString(report);
            check("final report retains unique records after close",all.contains(repeated)&&all.contains("T".repeat(3000)));
            check("privacy active in separate report",!all.contains("secret")&&!all.contains("minecraft:overworld")&&!all.contains("1,2,3")&&!all.contains("12345678-1234-1234-1234-123456789abc"));
            check("new cost scope explicitly elapsed not CPU",new SelfCost.Window().take().contains("diag_measurement=elapsed_inclusive_not_cpu"));
        } finally {
            ConflictReportLog.close();try(var walk=Files.walk(root)){for(Path p:walk.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
        System.out.println("PERFORMANCE_ACCURACY_REGRESSION PASS checks="+checks);
    }
}
