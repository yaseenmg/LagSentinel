package com.yaseen.lagsentinel;

import java.util.*;
import java.util.function.Function;
import java.util.regex.*;
import org.apache.logging.log4j.Level;

/** Snapshots values only. Never retains LogEvents or Throwables in the worker queue. */
final class ConflictEvidenceDetails {
    record Frame(int cause,int depth,StackTraceElement location) {}
    record Snapshot(String message,List<String> causes,List<Frame> frames,int omittedCauses,int omittedFrames,int omittedCharacters) {}
    static Snapshot snapshot(String message,Throwable error) {
        List<String> causes=new ArrayList<>();List<Frame> frames=new ArrayList<>();Set<Throwable> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        int omittedCauses=0,omittedFrames=0,omittedCharacters=Math.max(0,message.length()-65536);
        if(message.length()>65536)message=message.substring(0,65536);
        int causeCharacters=0;
        for(Throwable t=error;t!=null;t=t.getCause()) {
            if(!seen.add(t)){omittedCauses++;break;}
            if(causes.size()>=16){omittedCauses++;break;}
            int cause=causes.size();String detail=t.getClass().getName()+": "+String.valueOf(t.getMessage());
            int remaining=Math.max(0,32768-causeCharacters);
            if(detail.length()>remaining){omittedCharacters+=detail.length()-remaining;detail=detail.substring(0,remaining);}
            causeCharacters+=detail.length();causes.add(detail);
            StackTraceElement[] stack=t.getStackTrace();
            for(int i=0;i<stack.length;i++) {
                if(frames.size()<256)frames.add(new Frame(cause,i,stack[i]));else omittedFrames++;
            }
            for(Throwable suppressed:t.getSuppressed()) {
                // Explicit omission, never pretend suppressed exceptions were inspected.
                omittedCauses++;
            }
        }
        return new Snapshot(message,List.copyOf(causes),List.copyOf(frames),omittedCauses,omittedFrames,omittedCharacters);
    }
    static String kind(String base,String logger,String message,Level level) {
        if(base.equals("RUNTIME_LINKAGE_FAILURE") && !level.isMoreSpecificThan(Level.ERROR)
                && logger.toLowerCase(Locale.ROOT).contains("mixin") && message.toLowerCase(Locale.ROOT).contains("error loading class"))
            return "RUNTIME_OPTIONAL_CLASS_PROBE";
        return base;
    }
    static ConflictFinding.Risk risk(String kind,Level level) {
        if(kind.equals("RUNTIME_OPTIONAL_CLASS_PROBE")||kind.equals("RUNTIME_MIXIN_APPLICATION_OBSERVED"))return ConflictFinding.Risk.LOW;
        if(level==Level.FATAL)return ConflictFinding.Risk.HIGH;
        if(kind.equals("RUNTIME_RESOURCE_FAILURE"))return ConflictFinding.Risk.MEDIUM;
        return level.isMoreSpecificThan(Level.ERROR)?ConflictFinding.Risk.HIGH:ConflictFinding.Risk.MEDIUM;
    }
    static String assessment(String kind,Level level) {
        String status=kind.equals("RUNTIME_OPTIONAL_CLASS_PROBE")?"OPTIONAL_PROBE_OBSERVED"
                :kind.equals("RUNTIME_MIXIN_APPLICATION_OBSERVED")?"TRANSFORMATION_LOG_OBSERVED"
                :"LOADER_ERROR_OBSERVED";
        return " original_level="+level+" assessment="+status+" observation_confirmed=true two_mod_conflict_confirmed=false"
                +" fatal_log_observed="+(level==Level.FATAL)+" whole_game_failure_confirmed=false impact_scope="
                +(kind.equals("RUNTIME_OPTIONAL_CLASS_PROBE")?"unknown_optional_path":kind.equals("RUNTIME_RESOURCE_FAILURE")?"resource_load_attempt": "logged_operation_only");
    }
    static List<String> chunks(String id,String section,String raw) {
        return List.of("CONFLICT_DETAIL incident="+id+" section="+section+" part=1/1 text="+ConflictPresentation.escape(raw));
    }
    private static final Pattern ID=Pattern.compile("([a-z0-9_.-]+):([a-z0-9_./-]+)(?:#([^\\s:'\";,]+))?");
    record ResourceRef(String role,String id,String path,String namespace) {}
    static List<ResourceRef> resources(String message) {
        List<ResourceRef> out=new ArrayList<>();Set<String> seen=new HashSet<>();String lower=message.toLowerCase(Locale.ROOT);
        Matcher m=ID.matcher(message);boolean explicitLoad=lower.contains("unable to load model"),missingTexture=lower.contains("missing texture")||lower.contains("resolve texture");
        int loadTargetEnd=-1;
        while(m.find() && out.size()<64) {
            String ns=m.group(1),path=m.group(2);String role="resource_reference";
            if(path.equals("java") || ns.equals("java.lang"))continue;
            if(explicitLoad && loadTargetEnd<0){role="failed_model";loadTargetEnd=m.end();}
            else if(explicitLoad && lower.substring(0,m.start()).contains("referenced from"))role="referencing_model_or_blockstate";
            if(path.endsWith(".json")||path.endsWith(".png")||path.endsWith(".obj")||path.endsWith(".ogg"))role=path.contains("atlas/")?"atlas":"explicit_file";
            else if(missingTexture)role=lower.substring(0,m.start()).contains(".png:")?"missing_texture":"affected_model";
            String file=path;
            if(!file.matches(".*\\.(json|png|obj|ogg|mcmeta)$")) {
                if(role.equals("missing_texture"))file="textures/"+file+".png";
                else if(role.equals("failed_model"))file="models/"+(m.group(3)!=null && m.group(3).equals("inventory")?"item/":"")+file+".json";
                else file="unknown";
            }
            String archive=file.equals("unknown")?"unknown":"assets/"+ns+"/"+file;
            String id=ns+":"+path+(m.group(3)==null?"":"#"+m.group(3));
            if(seen.add(role+"|"+id))out.add(new ResourceRef(role,id,archive,ns));
        }
        return List.copyOf(out);
    }
    static String frame(Frame f,Function<String,String> ownership) {
        StackTraceElement s=f.location();
        return "cause="+f.cause()+" depth="+f.depth()+" class="+s.getClassName()+" method="+s.getMethodName()
                +" location="+s.getClassName()+"#"+s.getMethodName()+" source_file="+Objects.toString(s.getFileName(),"unknown")+" source_line="+s.getLineNumber()
                +" module="+Objects.toString(s.getModuleName(),"unknown")+" module_version="+Objects.toString(s.getModuleVersion(),"unknown")
                +" classloader="+Objects.toString(s.getClassLoaderName(),"unknown")+" native="+s.isNativeMethod()
                +" mod="+ownership.apply(s.getClassName())+" location_basis=runtime_stack invocation_type=unknown_from_stack_only";
    }
}
