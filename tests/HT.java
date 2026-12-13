package com.yaseen.lagsentinel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 1.12.0 regression checks: capacity verdicts (hardware versus mod), memory churn correlation,
 * the per-side census and the per-side mod profiles. Pure Java against the stubs, like T/WT/GT.
 */
public class HT { public static void main(String[] a) throws Exception {
  int[] counters = new int[2]; // {checks, passed}
  Path dir = Files.createTempDirectory("ls110");

  class Check {
    void ok(boolean condition, String what) {
      counters[0]++;
      if (condition) { counters[1]++; System.out.println("ok   " + what); }
      else System.out.println("FAIL " + what + (condition ? "" : ""));
    }
    void contains(String haystack, String needle, String what) {
      ok(haystack != null && haystack.contains(needle), what + " [expects '" + needle + "'] " + preview(haystack));
    }
    void notContains(String haystack, String needle, String what) {
      ok(haystack == null || !haystack.contains(needle), what + " [must NOT contain '" + needle + "']");
    }
    private String preview(String s) {
      if (s == null) return "null";
      return s.length() > 220 ? s.substring(0, 220) + "..." : s;
    }
  }
  Check c = new Check();

  DiagnosticsLog.start(dir, "client");

  // ---------------------------------------------------------------- 1. no Arabic in log values (1.9.0 fix)
  String heapNone = HybridEvidenceEngine.heapAssessment(0, "none");
  String heapRise = HybridEvidenceEngine.heapAssessment(300L * 1048576L, "somemod:40");
  String chunkSteady = HybridEvidenceEngine.chunkAssessment("steady", "somemod:5", false);
  String chunkLoading = HybridEvidenceEngine.chunkAssessment("settling", "", true);
  c.contains(heapNone, "hybrid_verdict=unknown", "heapAssessment no candidates");
  c.contains(heapRise, "hybrid_verdict=uncertain", "heapAssessment moderate evidence");
  c.notContains(heapNone + heapRise + chunkSteady + chunkLoading, "لا_يعرف", "HybridEvidenceEngine arabic-free");
  c.notContains(heapNone + heapRise + chunkSteady + chunkLoading, "لست_متأكد", "HybridEvidenceEngine arabic-free 2");
  c.contains(chunkSteady, "hybrid_reasons=chunk_frame_correlation_only note=direct_chunk_request_hook_missing",
          "chunkAssessment field split (kv-clean)");
  String memNote = ModImpactTracker.heapAttributionNote(System.nanoTime(), 512L * 1048576L);
  c.contains(memNote, "memory_verdict=", "heapAttributionNote present");
  c.notContains(memNote, "لا_يعرف", "heapAttributionNote arabic-free");

  // ---------------------------------------------------------------- 2. HostProfile
  String profile = HostProfile.capture();
  c.contains(profile, "HOST_PROFILE cores=", "HostProfile line shape");
  c.ok(profile.contains("power_class=LOW") || profile.contains("power_class=MID") || profile.contains("power_class=HIGH"),
          "HostProfile class is one of LOW/MID/HIGH");

  // ---------------------------------------------------------------- 3. census per side
  WorkloadCensus.resetForTest();
  CapacityAssessor.resetForTest();
  long SEC = 1_000_000_000L;
  long t0 = 1000L * SEC; // far above the churn tracker's 30 s line interval, so suppressed lines cannot mask checks
  long mb = 1048576L;
  // server scan A: 300 entities, 800 loaded chunks, one chunk load event
  WorkloadCensus.beginScan("server");
  for (int i = 0; i < 250; i++) WorkloadCensus.countEntity("server", "somemod:thing");
  for (int i = 0; i < 50; i++) WorkloadCensus.countEntity("server", "minecraft:pig");
  WorkloadCensus.setLoadedChunks("server", "minecraft:overworld", 800);
  WorkloadCensus.recordChunkLoad("server");
  WorkloadCensus.endScan("server", t0);
  // server scan B one second later: 350 entities, 900 chunks, second chunk load event
  WorkloadCensus.beginScan("server");
  for (int i = 0; i < 300; i++) WorkloadCensus.countEntity("server", "somemod:thing");
  for (int i = 0; i < 50; i++) WorkloadCensus.countEntity("server", "minecraft:pig");
  WorkloadCensus.setLoadedChunks("server", "minecraft:overworld", 900);
  WorkloadCensus.recordChunkLoad("server");
  WorkloadCensus.endScan("server", t0 + SEC);
  // client scan: 100 entities of another mod
  WorkloadCensus.beginScan("client");
  for (int i = 0; i < 100; i++) WorkloadCensus.countEntity("client", "othermod:widget");
  WorkloadCensus.endScan("client", t0);
  WorkloadCensus.Snapshot serverSnap = WorkloadCensus.snapshot("server");
  WorkloadCensus.Snapshot clientSnap = WorkloadCensus.snapshot("client");
  c.ok(serverSnap.entities() == 350, "server census counts only server scans (got " + serverSnap.entities() + ")");
  c.ok(clientSnap.entities() == 100, "client census counts only client scans (got " + clientSnap.entities() + ")");
  c.ok(serverSnap.loadedChunks() == 900, "server census loaded chunks (got " + serverSnap.loadedChunks() + ")");
  WorkloadCensus.Delta delta = WorkloadCensus.deltaSince("server", 0L, t0 + 2 * SEC);
  c.ok(delta.entityGrowth() == 50, "census delta entity growth (got " + delta.entityGrowth() + ")");
  c.ok(delta.chunkLoads() == 1, "census delta chunk loads (got " + delta.chunkLoads() + ")");

