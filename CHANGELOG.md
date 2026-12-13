# Changelog

How LagSentinel evolved, condensed. Each entry is what I changed, why, and what it fixed in a real
session. The full test evidence for each step lives in [VERIFICATION.md](VERIFICATION.md).

## 1.0.0-fabric — Fabric 1.20.1 Update

Updated the whole mod from Forge 1.20.1 to Fabric 1.20.1 while keeping every diagnostic feature:
hitch/stall/freeze attribution, conflict detection, explosion incidents, capacity verdicts, crash
analysis, disk I/O and memory pressure, entity lifecycle monitoring, self-protection and the two
journals.

- Build: Fabric Loom (Gradle 8.5, Loom 1.5.8), Fabric Loader 0.15.11, Fabric API 0.92.2+1.20.1,
  official Mojang mappings. Artifact: `LagSentinel-fabric-1.20.1-1.0.0.jar`.
- Metadata and entry points: `fabric.mod.json` replaces `mods.toml`; `ModInitializer` /
  `ClientModInitializer` replace `@Mod`; client code lives in a client entry point so a dedicated
  server never loads it.
- Events: server lifecycle, server/client ticks, entity load/unload, living damage/death, chunks,
  commands, resource reloads and key bindings now use Fabric API callbacks. Remaining Forge-only
  hooks are Mixins (frame boundary, sound play, projectile hit, item use start/stop/finish,
  explosion finalize, post-damage hurt).
- Config: `ForgeConfigSpec` replaced by a properties-backed `DiagnosticsConfig` in
  `config/lagsentinel-common.properties`; every key, default and accessor is preserved and the file
  is generated with all defaults on first launch.
- Platform integration: `FMLPaths`/`FMLEnvironment`/`ModList` replaced by `FabricLoader`; mod
  discovery for the package index and conflict scan uses Fabric origins; the crash analyzer,
  package index, origin trace and guarded surface know Fabric's packages too.
- Conflict scanner: reads `fabric.mod.json` mixin configs, access wideners and `depends`/`recommends`
  version predicates (with a Fabric predicate parser) alongside the old `mods.toml`/Maven-range path.

## 1.0.0 — open-source release (2026-12-10)

The 1.20.1 patch line consolidated into one release, re-versioned as **1.0.0**. The current audited
source and test results are recorded in [VERIFICATION.md](VERIFICATION.md).

**Audit follow-up (2026-12-10).** Removed the operator chat fault path and its stale configuration, test,
and guide entries. DIAGNOSTIC now refuses all stop requests; a separately armed TEST window is required
for the attack harness, and direct fault-map writes remain blocked. The supervisor now reports recovery
only after a later supervised execution succeeds. The orphan `player_snapshot_tracker` registration was
removed; live and held log records pass through privacy redaction before they are retained or written.

**Privacy rework — the player is never described.** I removed the last player-facing records entirely:

- Deleted records: the identity line (`identity_line=...`), `PLAYER_SNAPSHOT` and
  `CLIENT_PLAYER_SNAPSHOT` (health/food/xp/selected item/full inventory), `INCIDENT_PLAYER`
  (`place=`), `PLAYER_LOGIN`/`PLAYER_LOGOUT`, `BLOCK_BREAK`/`BLOCK_PLACE` and the three
  `PLAYER_*_CLICK` action records, the near-player ±10-block cube (`LAG_AREA_SNAPSHOT_BEGIN/END`,
  `LAG_AREA_ENTITY`, `LAG_AREA_ENTITY_OVERFLOW`, the `ENTITY_SNAPSHOT` near/far census with
  `player_pos=`), `PlayerContext` (`near_player=`/`player_item=`), `PlayerSnapshotTracker`, and the
  now-dead `AreaLogCompaction`.
- Stripped fields: `player=` from every `CLIENT_HITCH`, `world=` from `CLIENT_HEARTBEAT`,
  `dimension=` and the server address from `CLIENT_WORLD_JOIN` (only singleplayer/multiplayer
  remains), `dimension=` from client-side `WORLD_SNAPSHOT`, `sound_pos=`/`distance_to_player=`/
  `player_pos=` from `SOUND_PLAY`, `near_player` from the combat summaries, `observer_uuid`/
  `dimension`/`pos`/`distance_to_player`/`near` from the explosion records, `pos=` from
  `EXPLOSION_INCIDENT_*_DETAIL`, and `nbt=` from every item description.
