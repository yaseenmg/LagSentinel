package com.yaseen.lagsentinel;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Independent conflict journal; code candidates and observed code failures are mirrored in the main journal. */
final class ConflictDiagnostics {
    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static final Object LOCK = new Object();
    // Reserve a separate pre-session buffer for evidence that must not be displaced by routine scan chatter.
    private static final List<String> REPLAY = new ArrayList<>();
    private static long replayedSession = -1;
    /** 1.0.3 audit fix: these structures were unbounded before; a hostile or broken mod emitting endless
     *  unique loader errors grew them all session long. They are capped now, and every overflow is counted
     *  and reported honestly (CONFLICT_MIRROR_LIMIT / CONFLICT_DEDUP_LIMIT / CODE_EVIDENCE_REPLAY fields). */
    private static final int MAX_MIRROR_UNIQUE = 16_384;
    private static final int MAX_REPLAY = 8_192;
    private static final int MAX_RUNTIME_UNIQUE = 4_096;
    private static final java.util.concurrent.atomic.AtomicLong MIRROR_OVERFLOW = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong RUNTIME_UNIQUE_OVERFLOW = new java.util.concurrent.atomic.AtomicLong();
    private static long dropped;
    private static final ThreadLocal<Boolean> MIRROR_CODE=ThreadLocal.withInitial(()->false);
    private static final Set<String> MAIN_UNIQUE=new HashSet<>();
    private static final Map<String,String> RUNTIME_UNIQUE=new HashMap<>();
    private static final Map<String,Long> CODE_OCCURRENCES=new HashMap<>();
    private static void countCodeOccurrence(String label, long delta) {
        synchronized (CODE_OCCURRENCES) {
            Long prior = CODE_OCCURRENCES.get(label);
            if (prior != null) { CODE_OCCURRENCES.put(label, prior + delta); return; }
            if (CODE_OCCURRENCES.size() >= MAX_CODE_OCCURRENCES) {
                long overflow = CODE_OCCURRENCE_OVERFLOW.incrementAndGet();
                if (overflow == 1L || overflow % 1024L == 0L) ConflictReportLog.write("CONFLICT_DEDUP_LIMIT map=code_occurrences overflowed=" + overflow
                        + " cap=" + MAX_CODE_OCCURRENCES + " note=repetition_counters_beyond_the_cap_are_not_retained");
                return;
            }
            CODE_OCCURRENCES.put(label, delta);
        }
    }
    static void flushCodeRepetitions() {
        Map<String,Long> copy;
        synchronized(CODE_OCCURRENCES){copy=new LinkedHashMap<>(CODE_OCCURRENCES);CODE_OCCURRENCES.clear();}
        for(var entry:copy.entrySet())if(entry.getValue()>1)
            DiagnosticsLog.logOrHold("CONFLICT_CODE_REPETITION X "+entry.getValue()+" "+entry.getKey()
                    +" count_basis=total_observations_full_details_in_first_occurrence_and_conflict_detector.txt");
    }
    private static boolean codeKind(String kind) {
        return kind.equals("DEAD_CODE_CANDIDATE")||kind.equals("BROKEN_METHOD_CANDIDATE")
                ||kind.equals("RUNTIME_LINKAGE_FAILURE")||kind.equals("RUNTIME_MIXIN_FAILURE");
    }
    private static boolean codeLine(String line) {
        return line.contains("kind=DEAD_CODE_CANDIDATE ")||line.contains("kind=BROKEN_METHOD_CANDIDATE ")
                ||line.contains("kind=RUNTIME_LINKAGE_FAILURE ")||line.contains("kind=RUNTIME_MIXIN_FAILURE ")
                // the static-to-runtime link line is code evidence too: the journal reader should see that a
                // previously declared static overlap target later appeared in a runtime error (1.0.3)
                ||line.startsWith("CONFLICT_STATIC_RUNTIME_LINK ");
    }
    private static volatile ConflictRuntimeIndex runtimeIndex;
    private record Pending(String kind,String target,String evidence,List<String> sources,ConflictEvidenceDetails.Snapshot snapshot) {}
    private static final java.util.concurrent.atomic.AtomicLong INCIDENT_SEQUENCE=new java.util.concurrent.atomic.AtomicLong();
    private static final List<Pending> PENDING=new ArrayList<>();
    /** Bounded code-repetition map (audit M13): the incident label is unique per capped observation. */
    private static final int MAX_CODE_OCCURRENCES = 4_096;
    private static final java.util.concurrent.atomic.AtomicLong CODE_OCCURRENCE_OVERFLOW = new java.util.concurrent.atomic.AtomicLong();
    /** Mod id -> distinct HIGH/CRITICAL finding kinds that named it as a source. Read by WarningSystem so a
     *  confirmed RED on a mod that also has a serious conflict finding says so, without claiming the conflict
     *  CAUSED the hitch - the two detectors stay independent, this only tells the reader both exist. */
    private static final Map<String, Set<String>> HIGH_RISK_SOURCES = new java.util.concurrent.ConcurrentHashMap<>();
    private ConflictDiagnostics() {}
    static void start(Collection<ConflictScanner.ModArchive> archives) { start(archives, Map.of()); }
    /** Inputs kept so a scan worker that died can be retried by the core guardian (audit M9). */
    private static volatile List<ConflictScanner.ModArchive> lastArchives = List.of();
    private static volatile Map<String,String> lastVersions = Map.of();
    private static final java.util.concurrent.atomic.AtomicInteger SCAN_RETRIES = new java.util.concurrent.atomic.AtomicInteger();
    static void start(Collection<ConflictScanner.ModArchive> archives, Map<String,String> loadedVersions) {
        lastArchives = List.copyOf(archives);
        lastVersions = loadedVersions == null ? Map.of() : Map.copyOf(loadedVersions);
        startInternal();
    }
    private static void startInternal() {
        if(!STARTED.compareAndSet(false,true))return;
        Map<String,String> versions = lastVersions;
        // Supervised like every other system (1.20.1): a one-shot task has no cadence, so
        // expectedIntervalSeconds<=0 opts out of the stall check, but SelfSupervisor.run still catches and
        // reports an uncaught failure, and CoreIntegrity's registry-restore keeps this entry alive even if the
        // supervisor registry itself is attacked.
        SelfSupervisor.register("conflict_detector", "diagnostics", DiagnosticsConfig::conflictDetection, 0);
        List<ConflictScanner.ModArchive> inputs=List.copyOf(lastArchives);
        Thread worker=new Thread(() -> {
            try {
                SelfSupervisor.run("conflict_detector", () -> {
                    long start=System.nanoTime();
                    long cpuStart=threadCpuNs();
                    emit("CONFLICT_SCAN_BEGIN mode=hybrid_read_only game=1.21.1 static_ticks=none runtime=resource_reload_and_observed_errors");
                    SelfSupervisor.markActive("conflict_detector");
                    try {
                        ConflictScanner scanner=new ConflictScanner(ConflictDiagnostics::emit, versions,
                        net.fabricmc.loader.api.FabricLoader.getInstance().getEnvironmentType() == net.fabricmc.api.EnvType.CLIENT ? "CLIENT" : "SERVER");
                        ConflictScanner.Result result=scanner.scan(inputs);
                        installRuntimeIndex(scanner.runtimeIndex());
                        publishFindings(result.findings());
                        emit("CONFLICT_SCAN_END archives="+result.archives()+" entries="+result.entries()+" findings="+result.findings().size()
                                +" complete="+result.complete()+" duration_ms="+(System.nanoTime()-start)/1_000_000+cpuFields(cpuStart)
                                +" scope=dependencies_duplicate_classes_declared_mixins_coremods_resources_registry_literals"
                                +" limitations=plugins_dynamic_ASM_runtime_registry_ids_and_early_loader_failures_not_fully_resolved_mapping_candidates_only");
                    }catch(Exception | LinkageError e){emit("CONFLICT_SCAN_FAILED error="+ConflictFinding.safe(e.toString())+" complete=false");}
                    SelfSupervisor.markActive("conflict_detector");
                });
            } catch (Throwable fatal) {
                // audit M9: a StackOverflowError (M11) or OutOfMemoryError used to kill this thread with
                // STARTED still true, so conflict detection was silently gone for the session.
                STARTED.set(false);
                try { emit("CONFLICT_SCAN_FAILED error="+ConflictFinding.safe(String.valueOf(fatal))
                        +" complete=false retryable="+(SCAN_RETRIES.get() < 3)
                        +" note=the_scan_worker_died_and_the_latch_was_released"); } catch (Throwable ignored) { }
            }
        },"LagSentinel-ConflictScan");
        worker.setDaemon(true);worker.start();
    }