  // ---------------------------------------------------------------- 4. capacity verdicts
  String attrDominant = "samples=30 top_mod=somemod top_mod_share=75% top_mod_frame=somemod.a.b(X.java:1) all_stack_mods=somemod[30]";
  String attrDiffuse = "samples=40 top_mod=none top_mod_share=0% top_mod_frame=none";
  String attrModerate = "samples=15 top_mod=somemod top_mod_share=50% top_mod_frame=somemod.a.b(X.java:1)";

  // fresh light scene (300 entities, 800 chunks) + healthy baseline + dominant attribution -> mod_specific
  WorkloadCensus.beginScan("server");
  for (int i = 0; i < 300; i++) WorkloadCensus.countEntity("server", "somemod:thing");
  WorkloadCensus.setLoadedChunks("server", "minecraft:overworld", 800);
  WorkloadCensus.endScan("server", t0 + 4 * SEC);
  for (int i = 0; i < 40; i++) CapacityAssessor.observeTick("server", 15, "steady");
  String shortVerdict = CapacityAssessor.hitchVerdict("server", 800, "somemod", attrDominant, "steady");
  c.contains(shortVerdict, "capacity_verdict=mod_specific", "verdict: dominant attribution -> mod_specific");
  c.contains(shortVerdict, "capacity_confidence=high", "verdict: dominant attribution confidence");
  c.contains(shortVerdict, "baseline_healthy_scene_normal", "verdict: healthy baseline reason");
  String fullLine = CapacityAssessor.fullVerdictLine("server", 800, attrDominant, "steady");
  c.contains(fullLine, "HITCH_VERDICT side=server", "full verdict line shape");
  c.contains(fullLine, "entities=300", "full verdict line carries census entities");
  c.contains(fullLine, "loaded_chunks=800", "full verdict line carries loaded chunks");
  c.notContains(fullLine, "لا_يعرف", "verdict lines english-only");

  // heavy scene + diffuse attribution -> hardware_capacity (the device cannot keep up)
  WorkloadCensus.beginScan("server");
  for (int i = 0; i < 5000; i++) WorkloadCensus.countEntity("server", "somemod:thing");
  WorkloadCensus.setLoadedChunks("server", "minecraft:overworld", 4000);
  WorkloadCensus.endScan("server", t0 + 5 * SEC);
  String heavyVerdict = CapacityAssessor.hitchVerdict("server", 1500, "none", attrDiffuse, "steady");
  c.contains(heavyVerdict, "capacity_verdict=hardware_capacity", "verdict: heavy scene + diffuse -> hardware_capacity");
  c.contains(heavyVerdict, "scene_above_capacity_thresholds", "verdict: heavy scene reason");

  // heavy scene BUT dominant attribution -> still the mod (it drives the heavy scene)
  String heavyOwned = CapacityAssessor.hitchVerdict("server", 1500, "somemod", attrDominant, "steady");
  c.contains(heavyOwned, "capacity_verdict=mod_specific", "verdict: heavy scene with dominant mod -> mod_specific");
  c.contains(heavyOwned, "heavy_scene_driven_by_attributed_mod", "verdict: heavy scene driven by the mod");

  // degraded baseline + diffuse -> hardware_capacity with the baseline reason (scene may still be heavy)
  CapacityAssessor.resetForTest();
  for (int i = 0; i < 40; i++) CapacityAssessor.observeTick("server", 60, "steady");
  String degraded = CapacityAssessor.hitchVerdict("server", 700, "none", attrDiffuse, "steady");
  c.contains(degraded, "capacity_verdict=hardware_capacity", "verdict: degraded baseline + diffuse -> hardware_capacity");
  c.contains(degraded, "baseline_degraded_tick_ms", "verdict: degraded baseline reason");

