package com.yaseen.lagsentinel;

import java.util.*;
import java.util.regex.*;

/** Immutable archive facts correlate with observed errors; no class loading, no inferred missing provider. */
final class ConflictRuntimeIndex {
    private static final Pattern SYMBOL=Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(?:[./][A-Za-z_$][A-Za-z0-9_$]*)+");
    private static final Pattern MISSING=Pattern.compile("(?:NoClassDefFoundError|ClassNotFoundException):\\s*([a-zA-Z_$][a-zA-Z0-9_$./]+)");
    private final Map<String,List<String>> owners;
    private final Set<String> differing;
    private final Map<String,String> versions;
    private final boolean complete;
    private final Map<String,List<String>> resourceOwners;
    private final Map<String,List<CallSite>> calls;
    private final boolean callsComplete;
    private final Map<String,String> archiveFiles;
    private Map<String,List<String>> resourceFingerprints=Map.of();
    record CallSite(String source,String callerClass,String callerMethod,String callerDescriptor,String sourceFile,int line,
                    String invocation,String targetClass,String targetMethod,String targetDescriptor) {}

    ConflictRuntimeIndex(Map<String,List<String>> owners,Set<String> differing,Map<String,String> versions) {
        this(owners,differing,versions,true);
    }
    ConflictRuntimeIndex(Map<String,List<String>> owners,Set<String> differing,Map<String,String> versions,boolean complete) {
        this(owners,differing,versions,complete,Map.of(),Map.of(),true,Map.of());
    }
    ConflictRuntimeIndex(Map<String,List<String>> owners,Set<String> differing,Map<String,String> versions,boolean complete,
                         Map<String,List<String>> resourceOwners,Map<String,List<CallSite>> calls,boolean callsComplete,Map<String,String> archiveFiles) {
        this.archiveFiles=Map.copyOf(archiveFiles);
        this.complete=complete;this.callsComplete=callsComplete;
        Map<String,List<String>> resources=new HashMap<>();resourceOwners.forEach((k,v)->resources.put(k,List.copyOf(v)));this.resourceOwners=Map.copyOf(resources);
        Map<String,List<CallSite>> sites=new HashMap<>();calls.forEach((k,v)->sites.put(k,List.copyOf(v)));this.calls=Map.copyOf(sites);
        Map<String,List<String>> copy=new HashMap<>();owners.forEach((k,v)->copy.put(k,List.copyOf(v)));
        this.owners=Map.copyOf(copy);this.differing=Set.copyOf(differing);this.versions=Map.copyOf(versions);
    }
    ConflictRuntimeIndex withResourceFingerprints(Map<String,List<String>> hashes) {
        Map<String,List<String>> copy=new HashMap<>();hashes.forEach((k,v)->copy.put(k,List.copyOf(v)));
        resourceFingerprints=Map.copyOf(copy);return this;
    }
    String matchingResourceFields(String path,String hash) {
        List<String> exact=resourceFingerprints.getOrDefault(path+"|"+hash,List.of());
        return " content_archive_candidates="+ConflictFinding.safe(String.join(",",exact))
                +" content_archive_files="+ConflictFinding.safe(String.join(",",exact.stream().map(mod->archiveFiles.getOrDefault(mod,"unknown")).toList()))
                +" content_match_basis=exact_path_and_sha256 content_match_is_not_pack_identity_proof=true";
    }
    String ownership(String className) {
        List<String> exact=owners.getOrDefault(className.replace('.','/')+".class",List.of());
        if(!exact.isEmpty())return ConflictFinding.safe(String.join(",",exact))+" archive_files="+ConflictFinding.safe(String.join(",",exact.stream().map(mod->archiveFiles.getOrDefault(mod,"unknown")).toList()))+" ownership_basis=exact_archive_class";
        String guessed=ModPackageIndex.modOfClassName(className);
        return guessed==null?"unknown ownership_basis=unresolved":ConflictFinding.safe(guessed)+" ownership_basis=package_candidate_not_proven";
    }
    String resourceFields(String path,String namespace) {
        List<String> exact=resourceOwners.getOrDefault(path,List.of());
        return " archive_path="+ConflictFinding.safe(path)+" archive_providers="+ConflictFinding.safe(String.join(",",exact))
                +" provider_archive_files="+ConflictFinding.safe(String.join(",",exact.stream().map(mod->archiveFiles.getOrDefault(mod,"unknown")).toList()))
                +" namespace="+ConflictFinding.safe(namespace)+" namespace_loaded_mod_candidate="+(versions.containsKey(namespace)?ConflictFinding.safe(namespace):"unknown")
                +" namespace_mod_loaded="+versions.containsKey(namespace)+" namespace_is_not_ownership_proof=true static_index_complete="+complete+" effective_pack=unknown_from_archive_index";
    }
    List<String> callDetails(List<ConflictEvidenceDetails.Frame> frames) {
        List<String> out=new ArrayList<>();
        for(int i=0;i+1<frames.size();i++) {
            var target=frames.get(i);var caller=frames.get(i+1);
            if(caller.cause()!=target.cause() || caller.depth()!=target.depth()+1)continue;
            var c=caller.location();var targetFrame=target.location();
            int matched=0;
            for(CallSite site:calls.getOrDefault(c.getClassName()+"#"+c.getMethodName(),List.of())) {
                if(!site.targetMethod().equals(targetFrame.getMethodName()) || !site.targetClass().equals(targetFrame.getClassName()))continue;
                if(c.getLineNumber()<0 || site.line()!=c.getLineNumber())continue;
                if(matched++>=8){out.add("callsite_candidates_omitted=true caller="+c.getClassName()+"#"+c.getMethodName());break;}
                out.add("caller_mod="+site.source()+" caller="+site.callerClass()+"#"+site.callerMethod()+site.callerDescriptor()
                        +" source_file="+site.sourceFile()+" source_line="+site.line()+" invocation_type="+site.invocation()
                        +" callee="+site.targetClass()+"#"+site.targetMethod()+site.targetDescriptor()+" callee_mod="+ownership(site.targetClass())
                        +" evidence_basis=archive_bytecode_exact_line_and_adjacent_runtime_frames dispatched_target_confirmed=false transformed_bytecode_checked=false");
            }
        }
        out.add("callsite_index_complete="+callsComplete+" callsite_resolution=exact_line_candidates_only reflection_dynamic_dispatch_and_transforms_not_proven");
        return out;
    }
    List<String> failedCallDetails(ConflictEvidenceDetails.Snapshot snapshot) {
        String error=snapshot.message()+" "+String.join(" ",snapshot.causes());
        if(!error.contains("NoSuchMethodError") && !error.contains("AbstractMethodError"))return List.of();
        List<String> out=new ArrayList<>();
        for(var f:snapshot.frames())if(f.depth()==0 && f.location().getLineNumber()>=0) {
            var frame=f.location();int matched=0;
            for(CallSite site:calls.getOrDefault(frame.getClassName()+"#"+frame.getMethodName(),List.of())) {
                if(site.line()!=frame.getLineNumber() || !error.contains(site.targetClass()+"."+site.targetMethod()))continue;
                if(matched++>=8){out.add("failed_call_candidates_omitted=true");break;}
                out.add("caller_mod="+site.source()+" caller="+site.callerClass()+"#"+site.callerMethod()+site.callerDescriptor()
                        +" source_file="+site.sourceFile()+" source_line="+site.line()+" invocation_type="+site.invocation()
                        +" callee="+site.targetClass()+"#"+site.targetMethod()+site.targetDescriptor()+" callee_mod="+ownership(site.targetClass())
                        +" evidence_basis=archive_bytecode_line_and_error_symbol_candidate overload_and_transformed_target_not_proven=true");
            }
        }
        return out;
    }
    /** The class a linkage error names, in internal slashed form; null when the message has no such symbol. */
    static String missingSymbol(String evidence) {
        Matcher m=MISSING.matcher(evidence);
        return m.find()?m.group(1):null;
    }
    String fields(String evidence,List<String> participants) {
        StringBuilder out=new StringBuilder(" static_index_ready=true static_index_complete="+complete);
        Matcher m=MISSING.matcher(evidence);
        if(m.find()) {
            String symbol=m.group(1).replace('.','/');String path=symbol+".class";
            List<String> providers=owners.getOrDefault(path,List.of());
            out.append(" missing_symbol=").append(ConflictFinding.safe(symbol))
                    .append(" archive_providers=").append(ConflictFinding.safe(String.join(",",providers)))
                    .append(" different_archive_definitions=").append(differing.contains(path))
                    .append(" provider_note=archive_presence_not_classloader_visibility_no_provider_inferred_if_absent");
        }
        // Exact class tokens and explicit stack-frame owners only, no package-prefix guesses here.
        Matcher tokens=SYMBOL.matcher(evidence);
        Set<String> matched=new TreeSet<>();int checked=0;
        while(tokens.find() && checked++<64) {
            String symbol=tokens.group().replace('.','/');
            List<String> providers=owners.get(symbol+".class");
            if(providers!=null)matched.add(symbol+":"+String.join(",",providers));
        }
        out.append(" exact_symbol_archive_candidates=").append(ConflictFinding.safe(String.join(";",matched)))
                .append(" symbol_note=archive_facts_not_runtime_classloader_or_guilt");
        List<String> loaded=new ArrayList<>();
        for(String mod:participants)if(versions.containsKey(mod))loaded.add(mod+"@"+versions.get(mod));
        out.append(" participant_versions=").append(ConflictFinding.safe(String.join(",",loaded)))
                .append(" correlation_only=true");
        return out.toString();
    }
}