- Explosion evidence is intact but anonymous: the blast is registered internally
  (`LogPolicy.noteServerExplosion`), so dedup and spawn correlation still work while nothing about
  the place or the observer reaches the log. The explosion source is written as an **entity type**,
  not a uuid — a player-lit TNT can no longer leak the player's UUID.
- Retained entity evidence reports type and state; the later centralized privacy pass redacts structured
  coordinate and dimension fields before policy processing and writing.
- `PlayerPrivacyRegressionTest` now covers the central redactor, raw UUIDs, held records and replay, plus
  removal of the nearby-player census. The old radius-geometry test was replaced.
- Privacy containment: the log policy still had a pass-through branch for the four removed
  `LAG_AREA_*` record names — a patch4 leftover. No producer writes them any more, but any future
  path that did would have published straight into the log. The branch now discards and counts, and
  two new regression checks prove a synthetic `LAG_AREA` record is contained and never reaches the
  detail appendix.
- Build wiring: the deleted radius test's Gradle task is gone, and the replacement suites run under
  `gradlew check`. The latest Sandbox build passed all 14 regression suites and 431 checks; see
  VERIFICATION.md for the command, environment and limits of that run.

**Independent conflict report (folded in from the 1.0.1 hardening step).** `conflict_detector.txt` is
now a separate file, opened before the menu and replaced once per process launch (not per world). It
keeps every finding the scanner produces in full — no 6-example sampling, no result-count cap, and no
160-character evidence truncation; an exact repeat updates an in-place `X N` counter instead of adding a
new line. A different target, mod pair or evidence string is always a different finding, even when the
finding *kind* is the same. `DEAD_CODE_CANDIDATE` and `BROKEN_METHOD_CANDIDATE` results, plus observed
linkage/Mixin errors, are written to both the dedicated report and the main journal with full evidence
(message, stack, source file/line, candidate mod, and the bytecode call site when one was found —
`caller=none_in_scanned_bytecode` when the scanned bytecode shows no caller at all, since a call to code
suspected unused cannot be invented). Repeated code-error counters are folded into one summary at session
close instead of repeating the full detail. Read/time/comparison budgets still protect the running game;
hitting a budget is reported as an incomplete scan, not a policy of hiding found results. Dead-code
filtering is still not proof that code is dead — reflection, Mixin and dynamic calls may not appear in
the index — and a mod merely present on the stack, namespace or source is still not proof it caused the
error. Verified: full build, JAR renaming, 15 regression suites (481 checks) on JDK 17; not run inside
Minecraft or on Windows.

**Cost reduction and report-accuracy fixes (folded in from the 1.0.2 hardening step).** Built on the
1.0.1 source, this step responded to concrete numbers seen in real uploaded reports (a 14.4 s / 34,462-read
client resource audit; a 24.4 s / 110,414-entry, `complete=false` archive scan) and to real duplication
found in them (`readResolve`/`writeObject` dead-code candidates flagged despite being private JVM
serialization hooks with no required direct caller; many findings written twice, once as
`CONFLICT_FINDING` and again as `CONFLICT_EVIDENCE`, re-describing the same evidence; `mod_resources`
appearing as if it were the responsible mod when it is only an aggregate package name). Fixes, none of
which drop a discovered finding:
- Moved privacy redaction of live records outside the central log lock (log ordering, queueing and
  session-lifecycle protection stay inside the lock); split the sound-aggregation lock from the log lock
  so logging is never called while the sound lock is held (explosion sounds stay exempt from throttling).
- Regexes and resource-type sets are built once, not per finding/line; the capacity parser no longer makes
  a full string copy to extract each field; a finding's evidence, owner, confidence, limitation and
  resource classification are merged into one complete record instead of several redundant ones — no
  unique target is dropped and no long evidence is truncated; mod-pair lines stay for conflicts with real
  static evidence, and full runtime-error snapshot sections stay separate.
- Each new conflict-report finding is still written immediately as one batched write; repeat-counter
  updates are now batched in memory and flushed every 250 ms, then flushed again at clean shutdown — no
  sampling is used for unique findings. Caveat: on a sudden crash or kill, the counter shown on disk can
  lag the in-memory count during that last flush window; unique detail does not wait on the counter timer,
  but there is no durability guarantee across a power loss — only an explicit disk sync at clean close. A
  report read mid-game may show counters not yet updated.
