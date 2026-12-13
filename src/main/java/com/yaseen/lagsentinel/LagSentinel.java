package com.yaseen.lagsentinel;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.listener.SubscribeEvent;
import net.minecraftforge.eventbus.api.listener.EventListener;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.forgespi.language.IModInfo;
import net.minecraftforge.event.AddReloadListenerEvent;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.event.entity.ProjectileImpactEvent;
import net.minecraftforge.event.entity.living.LivingDamageEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.living.LivingEntityUseItemEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.ExplosionEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.event.TickEvent.ServerTickEvent;
import net.minecraftforge.api.distmarker.Dist;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import java.util.ArrayList;

@Mod(LagSentinel.MODID)
public class LagSentinel {
    public static final String MODID = "lagsentinel";

    private volatile MinecraftServer server;
    private long tickStartNs;
    private volatile long tickCount;
    private volatile long lastServerTickEndNs;
    private volatile long lastTickDurationMs;
    /** sustained-slow-tick window (1.18.0): slow tick after slow tick is ONE incident, not many NOTICEs */
    private long streakStartNs;
    private int streakTicks;
    private long streakMsTotal;
    private long streakMsMax;
    private int streakFastTicks;
    private boolean streakReported;
    private volatile long lastScanMs;
    /** the mod's own measured cost per heartbeat second (all threads of this JVM) and per 30 s summary window */
    private static final SelfCost.Window SERVER_HEARTBEAT_COST = new SelfCost.Window();
    private static final SelfCost.Window SERVER_SUMMARY_COST = new SelfCost.Window();
    private long lastCostSummaryNs;
    private volatile String serverContext = "not_started";
    private volatile Thread serverThread;
    private long lastSecondSnapshotNs;
    /** Join events since process start; the caller stack is read only for every 8th event (1.10.0 sampling). */
    private static long joinEvents;
    private volatile AtomicBoolean watchdogRunning = new AtomicBoolean(false);
    private final EntitySnapshotTracker serverEntityTracker = new EntitySnapshotTracker();
    private final long[] recentTickMs = new long[100];
    private int recentTickIndex;
    private int recentTickFilled;
    private static boolean globalHooksInstalled;
    /** Incident snapshot ids: the incident line names the id, the player lines only refer to it. */
    private static final java.util.concurrent.atomic.AtomicInteger SNAPSHOT_IDS = new java.util.concurrent.atomic.AtomicInteger();
    /** The listeners registered on the main game bus, kept so a core-integrity repair can re-register them. */
    private java.util.Collection<EventListener> gameListeners = java.util.List.of();

