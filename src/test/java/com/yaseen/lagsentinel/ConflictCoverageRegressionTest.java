package com.yaseen.lagsentinel;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.objectweb.asm.*;

/** Patch5 practical fixtures against production code; does not boot Minecraft. */
public final class ConflictCoverageRegressionTest {
    private static Path root; private static int checks;
    private static void check(String label,boolean ok){checks++;if(!ok)throw new AssertionError(label);System.out.println("PASS "+label);}
    private static byte[] text(String v){return v.getBytes(StandardCharsets.UTF_8);}
    private static byte[] zip(Map<String,byte[]> files)throws IOException{
        ByteArrayOutputStream b=new ByteArrayOutputStream();try(var z=new ZipOutputStream(b)){for(var e:files.entrySet()){z.putNextEntry(new ZipEntry(e.getKey()));z.write(e.getValue());z.closeEntry();}}return b.toByteArray();
    }
    private static ConflictScanner.ModArchive jar(String id,Map<String,byte[]> files)throws IOException{
        Path p=root.resolve(id+".jar");Files.write(p,zip(files));return new ConflictScanner.ModArchive(p,List.of(id));
    }
    private static boolean has(ConflictScanner.Result r,String kind){return r.findings().stream().anyMatch(f->f.kind().equals(kind));}
    private static void archives()throws Exception{
        byte[] inner=zip(Map.of("data/demo/recipes/a.json",text("{}")));
        var outer=jar("outer",Map.of("META-INF/jarjar/inner.jar",inner));
        try(var fs=FileSystems.newFileSystem(outer.path(),Map.of())){
            Path virtual=fs.getPath("/META-INF/jarjar/inner.jar");
            var nested=new ConflictScanner.ModArchive(virtual,List.of("nested"));
            var result=new ConflictScanner(x->{}).scan(List.of(nested));
            check("nested JAR on borrowed zip provider scanned",result.complete()&&result.entries()==1);
            check("nested scan never closes parent filesystem",fs.isOpen()&&Files.exists(virtual));
            var standalone=jar("standalone",Map.of("data/demo/recipes/a.json",text("{\"changed\":true}")));
            check("nested resource collision names both archives",new ConflictScanner(x->{}).scan(List.of(nested,standalone)).findings().stream().anyMatch(f->f.kind().equals("RESOURCE_OVERRIDE")&&f.sources().equals(List.of("nested","standalone"))));
        }
        Path dir=root.resolve("dev");Files.createDirectories(dir.resolve("data/demo/recipes"));Files.writeString(dir.resolve("data/demo/recipes/dev.json"),"{}");
        check("development directory supported",new ConflictScanner(x->{}).scan(List.of(new ConflictScanner.ModArchive(dir,List.of("dev")))).complete());
        byte[] media=new byte[5*1024*1024];Arrays.fill(media,(byte)7);
        var a=jar("media_a",Map.of("assets/demo/sounds/long.ogg",media));media[media.length-1]=8;
        var b=jar("media_b",Map.of("assets/demo/sounds/long.ogg",media));
        var r=new ConflictScanner(x->{}).scan(List.of(a,b));
        check("OGG above former 4MB cap streamed completely",r.complete());
        check("large OGG differing tail detected",has(r,"RESOURCE_OVERRIDE"));
        var scanner=new ConflictScanner(x->{},Map.of("dev","7.1"));scanner.scan(List.of(new ConflictScanner.ModArchive(dir,List.of("dev"))));
        check("scanner runtime index carries actual resolved versions",scanner.runtimeIndex().fields("",List.of("dev")).contains("dev@7.1"));
        check("streamed binary finding retains participants",r.findings().stream().anyMatch(f->f.sources().equals(List.of("media_a","media_b"))));
    }
    private static byte[] mixin(String name,String selector){
        ClassWriter w=new ClassWriter(0);w.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,"fixture/"+name,null,"java/lang/Object",null);
        AnnotationVisitor a=w.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;",false);AnnotationVisitor ts=a.visitArray("targets");ts.visit(null,"demo.Target");ts.visitEnd();a.visitEnd();
        MethodVisitor m=w.visitMethod(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"hook","()V",null,null);
        a=m.visitAnnotation("Lorg/spongepowered/asm/mixin/injection/Inject;",true);AnnotationVisitor methods=a.visitArray("method");methods.visit(null,selector);methods.visitEnd();AnnotationVisitor at=a.visitAnnotation("at","Lorg/spongepowered/asm/mixin/injection/At;");at.visit("value","HEAD");at.visitEnd();a.visitEnd();m.visitCode();m.visitInsn(Opcodes.RETURN);m.visitMaxs(0,0);m.visitEnd();w.visitEnd();return w.toByteArray();
    }
    private static ConflictScanner.ModArchive patch(String name,String selector,String section,String refmap)throws IOException{
        Map<String,byte[]> f=new HashMap<>();f.put("META-INF/MANIFEST.MF",text("Manifest-Version: 1.0\r\nMixinConfigs: mixins.json\r\n\r\n"));
        f.put("mixins.json",text("{\"package\":\"fixture\",\""+section+"\":[\""+name+"\"],\"refmap\":\"refmap.json\"}"));f.put("fixture/"+name+".class",mixin(name,selector));if(refmap!=null)f.put("refmap.json",text(refmap));return jar(name,f);
    }
    private static void mixins()throws Exception{
        var a=patch("mapped","tick()V","mixins","{\"data\":{\"searge\":{\"fixture/mapped\":{\"tick()V\":\"m_123_()V\"}}}}");
        var b=patch("obf","m_123_()V","mixins","{}");List<String> events=new ArrayList<>();
        var r=new ConflictScanner(events::add,Map.of(),"CLIENT").scan(List.of(a,b));
        check("named refmap data context selector correlated",has(r,"MIXIN_OVERLAP"));
        check("refmap candidates explicitly not runtime application",r.findings().stream().anyMatch(f->f.evidence().contains("refmap_candidates=true")&&f.evidence().contains("runtime_applied=unknown")));
        check("refmap coverage aggregate emitted",events.stream().anyMatch(e->e.contains("mapping_entries=1")));
        var client=patch("clientonly","tick()V","client","{}");
        check("client-only Mixin excluded on dedicated server",!has(new ConflictScanner(x->{},Map.of(),"SERVER").scan(List.of(a,client)),"MIXIN_OVERLAP"));
        check("client-only Mixin considered on client",has(new ConflictScanner(x->{},Map.of(),"CLIENT").scan(List.of(a,client)),"MIXIN_OVERLAP"));
        var missing=patch("missingmap","tick()V","mixins",null);r=new ConflictScanner(x->{}).scan(List.of(missing));
        check("missing refmap explicit unknown finding",r.findings().stream().anyMatch(f->f.kind().equals("MIXIN_REFMAP_UNAVAILABLE")&&f.confidence()==ConflictFinding.Confidence.UNKNOWN));
        check("missing refmap does not assert apply failure",r.findings().stream().noneMatch(f->f.risk()==ConflictFinding.Risk.HIGH));
    }
    private static final class View implements ConflictResourceAudit.View {
        final Map<String,List<ConflictResourceAudit.Blob>> all=new TreeMap<>();int opens,finds;
        void put(String id,String value,String pack){all.computeIfAbsent(id,k->new ArrayList<>()).add(new ConflictResourceAudit.Blob(){public String pack(){return pack;}public InputStream open(){opens++;return new ByteArrayInputStream(text(value));}});}
        public Optional<ConflictResourceAudit.Blob> find(String id){finds++;var l=all.get(id);return l==null?Optional.empty():Optional.of(l.get(l.size()-1));}
        public Map<String,List<ConflictResourceAudit.Blob>> stacks(String folder,String suffix){Map<String,List<ConflictResourceAudit.Blob>> out=new TreeMap<>();all.forEach((k,v)->{if(k.contains(":"+folder+"/")&&k.endsWith(suffix))out.put(k,v);});return out;}
    }
    private static void resources(){
        View v=new View();for(int i=0;i<20001;i++)v.put("demo:recipes/r"+i+".json","{}","low");v.put("demo:recipes/r0.json","{\"type\":\"demo:custom\"}","high");
        List<ConflictFinding> f=new ArrayList<>();ConflictResourceAudit audit=new ConflictResourceAudit(v,f::add);audit.run(false);
        check("more than 20000 distinct reads fully covered",audit.complete()&&audit.reads()==20002);
        check("effective parse reuses stack hash read",v.opens==20002);
        check("cache hits explicitly counted",audit.coverage().contains("cache_hits=1"));
        check("coverage no unvisited resources",audit.coverage().contains("unvisited=0"));
        check("batches reported",audit.coverage().contains("batches=79"));
        View obj=new View();obj.put("demo:models/item/obj.json","{\"loader\":\"forge:obj\",\"model\":\"demo:models/geometry.obj\"}","pack");f.clear();new ConflictResourceAudit(obj,f::add).run(true);
        check("explicit Forge OBJ missing geometry detected",f.stream().anyMatch(x->x.kind().equals("CUSTOM_GEOMETRY_REFERENCE_MISSING")));
        obj.put("demo:models/geometry.obj","not interpreted","pack");f.clear();new ConflictResourceAudit(obj,f::add).run(true);
        check("present OBJ not falsely missing",f.stream().noneMatch(x->x.kind().equals("CUSTOM_GEOMETRY_REFERENCE_MISSING")));
        obj.put("demo:models/item/dynamic.json","{\"loader\":\"demo:dynamic\"}","pack");f.clear();new ConflictResourceAudit(obj,f::add).run(true);
        check("unsupported dynamic loader clearly reported",f.stream().anyMatch(x->x.kind().equals("CUSTOM_LOADER_UNSUPPORTED")&&x.confidence()==ConflictFinding.Confidence.UNKNOWN));
    }
    private static void runtime(){
        var index=new ConflictRuntimeIndex(Map.of("demo/Helper.class",List.of("a","b")),Set.of("demo/Helper.class"),Map.of("a","1.2","b","2.3"));
        String s=index.fields("java.lang.NoClassDefFoundError: demo/Helper",List.of("a","b"));
        check("observed missing class correlates archive providers",s.contains("archive_providers=a,b"));
        check("observed missing class correlates differing definitions",s.contains("different_archive_definitions=true"));
        check("participants correlated with resolved versions",s.contains("participant_versions=a@1.2,b@2.3"));
        s=index.fields("java.lang.ClassNotFoundException: demo.Absent",List.of());
        check("absent provider never invented",s.contains("archive_providers=none ")&&s.contains("correlation_only=true"));
        check("actual Mixin application log classified","RUNTIME_MIXIN_APPLICATION_OBSERVED".equals(ConflictLogObserver.classify("mixin","Mixing fixture.Hook from mixins.json into demo.Target",null)));
        check("ordinary Mixin info not claimed applied",ConflictLogObserver.classify("mixin","Loaded config mixins.json",null)==null);
        s=index.fields("frame=demo.Helper#tick",List.of());
        check("exact stack owner matched to archive facts",s.contains("exact_symbol_archive_candidates=demo/Helper:a,b"));
        s=index.fields("frame=demo.Helpers#tick",List.of());
        check("similar class name not attributed to known class",s.contains("exact_symbol_archive_candidates=none"));
        s=new ConflictRuntimeIndex(Map.of(),Set.of(),Map.of(),false).fields("ClassNotFoundException: demo.Absent",List.of());
        check("partial static scan never reported complete",s.contains("static_index_complete=false"));
    }
    public static void main(String[] args)throws Exception{root=Files.createTempDirectory("lagsentinel-coverage-");try{archives();mixins();resources();runtime();}finally{try(var w=Files.walk(root)){for(Path p:w.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}System.out.println("CONFLICT_COVERAGE_REGRESSION PASS checks="+checks);}
}