  // moderate attribution -> mod_suspected even on a heavy scene
  CapacityAssessor.resetForTest();
  for (int i = 0; i < 40; i++) CapacityAssessor.observeTick("server", 15, "steady");
  String moderate = CapacityAssessor.hitchVerdict("server", 700, "somemod", attrModerate, "steady");
  c.contains(moderate, "capacity_verdict=mod_suspected", "verdict: moderate attribution -> mod_suspected");

  // ---------------------------------------------------------------- 5. memory retention sampling and churn correlation
  RetentionTrend.resetForTest();
  long retentionTestNs = t0 + 90L * SEC;
  long retentionMax = 4096L * mb;
  RetentionTrend.observe("client", 1000L * mb, retentionMax, 0L, retentionTestNs);
  RetentionTrend.observe("client", 700L * mb, retentionMax, 1L, retentionTestNs + SEC);
  for (int i = 1; i <= 8; i++)
    RetentionTrend.observe("client", (800L + i * 10L) * mb, retentionMax, 0L, retentionTestNs + (i + 1L) * SEC);
  RetentionTrend.Reading postGcReading = RetentionTrend.peek("client");
  c.ok(Math.abs(postGcReading.retainedMb() - 700.0) < 0.01,
          "retained_mb stays at the last post-GC sample and ignores later pre-GC rises (got " + postGcReading.retainedMb() + ")");
  c.ok(Math.abs(postGcReading.heapMaxMb() - 4096.0) < 0.01,
          "retention reading preserves actual heap maximum rather than reconstructing it from headroom");

  // ---------------------------------------------------------------- 5b. memory churn correlation
  RetentionTrend.resetForTest();
  MemoryChurnTracker.resetForTest();
  long t = t0 + 100L * SEC;
  long maxHeap = 4096L * mb;
  // episode 1: rise 1000 -> 1200 MB with NO workload growth, then a GC pulls it back -> churn_unexplained
  MemoryChurnTracker.observe("server", 1000 * mb, maxHeap, 0, t);
  t += SEC;
  MemoryChurnTracker.observe("server", 1200 * mb, maxHeap, 0, t);
  t += SEC;
  List<String> churn1 = MemoryChurnTracker.observe("server", 1010 * mb, maxHeap, 1, t);
  c.ok(!churn1.isEmpty(), "churn episode closed on gc recovery");
  c.contains(churn1.isEmpty() ? "" : churn1.get(0), "MEMORY_CHURN", "churn line label");
  c.contains(churn1.isEmpty() ? "" : churn1.get(0), "verdict=churn_unexplained", "churn without workload growth");
  c.contains(churn1.isEmpty() ? "" : churn1.get(0), "correlated_entity_growth=0", "churn correlation fields present");

  // episode 2: rise again; a census INSIDE the episode window grows 100 -> 300 entities -> justified
  t += 31L * SEC;
  MemoryChurnTracker.observe("server", 1010 * mb, maxHeap, 0, t);
  t += SEC;
  MemoryChurnTracker.observe("server", 1200 * mb, maxHeap, 0, t); // episode opens here
  WorkloadCensus.beginScan("server");
  for (int i = 0; i < 100; i++) WorkloadCensus.countEntity("server", "somemod:thing");
  WorkloadCensus.endScan("server", t);
  t += SEC;
  WorkloadCensus.beginScan("server");
  for (int i = 0; i < 300; i++) WorkloadCensus.countEntity("server", "somemod:thing");
  WorkloadCensus.endScan("server", t);
  List<String> churn2 = MemoryChurnTracker.observe("server", 1015 * mb, maxHeap, 1, t);
  c.ok(!churn2.isEmpty(), "justified episode closed on gc recovery");
  c.contains(churn2.isEmpty() ? "" : churn2.get(0), "verdict=justified", "churn with workload growth is justified");
  c.contains(churn2.isEmpty() ? "" : churn2.get(0), "correlated_entity_growth=200", "justified correlation counts entities");

