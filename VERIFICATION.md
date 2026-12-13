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