- Dead/broken-code candidates are no longer produced when the call-usage index or scan is incomplete — that
  conclusion is reported as undecided rather than accusing a method; this does not stop collection of
  linkage errors actually observed at runtime, or their stacks. Known serialization call signatures are
  excluded, and static `MethodHandle`/bootstrap references are counted as bytecode calls. Two mods merely
  appearing together on a linkage/Mixin/resource error stack is not by itself grounds for a
  "conflict between two mods" line — the participant list and original evidence are still kept. Matching
  an already-read referenced resource's content by path and SHA-256 adds source candidates to existing
  findings without re-reading files or producing a separate line per healthy resource; no match, or an
  index not yet ready, stays unknown rather than inferred from namespace — a content match proves matching
  content exists in a candidate archive, not which resource pack is actually active or which mod is at
  fault. Added timing for log-lock wait, conflict-report write operations and memory-growth stack capture —
  elapsed time, not CPU, and not folded into the event-handler cost share. Added current-worker-thread CPU
  time at the end of a resource/archive scan only where the JVM already exposes it — not a newly enabled
  monitoring feature, and not all-thread or whole-process CPU.
- Welcome screen: replaced the Skip and "don't show again" buttons with a single **Continue** button under
  the full text; the old hide preference is ignored, so the notice shows once per launch (report-destination
  settings are kept); clarified that both the diagnostic log and the conflict report are sent, and that on a
  crash the files are sent after the game closes, before the next launch; the privacy/redaction notice before
  any record is retained is unchanged; no player identity, position, inventory, action or nearby-entity
  monitoring was added. Memory-monitoring frequency and probes were not reduced — only the cost of capturing
  growth stacks was measured.
  Verified: build without network access, JAR renamed for the real environment; 16 regression suites, 504
  checks total, including 23 new performance/report-accuracy checks (10,000-iteration exact final counter,
  reduced counter-update churn, UTF-8 and concurrency, long-message and unique-resource retention,
  serialization/MethodHandle handling, incomplete-index behavior, dual-journal privacy and separation, object
  lifecycle). Not run inside Minecraft; no in-game screen test; no Windows run; no before/after FPS or CPU
  comparison on the original pack.

**Full internal-security audit (folded in from the 1.0.3 hardening step).** Built on the 1.0.2 source; a
dedicated pass looking only for bugs and security gaps in the mod's own protection layer. Confirmed, and
fixed, four defects; confirmed three points raised about the request itself; added 27 new regression checks
covering them.
- **`GuardedRegistry` extended `ConcurrentHashMap` and did not intercept every mutation path — confirmed,
  and worse than it first looked.** Of the 14 mutating `ConcurrentHashMap`/`Map` methods plus its collection
  views, only 6 were actually guarded. `putAll`, `compute`, `computeIfPresent`, `merge`, both `replace`
  overloads, `replaceAll`, and every mutation through `values().remove(...)`,
  `entrySet().iterator().remove()` or `keySet().retainAll(...)` were open. Verified on a live JVM that these
  paths reach `ConcurrentHashMap`'s own internal methods directly, see no override, and never record
  `CORE_TAMPER` — so a reflective `computeIfPresent(k, (k, v) -> null)` could silently delete a supervised
  system's registry entry with no record at all. `FaultInjector`'s `FaultMap` had the same gap
  (`putAll`/`compute`/`computeIfPresent`/`replaceAll`).
- **A permanent `handlersRepaired` latch in `CoreIntegrity` — confirmed.** After the first successful event-
  handler repair, the check returned early forever (`if (handlersRepaired) return false;`), so a second
  handler loss in the same process would never be detected or repaired again, while the log kept implying
  everything was fine.
- **A static-scan finding is not proof a conflict actually happened at runtime — confirmed as a sound
  principle, with one practical gap.** The wording was already honest (`evidence_confidence`,
  `two_mod_conflict_confirmed=false`, limitation text). The gap: nothing explicitly linked an earlier static
  finding to a later runtime error on the same target, leaving the reader to match them by hand.

Fixes:
1. **Both guarded maps rebuilt as composition, not inheritance** (`SelfSupervisor` / `FaultInjector`):
   `GuardedRegistry` now implements `ConcurrentMap` over an internal store instead of extending
   `ConcurrentHashMap` — every mutating method on the interface goes through `TamperGuard` (refuse + record
   `CORE_TAMPER` + counter), the `keySet`/`values`/`entrySet` views are handed out unmodifiable and throw
   `UnsupportedOperationException` instead of silently deleting, and legitimate internal writes go through
   `putDirect`/`clearDirect` (not visible through the `Map` interface). `FaultMap` was converted the same
   way. Every general-purpose reflective mutation path is now either refused-and-recorded or blocked by
   exception; no silent path is left (the shadow copy remains a safety net for the narrow set of things no
   Java guard can intercept at all, such as direct field injection through `sun.misc`).
