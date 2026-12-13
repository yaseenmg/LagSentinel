# LagSentinel

A Fabric 1.20.1 diagnostic mod that finds **likely causes of lag** in a modpack — the specific mod,
the specific thread, the specific resource — with evidence and explicit uncertainty. Author: **yaseen_mg**. License: MIT.
Current version: **1.0.3** (the 1.20.1 patch line consolidated and re-versioned as 1.0.0 for open-source release; re-run the verification suites before publishing — see [VERIFICATION.md](VERIFICATION.md)).

## Why I built it

A modpack of mine froze for 42 seconds at a time, and the existing logs were useless: thousands of
unrelated lines, no attribution, and every tool blamed something different. LagSentinel is the tool I
wrote to answer one question per freeze: *which mod did this?* Every design decision below comes from
debugging real sessions, not from a feature list.

## What it does

- **Hitch/stall/freeze attribution** — measures client render frames and server ticks, runs stack
  attribution on every hitch, and names the mod whose frame dominates. A red verdict requires
  `samples>=20, share>=70%`, and the same mod+frame seen 3+ times — no single-hitch accusations.
- **Conflict detection** — reads mod archives statically (bytecode + resources): Mixin targets, shadowed
  fields, relocated packages, resource/recipe/tag/model references, Access Transformer collisions,
  Maven version ranges. Risk and evidence confidence are reported separately; overlap is never
  auto-declared a root cause.
- **Explosion incidents** — one blast produces one incident with spawn evidence (entity types appearing
  in the blast window), never one red per affected entity.
- **Capacity verdicts** — after each hitch the log judges weak hardware against a specific mod, so a
  laptop with an iGPU is not told to remove its shaders.
- **Crash analysis** — parses the last crash report into plain statements.
- **Disk I/O + memory pressure** — Windows Kernel32 process I/O and OSHI physical-disk metrics with
  explicit PENDING/ENABLED/UNAVAILABLE/DEGRADED capability reporting.
- **Entity lifecycle monitoring** — learns each entity type's expected lifetime from its observed
  removal reasons (KILLED/DISCARDED) and warns on p90 outliers only, with a safety margin.
- **Self-protection** — the mod watches its own threads, supervisor, watchdog and log pipeline. Stop
  requests are refused in normal DIAGNOSTIC mode. Only an internally armed TEST window accepts an
  attributed test-harness request; there is no chat command to stop or enable a system. Recovery is
  confirmed only after the supervised code executes successfully. To deliberately run the separate
  attack test, the server owner can start Java with `-Dlagsentinel.testMode=true`; it is not a mod config
  toggle and cannot be enabled from in-game chat.
- **Two purpose-specific journals** — `LagSentinel/latest_session-1.txt` for normal diagnostics, and `LagSentinel/conflict_detector.txt` for complete conflict/overlap evidence. The conflict report opens before the menu and is replaced on the next game launch. Exact repeats update an in-place `X N` counter rather than adding lines. Counter writes are coalesced every 250 ms and flushed at clean close; abrupt termination may leave recent repeat counts behind. All unique discovered targets and their evidence are retained. Dead/broken-code candidates and observed code failures are mirrored into the main journal. Warnings remain log-only.

## Privacy

LagSentinel does not record player snapshots, player actions, inventory dumps, or the nearby-player census.
Before a live or held record reaches the log policy or writer, a central pass redacts recognized identity,
UUID, world/dimension and coordinate fields. It also removes UUIDs in standard raw form. Older log files are
not rewritten by an update.

Diagnostics retain system, thread, entity-type and mod evidence after those structured fields are redacted.
Entity join/leave summaries report entity type and state, not entity names or UUIDs. The logger does not
interpret arbitrary free-form text as a structured privacy field, so this is not a guarantee that every
third-party exception message or custom text is free of identifying words. Do not share a log containing
information you do not want to disclose. Explosion evidence keeps a source **entity type** instead of a UUID.

## Building

```bash
./gradlew build        # JDK 17, Fabric Loader 0.15.11, Fabric API 0.92.2+1.20.1
# jar: build/libs/LagSentinel-fabric-1.20.1-1.0.0.jar
```

Drop the jar into `mods/` together with Fabric Loader and Fabric API. Works on its own on either side:
a client without the mod can join a server that has it, and the reverse (`environment: "*"`).

## Repository layout

```
src/main/java/com/yaseen/lagsentinel/   the mod (package com.yaseen.lagsentinel)
src/main/java/.../mixin/                 Fabric mixins (frame, sound, projectile, item use, explosion, hurt)
src/main/resources/fabric.mod.json      Fabric metadata and entry points
src/main/resources/lagsentinel.mixins.json
src/test/java/.../                      standalone regression suites (plain Java mains, no JUnit)
tests/                                  additional offline harnesses
VERIFICATION.md                         what was compiled, what was tested, what is still unproven
CHANGELOG.md                            how the design evolved, condensed
```

## Status

**Updated from Forge to Fabric 1.20.1.** The Update keeps the full diagnostic feature set and replaces every
loader-facing surface: `fabric.mod.json` instead of `mods.toml`, Fabric entry points instead of `@Mod`,
Fabric API callbacks instead of the Forge event bus, Mixins instead of the remaining Forge-only hooks,
a Fabric-side config file instead of `ForgeConfigSpec`, and Fabric mod discovery/version metadata in the
conflict scanner. Built with JDK 17; all regression suites pass and a dedicated Fabric server started
cleanly with the mod loaded. See [VERIFICATION.md](VERIFICATION.md) and [CHANGELOG.md](CHANGELOG.md).
Client rendering has not been exercised on a real display in this environment.

## License

MIT — see [LICENSE](LICENSE). Third-party mods are never modified; the mod only reads logs, archives
and metrics.