    /** Core-guardian entry (audit M9): retries a scan that died, at most three times per session. */
    static boolean ensureRunning() {
        if (!DiagnosticsConfig.conflictDetection()) return false;
        if (lastArchives.isEmpty() || STARTED.get() || SCAN_RETRIES.get() >= 3) return false;
        SCAN_RETRIES.incrementAndGet();
        startInternal();
        return true;
    }
    /** Every finding is published, with full evidence; exact repetitions use in-place X counters. */
    static void publishFindings(List<ConflictFinding> findings) {
        for(String line:ConflictPresentation.lines(findings))emit(line);
        for(ConflictFinding f:findings) {
            rememberRisk(f);
            indexStaticTarget(f);
            if(runtimeIndex!=null && (f.target().contains("#") || f.target().endsWith(".class"))) {
                String cls=f.target().split("#",2)[0].replaceAll("\\.class$", "").replace('/','.');
                emit("CONFLICT_TARGET_OWNER kind="+f.kind()+" target="+f.target()+" target_mod="+runtimeIndex.ownership(cls));
            }
        }
        long low=0,medium=0,high=0;
        for(ConflictFinding f:findings)switch(f.risk()){case LOW->low++;case MEDIUM->medium++;case HIGH->high++;}
        emit("CONFLICT_SEVERITY_CENSUS findings="+findings.size()+" low="+low+" medium="+medium+" high="+high
                +" count_basis=observations_in_this_scan_not_unique_conflicts");
    }
    // ------------------------------------------------------------------ static-to-runtime linkage (1.0.3)
    /** Static overlap kinds whose TARGET can be matched against a later runtime error's class or resource id. */
    private static final java.util.Set<String> LINKABLE_STATIC_KINDS=Set.of(
            "MIXIN_OVERLAP","COREMOD_TARGET_CANDIDATE_OVERLAP","DUPLICATE_CLASS_DEFINITION","IDENTICAL_CLASS_COPY",
            "ACCESS_TRANSFORMER_CONFLICT","RESOURCE_OVERRIDE","IDENTICAL_RESOURCE","TAG_OVERLAP",
            "MERGEABLE_RESOURCE_OVERLAP","ACTIVE_RESOURCE_STACK","ACTIVE_TAG_STACK","ACTIVE_TAG_REPLACE");
    /** static target key (slashed class name, or assets/data path) -> the static kinds that named it. */
    private static final java.util.Map<String,java.util.Set<String>> STATIC_TARGETS=new java.util.concurrent.ConcurrentHashMap<>();
    /** Indexes one published finding's target so a LATER runtime error on the same target can be linked to it.
     *  The link stays correlation-only: a static overlap candidate followed by a runtime error is evidence
     *  the same target was involved twice, never proof the overlap CAUSED the error. */
    private static void indexStaticTarget(ConflictFinding f) {
        if(!LINKABLE_STATIC_KINDS.contains(f.kind()))return;
        String target=f.target();
        if(target==null||target.isBlank())return;
        if(target.endsWith(".class")||target.contains("#")) {
            String cls=target.split("#",2)[0].replaceAll("\\.class$", "");
            if(!cls.isBlank())STATIC_TARGETS.computeIfAbsent(cls,k->java.util.concurrent.ConcurrentHashMap.newKeySet()).add(f.kind());
        } else if(target.startsWith("assets/")||target.startsWith("data/")) {
            STATIC_TARGETS.computeIfAbsent(target,k->java.util.concurrent.ConcurrentHashMap.newKeySet()).add(f.kind());
        } else if(target.indexOf('/')>0&&target.indexOf(':')<0&&!target.endsWith(".class")) {
            // a bare slashed class name (coremod target candidates carry no '#')
            STATIC_TARGETS.computeIfAbsent(target,k->java.util.concurrent.ConcurrentHashMap.newKeySet()).add(f.kind());
        } else if(target.indexOf(':')>0&&target.indexOf('#')<0) {
            // effective-view resource findings name ns:path; archive findings name assets/ns/... - index BOTH spellings
            int colon=target.indexOf(':');
            String ns=target.substring(0,colon),path=target.substring(colon+1);
            STATIC_TARGETS.computeIfAbsent("assets/"+ns+"/"+path,k->java.util.concurrent.ConcurrentHashMap.newKeySet()).add(f.kind());
            STATIC_TARGETS.computeIfAbsent("data/"+ns+"/"+path,k->java.util.concurrent.ConcurrentHashMap.newKeySet()).add(f.kind());
        }
    }
    /** Emits at most 8 link lines for one runtime observation: which previously-declared static overlap
     *  targets the failing class(es)/resource(s) match. runtime_confirmed=true names the OBSERVED error only. */
    private static void emitStaticRuntimeLinks(String runtimeKind,ConflictEvidenceDetails.Snapshot snapshot,String evidence) {
        if(STATIC_TARGETS.isEmpty())return;
        java.util.TreeSet<String> hits=new java.util.TreeSet<>();
        for(var frame:snapshot.frames())collectStaticHit(frame.location().getClassName().replace('.','/'),hits);
        String missing=ConflictRuntimeIndex.missingSymbol(evidence);
        if(missing!=null)collectStaticHit(missing.replace('.','/'),hits);
        for(var r:ConflictEvidenceDetails.resources(snapshot.message())) {
            if(!r.path().equals("unknown"))collectStaticHit(r.path(),hits);
            int colon=r.id().indexOf(':');
            if(colon>0) {
                String ns=r.id().substring(0,colon),path=r.id().substring(colon+1);
                collectStaticHit("assets/"+ns+"/"+path,hits);
                collectStaticHit("data/"+ns+"/"+path,hits);
            }
        }
        int written=0;
        for(String hit:hits) {
            if(written>=8) {
                emit("CONFLICT_STATIC_RUNTIME_LINK runtime_kind="+runtimeKind+" static_links_truncated=true"
                        +" omitted_hits="+(hits.size()-8)+" note=link_lines_capped_at_8_per_observation");
                break;
            }
            written++;
            int split=hit.indexOf('|');
            emit("CONFLICT_STATIC_RUNTIME_LINK runtime_kind="+runtimeKind+" static_kind="+hit.substring(split+1)
                    +" target="+ConflictFinding.safe(hit.substring(0,split))
                    +" correlation_only=true runtime_error_observed=true static_overlap_confirmed=false two_mod_conflict_confirmed=false"
                    +" note=a_previously_declared_static_overlap_target_was_seen_again_in_a_runtime_error_same_target_evidence_not_proof_the_overlap_caused_it");
        }
    }
    private static void collectStaticHit(String key,java.util.TreeSet<String> hits) {
        java.util.Set<String> kinds=STATIC_TARGETS.get(key);
        if(kinds!=null)for(String k:kinds)hits.add(key+"|"+k);
    }
    private static void rememberRisk(ConflictFinding finding) {
        if (finding.risk() == ConflictFinding.Risk.HIGH) {
            for (String source : finding.sources()) {
                if (source == null || source.startsWith("archive[")) continue;
                HIGH_RISK_SOURCES.computeIfAbsent(source, k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(finding.kind());
            }
        }
    }
    static void record(ConflictFinding finding){
        for(String line:ConflictPresentation.lines(List.of(finding)))emit(line);
        rememberRisk(finding);
    }
    /** For WarningSystem: non-empty only when this exact mod id is a source of a HIGH/CRITICAL conflict
     *  finding. Correlation only - it does not claim the conflict caused this particular hitch. */
    static String crossReferenceFields(String modId) {
        if (modId == null) return "";
        Set<String> kinds = HIGH_RISK_SOURCES.get(modId);
        if (kinds == null || kinds.isEmpty()) return "";
        java.util.List<String> capped = kinds.stream().sorted().limit(3).toList();
        return " possibly_related_conflict_finding=true conflict_kinds=" + ConflictFinding.safe(String.join(",", capped))
                + " note2=correlation_only_not_a_claim_the_conflict_caused_this_hitch";
    }
    static void emit(String line) {
        line=PrivacyRedactor.redact(line);
        ConflictReportLog.write(line);
        if(!MIRROR_CODE.get() && !codeLine(line))return;
        // Never call the main logger while holding the conflict lock: DiagnosticsLog.start may notify us.
        boolean open, mirrorCapped=false;
        synchronized(LOCK) {
            if(MAIN_UNIQUE.size()>=MAX_MIRROR_UNIQUE) { mirrorCapped=true; }
            else if(!MAIN_UNIQUE.add(line)) return;
            else if(REPLAY.size()>=MAX_REPLAY) dropped++;
            else REPLAY.add(line);
            open=DiagnosticsLog.isOpen();
        }
        if(mirrorCapped) {
            // the report file above still has the record; only the MAIN-JOURNAL mirror is capped.
            long overflow=MIRROR_OVERFLOW.incrementAndGet();
            if(overflow==1L||overflow%1024L==0L)ConflictReportLog.write("CONFLICT_MIRROR_LIMIT overflowed="+overflow
                    +" mirror_unique_cap="+MAX_MIRROR_UNIQUE+" replay_cap="+MAX_REPLAY
                    +" note=code_evidence_beyond_the_cap_is_reported_in_this_file_only_not_mirrored_to_the_main_journal");
            return;
        }
        if(open) {
            if(replayedSession!=DiagnosticsLog.sessionId())sessionOpened();
            else DiagnosticsLog.logOrHold(line);
        }
    }
    /** Called outside DiagnosticsLog's monitor, immediately after a session has opened. */
    static void sessionOpenedAsync() {
        // Never acquire LOCK synchronously from inside DiagnosticsLog.start's monitor.

        Thread thread=new Thread(ConflictDiagnostics::sessionOpened,"LagSentinel-ConflictReplay");
        thread.setDaemon(true);thread.start();
    }
    static void sessionOpened() {
        List<String> copy; long omitted;
        if(!DiagnosticsLog.isOpen())return;
        synchronized(LOCK) {
            if(replayedSession==DiagnosticsLog.sessionId())return;
            replayedSession=DiagnosticsLog.sessionId();copy=List.copyOf(REPLAY);omitted=dropped;
        }
        DiagnosticsLog.log("CODE_EVIDENCE_REPLAY records="+copy.size()+" omitted="+omitted
                +" replay_overflow="+dropped+" mirror_unique_cap="+MAX_MIRROR_UNIQUE
                +" journal=main_code_evidence_only");
        for(String line:copy)DiagnosticsLog.logOrHold(line);
    }
    private static final java.lang.management.ThreadMXBean COST_BEAN=java.lang.management.ManagementFactory.getThreadMXBean();
    private static long threadCpuNs() {
        try {return COST_BEAN.isCurrentThreadCpuTimeSupported() && COST_BEAN.isThreadCpuTimeEnabled()
                ? COST_BEAN.getCurrentThreadCpuTime() : -1L;} catch(RuntimeException e){return -1L;}
    }
    private static String cpuFields(long start) {
        long end=threadCpuNs();
        return " worker_thread_cpu_ms="+(start<0 || end<start?"unknown":Long.toString((end-start)/1_000_000))
                +" cpu_scope=current_worker_only_not_total_process elapsed_duration_includes_io_wait=true";
    }
    static String matchingResourceFields(String id,String hash) {
        ConflictRuntimeIndex index=runtimeIndex;
        int colon=id.indexOf(':');
        if(index==null || colon<0 || hash==null)return " content_archive_candidates=unknown content_match_basis=unavailable";
        String folder=id.substring(colon+1);
        String prefix=folder.startsWith("recipes/")||folder.startsWith("loot_tables/")||folder.startsWith("tags/")||folder.startsWith("advancements/")?"data/":"assets/";
        return index.matchingResourceFields(prefix+id.substring(0,colon)+"/"+folder,hash);
    }
    static void audit(ConflictResourceAudit.View view,boolean client) {
        long start=System.nanoTime();
        long cpuStart=threadCpuNs();
        emit("CONFLICT_RESOURCE_AUDIT_BEGIN side="+(client?"client":"server")+" execution=reload_background read_only=true");
        List<ConflictFinding> collected = new ArrayList<>();
        ConflictResourceAudit auditor = new ConflictResourceAudit(view,collected::add);
        boolean failed = false;
        try{auditor.run(client);}
        catch(Exception | LinkageError e){failed=true;emit("CONFLICT_RESOURCE_AUDIT_FAILED side="+(client?"client":"server")+" complete=false error="+ConflictFinding.safe(e.toString()));}
        catch(StackOverflowError overflow){failed=true;emit("CONFLICT_RESOURCE_AUDIT_FAILED side="+(client?"client":"server")
                +" complete=false error=StackOverflowError limit=depth_limit note=the_recursive_walks_are_depth_bounded_the_audit_boundary_still_contains_the_error");}
        publishFindings(collected);
        emit("CONFLICT_RESOURCE_AUDIT_END side="+(client?"client":"server")+" complete="+(!failed && auditor.complete())+" reads="+auditor.reads()+auditor.coverage()+" findings="+collected.size()+" duration_ms="+(System.nanoTime()-start)/1_000_000
                +cpuFields(cpuStart)+" note=only_effective_resource_view_no_gameplay_or_pixel_inspection");
    }
    static void installRuntimeIndex(ConflictRuntimeIndex index) {
        List<Pending> pending;
        synchronized(PENDING){runtimeIndex=index;pending=List.copyOf(PENDING);PENDING.clear();}
        for(Pending p:pending) {
            emit("CONFLICT_RUNTIME_CORRELATION kind="+p.kind()+" target="+ConflictFinding.safe(p.target())
                    +index.fields(p.evidence(),p.sources())+" note=late_static_facts_for_prior_observation_not_a_new_incident");
            if(p.snapshot()!=null) {
                boolean prior=MIRROR_CODE.get();MIRROR_CODE.set(codeKind(p.kind()));
                try {emitSnapshot(p.target(),p.snapshot(),index,true);}finally {MIRROR_CODE.set(prior);}
            }
        }
        emit("CONFLICT_RUNTIME_INDEX ready=true late_correlations="+pending.size()+" class_loading=none");
    }
    static void runtimeObservation(String kind,String logger,ConflictEvidenceDetails.Snapshot snapshot,org.apache.logging.log4j.Level level) {
        String key=kind+"|"+logger+"|"+PrivacyRedactor.redact(snapshot.message())+"|"+PrivacyRedactor.redact(snapshot.causes().toString())+"|"+snapshot.frames()+"|"+snapshot.omittedFrames()+"|"+snapshot.omittedCauses()+"|"+snapshot.omittedCharacters()+"|"+level;
        String label;
        boolean dedupCapped;
        synchronized(RUNTIME_UNIQUE) {
            label=RUNTIME_UNIQUE.get(key);
            if(label!=null){
                ConflictReportLog.write(label);
                if(codeKind(kind))countCodeOccurrence(label,1L);
                return;
            }
            // 1.0.3 audit fix: the dedup map was unbounded; beyond the cap every identical observation
            // becomes its own incident line instead of a folded repeat - honest, and bounded in memory.
            dedupCapped=RUNTIME_UNIQUE.size()>=MAX_RUNTIME_UNIQUE;
        }
        String id="R"+INCIDENT_SEQUENCE.incrementAndGet();
        String function=snapshot.frames().isEmpty()?"unknown":snapshot.frames().get(0).location().getClassName()+"#"+snapshot.frames().get(0).location().getMethodName();
        label="CONFLICT_OCCURRENCE incident="+id+" kind="+kind+" function="+function
                +" logger="+logger+" repetition_type="+(dedupCapped?"dedup_capped_new_incident":"identical_message_causes_and_stack");
        if(dedupCapped) {
            long overflow=RUNTIME_UNIQUE_OVERFLOW.incrementAndGet();
            if(overflow==1L||overflow%1024L==0L)ConflictReportLog.write("CONFLICT_DEDUP_LIMIT overflowed="+overflow+" cap="+MAX_RUNTIME_UNIQUE
                    +" note=beyond_the_cap_each_identical_observation_is_a_new_incident_line_dedup_memory_is_bounded");
        } else synchronized(RUNTIME_UNIQUE){RUNTIME_UNIQUE.put(key,label);}
        ConflictReportLog.write(label);
        if(codeKind(kind))countCodeOccurrence(label,1L);
        ConflictRuntimeIndex index=runtimeIndex;
        TreeSet<String> sources=new TreeSet<>();
        for(var frame:snapshot.frames()) {
            String mod=ModPackageIndex.modOfClassName(frame.location().getClassName());
            if(mod!=null && !Set.of("minecraft","forge","fabric","fabricloader","lagsentinel").contains(mod))sources.add(mod);
        }
        String evidence=snapshot.message()+String.join(" cause=",snapshot.causes());
        String fields="incident="+id+ConflictEvidenceDetails.assessment(kind,level);
        if(index!=null)fields+=index.fields(evidence,List.copyOf(sources));
        else synchronized(PENDING) {
            index=runtimeIndex;
            if(index==null && PENDING.size()<256)PENDING.add(new Pending(kind,id,evidence,List.copyOf(sources),snapshot));
            else if(index!=null)fields+=index.fields(evidence,List.copyOf(sources));
            else fields+=" late_correlation_omitted=true reason=pending_budget";
        }
        record(new ConflictFinding(kind,ConflictEvidenceDetails.risk(kind,level),ConflictFinding.Confidence.OBSERVED,
                logger,List.copyOf(sources),fields,"package_index_and_stack_participants_only_not_proof_of_guilt_logged_operation_not_whole_game_failure"));
        emitStaticRuntimeLinks(kind,snapshot,evidence);
        boolean prior=MIRROR_CODE.get();MIRROR_CODE.set(codeKind(kind));
        try {emitSnapshot(id,snapshot,index,false);}finally {MIRROR_CODE.set(prior);}
    }
    private static String pendingOwnership(String cls) {
        String mod=ModPackageIndex.modOfClassName(cls);
        return mod==null?"unknown ownership_basis=static_index_pending":mod+" ownership_basis=package_candidate_static_index_pending";
    }
    private static void emitSnapshot(String id,ConflictEvidenceDetails.Snapshot snapshot,ConflictRuntimeIndex index,boolean late) {
        if(!late) {
            ConflictEvidenceDetails.chunks(id,"message",snapshot.message()).forEach(ConflictDiagnostics::emit);
            for(int i=0;i<snapshot.causes().size();i++)ConflictEvidenceDetails.chunks(id,"cause_"+i,snapshot.causes().get(i)).forEach(ConflictDiagnostics::emit);
        }
        for(var f:snapshot.frames()) {
            String detail=ConflictEvidenceDetails.frame(f,cls->index==null?pendingOwnership(cls):index.ownership(cls));
            ConflictEvidenceDetails.chunks(id,late?"frame_owner_late":"frame",detail).forEach(ConflictDiagnostics::emit);
        }
        for(var r:ConflictEvidenceDetails.resources(snapshot.message())) {
            String detail="role="+r.role()+" resource_id="+r.id()+" resource_name="+r.id().substring(r.id().lastIndexOf('/')+1)
                    +(index==null?" archive_path="+r.path()+" namespace="+r.namespace()+" archive_providers=unknown static_index_ready=false":index.resourceFields(r.path(),r.namespace()));
            ConflictEvidenceDetails.chunks(id,late?"resource_owner_late":"resource",detail).forEach(ConflictDiagnostics::emit);
        }
        if(index!=null) {
            for(String call:index.callDetails(snapshot.frames()))ConflictEvidenceDetails.chunks(id,"callsite_candidate",call).forEach(ConflictDiagnostics::emit);
            for(String call:index.failedCallDetails(snapshot))ConflictEvidenceDetails.chunks(id,"failed_call_candidate",call).forEach(ConflictDiagnostics::emit);
        }
        ConflictEvidenceDetails.chunks(id,"coverage","frames_written="+snapshot.frames().size()+" causes_written="+snapshot.causes().size()
                +" frames_omitted="+snapshot.omittedFrames()+" causes_omitted="+snapshot.omittedCauses()+" characters_omitted="+snapshot.omittedCharacters()
                +" details_complete="+(snapshot.omittedFrames()==0&&snapshot.omittedCauses()==0&&snapshot.omittedCharacters()==0)
                +" invocation_type_unknown_unless_exact_bytecode_candidate_exists=true").forEach(ConflictDiagnostics::emit);
    }
    static void runtime(String kind,String target,String evidence,ConflictFinding.Risk risk) {
        runtime(kind,target,evidence,risk,List.of());
    }
    static void runtime(String kind,String target,String evidence,ConflictFinding.Risk risk,List<String> observedSources) {
        List<String> sources = observedSources.isEmpty() ? List.of("runtime_loader") : observedSources;
        ConflictRuntimeIndex index=runtimeIndex;
        String correlated=evidence;
        if(index!=null)correlated+=index.fields(evidence,sources);
        else synchronized(PENDING) {
            index=runtimeIndex;
            if(index!=null)correlated+=index.fields(evidence,sources);
            else if(PENDING.size()<256)PENDING.add(new Pending(kind,target,evidence,List.copyOf(sources),null));
        }
        record(new ConflictFinding(kind,risk,ConflictFinding.Confidence.OBSERVED,target,sources,correlated,
                kind.equals("RUNTIME_MIXIN_APPLICATION_OBSERVED") ? "observed_transformation_log_not_proof_of_success_or_final_transformed_bytecode"
                : kind.equals("RUNTIME_OPTIONAL_CLASS_PROBE") ? "optional_class_probe_not_a_confirmed_runtime_failure"
                : observedSources.isEmpty() ? "observed_error_not_proof_of_two_mod_conflict_responsible_mods_unknown"
                : "package_index_and_stack_participants_only_not_proof_of_guilt_or_two_mod_conflict"));
    }
}