2. **Repeatable repair in `CoreIntegrity`**: the permanent latch is gone; detection re-arms whenever ticks
   resume (`gapMs < HANDLER_GAP_MS` resets the window), the DETECTED/RECOVERY pair repeats on every new
   detach (alarm pair throttled to 10 s while the check itself still runs every second), and the repair
   itself is now idempotent in `LagSentinel` (unregister-then-register), so a repeated repair after a
   repeated detach cannot double the event records.
3. **The conflict error-capture worker can no longer busy-spin at 100% CPU** (`ConflictLogObserver`): on
   interrupt, `poll(100ms)` used to throw immediately on every loop (the interrupt flag stayed set), spinning
   forever and making the queue impossible to drain on shutdown. The flag is now cleared so `poll` blocks
   again normally, and shutdown drains the queue without any blocking calls.
4. **Declared memory limits in `ConflictDiagnostics`**: `MAIN_UNIQUE`, `REPLAY` and `RUNTIME_UNIQUE` had no
   cap at all — a hostile or broken mod flooding the error log with distinct "unique" errors could grow this
   state for the whole session. Now bounded at 16384/8192/4096, every overflow is counted and reported
   (`CONFLICT_MIRROR_LIMIT`, `CONFLICT_DEDUP_LIMIT`, `replay_overflow=` in `CODE_EVIDENCE_REPLAY`), and
   `repetition_type=dedup_capped_new_incident` says honestly when a matching repeat is no longer being
   folded because the cap was hit.
- **Static-to-runtime correlation** (the third request point): `CONFLICT_STATIC_RUNTIME_LINK` — when an
  observed runtime error (linkage/Mixin/resource) arrives, its failing frame classes, missing symbol and
  resource ids are indexed against previously published static-finding targets (`STATIC_TARGETS`): same
  class, or the same `assets/ns/...`/`data/ns/...` identifier under both namings. Produces one link line per
  (target, static-kind) pair: `runtime_kind=`, `static_kind=`, `target=`,
  `correlation_only=true runtime_error_observed=true static_overlap_confirmed=false
  two_mod_conflict_confirmed=false`, capped at 8 lines per observation (`static_links_truncated=true`
  beyond that). Mirrored into the main journal as code evidence. Meaning: the same target appeared in both
  layers — evidence the two findings are talking about the same thing, never proof the overlap caused the
  error.
- Noted and deliberately left as-is: `ORIGINS`/`STARTED_NS`/`REENABLED` in `FaultInjector` are unguarded
  metadata maps — poisoning them via reflection only corrupts "who requested it" text, not the actual fault
  state (read from the guarded `DISABLED_UNTIL_NS`); the single-character `x|y|z` privacy redaction is
  theoretically broader than strictly needed but no real collision with a legitimate field was found (
  `index=`/`chunk_x=` are protected by a negative lookbehind), and the cost is lost diagnostic detail, not a
  privacy leak; `ConflictDiagnostics.runtime(...)` has no production caller (test-only) and was kept
  deliberately; an interrupted `ConflictReportLog` write mid-session can leave a stale fragment at the old
  position until the next write (non-destructive).
- Verified offline on JDK 21: Tier 1 — 57 non-Minecraft-importing source files compiled against full stubs
  for log4j2, gson, ASM, nightconfig, maven-versioning, `ForgeConfigSpec` and `FMLEnvironment`, and
  oshi/JNA (155 class files, no errors). Tier 2 — syntax-parsed the 12 game-side-only files. Tier 3 —
  compiled all 17 test files. Tier 4 — actually run and passing: ProtectionPolicy (6), SelfSupervisor (6),
  the new GuardedSurface suite (27 checks: every mutation surface of both guarded maps, double handler
  repair, and 12 CORE_TAMPER refusals), LogFormat (17), LogCompaction (5), LoggerActivity (21),
  SingleJournal (14), EntityLifecycleMonitor (35), DiskIo (52) — 183 checks total. The six ASM/gson tests and
  PlayerPrivacy (needs real `AreaEntityMonitor` logic) only compiled here; they run under the full Gradle
  build as in 1.0.2. Not run inside Minecraft, not on Windows, no before/after FPS/CPU measurement.

