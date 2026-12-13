package com.yaseen.lagsentinel;

import com.electronwill.nightconfig.toml.TomlParser;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.objectweb.asm.*;

/** Actual TOML, archive bytecode, resource fixtures and production presentation logic. No game boot. */
public final class ConflictUpgradeRegressionTest {
    private static int checks;
    private static Path root;
    private static void check(String label, boolean pass) {
        checks++; if (!pass) throw new AssertionError(label); System.out.println("PASS "+label);
    }
    private static ConflictScanner.ModArchive jar(String id, Map<String,byte[]> files) throws IOException {
        Path path=root.resolve(id+".jar");
        try(var z=new ZipOutputStream(Files.newOutputStream(path))) {
            for(var entry:files.entrySet()) {z.putNextEntry(new ZipEntry(entry.getKey()));z.write(entry.getValue());z.closeEntry();}
        }
        return new ConflictScanner.ModArchive(path,List.of(id));
    }
    private static byte[] text(String s){return s.getBytes(StandardCharsets.UTF_8);}
    private static String dep(String id,String range,boolean mandatory,String side) {
        return "[[dependencies.owner]]\nmodId=\""+id+"\"\nversionRange=\""+range+"\"\nmandatory="+mandatory+"\nside=\""+side+"\"\nordering=\"NONE\"\n";
    }
    private static boolean has(ConflictScanner.Result r,String kind){return r.findings().stream().anyMatch(f->f.kind().equals(kind));}
    private static void dependencies() throws Exception {
        UnmodifiableConfig c=new TomlParser().parse(new StringReader("modId=\"library\""));
        boolean reproduced=false;
        try { String ignored=String.valueOf(c.get("modId")); } catch(ClassCastException expected) {reproduced=true;}
        check("previous generic get/valueOf ClassCastException reproduced",reproduced);
        List<String> events=new ArrayList<>();
        String descriptor="modLoader=\"javafml\"\nloaderVersion=\"[47,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"owner\"\nversion=\"1.0\"\n";
        var good=jar("owner",Map.of("META-INF/mods.toml",text(descriptor+dep("library","[1.2,2)",true,"BOTH"))));
        var ok=new ConflictScanner(events::add,Map.of("owner","1","library","1.5"),"CLIENT").scan(List.of(good));
        check("real nested dependencies TOML parsed without ClassCastException",!has(ok,"DEPENDENCY_DECLARATION_UNREADABLE"));
        check("valid dependency descriptor retains complete scan",ok.complete());
        check("compatible range no mismatch",!has(ok,"DEPENDENCY_VERSION_MISMATCH"));
        check("dependency coverage summary reports one parsed declaration",events.stream().anyMatch(e->e.contains("archives_parsed=1")&&e.contains("declarations=1")&&e.contains("archives_failed=0")));
        List<ConflictScanner.ModArchive> many = new ArrayList<>();
        for (int i=0;i<164;i++) many.add(jar("toml_fixture_"+i,Map.of("META-INF/mods.toml",text(descriptor+dep("library","[1.2,2)",true,"BOTH")))));
        List<String> coverage = new ArrayList<>();
        var manyResult = new ConflictScanner(coverage::add,Map.of("library","1.5"),"CLIENT").scan(many);
        check("164 synthetic dependency archives parse cleanly",!has(manyResult,"DEPENDENCY_DECLARATION_UNREADABLE")&&manyResult.complete());
        check("164 archive coverage reported without per-jar spam",coverage.size()==1&&coverage.get(0).contains("archives_parsed=164")&&coverage.get(0).contains("declarations=164"));
        var mismatch=new ConflictScanner(x->{},Map.of("owner","1","library","3"),"CLIENT").scan(List.of(good));
        check("incompatible dependency found",has(mismatch,"DEPENDENCY_VERSION_MISMATCH"));
        check("dependency mismatch names declaring and target mods",mismatch.findings().stream().anyMatch(f->f.kind().equals("DEPENDENCY_VERSION_MISMATCH")&&f.sources().equals(List.of("library","owner"))));
        check("missing mandatory dependency found",has(new ConflictScanner(x->{},Map.of("owner","1"),"CLIENT").scan(List.of(good)),"DEPENDENCY_MISSING"));
        check("empty resolved list makes no missing claims",!has(new ConflictScanner(x->{}).scan(List.of(good)),"DEPENDENCY_MISSING"));
        var optional=jar("optional",Map.of("META-INF/mods.toml",text(dep("missing","[1,)",false,"BOTH"))));
        check("missing optional dependency ignored",!has(new ConflictScanner(x->{},Map.of("owner","1"),"CLIENT").scan(List.of(optional)),"DEPENDENCY_MISSING"));
        var client=jar("client_only",Map.of("META-INF/mods.toml",text(dep("missing","[1,)",true,"CLIENT"))));
        check("client dependency not blamed on dedicated server",!has(new ConflictScanner(x->{},Map.of("owner","1"),"SERVER").scan(List.of(client)),"DEPENDENCY_MISSING"));
        check("client dependency checked on client",has(new ConflictScanner(x->{},Map.of("owner","1"),"CLIENT").scan(List.of(client)),"DEPENDENCY_MISSING"));
        var malformed=jar("malformed",Map.of("META-INF/mods.toml",text("[[dependencies.owner]\n")));
        var bad=new ConflictScanner(x->{},Map.of("owner","1")).scan(List.of(malformed));
        check("malformed TOML explicitly reported",has(bad,"DEPENDENCY_DECLARATION_UNREADABLE"));
        check("malformed TOML marks scan incomplete",!bad.complete());
        var platform=jar("platform",Map.of("META-INF/mods.toml",text(dep("forge","[48,)",true,"BOTH")+dep("minecraft","[1.21,)",true,"BOTH"))));
        var pr=new ConflictScanner(x->{},Map.of("forge","47.3.0","minecraft","1.20.1")).scan(List.of(platform));
        check("Forge and Minecraft constraints checked",pr.findings().stream().filter(f->f.kind().equals("DEPENDENCY_VERSION_MISMATCH")).count()==2);
        var multi=new ConflictScanner.ModArchive(good.path(),List.of("owner","second"));
        check("multi-mod archive attribution remains ambiguous",new ConflictScanner(x->{},Map.of("library","3")).scan(List.of(multi)).findings().stream().allMatch(f->f.sources().contains("archive[owner+second]")||!f.kind().equals("DEPENDENCY_VERSION_MISMATCH")));

        // Fabric metadata: dependencies and mixin configurations come from fabric.mod.json.
        var fabricArchive=jar("fowner",Map.of("fabric.mod.json",text(
                "{\"schemaVersion\":1,\"id\":\"fowner\",\"version\":\"1.0\",\"depends\":{\"library\":\">=1.2 <2\"}}")));
        var fabricOk=new ConflictScanner(x->{},Map.of("library","1.5"),"CLIENT").scan(List.of(fabricArchive));
        check("Fabric dependency descriptor parsed",!has(fabricOk,"DEPENDENCY_DECLARATION_UNREADABLE")&&fabricOk.complete());
        check("Fabric dependency predicate satisfied",!has(fabricOk,"DEPENDENCY_VERSION_MISMATCH"));
        var fabricBad=new ConflictScanner(x->{},Map.of("library","2.1"),"CLIENT").scan(List.of(fabricArchive));
        check("Fabric dependency predicate mismatch found",has(fabricBad,"DEPENDENCY_VERSION_MISMATCH"));
        check("Fabric mismatch names declaring and target mods",fabricBad.findings().stream().anyMatch(f->f.kind().equals("DEPENDENCY_VERSION_MISMATCH")&&f.sources().equals(List.of("fowner","library"))));
        var fabricMixin=jar("fmixin",Map.of(
                "fabric.mod.json",text("{\"schemaVersion\":1,\"id\":\"fmixin\",\"version\":\"1.0\",\"mixins\":[{\"config\":\"fmixin.mixins.json\"}]}"),
                "fmixin.mixins.json",text("{\"required\":true,\"package\":\"demo\",\"mixins\":[]}")));
        check("Fabric mixin config discovered from fabric.mod.json",!has(new ConflictScanner(x->{}).scan(List.of(fabricMixin)),"MIXIN_CONFIG_MISSING"));
        var fabricMissingMixin=jar("fmissing",Map.of(
                "fabric.mod.json",text("{\"schemaVersion\":1,\"id\":\"fmissing\",\"version\":\"1.0\",\"mixins\":[\"gone.mixins.json\"]}")));
        check("Fabric declared missing mixin config reported",has(new ConflictScanner(x->{}).scan(List.of(fabricMissingMixin)),"MIXIN_CONFIG_MISSING"));
    }
    private static void accessTransformers() throws Exception {
        String manifestA="Manifest-Version: 1.0\r\nFMLAT: META-INF/accesstransformer.cfg\r\n\r\n";
        String manifestB="Manifest-Version: 1.0\r\nFMLAT: META-INF/accesstransformer.cfg\r\n\r\n";
        var a=jar("at_public",Map.of("META-INF/MANIFEST.MF",text(manifestA),
                "META-INF/accesstransformer.cfg",text("# exposed by first mod\npublic net.minecraft.world.entity.Entity\n")));
        var b=jar("at_protected",Map.of("META-INF/MANIFEST.MF",text(manifestB),
                "META-INF/accesstransformer.cfg",text("protected net.minecraft.world.entity.Entity\n")));
        var conflict=new ConflictScanner(x->{ }).scan(List.of(a,b));
        check("incompatible access transformers on the same class are detected",has(conflict,"ACCESS_TRANSFORMER_CONFLICT"));
        check("access transformer conflict identifies both mods",conflict.findings().stream().anyMatch(f->f.kind().equals("ACCESS_TRANSFORMER_CONFLICT")
                &&f.sources().equals(List.of("at_protected","at_public"))));
        var same=jar("at_same",Map.of("META-INF/MANIFEST.MF",text(manifestB),
                "META-INF/accesstransformer.cfg",text("public net.minecraft.world.entity.Entity\n")));
        check("identical access transformer directives are not reported as conflicts",
                !has(new ConflictScanner(x->{ }).scan(List.of(a,same)),"ACCESS_TRANSFORMER_CONFLICT"));
        var missing=jar("at_missing",Map.of("META-INF/MANIFEST.MF",text("Manifest-Version: 1.0\r\nFMLAT: custom_at.cfg\r\n\r\n")));
        check("declared but absent access transformer config is reported",
                has(new ConflictScanner(x->{ }).scan(List.of(missing)),"ACCESS_TRANSFORMER_CONFIG_MISSING"));
        var pairLines=ConflictPresentation.lines(conflict.findings());
        check("access-transformer conflict appears in the two-mod warning summary",
                pairLines.stream().anyMatch(line->line.startsWith("CONFLICT_BETWEEN_MODS warning=ORANGE")
                        &&line.contains("kind=ACCESS_TRANSFORMER_CONFLICT")
                        &&line.contains("mod_a=at_protected")&&line.contains("mod_b=at_public")));
    }
    private static void severityBudget() throws Exception {
        ConflictScanner scanner=new ConflictScanner(x->{ });
        var add=ConflictScanner.class.getDeclaredMethod("add",String.class,ConflictFinding.Risk.class,
                ConflictFinding.Confidence.class,String.class,Collection.class,String.class,String.class);
        add.setAccessible(true);
        for(int i=0;i<10_000;i++) add.invoke(scanner,"ROUTINE_"+i,ConflictFinding.Risk.LOW,
                ConflictFinding.Confidence.DECLARED,"target:"+i,List.of("routine_mod"),"routine_only","not_a_failure");
        add.invoke(scanner,"LATE_CRITICAL",ConflictFinding.Risk.HIGH,ConflictFinding.Confidence.OBSERVED,
                "target:critical",List.of("alpha_mod","beta_mod"),"full_critical_evidence","must_be_preserved");
        ConflictScanner.Result result=scanner.scan(List.of());
        check("routine finding budget does not consume the severe-evidence reserve",
                result.findings().stream().anyMatch(f->f.kind().equals("LATE_CRITICAL")&&f.risk()==ConflictFinding.Risk.HIGH)
                        &&result.findings().size()==10_001&&result.complete());
    }
    private static void ranges() {
        check("exact Maven range accepted",Boolean.TRUE.equals(ConflictScanner.MavenRange.satisfies("[1.2.3]","1.2.3")));
        check("exact Maven range mismatch detected",Boolean.FALSE.equals(ConflictScanner.MavenRange.satisfies("[1.2.3]","1.2.4")));
        check("union Maven ranges accepted",Boolean.TRUE.equals(ConflictScanner.MavenRange.satisfies("(,1.0],[1.2,)","1.3")));
        check("gap between union bounds rejected",Boolean.FALSE.equals(ConflictScanner.MavenRange.satisfies("(,1.0],[1.2,)","1.1")));
        check("prerelease not treated as final",Boolean.FALSE.equals(ConflictScanner.MavenRange.satisfies("[1.2,)","1.2-beta")));
        check("release satisfies prerelease minimum",Boolean.TRUE.equals(ConflictScanner.MavenRange.satisfies("[1.2-beta,)","1.2")));
        check("bare recommended version not hard constraint",ConflictScanner.MavenRange.satisfies("1.2","2.0")==null);
        check("invalid range not invented mismatch",ConflictScanner.MavenRange.satisfies("[broken","1.2")==null);
        check("unresolved version placeholder not compared",ConflictScanner.MavenRange.satisfies("[1,)","${file.jarVersion}")==null);
        check("exact Fabric predicate accepted",Boolean.TRUE.equals(ConflictScanner.FabricRange.satisfies("1.2.3","1.2.3")));
        check("Fabric comparator range accepted",Boolean.TRUE.equals(ConflictScanner.FabricRange.satisfies(">=1.20 <1.21","1.20.1")));
        check("Fabric comparator upper bound rejected",Boolean.FALSE.equals(ConflictScanner.FabricRange.satisfies(">=1.20 <1.21","1.21")));
        check("Fabric tilde range accepted",Boolean.TRUE.equals(ConflictScanner.FabricRange.satisfies("~1.20.1","1.20.9")));
        check("Fabric tilde upper bound rejected",Boolean.FALSE.equals(ConflictScanner.FabricRange.satisfies("~1.20.1","1.21.0")));
        check("Fabric caret upper bound rejected",Boolean.FALSE.equals(ConflictScanner.FabricRange.satisfies("^1.20","2.0")));
        check("Fabric wildcard accepted",Boolean.TRUE.equals(ConflictScanner.FabricRange.satisfies("1.20.x","1.20.4")));
        check("Fabric any is not a constraint",ConflictScanner.FabricRange.satisfies("*","1.0")==null);
        check("Fabric unsupported union not guessed",ConflictScanner.FabricRange.satisfies("1.2 || 1.3","1.2")==null);
    }
    private static byte[] clazz(int value) {
        ClassWriter w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"demo/shared/Helper",null,"java/lang/Object",null);
        w.visitField(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC|Opcodes.ACC_FINAL,"VERSION","I",null,value).visitEnd();w.visitEnd();return w.toByteArray();
    }
    private static void duplicateClasses() throws Exception {
        var a=jar("class_a",Map.of("demo/shared/Helper.class",clazz(1)));
        var b=jar("class_b",Map.of("demo/shared/Helper.class",clazz(2)));
        var same=jar("class_same",Map.of("demo/shared/Helper.class",clazz(1)));
        var result=new ConflictScanner(x->{}).scan(List.of(a,b));
        check("different duplicate class bytes found",has(result,"DUPLICATE_CLASS_DEFINITION"));
        check("duplicate class participants precise",result.findings().stream().anyMatch(f->f.sources().equals(List.of("class_a","class_b"))));
        check("duplicate class not called confirmed root cause",result.findings().stream().allMatch(f->f.line().contains("root_cause_confirmed=false")));
        var identical=new ConflictScanner(x->{}).scan(List.of(a,same));
        check("identical class copies distinguished",has(identical,"IDENTICAL_CLASS_COPY")&&!has(identical,"DUPLICATE_CLASS_DEFINITION"));
        check("identical class copies normal risk",identical.findings().stream().allMatch(f->f.risk()==ConflictFinding.Risk.LOW));
        check("same archive deduplicated in class index",new ConflictScanner(x->{}).scan(List.of(a,a)).findings().isEmpty());
        var mr=jar("multi_release",Map.of("META-INF/versions/17/demo/shared/Helper.class",clazz(2)));
        check("multi-release entry not conflated with base class",!has(new ConflictScanner(x->{}).scan(List.of(a,mr)),"DUPLICATE_CLASS_DEFINITION"));
    }
    private static final class View implements ConflictResourceAudit.View {
        final Map<String,ConflictResourceAudit.Blob> blobs=new TreeMap<>();
        void put(String id,String json){blobs.put(id,new ConflictResourceAudit.Blob(){public String pack(){return "demo_pack";}public InputStream open(){return new ByteArrayInputStream(text(json));}});}
        public Optional<ConflictResourceAudit.Blob> find(String id){return Optional.ofNullable(blobs.get(id));}
        public Map<String,List<ConflictResourceAudit.Blob>> stacks(String folder,String suffix){Map<String,List<ConflictResourceAudit.Blob>> out=new TreeMap<>();blobs.forEach((id,b)->{if(id.contains(":"+folder+"/")&&id.endsWith(suffix))out.put(id,List.of(b));});return out;}
    }
    private static void resources() {
        View v=new View();v.put("demo:models/block/template.json","{\"textures\":{\"particle\":\"#surface\"}}");
        v.put("demo:models/block/concrete.json","{\"parent\":\"demo:block/template\",\"textures\":{\"surface\":\"demo:block/surface\"}}");
        v.put("demo:textures/block/surface.png","exists");
        List<ConflictFinding> f=new ArrayList<>();new ConflictResourceAudit(v,f::add).run(true);
        check("parent template explicitly deferred",f.stream().anyMatch(x->x.kind().equals("MODEL_TEMPLATE_DEFERRED")));
        check("abstract parent texture variable not falsely unresolved",f.stream().noneMatch(x->x.kind().equals("TEXTURE_VARIABLE_UNRESOLVED")));
        check("concrete child texture inheritance resolved",f.stream().noneMatch(x->x.kind().equals("TEXTURE_REFERENCE_MISSING")));
        View custom=new View();custom.put("demo:models/base.json","{\"loader\":\"demo:dynamic\"}");custom.put("demo:models/child.json","{\"parent\":\"demo:base\",\"textures\":{\"a\":\"#not_vanilla\"}}");
        List<ConflictFinding> cf=new ArrayList<>();new ConflictResourceAudit(custom,cf::add).run(true);
        check("custom parent chain reported as skipped",cf.stream().anyMatch(x->x.kind().equals("CUSTOM_MODEL_CHAIN_SKIPPED")));
        check("custom parent semantics not falsely blamed",cf.stream().noneMatch(x->x.kind().equals("TEXTURE_VARIABLE_UNRESOLVED")));
        View inherited = new View();
        inherited.put("demo:models/block/face_parent.json","{\"elements\":[{\"faces\":{\"north\":{\"texture\":\"#absent\"}}}]}");
        inherited.put("demo:models/item/face_child.json","{\"parent\":\"demo:block/face_parent\"}");
        List<ConflictFinding> inheritedFindings = new ArrayList<>();
        new ConflictResourceAudit(inherited,inheritedFindings::add).run(true);
        check("inherited face texture validated on concrete child",inheritedFindings.stream().anyMatch(x->x.kind().equals("TEXTURE_VARIABLE_UNRESOLVED")&&x.target().contains("face_child")));
        View realMissing=new View();realMissing.put("demo:models/item/missing.json","{\"textures\":{\"layer0\":\"demo:item/absent\"}}");
        List<ConflictFinding> mf=new ArrayList<>();new ConflictResourceAudit(realMissing,mf::add).run(true);
        check("real effective missing texture still detected",mf.stream().anyMatch(x->x.kind().equals("TEXTURE_REFERENCE_MISSING")));
    }
    private static void serverResourceReferences() {
        View v=new View();
        v.put("demo:tags/items/base.json","{\"values\":[\"#demo:missing_tag\",{\"id\":\"#demo:optional_tag\",\"required\":false}]} ");
        v.put("demo:advancements/root.json","{\"display\":{}} ");
        v.put("demo:advancements/child.json","{\"parent\":\"demo:absent_parent\",\"rewards\":{\"recipes\":[\"demo:absent_recipe\"]}} ");
        v.put("demo:recipes/broken.json","{\"type\":\"minecraft:crafting_shaped\",\"pattern\":[]} ");
        v.put("demo:loot_tables/main.json","{\"pools\":[{\"entries\":[{\"type\":\"minecraft:loot_table\",\"name\":\"demo:absent_loot\"}]}]} ");
        List<ConflictFinding> findings=new ArrayList<>();new ConflictResourceAudit(v,findings::add).run(false);
        check("missing tag-to-tag reference detected",findings.stream().anyMatch(f->f.kind().equals("TAG_REFERENCE_MISSING")&&f.target().equals("demo:tags/items/missing_tag.json")));
        check("optional tag reference is not reported missing",findings.stream().noneMatch(f->f.kind().equals("TAG_REFERENCE_MISSING")&&f.target().contains("optional_tag")));
        check("missing advancement parent detected",findings.stream().anyMatch(f->f.kind().equals("ADVANCEMENT_PARENT_MISSING")));
        check("missing advancement reward recipe detected",findings.stream().anyMatch(f->f.kind().equals("ADVANCEMENT_RECIPE_MISSING")));
        check("known vanilla recipe structure validated",findings.stream().anyMatch(f->f.kind().equals("RECIPE_SCHEMA_INVALID")));
        check("missing nested loot-table link detected",findings.stream().anyMatch(f->f.kind().equals("LOOT_TABLE_REFERENCE_MISSING")));
    }
    private static void presentation() {
        List<ConflictFinding> findings=new ArrayList<>();
        for(int i=0;i<300;i++) findings.add(new ConflictFinding("NOISY",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.DECLARED,"demo:"+i,List.of("a"),"template","not_a_failure"));
        for(int i=0;i<12;i++) findings.add(new ConflictFinding("SERIOUS",ConflictFinding.Risk.HIGH,ConflictFinding.Confidence.OBSERVED,"demo:"+i,List.of("a","b"),"different_bytes","not_a_failure"));
        for(int i=0;i<2;i++) findings.add(new ConflictFinding("CRITICAL_CASE",ConflictFinding.Risk.HIGH,ConflictFinding.Confidence.OBSERVED,
                "critical:"+i,List.of("alpha_mod","beta_mod"),"complete_stack_and_bytes="+i,"full_forensic_required"));
        findings.add(new ConflictFinding("DEPENDENCY_VERSION_MISMATCH",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                "shared_api",List.of("alpha_mod","beta_mod"),"declared_range=[2,),loaded_version=1","version_mismatch"));
        for(int i=0;i<25;i++) findings.add(new ConflictFinding("TEXTURE_REFERENCE_MISSING",ConflictFinding.Risk.MEDIUM,ConflictFinding.Confidence.OBSERVED,
                "demo:textures/block/missing_"+i+".png",List.of("mod:demo_owner"),"referenced_by=demo:models/block/sample.json","not_render_proof"));
        for(int i=0;i<14;i++) findings.add(new ConflictFinding("MIXIN_REFMAP_UNAVAILABLE",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.UNKNOWN,
                "mixins/refmap_"+i+".json",List.of("mod:demo_owner"),"declared_refmap_not_found","dev_or_unmapped_context_possible_no_apply_failure_proven"));
        for(int i=0;i<9;i++) findings.add(new ConflictFinding("MIXIN_OVERLAP",ConflictFinding.Risk.LOW,ConflictFinding.Confidence.POTENTIAL,
                "demo/Target#tick"+i,List.of("alpha_mod","beta_mod"),"different_handlers","runtime_apply_unknown"));
        var lines=ConflictPresentation.lines(findings);
        check("all 300 distinct low risk targets preserved",lines.stream().filter(x->x.startsWith("CONFLICT_FINDING warning=YELLOW kind=NOISY ")).count()==300);
        check("last low risk target retained",lines.stream().anyMatch(x->x.contains("target=demo:299")));
        check("all high-risk details preserved",lines.stream().filter(x->x.startsWith("CONFLICT_FINDING warning=RED kind=SERIOUS ")).count()==12);
        check("all critical details remain complete and red",lines.stream().filter(x->x.startsWith("CONFLICT_FINDING warning=RED kind=CRITICAL_CASE ")).count()==2
                &&lines.stream().filter(x->x.startsWith("CONFLICT_FINDING warning=RED kind=CRITICAL_CASE ")).allMatch(x->x.contains("complete_stack_and_bytes")));
        check("dependency mismatch between two mods is grouped as pair interaction",lines.stream().anyMatch(x->x.startsWith("CONFLICT_BETWEEN_MODS warning=ORANGE")
                &&x.contains("kind=DEPENDENCY_VERSION_MISMATCH")&&x.contains("mod_a=alpha_mod")&&x.contains("mod_b=beta_mod")));
        check("all missing assets owners retained",lines.stream().filter(x->x.startsWith("CONFLICT_FINDING ")&&x.contains("kind=TEXTURE_REFERENCE_MISSING")&&x.contains("owner=mod:demo_owner")).count()==25);
        check("all missing refmaps owners retained",lines.stream().filter(x->x.startsWith("CONFLICT_FINDING ")&&x.contains("kind=MIXIN_REFMAP_UNAVAILABLE")&&x.contains("owner=mod:demo_owner")).count()==14);
        check("low-risk mod-pair conflicts remain recorded",lines.stream().anyMatch(x->x.startsWith("CONFLICT_BETWEEN_MODS warning=YELLOW")&&x.contains("mod_a=alpha_mod")&&x.contains("mod_b=beta_mod")&&x.contains("kind=MIXIN_OVERLAP")));
        check("warning levels map to three severities",ConflictPresentation.warning(ConflictFinding.Risk.LOW).equals("YELLOW")
                &&ConflictPresentation.warning(ConflictFinding.Risk.MEDIUM).equals("ORANGE")
                &&ConflictPresentation.warning(ConflictFinding.Risk.HIGH).equals("RED"));
        check("serious evidence line contains full target",lines.stream().filter(x->x.startsWith("CONFLICT_FINDING warning=RED kind=SERIOUS ")).allMatch(x->x.contains("different_bytes")));
        check("summary does not turn observations into confirmed conflicts",lines.stream().filter(x->x.startsWith("CONFLICT_KIND_SUMMARY")).allMatch(x->x.contains("observations_are_not_all_confirmed_conflicts")));
        check("wrapped missing class classified", "RUNTIME_LINKAGE_FAILURE".equals(ConflictLogObserver.classify("demo", "plugin failed",new RuntimeException(new ClassNotFoundException("demo.Missing")))));
        check("text-only missing linkage classified", "RUNTIME_LINKAGE_FAILURE".equals(ConflictLogObserver.classify("plugin", "java.lang.NoSuchMethodError: demo.Api.tick()",null)));
        check("ordinary plugin error not invented conflict",ConflictLogObserver.classify("plugin","Optional integration not installed",null)==null);
    }
    public static void main(String[] args) throws Exception {
        root=Files.createTempDirectory("lagsentinel-upgrade-");
        try {dependencies();accessTransformers();severityBudget();ranges();duplicateClasses();resources();serverResourceReferences();presentation();}
        finally {try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
        System.out.println("CONFLICT_UPGRADE_REGRESSION PASS checks="+checks);
    }
}