  // leak: heap pinned at ~95% for 61 s -> MEMORY_LEAK_SUSPECTED
  MemoryChurnTracker.resetForTest();
  t += 100L * SEC;
  long pinned = 3900L * mb;
  List<String> leak = List.of();
  for (int i = 0; i <= 61; i++) {
    List<String> lines = MemoryChurnTracker.observe("server", pinned, maxHeap, i % 10 == 0 ? 1 : 0, t);
    if (!lines.isEmpty()) leak = lines;
    t += SEC;
  }
  c.ok(!leak.isEmpty(), "leak line written after 60 s pinned");
  c.contains(leak.isEmpty() ? "" : leak.get(0), "MEMORY_LEAK_SUSPECTED", "leak line label");
  c.contains(leak.isEmpty() ? "" : leak.get(0), "verdict=leak_suspected", "leak verdict without workload growth");

  // ---------------------------------------------------------------- 6. per-side mod profiles (1.9.0 fix)
  long nowNs = System.nanoTime();
  ModImpactTracker.recordHitch("servermod", "servermod.a.b(Y.java:1)", 500, "server");
  ModImpactTracker.recordEntityJoin("client", "othermod:widget", "othermod", "othermod.c.d(Z.java:1)");
  ModImpactTracker.emitPeriodic("server", nowNs);
  ModImpactTracker.emitPeriodic("client", nowNs + 1);

  // ---------------------------------------------------------------- 7. chunk ticket probe (1.10.1)
  ChunkTicketProbe.resetForTest();
  class TicketType { private final String name; TicketType(String name) { this.name = name; } @Override public String toString() { return name; } }
  class Ticket { final TicketType type; final Object key; Ticket(TicketType type, Object key) { this.type = type; this.key = key; } }
  class TicketOwner { final String modId; TicketOwner(String modId) { this.modId = modId; } }
  class DistanceManager { final java.util.Map<Long, java.util.Set<Ticket>> tickets = new java.util.TreeMap<>(); }
  class ChunkSource { final DistanceManager distanceManager = new DistanceManager(); }
  ChunkSource source = new ChunkSource();
  for (int i = 0; i < 5; i++) source.distanceManager.tickets.put((long) i,
          new java.util.LinkedHashSet<>(List.of(new Ticket(new TicketType("player"), null))));
  for (int i = 5; i < 8; i++) source.distanceManager.tickets.put((long) i,
          new java.util.LinkedHashSet<>(List.of(new Ticket(new TicketType("forced"), new TicketOwner("chunky")))));
  for (int i = 8; i < 10; i++) source.distanceManager.tickets.put((long) i,
          new java.util.LinkedHashSet<>(List.of(new Ticket(new TicketType("portal"), null))));
  source.distanceManager.tickets.put(10L,
          new java.util.LinkedHashSet<>(List.of(new Ticket(new TicketType("modloader"), new TicketOwner("chunky")))));
  long chunkT = t0 + 200L * SEC;
  ChunkTicketProbe.scan("minecraft:overworld", source, chunkT);
  String overworldTypes = ChunkTicketProbe.typesSummary("minecraft:overworld");
  c.contains(overworldTypes, "player:5", "ticket probe counts player tickets by type");
  c.contains(overworldTypes, "forced:3", "ticket probe counts forced tickets by type");
  c.contains(overworldTypes, "portal:2", "ticket probe counts portal tickets by type");
  c.contains(ChunkTicketProbe.modTicketsSummary(), "chunky:4", "ticket probe names the mod that owns its tickets");
  c.ok(ChunkTicketProbe.modTicketTotal() == 4, "mod ticket total across dimensions (got " + ChunkTicketProbe.modTicketTotal() + ")");
  ChunkTicketProbe.scan("minecraft:overworld", source, chunkT + 10L * SEC);
  c.contains(ChunkTicketProbe.ownerPresenceSummary("minecraft:overworld", chunkT + 10L * SEC),
          "presence_s=10", "ticket probe measures continuous owner presence across scans");
  c.contains(ChunkTicketProbe.ownerPresenceSummary("minecraft:overworld", chunkT + 10L * SEC),
          "stable_s=10", "ticket probe tracks how long owner ticket count has stayed unchanged");
  c.ok(ChunkTicketProbe.scannedCount("minecraft:overworld") == 11L, "ticket probe exposes scanned ticket count");
  ChunkSource netherSource = new ChunkSource();
  for (int i = 0; i < 2; i++) netherSource.distanceManager.tickets.put((long) i,
          new java.util.LinkedHashSet<>(List.of(new Ticket(new TicketType("player"), null))));
  ChunkTicketProbe.scan("minecraft:the_nether", netherSource);
  c.contains(ChunkTicketProbe.typesSummary("minecraft:the_nether"), "player:2", "ticket probe keeps dimensions separate");
  c.contains(ChunkTicketProbe.probeState("minecraft:the_nether"), "ok", "ticket probe state is retained per dimension");
  c.contains(ChunkTicketProbe.modTicketsSummary(), "chunky:4", "mod tickets stay stable across dimensions");
  ChunkTicketProbe.scan("minecraft:overworld", new Object(), chunkT + 20L * SEC);
  c.ok("none".equals(ChunkTicketProbe.typesSummary("minecraft:overworld")), "unavailable probe clears the dimension (stale counts never linger)");
  c.ok("none".equals(ChunkTicketProbe.ownerPresenceSummary("minecraft:overworld", chunkT + 20L * SEC)),
          "unavailable probe clears owner-presence history for that dimension");
  c.ok(ChunkTicketProbe.probeState("minecraft:overworld").startsWith("unavailable"), "probe degrades honestly on unexpected internals");
  c.contains(ChunkTicketProbe.probeState("minecraft:the_nether"), "ok", "one dimension failure does not overwrite another dimension's probe state");
  c.contains(ChunkTicketProbe.typesSummary("minecraft:the_nether"), "player:2", "other dimension unaffected by the failure");
  ChunkSource manyTypes = new ChunkSource();
  for (int i = 0; i < 14; i++) manyTypes.distanceManager.tickets.put((long) i,
          new java.util.LinkedHashSet<>(List.of(new Ticket(new TicketType("type" + i), null))));
  ChunkTicketProbe.scan("minecraft:the_end", manyTypes, chunkT + 30L * SEC);
  String truncatedTypes = ChunkTicketProbe.typesSummary("minecraft:the_end");
  c.contains(truncatedTypes, "type0:1", "ticket type truncation preserves the most common/ordered entries");
  c.contains(truncatedTypes, "truncated_more_types:3", "ticket type truncation summarizes the overflow count");