**Dedicated-server safety fix (folded in from the 1.0.4 hardening step, the last step before this
release).** Built on the audited 1.0.3 source, one code change: `StallWatchdog` (shared between sides)
called `ClientDiagnostics.currentScreenName()` when writing a `THREAD_STALL_*_ATTRIBUTION` line, and the
client class it belongs to imports `net.minecraft.client.*`, which does not exist on a dedicated server.
The only guard was a runtime ternary (`serverMonitor ? "" : ...`) — a pattern that usually survives thanks
to HotSpot's lazy class resolution, but is exactly the pattern that intermittently kills server
installs, while `mods.toml` still declares the mod safe on either side. Fix: a side-agnostic holder,
`ScreenContext` (one `volatile String` field, default `none`) — the client tick pushes the current screen
name into it, the watchdog thread reads from it, so the shared report path never again holds a reference
to a client class. Log output is byte-identical (same `screen=` field, same value in
`THREAD_STALL_*_ATTRIBUTION`); the `volatile` holder also fixed a pre-existing unsynchronized cross-thread
read of the non-`volatile` `mc.screen` field. `currentScreenName()` was removed from `ClientDiagnostics`
entirely so the pattern cannot return; a full-tree review found no other shared file importing a client
class, and `WelcomeScreen` is only ever reached through `WelcomeScreenEvents`, which is `Dist.CLIENT`-gated
(the safe, standard pattern). Required before publishing: `gradlew assemble check` on JDK 17, and one
dedicated-server smoke test (install, join once from a client, confirm no `NoClassDefFoundError`/
`ClassNotFoundException` for a `net.minecraft.client` class in the server log).

## 1.20.1 patch line (condensed)

- **patch11** — hardening of the conflict scanner and journal (the line this release continues).
- **patch10** — hybrid entity-lifecycle monitor: join/leave + census, side/dimension/type baselines,
  conservative learning (fresh DISCARDED samples only, killed/unloaded/reloaded excluded), cached
  percentiles, bounded state. Restored tick/chunk/archive warnings removed in patch9; fixed duplicate
  `Set.of` entries crashing the conflict presentation.
- **patch9** — generic entity-lifecycle system replaced the corpse-specific warning; p90 + safety
  margin against false alarms; 9 new synthetic tests.
- **patch8** — conflict audit + single-journal consolidation: HIGH/CRITICAL findings keep every full
  record, grouped missing/invalid resources, cross-mod overlap summary, Access Transformer collision
  checks, one `latest_session-1.txt` per session (no overflow parts that read like new sessions).
- **patch7** — Windows Kernel32 process I/O + OSHI physical-disk metrics with explicit capability
  states and partial-fallback safety.
- **patch6** — evidence-aware severity, chunked runtime details, source files/lines, exact archive
  ownership, bytecode invocation candidates, named model/texture paths.
- **patch5** — provider-aware archive access, streamed binary hashing, side-aware Mixin/refmap
  candidates, runtime archive correlation.
- **patch4** — near-entity detail shrunk to incident-only snapshots (this plumbing was removed
  entirely in 1.0.0).
- **patch3** — incident snapshot capture from retained frames (no per-tick rescan).
- **patch2** — reliability fixes on the 1.20.0 conflict layer.

## 1.20.0 — conflict detection inside the mod

Bounded read-only archive bytecode/resource analysis, resource-reload auditing, observed loader
error capture. Risk and evidence confidence kept independent. 47 fixture + 15 logger integration
checks; full ForgeGradle build and reobfJar succeeded on Java 17 / Forge 1.20.1-47.3.0.

## 1.19.x — the logging layer rebuilt

- **1.19.5** — introduced a guarded operator fault-command channel, later removed in the audit follow-up;
  near entities became incident-only; unmistakable part-file naming (`latest_session-1_part-002.txt`).
- **1.19.4** — CoreIntegrity core guardian (shadow registrations, log-session rebuild, handler
  re-registration), never-ran alarm gating, hold-and-replay while the log is dead; single-journal
  suite added (12/12).
- **1.19.2** — noise gate (idle-play records only written near incidents) and the first privacy
  rules (UUID never written); **1.19.3** — fixed rules, nothing to configure; **1.19.1** —
  protection rewrite; **1.19.0** — disk I/O pressure + JFR churn episodes, grounded in JDK probe
  experiments (verified `jdk.OldObjectSample` field semantics on JDK 17 and 21 before writing code).

## Earlier line (1.10–1.18)

- **1.17/1.18** — offline-safe attribution (no live Minecraft references in watchdog threads),
  bounded pre-incident history, external watchdog.
- **1.10–1.12** — multi-task dominance red, chunk-tracker evidence rules (a renderer was once blamed
  617 times for chunks it only drew — that rule exists because of it), entity census, red/yellow
  warning system.
- **1.4–1.7** — area monitoring, lag START/END pairs, explosion incidents, the warning system's
  yellow/orange/red escalation.
