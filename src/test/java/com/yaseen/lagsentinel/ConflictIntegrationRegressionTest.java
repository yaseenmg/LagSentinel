package com.yaseen.lagsentinel;

import java.nio.file.*;
import java.util.*;

/** Real logger/policy and runtime classifier integration, no game boot. */
public final class ConflictIntegrationRegressionTest {
    private static int checks;
    private static void check(String label,boolean pass){checks++;if(!pass)throw new AssertionError(label);System.out.println("PASS "+label);}
    public static void main(String[] args) throws Exception {
        check("NoSuchMethodError observed", "RUNTIME_LINKAGE_FAILURE".equals(ConflictLogObserver.classify("demo", "failure", new NoSuchMethodError("demo.Target.work()"))));
        check("wrapped linkage observed", "RUNTIME_LINKAGE_FAILURE".equals(ConflictLogObserver.classify("demo", "failure", new RuntimeException(new NoSuchFieldError("x")))));
        check("registry rejection recognized", "RUNTIME_REGISTRY_REJECTION".equals(ConflictLogObserver.classify("net.minecraftforge.registries.ForgeRegistry", "Duplicate registration demo:item", null)));
        check("non-registry duplicate not accused", ConflictLogObserver.classify("demo.Other", "Duplicate key demo:item", null)==null);
        check("texture loader failure recognized", "RUNTIME_RESOURCE_FAILURE".equals(ConflictLogObserver.classify("net.minecraft.client.resources.model.ModelBakery", "Unable to resolve texture reference #x", null)));
        check("normal texture message ignored",ConflictLogObserver.classify("net.minecraft.client.renderer.texture.TextureAtlas", "Created atlas", null)==null);
        check("mixin injection failure recognized", "RUNTIME_MIXIN_FAILURE".equals(ConflictLogObserver.classify("mixin", "Critical injection failure",null)));
        check("ordinary error not fabricated conflict", ConflictLogObserver.classify("demo", "Something went wrong",new IllegalArgumentException("x"))==null);
        Path dir=Files.createTempDirectory("lagsentinel-conflict-integration-");
        try {
            ConflictReportLog.start(dir);
            Path report=dir.resolve("LagSentinel").resolve(ConflictReportLog.FILE_NAME);
            ConflictDiagnostics.emit("CONFLICT_TEST_EVIDENCE id=before_session risk=LOW");
            DiagnosticsLog.start(dir,"conflict_integration");
            ConflictDiagnostics.sessionOpened();
            ConflictDiagnostics.sessionOpened(); // must not duplicate replay.
            ConflictDiagnostics.record(new ConflictFinding("TEST_OVERLAP",ConflictFinding.Risk.MEDIUM,
                    ConflictFinding.Confidence.POTENTIAL,"demo/Target#tick()V",List.of("mod_a","mod_b"),
                    "same_declared_target","not_a_proven_fault"));
            ConflictDiagnostics.runtime("RUNTIME_LINKAGE_FAILURE","demo.logger","NoSuchMethodError:demo.Target.tick()",ConflictFinding.Risk.HIGH);
            Path file=DiagnosticsLog.currentFile();
            Path fixture = dir.resolve("integration_owner.jar");
            org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
            cw.visit(org.objectweb.asm.Opcodes.V17,org.objectweb.asm.Opcodes.ACC_PUBLIC,"fixture/owner/Plugin",null,"java/lang/Object",null);cw.visitEnd();
            try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(fixture))) {
                zip.putNextEntry(new java.util.zip.ZipEntry("fixture/owner/Plugin.class"));zip.write(cw.toByteArray());zip.closeEntry();
            }
            ModPackageIndex.build(List.of(new ModPackageIndex.ModFile(fixture,List.of("integration_owner"))));
            check("runtime attribution fixture indexed", "integration_owner".equals(ModPackageIndex.modOfClassName("fixture.owner.Plugin")));
            ConflictLogObserver.install();
            NoSuchMethodError linkage = new NoSuchMethodError("missing.runtime.Api.tick()");
            linkage.setStackTrace(new StackTraceElement[]{new StackTraceElement("fixture.owner.Plugin","init","Plugin.java",12)});
            org.apache.logging.log4j.LogManager.getLogger("fixture.owner.Plugin").error("integration_linkage_fixture",linkage);
            org.apache.logging.log4j.LogManager.getLogger("net.minecraftforge.registries.ForgeRegistry")
                    .error("Duplicate registration demo:integration_test_item");
            String longMessage="Unable to load model: 'demo:block/broken_model' referenced from: other:block#state: java.io.FileNotFoundException: demo:models/block/broken_model.json "+"Z".repeat(1800);
            org.apache.logging.log4j.LogManager.getLogger("net.minecraft.client.resources.model.ModelBakery").error(longMessage);
            ConflictScanner scanner=new ConflictScanner(x->{},Map.of("integration_owner","1"));scanner.scan(List.of(new ConflictScanner.ModArchive(fixture,List.of("integration_owner"))));
            ConflictDiagnostics.installRuntimeIndex(scanner.runtimeIndex());
            long deadline=System.nanoTime()+5_000_000_000L;
            while(System.nanoTime()<deadline && (!Files.exists(file)||(!Files.readString(report).contains("RUNTIME_REGISTRY_REJECTION") || !Files.readString(report).contains("ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ"))))Thread.sleep(25L);
            ConflictLogObserver.shutdown(3000L);
            DiagnosticsLog.shutdown("integration_complete",3000L);
            String text=Files.readString(file);
            String conflictText=Files.readString(report);
            String fullDetails=String.join("",conflictText.lines().filter(l->l.contains("CONFLICT_DETAIL ")&&l.contains(" text=")).map(l->l.substring(l.indexOf(" text=")+6)).toList());
            check("runtime original source file and line visible",fullDetails.contains("source_file=Plugin.java")&&fullDetails.contains("source_line=12"));
            check("runtime full original model message kept beyond prior cap",fullDetails.contains("Z".repeat(1800)));
            check("runtime resource name and explicit path detailed",fullDetails.contains("resource_id=demo:block/broken_model")&&fullDetails.contains("assets/demo/models/block/broken_model.json"));
            check("original severity recorded",text.contains("original_level=ERROR"));
            check("caught integration failure no longer critical",text.contains("kind=RUNTIME_LINKAGE_FAILURE risk=HIGH"));
            check("late or ready exact archive ownership reported",fullDetails.contains("ownership_basis=exact_archive_class"));
            check("runtime failure includes observed mod participant",text.contains("sources=integration_owner"));
            check("runtime failure preserves caller stack",text.contains("fixture.owner.Plugin#init"));
            check("runtime attribution does not claim guilt",text.contains("package_index_and_stack_participants_only_not_proof_of_guilt"));
            check("live log observer copies registry error",conflictText.contains("kind=RUNTIME_REGISTRY_REJECTION"));
            check("startup evidence reaches same journal",conflictText.contains("CONFLICT_TEST_EVIDENCE id=before_session"));
            check("startup replay only once",conflictText.indexOf("CONFLICT_TEST_EVIDENCE")==conflictText.lastIndexOf("CONFLICT_TEST_EVIDENCE"));
            check("normal risk is not policy dropped",conflictText.contains("id=before_session risk=LOW"));
            check("ordinary overlap goes only to independent report",conflictText.contains("kind=TEST_OVERLAP")&&!text.contains("kind=TEST_OVERLAP"));
            check("runtime linkage recorded without mod guilt",text.contains("kind=RUNTIME_LINKAGE_FAILURE")&&text.contains("root_cause_confirmed=false"));
            try(var files=Files.list(dir.resolve(DiagnosticsLog.LOG_FOLDER))) {
                check("main and separate conflict journal",files.filter(Files::isRegularFile).count()==2);
            }
        }finally {
            ConflictReportLog.close();
            ModPackageIndex.clearForTest();
            try(var paths=Files.walk(dir)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
        System.out.println("CONFLICT_INTEGRATION_REGRESSION PASS checks="+checks);
    }
}