  ChunkProvenanceTracker.resetForTest();
  ChunkProvenanceTracker.record("minecraft:overworld", "chunky", chunkT);
  ChunkProvenanceTracker.record("minecraft:overworld", "chunky", chunkT + SEC);
  c.contains(ChunkProvenanceTracker.candidates("minecraft:overworld", chunkT + 2L * SEC),
          "chunky:2", "chunk event candidates aggregate inside the live window");
  c.ok("none".equals(ChunkProvenanceTracker.candidates("minecraft:overworld", chunkT + 121L * SEC)),
          "old chunk event stack candidates expire instead of accumulating for the full session");

  // ---------------------------------------------------------------- 8. chunk lifecycle (bounded, coordinate-only evidence)
  ChunkLifecycleTracker.resetForTest();
  ChunkLifecycleTracker.onLoad("minecraft:overworld", 4, -7, t0);
  String lifecycleAtTen = ChunkLifecycleTracker.summary("minecraft:overworld", t0 + 10 * SEC);
  c.contains(lifecycleAtTen, "active_tracked=1", "chunk lifecycle tracks an observed loaded chunk");
  c.contains(lifecycleAtTen, "oldest_active_s=10", "chunk lifecycle measures observed age since load event");
  c.contains(lifecycleAtTen, "loads_60s=1", "chunk lifecycle counts recent loads");
  ChunkLifecycleTracker.onUnload("minecraft:overworld", 4, -7, t0 + 15 * SEC);
  String lifecycleAfterUnload = ChunkLifecycleTracker.summary("minecraft:overworld", t0 + 15 * SEC);
  c.contains(lifecycleAfterUnload, "active_tracked=0", "chunk lifecycle removes observed unloaded chunk");
  c.contains(lifecycleAfterUnload, "residence_samples=1", "chunk lifecycle records observed load-to-unload duration");
  c.contains(lifecycleAfterUnload, "avg_residence_s=15", "chunk lifecycle computes average residence duration");
  c.contains(lifecycleAfterUnload, "max_residence_s=15", "chunk lifecycle computes maximum residence duration");
  ChunkLifecycleTracker.onUnload("minecraft:overworld", 99, 99, t0 + 16 * SEC);
  ChunkLifecycleTracker.onLoad("minecraft:overworld", 8, 8, t0 + 17 * SEC);
  ChunkLifecycleTracker.onLoad("minecraft:overworld", 8, 8, t0 + 18 * SEC);
  String lifecycleAnomalies = ChunkLifecycleTracker.summary("minecraft:overworld", t0 + 18 * SEC);
  c.contains(lifecycleAnomalies, "unmatched_unloads_60s=1", "unmatched unloads are explicit recent-window anomalies");
  c.contains(lifecycleAnomalies, "duplicate_loads_60s=1", "duplicate loads are explicit recent-window anomalies");
  c.contains(lifecycleAnomalies, "active_tracked=1", "duplicate load does not duplicate active chunk state");
  c.contains(ChunkLifecycleTracker.summary("minecraft:overworld", t0 + 80 * SEC), "loads_60s=0",
          "chunk lifecycle recent event counters expire after the 60-second window");

