package com.yaseen.lagsentinel;

import com.google.gson.JsonParser;
import org.objectweb.asm.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Real ASM-generated .class fixtures and in-memory effective resource packs; no Minecraft stubs here. */
public final class ConflictRegressionTest {
    private static int checks;
    private static Path root;
    public static void main(String[] args) throws Exception {
        root=Files.createTempDirectory("lagsentinel-conflicts-");
        try {
            testResources(); testMixins(); testCoremods(); testRegistry(); testEffectiveResources(); testLimits();
            testSafety(); testQuietArchiveScan();
            System.out.println("CONFLICT_REGRESSION PASS checks="+checks);
        }finally {
            try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
    }
    private static void check(String name,boolean pass){checks++;if(!pass)throw new AssertionError(name);System.out.println("PASS "+name);}
    private static Map<String,byte[]> content(String path,String text){Map<String,byte[]> out=new LinkedHashMap<>();out.put(path,text.getBytes(StandardCharsets.UTF_8));return out;}
    private static ConflictScanner.ModArchive jar(String name,Map<String,byte[]> entries) throws IOException {
        Path path=root.resolve(name+".jar");
        try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(path))){for(var e:entries.entrySet()){
            out.putNextEntry(new ZipEntry(e.getKey()));out.write(e.getValue());out.closeEntry();}}
        return new ConflictScanner.ModArchive(path,List.of(name));
    }
    private static List<ConflictFinding> scan(ConflictScanner.ModArchive... inputs){return new ConflictScanner(x->{}).scan(List.of(inputs)).findings();}
    private static Optional<ConflictFinding> find(List<ConflictFinding> fs,String kind){return fs.stream().filter(f->f.kind().equals(kind)).findFirst();}
    private static void testResources() throws Exception {
        String path="data/demo/recipes/tool.json";
        var a=jar("recipe_a",content(path,"{\"type\":\"minecraft:crafting_shapeless\"}"));
        var b=jar("recipe_b",content(path,"{\"type\":\"minecraft:crafting_shapeless\"}"));
        check("identical recipes normal",find(scan(a,b),"IDENTICAL_RESOURCE").orElseThrow().risk()==ConflictFinding.Risk.LOW);
        var c=jar("recipe_c",content(path,"{\"type\":\"minecraft:smelting\"}"));
        ConflictFinding f=find(scan(a,c),"RESOURCE_OVERRIDE").orElseThrow();
        check("different recipe medium",f.risk()==ConflictFinding.Risk.MEDIUM);
        check("overlap records exact participants",f.sources().equals(List.of("recipe_a","recipe_c")));
        check("overlap does not claim root cause",f.line().contains("root_cause_confirmed=false"));
        check("same archive not compared to itself",scan(a,a).isEmpty());
        var tagA=jar("tag_a",content("data/demo/tags/items/tool.json","{\"values\":[\"demo:a\"]}"));
        var tagB=jar("tag_b",content("data/demo/tags/items/tool.json","{\"values\":[\"demo:b\"]}"));
        check("tags merge normal",find(scan(tagA,tagB),"TAG_OVERLAP").orElseThrow().risk()==ConflictFinding.Risk.LOW);
        var tagC=jar("tag_c",content("data/demo/tags/items/tool.json","{\"replace\":true,\"values\":[]}"));
        check("replace tag medium",find(scan(tagA,tagC),"TAG_OVERLAP").orElseThrow().risk()==ConflictFinding.Risk.MEDIUM);
        var broken=jar("broken_json",content("data/demo/recipes/bad.json","{ broken"));
        check("malformed json recorded",find(scan(broken),"INVALID_JSON").isPresent());
        var texture=jar("bad_texture",content("assets/demo/textures/item/bad.png","not_png"));
        check("bad png header recorded",find(scan(texture),"TEXTURE_STRUCTURE_INVALID").isPresent());
    }
    private static byte[] mixin(String className,String type,String selector,String target,boolean cancellable,String atTarget) {
        ClassWriter w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,className,null,"java/lang/Object",null);
        AnnotationVisitor mix=w.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;",false);
        AnnotationVisitor vals=mix.visitArray("targets");vals.visit(null,target);vals.visitEnd();mix.visitEnd();
        String method=type.equals("Overwrite")?"tick":"hook";
        MethodVisitor m=w.visitMethod(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,method,"()V",null,null);
        AnnotationVisitor a=m.visitAnnotation("Lorg/spongepowered/asm/mixin/"+(type.equals("Overwrite")?"":"injection/")+type+";",true);
        if(!type.equals("Overwrite")) {
            AnnotationVisitor list=a.visitArray("method");list.visit(null,selector);list.visitEnd();
            AnnotationVisitor at=a.visitAnnotation("at","Lorg/spongepowered/asm/mixin/injection/At;");
            at.visit("value",type.equals("Redirect")?"INVOKE":"HEAD");if(atTarget!=null)at.visit("target",atTarget);at.visitEnd();
            if(cancellable)a.visit("cancellable",true);
        }
        a.visitEnd();m.visitCode();m.visitInsn(Opcodes.RETURN);m.visitMaxs(0,0);m.visitEnd();w.visitEnd();return w.toByteArray();
    }
    private static ConflictScanner.ModArchive patch(String name,String type,String selector,String target,boolean cancellable,String atTarget,boolean plugin) throws IOException {
        Map<String,byte[]> map=content("META-INF/MANIFEST.MF","Manifest-Version: 1.0\r\nMixinConfigs: mixins.json\r\n\r\n");
        map.put("mixins.json",("{\"package\":\"fixture\",\"mixins\":[\""+name+"\"]"+(plugin?",\"plugin\":\"fixture.Plugin\"":"")+"}").getBytes(StandardCharsets.UTF_8));
        map.put("fixture/"+name+".class",mixin("fixture/"+name,type,selector,target,cancellable,atTarget));return jar(name,map);
    }
    private static void testMixins() throws Exception {
        var a=patch("inject_a","Inject","tick()V","demo.Target",false,null,false);
        var b=patch("inject_b","Inject","tick()V","demo.Target",false,null,false);
        check("ordinary inject overlap normal",find(scan(a,b),"MIXIN_OVERLAP").orElseThrow().risk()==ConflictFinding.Risk.LOW);
        var c=patch("cancel_c","Inject","tick()V","demo.Target",true,null,false);
        check("cancellable inject medium",find(scan(a,c),"MIXIN_OVERLAP").orElseThrow().risk()==ConflictFinding.Risk.MEDIUM);
        var o1=patch("overwrite_a","Overwrite","tick()V","demo.Target",false,null,false);
        var o2=patch("overwrite_b","Overwrite","tick()V","demo.Target",false,null,false);
        check("double overwrite high potential risk not critical",find(scan(o1,o2),"MIXIN_OVERLAP").orElseThrow().risk()==ConflictFinding.Risk.HIGH);
        check("overwrite remains declared not proven failure",find(scan(o1,o2),"MIXIN_OVERLAP").orElseThrow().confidence()==ConflictFinding.Confidence.DECLARED);
        var r1=patch("redirect_a","Redirect","tick()V","demo.Target",false,"Ldemo/Call;run()V",false);
        var r2=patch("redirect_b","Redirect","tick()V","demo.Target",false,"Ldemo/Call;run()V",false);
        check("same redirect anchor high",find(scan(r1,r2),"MIXIN_OVERLAP").orElseThrow().risk()==ConflictFinding.Risk.HIGH);
        var r3=patch("redirect_c","Redirect","tick()V","demo.Target",false,"Ldemo/Other;run()V",false);
        check("different redirect anchors not high",find(scan(r1,r3),"MIXIN_OVERLAP").orElseThrow().risk()!=ConflictFinding.Risk.HIGH);
        var overload=patch("overload_a","Inject","tick(I)V","demo.Target",false,null,false);
        check("distinct descriptors not conflated",find(scan(a,overload),"MIXIN_OVERLAP").isEmpty());
        var dynamic=patch("plugin_a","Inject","tick()V","demo.Target",false,null,true);
        check("plugin overlap only potential",find(scan(a,dynamic),"MIXIN_OVERLAP").orElseThrow().confidence()==ConflictFinding.Confidence.POTENTIAL);
        check("name-only selector uncertain",ConflictScanner.selectorOverlap("tick","tick(I)V"));
        check("wildcard selector intersection",ConflictScanner.selectorOverlap("ti*","tick()V"));
        check("distinct functions no overlap",!ConflictScanner.selectorOverlap("work()V","tick()V"));
        var other=patch("other_class","Inject","tick()V","demo.Other",false,null,false);
        check("different target class independent",find(scan(a,other),"MIXIN_OVERLAP").isEmpty());
    }
    private static void testCoremods() throws Exception {
        Map<String,byte[]> a=content("META-INF/coremods.json","{\"x\":\"core.js\"}");
        a.put("core.js","function initializeCoreMod(){return {x:{target:{'type':'CLASS','name':'demo.Target'}}};}".getBytes(StandardCharsets.UTF_8));
        var x=jar("core_a",a);var y=jar("core_b",a);
        ConflictFinding overlap=find(scan(x,y),"COREMOD_TARGET_CANDIDATE_OVERLAP").orElseThrow();
        check("coremod literals only potential",overlap.confidence()==ConflictFinding.Confidence.POTENTIAL);
        check("coremod overlap not critical",overlap.risk()==ConflictFinding.Risk.MEDIUM);
    }
    private static byte[] registration(String name) {
        ClassWriter w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"fixture/Registry",null,"java/lang/Object",null);
        MethodVisitor m=w.visitMethod(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"init","()V",null,null);m.visitCode();
        m.visitInsn(Opcodes.ACONST_NULL);m.visitLdcInsn(name);
        m.visitInvokeDynamicInsn("get","()Ljava/util/function/Supplier;",new Handle(Opcodes.H_INVOKESTATIC,"fixture/Factory","bootstrap","()Ljava/lang/invoke/CallSite;",false));
        m.visitMethodInsn(Opcodes.INVOKEVIRTUAL,"net/minecraftforge/registries/DeferredRegister","register","(Ljava/lang/String;Ljava/util/function/Supplier;)Ljava/lang/Object;",false);
        m.visitInsn(Opcodes.POP);m.visitInsn(Opcodes.RETURN);m.visitMaxs(3,0);m.visitEnd();w.visitEnd();return w.toByteArray();
    }
    private static void testRegistry() throws Exception {
        var a=jar("registry_a",Map.of("fixture/Registry.class",registration("tool")));
        var b=jar("registry_b",Map.of("fixture/Registry.class",registration("tool")));
        ConflictFinding f=find(scan(a,b),"REGISTRY_LITERAL_OVERLAP").orElseThrow();
        check("registry literal same not duplicate id",f.confidence()==ConflictFinding.Confidence.UNKNOWN);
        check("registry literal no alarm",f.risk()==ConflictFinding.Risk.LOW);
        check("namespace limitation explicit",f.limitation().contains("namespace"));
    }
    private record Blob(String pack,byte[] bytes) implements ConflictResourceAudit.Blob {
        public InputStream open(){return new ByteArrayInputStream(bytes);}
    }
    private static class View implements ConflictResourceAudit.View {
        final Map<String,List<ConflictResourceAudit.Blob>> content=new TreeMap<>();
        void put(String id,String text){content.put(id,List.of(new Blob("test_pack",text.getBytes(StandardCharsets.UTF_8))));}
        public Map<String,List<ConflictResourceAudit.Blob>> stacks(String folder,String suffix) {
            Map<String,List<ConflictResourceAudit.Blob>> out=new TreeMap<>();content.forEach((id,blobs)->{
                if(id.contains(":"+folder+"/")&&id.endsWith(suffix))out.put(id,blobs);});return out;
        }
        public Optional<ConflictResourceAudit.Blob> find(String id){List<ConflictResourceAudit.Blob> b=content.get(id);return b==null?Optional.empty():Optional.of(b.get(b.size()-1));}
    }
    private static List<ConflictFinding> audit(View view,boolean client){List<ConflictFinding> out=new ArrayList<>();new ConflictResourceAudit(view,out::add).run(client);return out;}
    private static void testEffectiveResources() {
        View v=new View();v.put("demo:models/item/tool.json","{\"parent\":\"item/generated\",\"textures\":{\"layer0\":\"demo:item/tool\"}}");
        v.put("minecraft:models/item/generated.json","{\"parent\":\"builtin/generated\"}");
        List<ConflictFinding> fs=audit(v,true);
        check("effective missing texture found",find(fs,"TEXTURE_REFERENCE_MISSING").isPresent());
        check("builtin parent not flagged",find(fs,"MODEL_PARENT_MISSING").isEmpty());
        check("missing texture not pixel claim",find(fs,"TEXTURE_REFERENCE_MISSING").orElseThrow().limitation().contains("pink_black"));
        v.put("demo:textures/item/tool.png","stub");
        check("present texture reference not missing",find(audit(v,true),"TEXTURE_REFERENCE_MISSING").isEmpty());
        check("invalid effective png found",find(audit(v,true),"ACTIVE_TEXTURE_INVALID").isPresent());
        View alias=new View();alias.put("demo:models/item/a.json","{\"textures\":{\"a\":\"#b\",\"b\":\"#a\"}}");
        check("texture alias cycles found",find(audit(alias,true),"TEXTURE_VARIABLE_CYCLE").isPresent());
        View parent=new View();parent.put("demo:models/a.json","{\"parent\":\"demo:b\"}");parent.put("demo:models/b.json","{\"parent\":\"demo:a\"}");
        check("parent cycle found",find(audit(parent,true),"MODEL_PARENT_CYCLE").isPresent());
        View custom=new View();custom.put("demo:models/custom.json","{\"loader\":\"demo:dynamic\",\"textures\":{\"x\":\"demo:generated\"}}");
        check("custom loader not accused",find(audit(custom,true),"TEXTURE_REFERENCE_MISSING").isEmpty());
        View stacks=new View();
        stacks.content.put("demo:recipes/tool.json",List.of(new Blob("low","{\"x\":1}".getBytes()),new Blob("high","{\"x\":2}".getBytes())));
        ConflictFinding f=find(audit(stacks,false),"ACTIVE_RESOURCE_STACK").orElseThrow();
        check("runtime active differing recipe medium",f.risk()==ConflictFinding.Risk.MEDIUM);
        check("actual top pack recorded",f.evidence().contains("top_pack=high"));
        stacks.content.put("demo:recipes/tool.json",List.of(new Blob("low","{}".getBytes()),new Blob("high","{}".getBytes())));
        check("active identical recipe normal",find(audit(stacks,false),"ACTIVE_RESOURCE_STACK").orElseThrow().risk()==ConflictFinding.Risk.LOW);
        View tags=new View();tags.put("demo:tags/items/tool.json","{\"replace\":true,\"values\":[]}");
        check("active tag replace observed",find(audit(tags,false),"ACTIVE_TAG_REPLACE").isPresent());
        check("model resource id",ConflictResourceAudit.modelId("demo:item/tool").equals("demo:models/item/tool.json"));
        check("invalid resource id rejected",ConflictResourceAudit.textureId("Bad:../foo")==null);
    }
    private static void testLimits() throws Exception {
        var a=jar("oversized",Map.of("data/demo/recipes/large.json",new byte[4*1024*1024+1]));
        ConflictScanner.Result result=new ConflictScanner(x->{}).scan(List.of(a));
        check("oversized entry explicit partial",!result.complete());
        check("oversized entry budget record",find(result.findings(),"SCAN_LIMIT").isPresent());
        var missing=new ConflictScanner.ModArchive(root.resolve("does-not-exist.jar"),List.of("absent"));
        check("unreadable archive not clean",!new ConflictScanner(x->{}).scan(List.of(missing)).complete());
    }
    private static void testQuietArchiveScan() throws Exception {
        List<ConflictScanner.ModArchive> inputs = new ArrayList<>();
        for (int i=0; i<400; i++) inputs.add(jar("quiet_"+i, Map.of()));
        List<String> progress = new ArrayList<>();
        ConflictScanner.Result result = new ConflictScanner(progress::add).scan(inputs);
        check("400 archives counted without per-archive progress", result.archives()==400);
        check("healthy archive scan does not repeat mod names", progress.isEmpty());
        check("healthy archive scan does not fabricate findings", result.findings().isEmpty());
        check("quiet archive scan completes", result.complete());
        ConflictScanner.ModArchive bad = jar("quiet_invalid", content("data/demo/recipes/bad.json", "{ malformed"));
        List<ConflictFinding> fs = new ConflictScanner(progress::add).scan(List.of(bad)).findings();
        check("quiet mode preserves actual archive error", find(fs,"INVALID_JSON").isPresent());
        check("actual archive error retains diagnostic source", find(fs,"INVALID_JSON").orElseThrow().sources().contains("quiet_invalid"));
    }
    private static void testSafety() {
        String value=ConflictFinding.safe("mod\nFAKE event=x\t|evil");
        check("log fields prevent newline injection",!value.contains("\n")&&!value.contains("=")&&!value.contains("|"));
        check("null safe",ConflictFinding.safe(null).equals("none"));
        byte[] png=java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        check("valid png chunk structure accepted",ConflictScanner.validPngStructure(png));
        png[40]^=1;
        check("corrupt png crc rejected",!ConflictScanner.validPngStructure(png));
    }
}
