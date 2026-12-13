# LagSentinel

A NeoForge 1.21.1 diagnostic mod that finds **likely causes of lag** in a modpack - the specific mod,
the specific thread, the specific resource — with evidence and explicit uncertainty. Author: **yaseen_mg**. License: MIT.
Current version: **1.0.2** (the 1.20.1 patch line consolidated and re-versioned as 1.0.0 for open-source release; re-run the verification suites before publishing — see [VERIFICATION.md](VERIFICATION.md)).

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
./gradlew build        # JDK 21, NeoForge 21.1.268
# jar: build/libs/LagSentinel-neoforge-1.21.1-1.0.0.jar
```

Drop the jar into `mods/`. Works on its own on either side: a client without the mod can join a server
that has it, and the reverse (`displayTest=IGNORE_ALL_VERSION`).

## Repository layout

```
src/main/java/com/yaseen/lagsentinel/   the mod (70 files, package com.yaseen.lagsentinel)
src/test/java/.../                      standalone regression suites (plain Java mains, no JUnit)
tests/                                  additional offline harnesses
VERIFICATION.md                         what was compiled, what was tested, what is still unproven
CHANGELOG.md                            how the design evolved, condensed
```

## Status

**Updated to NeoForge 1.21.1.** Built with JDK 21 against NeoForge 21.1.268; all 16 regression suites (504 checks) pass and a dedicated NeoForge 1.21.1 server started cleanly with the mod loaded (`SERVER_START mc=1.21.1 neoforge=21.1.268`, guardian `session_open=true`). See [VERIFICATION.md](VERIFICATION.md) and [CHANGELOG.md](CHANGELOG.md). Client rendering has not been exercised on a real display in this environment.

## License

MIT — see [LICENSE](LICENSE). Third-party mods are never modified; the mod only reads logs, archives
and metrics.