  // ---------------------------------------------------------------- 9. allocation profiling (1.12.0)

  // synthetic profiles drive the verdict logic; the real JVM recording is verified afterwards
  java.util.Map<String, Long> allocDominant = new java.util.LinkedHashMap<>();
  allocDominant.put("mobdismemberment", 712L * mb);
  allocDominant.put("oculus", 120L * mb);
  allocDominant.put("xaerominimap", 64L * mb);
  java.util.Map<String, Long> classesDominant = new java.util.LinkedHashMap<>();
  classesDominant.put("EntityGib", 500L * mb);
  long dominantBytes = 896L * mb;
  AllocationProfiler.Profile strong = new AllocationProfiler.Profile(8000, 912, 3, 0, 0,
          dominantBytes, dominantBytes, 0, 0, 0, 0, 0, false, allocDominant, classesDominant, java.util.Map.of(),
          java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), null);
  String attributed = MemoryChurnTracker.churnLineForTest("server", new long[] {t, 1000, 2200}, 1200, true, t, strong);
  c.contains(attributed, "verdict=churn_attributed", "one dominant allocator upgrades the churn verdict");
  c.contains(attributed, "alloc_mod=mobdismemberment alloc_share=79%", "the attributed mod and its measured share");
  c.contains(attributed, "alloc_mods=mobdismemberment:712,oculus:120,xaerominimap:64", "measured megabytes per mod");
  c.contains(attributed, "alloc_classes=EntityGib:500", "measured allocation classes");
  c.contains(attributed, "alloc_events=912", "sample count in the line");
  c.contains(attributed, "note=allocation_sample_names_the_allocator_not_its_intent", "attribution stays honest about intent");
  c.contains(attributed, "alloc_coverage_pct=100", "allocation coverage reports mod-attributed sample bytes");
  AllocationProfiler.Profile partialCoverage = new AllocationProfiler.Profile(8000, 900, 5, 0, 0,
          1000L * mb, 500L * mb, 0, 0, 0, 0, 0, false,
          java.util.Map.of("singlemod", 500L * mb), java.util.Map.of(), java.util.Map.of(),
          java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), null);
  c.ok(partialCoverage.topModShare() == 50, "dominant share denominator includes unassigned sampled bytes");
  c.notContains(attributed, "لا_يعرف", "allocation line arabic-free");
  java.util.Map<String, Long> allocDiffuse = new java.util.LinkedHashMap<>();
  allocDiffuse.put("somemod", 300L * mb);
  allocDiffuse.put("othermod", 400L * mb);
  long diffuseBytes = 700L * mb;
  AllocationProfiler.Profile diffuse = new AllocationProfiler.Profile(9000, 700, 1, 0, 0,
          diffuseBytes, diffuseBytes, 0, 0, 0, 0, 0, false, allocDiffuse, java.util.Map.of(), java.util.Map.of(),
          java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), null);
  String unattributed = MemoryChurnTracker.churnLineForTest("server", new long[] {t, 1000, 1700}, 700, true, t, diffuse);
  c.contains(unattributed, "verdict=churn_unexplained", "diffuse allocators never get a mod verdict");
  c.contains(unattributed, "alloc_mods=somemod:300,othermod:400", "diffuse allocators are still reported measured");
  c.contains(unattributed, "note2=allocation_sample_names_the_allocator_not_its_intent", "intent note on the unattributed path");
  AllocationProfiler.Profile pathCandidates = new AllocationProfiler.Profile(5000, 80, 0, 0, 0,
          100L * mb, 100L * mb, 4, 256L * 1024L, 2, 0, 3, true,
          java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(),
          java.util.Map.of("Class Loader Data/<unknown>", 2L), java.util.Map.of("examplemod", 2L),
          java.util.Map.of("ExampleCache", 2L), null);
  String pathLine = AllocationProfiler.profileFields(pathCandidates);
  c.contains(pathLine, "gc_root_path_requested=true", "leak snapshots report whether GC-root paths were requested");
  c.contains(pathLine, "old_object_referrer_mods=examplemod:2", "retention path mod is shown as evidence candidate");
  c.contains(pathLine, "old_object_path_skipped_links=3", "JFR path skipped-link metadata is preserved");
  c.contains(pathLine, "old_object_path_truncated_samples=0", "path traversal truncation is reported explicitly");
  c.notContains(pathLine, "retention_owner=examplemod", "a reference-path candidate is not promoted to an unproven exact owner");
  AllocationProfiler.Profile failed = new AllocationProfiler.Profile(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false,
          java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), java.util.Map.of(),
          java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), "jfr_unavailable_no_recorder");
  String degradedChurn = MemoryChurnTracker.churnLineForTest("client", new long[] {t, 1000, 1700}, 700, true, t, failed);
  c.contains(degradedChurn, "alloc_profile=unavailable reason=jfr_unavailable_no_recorder", "JFR failure degrades honestly");
  c.contains(degradedChurn, "verdict=churn_unexplained", "a failed profile never invents attribution");
  String disabled = MemoryChurnTracker.churnLineForTest("client", new long[] {t, 1000, 1700}, 700, true, t, null);
  c.contains(disabled, "alloc_profile=disabled_by_config", "config-off is visible in the line");
  // real JVM smoke test on THIS Java: the event name and fields must exist on the game's Java 17
  AllocationProfiler.startSync("client");
  for (int i = 0; i < 300; i++) {
    byte[] block = new byte[1024 * 1024];
    if (block[0] == 1) System.out.print("");
    try { Thread.sleep(5); } catch (InterruptedException interrupted) { break; }
  }
  AllocationProfiler.Profile real = AllocationProfiler.stopAndParse("client");
  c.ok(real.error() == null, "real JFR recording parsed without error" + (real.error() == null ? "" : " (got " + real.error() + ")"));
  c.ok(real.events() >= 10, "real JFR captured allocation samples (events=" + real.events() + ")");
  c.ok(real.windowMs() > 0, "real JFR window is measured");
  AllocationProfiler.startRollingSync("client");
  java.util.List<Object> retainedForJfr = new java.util.ArrayList<>();
  for (int i = 0; i < 80; i++) retainedForJfr.add(new byte[64 * 1024]);
  AllocationProfiler.Profile rolling = AllocationProfiler.snapshotRollingForTest("client");
  c.ok(rolling.error() == null, "rolling JFR snapshot can be copied and parsed while the ring remains live");
  c.ok(AllocationProfiler.rollingRunning("client"), "rolling JFR snapshot does not stop the live bounded ring");
  c.ok(rolling.error() == null, "HotSpot GC-root-path dump or ordinary fallback returns a valid rolling profile");
  c.ok(rolling.oldObjectPathSamples() <= rolling.oldObjectSamples(),
          "parsed complete reference paths cannot exceed sampled old objects");
  AllocationProfiler.stopRollingForTest("client");

  // ---------------------------------------------------------------- 10. mod-level dominance red (1.10.1)
  // the display recorder sees LEVELS (Warning.type is always blank); the record TYPE is asserted on the log line
  java.util.List<String> shownLevels = new java.util.ArrayList<>();
  java.util.List<Boolean> shownRefreshes = new java.util.ArrayList<>();
  WarningSystem.Display recorder = w -> { shownLevels.add(w.level.name()); shownRefreshes.add(w.refresh); };
  WarningSystem.setDisplay("server", recorder);
  WarningSystem.setDisplay("client", recorder);
  // evidence gate: below-evidence incidents never count toward dominance
  shownLevels.clear();
  for (int i = 1; i <= 3; i++)
    DiagnosticsLog.log("SERVER_INCIDENT id=HT-W" + i + " first=00:01:00.000 last=00:01:05.000 count=1 total_ms=1500"
            + " max_ms=1500 phase=steady top_mod=weakmod frame=com.w.A" + i + " samples=11 share=100%"
            + " verdict=CONFIRMED cause=weakmod");
  c.ok(shownLevels.isEmpty(), "below-evidence incidents never count toward the dominance gate");
  // per-frame priority: three incidents of the SAME frame keep the classic per-frame red
  shownLevels.clear();
  shownRefreshes.clear();
  for (int i = 1; i <= 3; i++)
    DiagnosticsLog.log("SERVER_INCIDENT id=HT-F" + i + " first=00:01:10.000 last=00:01:15.000 count=1 total_ms=1500"
            + " max_ms=1500 phase=steady top_mod=framemod frame=com.frame.A.run samples=40 share=95%"
            + " verdict=CONFIRMED cause=framemod");
  c.ok(shownLevels.equals(List.of("RED")), "same frame 3x fires exactly one classic red");
  c.contains(WarningSystem.lastWarningLine(), "type=server_hitch", "per-frame red keeps its record type");
  c.contains(WarningSystem.lastWarningLine(), "count=3 verdict=CONFIRMED incident_id=HT-F3", "the per-frame red belongs to the third sighting");
  // dominance: one mod, four DIFFERENT frames, each incident confirmed on its own. The four feeds can share one
  // wall second with the framemod red above, so the third's red may be screen-skipped (one warning per second);
  // the LOG line and its counters are what the assertions read
  shownLevels.clear();
  shownRefreshes.clear();
  String[] rotating = {"com.task.A.run", "com.task.B.work", "com.task.C.poll", "com.task.D.sync"};
  for (int i = 1; i <= 4; i++)
    DiagnosticsLog.log("RENDER_INCIDENT id=HT-R" + i + " first=00:02:00.000 last=00:02:05.000 count=1 total_ms=3500"
            + " max_ms=3500 phase=steady top_mod=taskymod frame=" + rotating[i - 1] + " samples=40 share=100%"
            + " verdict=CONFIRMED cause=taskymod");
  c.contains(WarningSystem.lastWarningLine(), "type=multi_task_dominance",
          "the third confirmed incident of a rotating mod fires the dominance red");
  c.contains(WarningSystem.lastWarningLine(), "confirmed_hitches=4", "the fourth incident raises the confirmed-hitch count");
  c.contains(WarningSystem.lastWarningLine(), "distinct_frames=4", "the fourth incident raises the distinct-frame count");
  c.contains(WarningSystem.lastWarningLine(), "frames=A,B,C,D",
          "dominance red lists the rotating frames (short class names, like every frame field)");
  c.contains(WarningSystem.lastWarningLine(), "evidence=three_or_more_confirmed_incidents_of_one_mod", "dominance evidence field");
  c.contains(WarningSystem.lastWarningLine(), "repeats=2 folded=true", "the fourth incident is a cooldown fold, not a second chat red");
  c.ok(!shownRefreshes.isEmpty() && shownRefreshes.get(shownRefreshes.size() - 1),
          "the fold refreshed the hotbar with (x2)");
  c.ok(shownRefreshes.size() <= 2 && (shownRefreshes.size() < 2 || !shownRefreshes.get(0)),
          "at most the first red and the fold reached the screen, and the fold is refresh-only");
  c.notContains(WarningSystem.lastWarningLine(), "لا", "dominance red arabic-free");

  // ---------------------------------------------------------------- close and verify the file
  DiagnosticsLog.stop("ht");
  Path file = null;
  for (int i = 0; i < 100 && file == null; i++) {
    try (java.util.stream.Stream<Path> files = Files.list(dir.resolve(DiagnosticsLog.LOG_FOLDER))) {
      file = files.filter(p -> p.getFileName().toString().endsWith(".txt"))
              .max(java.util.Comparator.comparingLong(p -> p.toFile().lastModified())).orElse(null);
    } catch (Exception retry) { }
    if (file == null) Thread.sleep(50);
  }
  c.ok(file != null, "log file written under LagSentinel/ (tests use the layout constant)");
  String text = file == null ? "" : Files.readString(file);
  c.contains(text, "HOST_PROFILE cores=", "HOST_PROFILE reached the log");
  c.contains(text, "MOD_IMPACT_PROFILE side=server mod=servermod", "server profile only server mods");
  boolean serverLineClean = true;
  if (text.contains("MOD_IMPACT_PROFILE side=server")) {
    String serverLine = text.split("MOD_IMPACT_PROFILE side=server")[1].split("\n")[0];
    serverLineClean = !serverLine.contains("othermod");
  }
  c.ok(serverLineClean, "server profile does not mix client data");
  c.contains(text, "MOD_IMPACT_PROFILE side=client mod=othermod", "client profile only client mods");
  c.contains(text, "join_stack_sampling=every_8th_join_event", "join sampling documented on the profile");
  c.contains(text, "ticket_types=", "CHUNK_CENSUS carries the ticket probe fields");
  c.contains(text, "mod_tickets=none", "census reports none before any probe run (honest empty state)");
  c.contains(text, "type=multi_task_dominance", "the dominance red reached the log file");
  c.notContains(text, "لا_يعرف", "whole log arabic-free");
  c.notContains(text, "لست_متأكد", "whole log arabic-free 2");

  System.out.println("TOTAL_HT_CHECKS=" + counters[0] + " PASSED=" + counters[1]);
  if (counters[1] != counters[0]) { System.out.println("HT FAILED"); System.exit(1); }
  System.out.println("ALL OK");
}}