    public LagSentinel(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.COMMON, DiagnosticsConfig.SPEC);
        FMLCommonSetupEvent.getBus(context.getModBusGroup()).addListener(this::commonSetup);
        this.gameListeners = MinecraftForge.EVENT_BUS.register(this);
        if (FMLEnvironment.dist == Dist.CLIENT) {
            LagSentinelClient.register();
        }
        installGlobalHooks();
        ConflictReportLog.start(FMLPaths.GAMEDIR.get());
        ConflictLogObserver.install();
        registerSelfSupervision();
        // the warning layer reads the warnings section of the config live, through this bridge
        WarningSystem.setSettings(new WarningSystem.Settings() {
            @Override public boolean warningsEnabled() { return DiagnosticsConfig.warningsEnabled(); }
            @Override public boolean earlyWarnings() { return DiagnosticsConfig.earlyWarnings(); }
            @Override public boolean showYellow() { return true; }
            @Override public boolean showOrange() { return true; }
            @Override public int yellowCooldownSeconds() { return DiagnosticsConfig.warningCooldownSeconds(); }
            @Override public int orangeCooldownSeconds() { return DiagnosticsConfig.orangeCooldownSeconds(); }
            @Override public int redCooldownSeconds() { return DiagnosticsConfig.redCooldownSeconds(); }
            @Override public boolean consoleWarnings() { return false; }
        });
    }

    /** One line per subsystem, kept here so the roster is easy to find and extend. kind is free text (tracker/detector/warning/log). */
    private static void registerSelfSupervision() {
        SelfSupervisor.register("warning_system", "warning", DiagnosticsConfig::warningsEnabled, 90);
        SelfSupervisor.register("stack_sampler", "detector", null, 0); // event-driven: only runs during a hitch
        SelfSupervisor.register("capacity_assessor", "detector", DiagnosticsConfig::capacityAssessment, 90);
        SelfSupervisor.register("entity_snapshot_tracker", "tracker", null, 90);
        SelfSupervisor.register("area_entity_monitor", "tracker", null, 90);
        SelfSupervisor.register("combat_log_aggregator", "tracker", null, 90);
        SelfSupervisor.register("entity_lifecycle_aggregator", "tracker", null, 90);
        SelfSupervisor.register("entity_lifecycle_monitor", "detector", null, 90);
        SelfSupervisor.register("chunk_ticket_probe", "detector", DiagnosticsConfig::chunkTicketProbe, 90);
        SelfSupervisor.register("memory_check", "detector", null, 90);
        SelfSupervisor.register("sound_deduplicator", "tracker", () -> FMLEnvironment.dist == Dist.CLIENT, 90);
        SelfSupervisor.register("lock_wait_probe", "detector", () -> DiagnosticsConfig.lockWaitScanMs() > 0, 90);
        SelfSupervisor.register("disk_io_probe", "detector", () -> DiagnosticsConfig.diskIoScanMs() > 0, 90);
        SelfSupervisor.register("diagnostics_log", "logger", null, 0);
    }

    /**
     * Lists the packages of every mod jar on a background thread, so allocation samples can be named by package
     * (Forge's shared class loaders hide the mod). A jar that cannot be located or read is simply left out.
     */
    private static void buildPackageIndexAsync() {
        java.util.Map<java.nio.file.Path, java.util.List<String>> files = new java.util.LinkedHashMap<>();
        try {
            java.lang.reflect.Method filePath = Class.forName("net.minecraftforge.forgespi.locating.IModFile").getMethod("getFilePath");
            for (IModInfo mod : ModList.getMods()) {
                try {
                    Object file = mod.getOwningFile().getFile();
                    java.nio.file.Path path = (java.nio.file.Path) filePath.invoke(file);
                    if (path != null) files.computeIfAbsent(path, k -> new java.util.ArrayList<>()).add(mod.getModId());
                } catch (Throwable ignored) {
                    // this mod stays out of the index
                }
            }
        } catch (Throwable unavailable) {
            return; // the index stays empty: allocation records then say "owner unknown"
        }
        Thread worker = new Thread(() -> {
            java.util.List<ModPackageIndex.ModFile> list = new java.util.ArrayList<>();
            files.forEach((path, ids) -> list.add(new ModPackageIndex.ModFile(path, ids)));
            ModPackageIndex.build(list);
        }, "LagSentinel-PackageIndex");
        worker.setDaemon(true);
        worker.start();
    }

    /** Static archive scan starts once, independently of the game tick. */
    private static void startConflictDiagnostics() {
        if (!DiagnosticsConfig.conflictDetection()) return;
        java.util.Map<java.nio.file.Path, java.util.List<String>> files = new java.util.LinkedHashMap<>();
        for (IModInfo mod : ModList.getMods()) {
            try {
                java.nio.file.Path path = mod.getOwningFile().getFile().getFilePath();
                files.computeIfAbsent(path, key -> new java.util.ArrayList<>()).add(mod.getModId());
            } catch (Exception | LinkageError e) {
                ConflictDiagnostics.emit("CONFLICT_ARCHIVE_UNAVAILABLE source=" + ConflictFinding.safe(mod.getModId()) + " complete=false");
            }
        }
        java.util.List<ConflictScanner.ModArchive> archives = new java.util.ArrayList<>();
        files.forEach((path, ids) -> archives.add(new ConflictScanner.ModArchive(path, ids)));
        java.util.Map<String,String> loadedVersions = new java.util.HashMap<>();
        for (IModInfo mod : ModList.getMods()) {
            try { loadedVersions.put(mod.getModId(), mod.getVersion().toString()); } catch (Exception ignored) { }
        }
        loadedVersions.putIfAbsent("minecraft", "26.1.2");
        loadedVersions.putIfAbsent("neoforge", neoforgeVersion());
        // NeoForge's own resolved load order (26.1): recorded as a fact only. It says nothing by itself about
        // which mod "wins" a resource or mixin overlap - that depends on resource pack stacking and mixin
        // priority, both already evaluated separately above - but a reader comparing two sessions after
        // reordering mods (load-order mods, launch profile changes) can now see the order that was actually used.
        // MOD_LOADED already records the roster once per session; do not repeat names here.
        ConflictDiagnostics.emit("CONFLICT_MOD_LOAD_ORDER count=" + ModList.getMods().size()
                + " names=shared_MOD_LOADED_roster note=neoforge_resolved_order_not_resource_or_mixin_precedence");
        ConflictDiagnostics.start(archives, loadedVersions);
    }

    @SubscribeEvent
    public void conflictServerReload(net.minecraftforge.event.AddReloadListenerEvent event) {
        event.addListener(new ConflictReloadListener(false));
    }

    /** The config file is loaded by now, so the analysis can use the configured values. */
    private void commonSetup(FMLCommonSetupEvent event) {
        // module names of mod code are mod ids; the list lets stack frames be attributed to the right mod
        OperatingMode.armFromLaunchProperty();
        CrashMoment.setGameDirectory(FMLPaths.GAMEDIR.get());
        ModAttribution.setKnownMods(ModList.getMods().stream().map(IModInfo::getModId).toList());
        DiagnosticsLog.setVersionSource(LagSentinel::version);
        buildPackageIndexAsync();
        startConflictDiagnostics();
        // the external watchdog: an independent daemon thread that watches the logging pipeline and the
        // fault blocks from outside the supervised call graph. It rebuilds the log session in place when
        // the pipeline dies; it never restarts Minecraft or the JVM.
        ExternalWatchdog.configure(FMLPaths.GAMEDIR.get(), () -> this.server != null);
        ExternalWatchdog.start();
        // The crash analysis runs BEFORE the guardian so it reads the previous journal before any
        // recovery session can touch that folder.
        if (DiagnosticsConfig.analyzeCrashes()) {
            CrashAnalyzer.runStartup(FMLPaths.GAMEDIR.get(), DiagnosticsConfig.crashLogLines());
        }
        // The core guardian (1.19.1): the layer above the supervisor, the watchdog and the logger. It holds a
        // shadow copy of every registration, rebuilds a cleared registry, reopens a closed log session,
        // restarts the watchdog loop and re-registers the handlers if the tick heartbeat stops. Its records
        // go into the main session log (1.19.4): while that log is dead they are held in memory and replayed
        // into the rebuilt session, so a destroyed log cannot hide the fact that it was destroyed.
        // Idempotent re-registration (1.0.3): unregister first, then register. A repair that repeats after
        // a repeated detach must never double-register the same instance - duplicate registrations would
        // duplicate every event record. unregister on a not-registered instance is a harmless no-op.
        CoreIntegrity.start(FMLPaths.GAMEDIR.get(), () -> {
            try { net.minecraftforge.eventbus.api.bus.BusGroup.DEFAULT.unregister(gameListeners); } catch (Throwable ignored) { }
            gameListeners = MinecraftForge.EVENT_BUS.register(this);
        });
    }

    /** Records uncaught exceptions in the log and makes sure the end of the log reaches the disk when the JVM exits. */
    private static synchronized void installGlobalHooks() {
        if (globalHooksInstalled) return;
        globalHooksInstalled = true;
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                DiagnosticsLog.logThrowable("UNCAUGHT_EXCEPTION thread=" + DiagnosticsLog.clean(thread.getName()), error);
                if (DiagnosticsConfig.conflictDetection() && DiagnosticsConfig.conflictRuntimeErrors()) {
                    String kind = ConflictLogObserver.classify("uncaught_handler", "", error);
                    if (kind != null) ConflictDiagnostics.runtimeObservation(kind, "uncaught_thread:" + thread.getName(),
                            ConflictEvidenceDetails.snapshot(error.toString(), error), org.apache.logging.log4j.Level.ERROR);
                }
                CrashMoment.uncaught(thread, error);
            } catch (Throwable ignored) {
                // never let logging hide the original error
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
        // Load classes the hook needs while the mod class loader is still open: at JVM shutdown
        // the loader can already be closed, and a first-time load then fails with NoClassDefFoundError.
        CombatLogAggregator.eagerLoad();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            shutdownStep("core_integrity_stop", CoreIntegrity::stop); // the guardian must not fight the shutdown
            shutdownStep("watchdog_stop", ExternalWatchdog::forceStop); // the watchdog must not "recover" the log while the JVM is going down
            // any freeze still open at shutdown gets its status=ended line before the log closes
            shutdownStep("combat_flush", () -> CombatLogAggregator.flushAll(System.nanoTime()));
            shutdownStep("warning_flush", () -> {
                for (String line : WarningSystem.flushIncidents()) DiagnosticsLog.log(line);
            });
            shutdownStep("crash_moment", CrashMoment::shutdown); // a crash report written during this run goes into the log with its time
            shutdownStep("log_lock", DiagnosticsLog::lockForShutdown);
            shutdownStep("conflict_observer", () -> ConflictLogObserver.shutdown(3000L));
            shutdownStep("log_shutdown", () -> DiagnosticsLog.shutdown("jvm_shutdown", 3000L));
            shutdownStep("conflict_report", ConflictReportLog::close);
        }, "LagSentinel-Shutdown"));
    }

    /** One shutdown-hook step: a failure is reported on stderr and never prevents the later steps. */
    private static void shutdownStep(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable error) {
            try {
                System.err.println("[LagSentinel] shutdown step " + name + " failed: " + error);
            } catch (Throwable ignored) {
                // nothing else can be done while the JVM is going down
            }
        }
    }

    // ---------------------------------------------------------------- command

    @SubscribeEvent
    public void registerCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("lagsentinel")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("status").executes(context -> {
                    reply(context.getSource(), statusLines());
                    return 1;
                }))
                .then(Commands.literal("lastcrash").executes(context -> {
                    List<String> lines = CrashAnalyzer.lastAnalysisLines;
                    if (lines.isEmpty()) {
                        reply(context.getSource(), List.of("No crash found. Crashes are written into the newest LagSentinel/latest_session-N.txt (CRASH_MOMENT records)."));
                    } else {
                        List<String> shown = new ArrayList<>();
                        for (String line : lines) {
                            if (line.startsWith("LAST ") || line.startsWith("WARNINGS IN THE LAST")) break;
                            if (!line.isBlank()) shown.add(line);
                            if (shown.size() >= 24) break;
                        }
                        reply(context.getSource(), shown);
                    }
                    return 1;
                })));
    }

    private static void reply(CommandSourceStack source, List<String> lines) {
        for (String line : lines) {
            source.sendSuccess(() -> Component.literal(line), false);
        }
    }

    private List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        lines.add("LagSentinel " + version());
        lines.add("Log file: " + (DiagnosticsLog.currentFile() == null ? "none" : DiagnosticsLog.currentFile()));
        if (recentTickFilled > 0) {
            long sum = 0L;
            long max = 0L;
            for (int i = 0; i < recentTickFilled; i++) {
                sum += recentTickMs[i];
                max = Math.max(max, recentTickMs[i]);
            }
            double average = (double) sum / recentTickFilled;
            lines.add(String.format(Locale.ROOT, "Last %d ticks: average %.1f ms, worst %d ms, about %.1f TPS",
                    recentTickFilled, average, max, Math.min(20.0, 1000.0 / Math.max(1.0, average))));
        }
        lines.add("Last entity scan: " + serverEntityTracker.summary());
        lines.add(DiagnosticsLog.runtimeStats());
        return lines;
    }

    /** Version string from neoforge.mods.toml, used in the log header. */
    static String version() {
        return ModList.getModContainerById(MODID)
                .map(container -> container.getModInfo().getVersion().toString())
                .orElse(DiagnosticsLog.BUILD_VERSION);
    }

    /** NeoForge version, written into the session header instead of Forge's build number. */
    static String neoforgeVersion() {
        return ModList.getModContainerById("forge")
                .map(container -> container.getModInfo().getVersion().toString())
                .orElse("unknown");
    }

    // ---------------------------------------------------------------- server lifecycle

    @SubscribeEvent
    public void serverStarting(ServerStartingEvent event) {
        serverEntityTracker.reset();
        AreaEntityMonitor.reset("server");
        server = event.getServer();
        serverThread = Thread.currentThread();
        lastServerTickEndNs = System.nanoTime();
        lastSecondSnapshotNs = 0L;
        tickCount = 0L;
        tickStartNs = 0L;
        recentTickIndex = 0;
        recentTickFilled = 0;
        serverContext = "starting server";
        PhaseTracker.serverStarting();
        StackSampler.startServer(() -> serverThread);
        Path dir = FMLPaths.GAMEDIR.get();
        DiagnosticsLog.start(dir, "server");
        ConflictDiagnostics.sessionOpened();
        DiagnosticsLog.log("SERVER_START mc=26.1.2 neoforge=" + neoforgeVersion());
        logLoadedMods();
        SelfSupervisor.logSystemsRoster();
        // timed-deadlock and stuck-park visibility: one global scanner covers both sides
        LockWaitProbe.start();
        // Platform-aware background I/O probe; Windows does not depend on /proc.
        DiskIoProbe.start();
        // a fresh flag per server session, so monitors of an earlier session end for good
        final AtomicBoolean running = new AtomicBoolean(true);
        watchdogRunning = running;
        StallWatchdog.start("server_tick", running,
                () -> lastServerTickEndNs, () -> serverContext, () -> serverThread, 2000L);
        // reports what the server thread is doing while a single tick is slow; starts after the first tick
        // so that world loading is not reported
        StallWatchdog.start("server_slow_tick", "SLOW_TICK", running,
                () -> tickCount > 0 ? lastServerTickEndNs : 0L, () -> serverContext, () -> serverThread,
                DiagnosticsConfig.slowTickMs(), DiagnosticsConfig.slowTickFrames());
    }

    @SubscribeEvent
    public void serverStarted(ServerStartedEvent event) {
        PhaseTracker.serverReady(System.nanoTime());
        DiagnosticsLog.log("SERVER_READY players=" + server.getPlayerList().getPlayerCount()
                + " view_distance=" + server.getPlayerList().getViewDistance()
                + " simulation_distance=" + server.getPlayerList().getSimulationDistance());
    }

    @SubscribeEvent
    public void serverStopping(ServerStoppingEvent event) {
        CombatLogAggregator.flushAll(System.nanoTime());
        DiagnosticsLog.log("SERVER_STOP ticks=" + tickCount);
        watchdogRunning.set(false);
        LockWaitProbe.stop();
        StackSampler.stopServer();
        PhaseTracker.serverStopped();
        EntitySnapshotTracker.awaitContext(500L);
        DiagnosticsLog.serverStopped();
        server = null;
        serverContext = "stopped";
    }

    @SubscribeEvent
    public void serverTickPre(ServerTickEvent.Pre event) {
        final long selfCostStart = SelfCost.begin();
        try {
            tickStartNs = System.nanoTime();
            serverThread = Thread.currentThread();
        } finally { SelfCost.end(SelfCost.TICK, selfCostStart); }
    }

    @SubscribeEvent
    public void serverTick(ServerTickEvent.Post event) {
        final long selfCostStart = SelfCost.begin();
        try {
        tickCount++;
        long now = System.nanoTime();
        long ms = tickStartNs == 0L ? 0L : (now - tickStartNs) / 1_000_000L;
        lastTickDurationMs = ms;
        recentTickMs[recentTickIndex] = ms;
        recentTickIndex = (recentTickIndex + 1) % recentTickMs.length;
        if (recentTickFilled < recentTickMs.length) recentTickFilled++;
        lastServerTickEndNs = now;
        serverContext = "tick=" + tickCount + " tick_ms=" + ms;

        if (ms >= 100L) {
            String severity = ms >= 1000L ? "CRITICAL" : ms >= 500L ? "HIGH" : "NOTICE";
            DiagnosticsLog.log("SERVER_HITCH severity=" + severity + " duration_ms=" + ms
                    + " tick=" + tickCount
                    + " tps_est=" + String.format(Locale.ROOT, "%.1f", Math.min(20.0, 1000.0 / Math.max(1L, ms)))
                    + " phase=" + PhaseTracker.server());
            SelfSupervisor.run("entity_snapshot_tracker", () -> EntitySnapshotTracker.incident("server", tickStartNs, now, "SERVER_HITCH"));
            // what the server thread was running during this tick, from the stack samples
            String attribution = SelfSupervisor.get("stack_sampler", () -> StackSampler.describeServer(tickStartNs, now));
            if (attribution == null) attribution = "top_mod=unknown reason=stack_sampler_failed";
            final String attributionF = attribution;
            DiagnosticsLog.log("HITCH_ATTRIBUTION side=server duration_ms=" + ms + " tick=" + tickCount
                    + " phase=" + PhaseTracker.server() + " " + attributionF);
            // hardware versus mod (1.10.0): scene size, baseline and GC pressure say whether the device was
            // at its limit before the hitch, or whether one mod owned the samples
            String verdictLine = SelfSupervisor.get("capacity_assessor",
                    () -> CapacityAssessor.fullVerdictLine("server", ms, attributionF, PhaseTracker.server()));
            if (verdictLine != null) DiagnosticsLog.log(verdictLine);
            // from 200 ms the hitch becomes an orange (or red above 2 s) warning record; under 200 ms it stays an ordinary hitch record
            if (ms >= 200L) SelfSupervisor.run("warning_system", () -> WarningSystem.hitch("server", tickStartNs, now, attributionF));
            if (ms >= 500L) {
                DiagnosticsLog.log("HITCH_CONTEXT tick=" + tickCount + " duration_ms=" + ms + " last_entity_scan=" + serverEntityTracker.summary()
                        + " phase=" + PhaseTracker.server() + " note=entity_counts_are_context_only_not_the_cause");
            }
            if (ms >= 1000L) logServerSnapshot("HITCH");
        }
        // ticks that stay above 100 ms for 5 s straight warn early, before they become a real hitch
        SelfSupervisor.run("warning_system", () -> WarningSystem.observeTick(ms, now));
        // 1.18.0: the WINDOW is the incident. The 2026-12-09 disk hog turned 14 s into 150-190 ms ticks -
        // each one NOTICE, each one unattributed (I/O reads as native), so no incident ever formed. When
        // slow ticks follow each other for slowStreakSeconds, SERVER_SLOW_STREAK names the whole window
        // with the attribution accumulated over it.
        if (ms >= 100L) {
            if (streakStartNs == 0L) streakStartNs = now;
            streakTicks++;
            streakMsTotal += ms;
            streakMsMax = Math.max(streakMsMax, ms);
            streakFastTicks = 0;
            long streakMs = (now - streakStartNs) / 1_000_000L;
            if (streakMs >= Math.max(2, DiagnosticsConfig.slowStreakSeconds()) * 1_000L && !streakReported) {
                streakReported = true;
                String streakAttribution = SelfSupervisor.get("stack_sampler", () -> StackSampler.describeServer(streakStartNs, now));
                if (streakAttribution == null) streakAttribution = "top_mod=unknown reason=stack_sampler_failed";
                DiagnosticsLog.log("SERVER_SLOW_STREAK end_ns=" + now + " duration_ms=" + streakMs
                        + " slow_ticks=" + streakTicks
                        + " avg_tick_ms=" + (streakTicks > 0 ? streakMsTotal / streakTicks : 0L)
                        + " max_tick_ms=" + streakMsMax
                        + " tps_worst_est=" + String.format(Locale.ROOT, "%.1f", Math.min(20.0, 1000.0 / Math.max(1L, streakMsMax)))
                        + " phase=" + PhaseTracker.server() + " " + streakAttribution
                        + " note=window_incident_each_tick_was_individually_small_but_the_server_never_recovered");
            }
        } else if (ms < 60L) {
            // a genuinely fast tick breaks the streak; two in a row reset the window
            streakFastTicks++;
            if (streakFastTicks >= 2) {
                streakStartNs = 0L;
                streakTicks = 0;
                streakMsTotal = 0L;
                streakMsMax = 0L;
                streakReported = false;
            }
        }
        // one heartbeat + entity scan per second. AreaEntityMonitor.pending() is deliberately NOT part of this
        // gate (session-11 root cause): during an incident it used to make the whole once-per-second scan run
        // EVERY tick — 20x heartbeats, 20x world snapshots, 20x chunk warnings (617 folded warning lines).
        // Incident snapshots are captured by AreaEntityMonitor.start()/finish() from the retained frames, which
        // do not need this scan to accelerate.
        if (server != null && (lastSecondSnapshotNs == 0L || now - lastSecondSnapshotNs >= 1_000_000_000L)) {
            lastSecondSnapshotNs = now;
            long scanStartNs = System.nanoTime();
            logServerSecondSnapshot(ms);
            SelfSupervisor.run("area_entity_monitor", () -> AreaEntityMonitor.finish("server", System.nanoTime()));
            lastScanMs = (System.nanoTime() - scanStartNs) / 1_000_000L;
            SelfSupervisor.run("combat_log_aggregator", () -> CombatLogAggregator.flush(now));
            SelfSupervisor.run("entity_lifecycle_aggregator", () -> EntityLifecycleAggregator.flush("server"));
            if (lastCostSummaryNs == 0L) { lastCostSummaryNs = now; SERVER_SUMMARY_COST.take(); }
            else if (now - lastCostSummaryNs >= 30_000_000_000L) {
                lastCostSummaryNs = now;
                // the mod's own measured cost; compare with an external profiler (Spark) instead of trusting either alone
                String cost = SERVER_SUMMARY_COST.take();
                DiagnosticsLog.log("DIAG_SELF_COST side=server window_ms=" + SERVER_SUMMARY_COST.wallMs() + cost
                        + " scan_ms=" + lastScanMs + " note=measured_inside_this_mod_all_threads_log_is_part_of_tick_and_events");
            }
        }
        CoreIntegrity.noteTick(now);
        // 1.19.4: "a system never ran" is only a finding once a server actually existed (a client at the
        // title screen is not a fault report for server-side subsystems)
        SelfSupervisor.markServerObserved();
        SelfSupervisor.sweep(now);
    } finally { SelfCost.end(SelfCost.TICK, selfCostStart); }
    }

    private void logServerSecondSnapshot(long tickMs) {
        MinecraftServer current = server;
        if (current == null) return;
        // privacy: names the running server knows are removed from every later free-text record
        PrivacyRedactor.setKnownNames(current.getPlayerList().getPlayers().stream()
                .map(player -> player.getName().getString()).toList());

        int worldCount = 0;
        for (ServerLevel ignored : current.getAllLevels()) worldCount++;

        DiagnosticsLog.log("SERVER_HEARTBEAT tick=" + tickCount + " tick_ms=" + tickMs
                + " phase=" + PhaseTracker.server() + " diag_scan_ms=" + lastScanMs + SERVER_HEARTBEAT_COST.take()
                + " worlds=" + worldCount + " players=" + current.getPlayerList().getPlayerCount()
                + " " + DiagnosticsLog.runtimeStats());

        long scanNs = System.nanoTime();
        SelfSupervisor.run("area_entity_monitor", () -> AreaEntityMonitor.begin("server", current.getPlayerList().getPlayers().stream()
                .map(p -> AreaEntityMonitor.Observer.of(p, current.getPlayerList().getViewDistance())).toList(), scanNs));
        final int worldCountFinal = worldCount;
        final long totalEntitiesFinal;
        SelfSupervisor.run("entity_snapshot_tracker", () -> serverEntityTracker.begin("server", scanNs, "tick=" + tickCount + " worlds=" + worldCountFinal));
        // what the players' view distance alone would explain; loaded chunks far above this point at a chunk tracker
        int viewDistance = current.getPlayerList().getViewDistance();
        int playerCount = current.getPlayerList().getPlayerCount();
        int expectedChunks = playerCount * (2 * viewDistance + 1) * (2 * viewDistance + 1);
        long totalEntities = 0L;
        for (ServerLevel level : current.getAllLevels()) {
            long count = 0L;
            String dimension = level.dimension().identifier().toString();
            for (Entity entity : level.getAllEntities()) {
                count++;
                final Entity entityF = entity;
                SelfSupervisor.run("entity_snapshot_tracker", () -> serverEntityTracker.record("server", entityF));
            }
            totalEntities += count;
            final String dimensionF = dimension; final int loadedChunks = level.getChunkSource().getLoadedChunksCount();
            SelfSupervisor.run("warning_system", () -> WarningSystem.observeChunks(dimensionF, loadedChunks, expectedChunks, scanNs));
            WorkloadCensus.setLoadedChunks("server", dimension, loadedChunks);
            SelfSupervisor.run("chunk_ticket_probe", () -> ChunkTicketProbe.scan(dimensionF, level.getChunkSource()));
            DiagnosticsLog.log("WORLD_SNAPSHOT side=server dimension=" + dimension + " entities=" + count
                    + " game_time=" + level.getGameTime() + " day_time=" + level.getOverworldClockTime());
        }
        totalEntitiesFinal = totalEntities;
        SelfSupervisor.run("entity_snapshot_tracker", () -> serverEntityTracker.end("server"));
        SelfSupervisor.run("area_entity_monitor", () -> AreaEntityMonitor.end("server"));
        SelfSupervisor.run("capacity_assessor", () -> CapacityAssessor.observeTick("server", tickMs, PhaseTracker.server()));
        SelfSupervisor.run("memory_check", () -> DiagnosticsLog.checkMemory("server"));
        SelfSupervisor.run("warning_system", () -> WarningSystem.observeEntityCount(totalEntitiesFinal, scanNs));
        SelfSupervisor.run("warning_system", () -> WarningSystem.scanArchives(FMLPaths.GAMEDIR.get(), scanNs));

        // 1.0.0 privacy: PLAYER_SNAPSHOT was removed entirely - it described the player
        // (health, food, saturation, air, experience, selected slot and item, the full inventory).
        // The log no longer describes the person playing, only the systems around them.
    }

    // ---------------------------------------------------------------- entities / combat

    @SubscribeEvent
    public void entityJoin(EntityJoinLevelEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        Entity e = event.getEntity();
        String side = event.getLevel().isClientSide() ? "client" : "server";
        // Spawn correlation for explosion incidents: the position is matched in memory and never written
        // to the log (audit M4 - the log line deliberately carries no pos=).
        if ("server".equals(side))
            LogPolicy.noteEntitySpawn(side, entityTypeId(e), e.getX(), e.getY(), e.getZ(), System.currentTimeMillis());
        SelfSupervisor.run("entity_lifecycle_monitor", () -> EntityLifecycleMonitor.joined(side, dimensionId(e.level()), entityTypeId(e), e.getUUID(), e.tickCount, System.nanoTime()));
        if (!DiagnosticsConfig.logEntityJoinLeave()) return;
        // aggregated types (armor stands) never need attribution: record the aggregate and return
        // before any stack walk (1.10.0: this used to pay the full stack walk even for aggregates)
        if (EntityLifecycleAggregator.shouldAggregate(e)) {
            EntityLifecycleAggregator.record(side,
                    event.getLevel().dimension().identifier().toString(), e, true);
            return;
        }
        // Thread.currentThread().getStackTrace() is expensive and entity joins burst by the thousands
        // while a world loads: only every 8th event walks the caller stack, the rest are counted without
        // it (1.10.0 sampling). The census and the join/leave records do not need a stack at all.
        boolean sampled = (joinEvents++ % 8L) == 0L;
        String callerMod = null;
        String callerFrame = null;
        if (sampled) {
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                if (ModAttribution.isSelf(frame)) continue;
                String candidate = ModAttribution.modOf(frame);
                if (candidate != null && !ModAttribution.isRenderMod(candidate) && !ModAttribution.isLibraryLike(candidate)) {
                    callerMod = candidate;
                    callerFrame = ModAttribution.shortFrame(frame);
                    break;
                }
            }
        }
        Identifier entityKey = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        ModImpactTracker.recordEntityJoin(side, entityKey == null ? "unknown" : entityKey.toString(), callerMod, callerFrame);
        DiagnosticsLog.log("ENTITY_JOIN side=" + side
                + " dimension=" + event.getLevel().dimension().identifier() + " " + entityDescription(e));
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void entityLeave(EntityLeaveLevelEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        Entity e = event.getEntity();
        EntityDelta.forget(e);
        String side = event.getLevel().isClientSide() ? "client" : "server";
        String removalReason = e.getRemovalReason() == null ? "UNKNOWN" : e.getRemovalReason().name();
        SelfSupervisor.run("entity_lifecycle_monitor", () -> EntityLifecycleMonitor.removed(side, dimensionId(e.level()), e.getUUID(), e.tickCount, removalReason, System.nanoTime()));
        if (!DiagnosticsConfig.logEntityJoinLeave()) return;
        if (EntityLifecycleAggregator.shouldAggregate(e)) {
            EntityLifecycleAggregator.record(event.getLevel().isClientSide() ? "client" : "server",
                    event.getLevel().dimension().identifier().toString(), e, false);
            return;
        }
        DiagnosticsLog.log("ENTITY_LEAVE side=" + (event.getLevel().isClientSide() ? "client" : "server")
                + " dimension=" + event.getLevel().dimension().identifier() + " " + entityDescription(e));
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void projectileImpact(ProjectileImpactEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        DiagnosticsLog.log("PROJECTILE_IMPACT projectile=" + EntityDelta.describe(event.getProjectile())
                + " hit=" + event.getRayTraceResult().getType());
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void attack(LivingHurtEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        String side = event.getEntity().level().isClientSide() ? "client" : "server";
        if (involvesPlayer(event.getEntity(), event.getSource())) return;
        if (!CombatLogAggregator.accept("attack", side, event.getEntity(), event.getSource(), event.getAmount(), System.nanoTime())) return;
        DiagnosticsLog.log("LIVING_ATTACK target=" + EntityDelta.describe(event.getEntity())
                + " source=" + damageSource(event.getSource()) + " amount=" + fmt(event.getAmount()));
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void damage(LivingDamageEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        float applied = event.getAmount();
        String damageSide = event.getEntity().level().isClientSide() ? "client" : "server";
        if (involvesPlayer(event.getEntity(), event.getSource())) return;
        if (!CombatLogAggregator.accept("damage", damageSide, event.getEntity(), event.getSource(), applied, System.nanoTime())) return;
        DiagnosticsLog.log("LIVING_DAMAGE target=" + EntityDelta.describe(event.getEntity())
                + " source=" + damageSource(event.getSource()) + " amount=" + fmt(applied)
                + " health_after_event=" + fmt(event.getEntity().getHealth())
                + " note=forge_LivingDamageEvent_fires_before_entity_health_mutation");
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void death(LivingDeathEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.getEntity() instanceof Player) return;
        if (!DiagnosticsLog.claimOnce("death|" + event.getEntity().getUUID())) return;
        CombatLogAggregator.flushTarget(event.getEntity().getUUID().toString(), System.nanoTime());
        DiagnosticsLog.log("LIVING_DEATH side=" + (event.getEntity().level().isClientSide() ? "client" : "server")
                + " entity=" + entityDescription(event.getEntity())
                + " source=" + damageSource(event.getSource()));
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    // ---------------------------------------------------------------- items

    @SubscribeEvent
    public void itemFinished(LivingEntityUseItemEvent.Finish event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.getEntity() instanceof Player) return;
        ItemStack stack = event.getItem();
        DiagnosticsLog.log("ITEM_USE_FINISH user=" + EntityDelta.describe(event.getEntity())
                + " item=" + itemDescription(stack) + " remaining_count=" + stack.getCount());
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void itemStart(LivingEntityUseItemEvent.Start event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.getEntity() instanceof Player) return;
        DiagnosticsLog.log("ITEM_USE_START user=" + EntityDelta.describe(event.getEntity())
                + " item=" + itemDescription(event.getItem()) + " duration=" + event.getDuration());
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void itemStop(LivingEntityUseItemEvent.Stop event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.getEntity() instanceof Player) return;
        DiagnosticsLog.log("ITEM_USE_STOP user=" + EntityDelta.describe(event.getEntity())
                + " item=" + itemDescription(event.getItem()) + " duration=" + event.getDuration());
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    // ---------------------------------------------------------------- players / blocks / chunks

    // 1.0.0 privacy: PLAYER_LOGIN, PLAYER_LOGOUT, BLOCK_BREAK, BLOCK_PLACE and the three
    // PLAYER_*_CLICK records were removed entirely. They existed to record who the player is and what
    // they are doing (names, exact block positions, held items) - all of it is player privacy, none of
    // it ever attributed a freeze to a mod. Chunk load/unload diagnostics below are unchanged.

    @SubscribeEvent
    public void chunkLoad(ChunkEvent.Load event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.getLevel().isClientSide()) return;
        String dimension = levelDimension(event.getLevel());
        var chunkPos = event.getChunk().getPos();
        ChunkLifecycleTracker.onLoad(dimension, chunkPos.x(), chunkPos.z());
        String callerMod = null;
        String callerFrame = null;
        for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            if (ModAttribution.isSelf(frame)) continue;
            String candidate = ModAttribution.modOf(frame);
            if (candidate != null && !ModAttribution.isRenderMod(candidate) && !ModAttribution.isLibraryLike(candidate)) {
                callerMod = candidate;
                callerFrame = ModAttribution.shortFrame(frame);
                break;
            }
        }
        ChunkProvenanceTracker.record(dimension, callerMod);
        WorkloadCensus.recordChunkLoad("server");
        DiagnosticsLog.log("CHUNK_LOAD dimension=" + dimension
                + " event_stack_mod=" + (callerMod == null ? "none" : DiagnosticsLog.clean(callerMod))
                + " event_stack_frame=" + (callerFrame == null ? "none" : DiagnosticsLog.clean(callerFrame))
                + " evidence=" + (callerMod == null ? "none" : "chunk_load_event_stack_presence_not_request_proof"));
                
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void chunkUnload(ChunkEvent.Unload event) {
        final long selfCostStart = SelfCost.begin();
        try {
            if (event.getLevel().isClientSide()) return;
            String dimension = levelDimension(event.getLevel());
            var chunkPos = event.getChunk().getPos();
            ChunkLifecycleTracker.onUnload(dimension, chunkPos.x(), chunkPos.z());
        } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    @SubscribeEvent
    public void explosion(ExplosionEvent.Detonate event) {
        final long selfCostStart = SelfCost.begin();
        try {
        var pos = event.getExplosion().center();
        Entity source = event.getExplosion().getDirectSourceEntity();
        // 1.0.0 privacy: the explosion is written with its SOURCE TYPE (e.g. minecraft:creeper),
        // never a uuid - a player-lit TNT used to write the player's uuid here. The position, dimension and
        // observer identity stay inside the mod: they decide whether the blast is near enough to record,
        // and are never written.
        AreaEntityMonitor.explosion(event.getLevel().isClientSide() ? "client" : "server",
                event.getLevel().dimension().identifier().toString(), pos.x, pos.y, pos.z,
                Float.NaN, source == null ? "none" : entityTypeId(source),
                event.getAffectedBlocks().size(), event.getAffectedEntities().size(), false);
    } finally { SelfCost.end(SelfCost.EVENT, selfCostStart); }
    }

    // ---------------------------------------------------------------- helpers

    private void logLoadedMods() {
        if (!DiagnosticsLog.claimOnce("loaded_mod_list")) return;
        DiagnosticsLog.log("MOD_LIST_BEGIN count=" + ModList.getMods().size());
        ModList.getMods().stream()
                .sorted(Comparator.comparing((IModInfo m) -> m.getModId()))
                .forEach(m -> DiagnosticsLog.log("MOD_LOADED id=" + m.getModId()
                        + " name=" + DiagnosticsLog.clean(m.getDisplayName())
                        + " version=" + DiagnosticsLog.clean(m.getVersion().toString())));
        DiagnosticsLog.log("MOD_LIST_END");
    }

    private void logServerSnapshot(String reason) {
        if (server == null) return;
        String incidentId = "INC-" + String.format(Locale.ROOT, "%04d", SNAPSHOT_IDS.incrementAndGet());
        // 1.0.0 privacy: INCIDENT_PLAYER was removed - it wrote each player's rounded position
        // once per incident. Counts stay, identities and places do not.
        DiagnosticsLog.log("INCIDENT_SNAPSHOT incident_id=" + incidentId + " reason=" + reason + " tick=" + tickCount
                + " last_tick_ms=" + lastTickDurationMs
                + " players=" + server.getPlayerList().getPlayerCount()
                + " worlds=" + serverWorldCount());
    }

    private int serverWorldCount() {
        int count = 0;
        MinecraftServer current = server;
        if (current != null) {
            for (ServerLevel ignored : current.getAllLevels()) count++;
        }
        return count;
    }

    static String entityDescription(Entity e) {
        Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        String namespace = key == null ? "unknown" : key.getNamespace();
        return "type=" + (key == null ? "unknown" : key)
                + " mod_id_guess=" + namespace
                + " class=" + e.getClass().getName()
                + " alive=" + e.isAlive() + " tick_count=" + e.tickCount
                + " on_ground=" + e.onGround()
                + " passenger=" + e.isPassenger()
                + " has_vehicle=" + (e.getVehicle() != null)
                + (e instanceof LivingEntity living
                        ? " health=" + fmt(living.getHealth()) + " max_health=" + fmt(living.getMaxHealth())
                        : "")
                + (e instanceof ItemEntity item
                        ? " item=" + itemDescription(item.getItem())
                        : "");
    }

    private static final java.util.concurrent.ConcurrentHashMap<Object, String> TYPE_IDS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Object, String> DIMENSION_IDS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Registry name of the entity type. Cached per type: the scan asks for it once per entity per second. */
    static String entityTypeId(Entity entity) {
        net.minecraft.world.entity.EntityType<?> type = entity.getType();
        String cached = TYPE_IDS.get(type);
        if (cached != null) return cached;
        Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
        String id = key == null ? "unknown" : key.toString();
        TYPE_IDS.put(type, id);
        return id;
    }

    /** Dimension name such as minecraft:overworld, cached per dimension key. */
    static String dimensionId(Level level) {
        Object dimension = level.dimension();
        String cached = DIMENSION_IDS.get(dimension);
        if (cached != null) return cached;
        String id = level.dimension().identifier().toString();
        DIMENSION_IDS.put(dimension, id);
        return id;
    }

    private static long mix(long h, String text) {
        for (int i = 0; i < text.length(); i++) { h ^= text.charAt(i); h *= 0x100000001b3L; }
        return (h ^ 0x7C) * 0x100000001b3L;
    }

    private static long mix(long h, long value) {
        h ^= value; h *= 0x100000001b3L;
        h ^= value >>> 32; h *= 0x100000001b3L;
        return h;
    }

    /** Same information as entityChangeSignature, as a hash computed without building a string. */
    static long entityChangeFingerprint(Entity e) {
        long h = 0xcbf29ce484222325L;
        h = mix(h, entityTypeId(e));
        h = mix(h, e.getClass().getName());
        h = mix(h, (e.isAlive() ? 1L : 0L) | (e.isPassenger() ? 2L : 0L));
        Entity vehicle = e.getVehicle();
        if (vehicle == null) {
            h = mix(h, 0L);
        } else {
            h = mix(h, entityTypeId(vehicle));
        }
        if (e instanceof LivingEntity living) {
            h = mix(h, Float.floatToRawIntBits(living.getHealth()));
            h = mix(h, Float.floatToRawIntBits(living.getMaxHealth()));
        }
        if (e instanceof ItemEntity item) {
            h = mix(h, itemDescription(item.getItem()));
        }
        return h;
    }

    /** Compact fingerprint of everything that matters for "did this entity change since last scan". */
    static String entityChangeSignature(Entity e) {
        StringBuilder state = new StringBuilder(256);
        state.append(entityTypeId(e)).append('|')
                .append(e.getClass().getName()).append('|')
                .append(e.isAlive()).append('|')
                .append(e.isPassenger()).append('|')
                .append(e.getVehicle() == null ? "none" : entityTypeId(e.getVehicle()));
        if (e instanceof LivingEntity living) {
            state.append('|').append(Integer.toHexString(Float.floatToRawIntBits(living.getHealth())))
                    .append('|').append(Integer.toHexString(Float.floatToRawIntBits(living.getMaxHealth())));
        }
        if (e instanceof ItemEntity item) {
            state.append('|').append(itemDescription(item.getItem()));
        }
        return state.toString();
    }

    // 1.0.0 privacy: the player is never described in the log. The identity line, the per-incident
    // place=, the inventory dump, the player= segments and the near-player context were removed entirely.
    // Diagnostics describe systems, entities, threads and mods - never the person playing.

    private static String itemDescription(ItemStack stack) {
        Identifier key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return "id=" + key + " count=" + stack.getCount();
    }

    private static boolean involvesPlayer(LivingEntity target, DamageSource source) {
        return target instanceof Player || source.getEntity() instanceof Player
                || source.getDirectEntity() instanceof Player;
    }

    private static String damageSource(DamageSource source) {
        String direct = source.getDirectEntity() == null ? "none" : EntityDelta.describe(source.getDirectEntity());
        String causing = source.getEntity() == null ? "none" : EntityDelta.describe(source.getEntity());
        return "type=" + source.typeHolder().unwrapKey().map(k -> k.identifier().toString()).orElse("unknown")
                + " direct=" + direct + " causing=" + causing;
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String levelDimension(LevelAccessor accessor) {
        return accessor instanceof Level level ? level.dimension().identifier().toString() : "unknown";
    }
}
