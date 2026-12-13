# Verification — Fabric 1.20.1 Update (1.0.0)

Environment: Windows, JDK 17 (Temurin 17.0.20.1), Gradle 8.5, Fabric Loom 1.5.8, Fabric Loader
0.15.11, Fabric API 0.92.2+1.20.1, Minecraft 1.20.1 with official Mojang mappings.

- `gradlew build` succeeds: main sources, test sources, all 16 regression suites (504 checks, the same
  checks as the Forge tree) and both jars are produced:
  `build/libs/LagSentinel-fabric-1.20.1-1.0.0.jar` and `...-sources.jar`.
- Dedicated-server smoke test: the Fabric development server loaded 46 mods including
  `lagsentinel 1.0.0`, reached `Done (31.011s)!`, and wrote `SESSION_START version=1.0.0`,
  `SERVER_START mc=1.20.1 fabric=0.15.11` and `MOD_LIST_BEGIN count=46` into
  `LagSentinel/latest_session-1.txt`. No mixin apply error, no `NoClassDefFoundError` and no
  `ClassNotFoundException` appeared. The client-only mixin section is correctly skipped on a
  dedicated server (the existing "client-only Mixin excluded on dedicated server" check passes).
- Production-artifact smoke test: the final remapped jar was installed in a real Fabric 1.20.1
  server (Fabric Loader 0.15.11, Fabric API 0.92.2+1.20.1) with 48 mods. The server reached
  `Done (28.230s)!`, the mod wrote `SERVER_START mc=1.20.1 fabric=0.15.11`, and five minutes of
  `CORE_GUARDIAN_STATUS ... session_open=true writer_alive=true watchdog_running=true` followed.
  No mixin apply error, `InjectionError`, `NoSuchMethodError` or `NoSuchFieldError` appeared.
- Not verified in this environment: client rendering on a real display, in-game FPS/CPU impact,
  multiplayer join, and the UI on a small window. The client mixins were remapped without target
  warnings, but a dedicated server cannot apply them.

Update changes: Forge `@Mod`/event bus replaced by Fabric entry points and Fabric API callbacks;
`mods.toml` replaced by `fabric.mod.json`; `ForgeConfigSpec` replaced by a properties-backed
`DiagnosticsConfig` with the same keys, defaults and accessors; `FMLPaths`/`FMLEnvironment`/`ModList`
replaced by `FabricLoader`; remaining Forge-only hooks (frame boundary, sound play, projectile hit,
item use, explosion, post-damage) implemented as Mixins; the conflict scanner now reads
`fabric.mod.json` mixins, access wideners and Fabric version predicates in addition to the old
Forge-format metadata.

# Verification — 1.0.4

This tree is **1.0.3 + the dedicated-server screen-name fix**. It has **not** been built or tested
yet; the audit records below were produced before this change. The change is three files:

- `ScreenContext.java` (new) — a side-agnostic, package-private holder with one volatile
  `String`, default `"none"`.
- `StallWatchdog.java` — the `screen=` field of `THREAD_STALL_*_ATTRIBUTION` now reads
  `ScreenContext.name()` instead of `ClientDiagnostics.currentScreenName()`. No client class is
  referenced from common code any more.
- `ClientDiagnostics.java` — `currentScreenName()` was removed; the client tick pushes the screen
  class name into `ScreenContext` every tick. The `clientContext` string and
  `PhaseTracker.clientTick(...)` reuse the same local variable, so the values written to the log
  are byte-identical to 1.0.3.

Before publishing 1.0.4, run:

1. `./gradlew assemble check` (JDK 17) — the suites must pass again on this tree.
2. One dedicated-server smoke test: install a Forge 1.20.1 server, drop the mod jar into
   `mods/`, start it, confirm `SESSION_START version=1.0.4` in the log, join once from a
   client, and confirm the server log contains no `NoClassDefFoundError` /
   `ClassNotFoundException` for a `net.minecraft.client` class.

# Verification — 1.0.3

Full offline audit verification (JDK 21 in this environment, no network): tier 1 compiled all 57 non-game main sources against complete stubs of log4j2 / gson / ASM / nightconfig / maven-versioning / ForgeConfigSpec / FMLEnvironment / oshi / JNA (155 class files, zero errors); tier 2 parse-checked the 12 game-side files; tier 3 compiled all 17 test sources; tier 4 ran nine pure-JDK regression suites: ProtectionPolicy (6), SelfSupervisor (6), the new GuardedSurface (27: the entire guarded write surface of both registries, blocked views, repeated handler repair, 12 recorded CORE_TAMPER refusals), LogFormat (17), LogCompaction (5), LoggerActivity (21), SingleJournal (14), EntityLifecycleMonitor (35), DiskIo (52) - 183 checks, all passing. The six ASM/gson fixture suites and PlayerPrivacy (needs the real game-side AreaEntityMonitor logic) are compile-verified here and run under the full gradle build as in 1.0.2. Minecraft gameplay, actual UI rendering, Windows and before/after FPS or CPU benchmarks have not been run.

See [CHANGES-1.0.3-ar.md](CHANGES-1.0.3-ar.md) for the audit findings, fixes and limitations.

# Verification — 1.0.2

Offline JDK 17 / Gradle 8.1.1 `assemble check` succeeded, including Forge reobfuscation. All 16 regression suites passed: 504 checks. Production JAR manifest and mods.toml agree on version 1.0.2; test classes are not packaged.

See [CHANGES-1.0.2-ar.md](CHANGES-1.0.2-ar.md) for the changes, preservation guarantees and limitations. Minecraft gameplay, actual UI rendering, Windows and before/after FPS or CPU benchmarks have not been run.
