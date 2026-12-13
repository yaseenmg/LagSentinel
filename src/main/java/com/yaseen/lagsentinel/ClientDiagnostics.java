package com.yaseen.lagsentinel;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.sound.PlaySoundEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.forgespi.language.IModInfo;

import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Client-side half of the diagnostics: frame hitches, client heartbeat, sounds, client entity scan. */
@Mod.EventBusSubscriber(modid = LagSentinel.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class ClientDiagnostics {
    private static long previousFrameNs = System.nanoTime();
    private static long frameNo;
    /** A render gap this long is a paused loop (loading screen, drag, debugger), never one frame. */
    private static final long FRAME_GAP_MS = 10_000L;
    private static long clientTicks;
    private static boolean joinedWorld;
    private static boolean clientSessionStarted;
    private static long lastSecondSnapshotNs;
    private static volatile long lastClientTickNs = System.nanoTime();
    private static volatile long lastRenderNs = System.nanoTime();
    private static volatile Thread clientThread;
    private static volatile String clientContext = "client_not_started";
    private static final AtomicBoolean clientWatchdogsStarted = new AtomicBoolean(false);
    private static final AtomicBoolean clientWatchdogsRunning = new AtomicBoolean(true);
    private static final EntitySnapshotTracker clientEntityTracker = new EntitySnapshotTracker();

    private ClientDiagnostics() {}

    @SubscribeEvent
    public static void clientTick(TickEvent.ClientTickEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        long now = System.nanoTime();
        clientThread = Thread.currentThread();
        lastClientTickNs = now;
        StallWatchdog.gamePaused = mc.isPaused();
        String screenName = mc.screen == null ? null : mc.screen.getClass().getName();
        // 1.0.4: push the screen name into the side-agnostic holder; the stall watchdog
        // (common code) reports it without ever resolving a client-only class from its path
        ScreenContext.set(screenName);
        clientContext = "ticks=" + clientTicks + " fps=" + mc.getFps()
                + " screen=" + (screenName == null ? "none" : screenName)
                + " world=" + (mc.level == null ? "none" : mc.level.dimension().location());

        PhaseTracker.clientTick(mc.player != null && mc.level != null, screenName, now);

        // the client log session (and its two watchdogs) start on the first client tick
        if (!clientSessionStarted || !DiagnosticsLog.isOpen()) {
            DiagnosticsLog.start(mc.gameDirectory.toPath(), "client");
            ConflictDiagnostics.sessionOpened();
            DiagnosticsLog.log("CLIENT_START mc=1.20.1 forge=47.x");
            SelfSupervisor.logSystemsRoster();
            clientSessionStarted = true;
            if (clientWatchdogsStarted.compareAndSet(false, true)) {
                StallWatchdog.start("client_tick", clientWatchdogsRunning,
                        () -> lastClientTickNs, () -> clientContext, () -> clientThread, 2000L);
                StallWatchdog.start("client_render", clientWatchdogsRunning,
                        () -> lastRenderNs, () -> clientContext, () -> clientThread, 3000L);
                StackSampler.startClient(() -> clientThread);
            }
        }
        // the Copy Last Warning key: full log line of the latest warning to the clipboard
        ClientKeys.tick(mc);

        LocalPlayer player = mc.player;
        if (player != null && mc.level != null && !joinedWorld) {
            clientEntityTracker.reset();
            AreaEntityMonitor.reset("client");
            joinedWorld = true;
            // 1.0.0 privacy: CLIENT_WORLD_JOIN no longer names the dimension (it is the world the
            // player is in) and no longer carries the server address - only single/multiplayer remains.
            DiagnosticsLog.log("CLIENT_WORLD_JOIN server="
                    + (mc.getCurrentServer() == null ? "singleplayer" : "multiplayer"));
            logLoadedMods();
        } else if ((player == null || mc.level == null) && joinedWorld) {
            DiagnosticsLog.log("CLIENT_WORLD_LEAVE");
            clientEntityTracker.reset();
            AreaEntityMonitor.reset("client");
            joinedWorld = false;
        }

        clientTicks++;
        // audit L9: the supervision sweep runs once per client tick (20/s), not on every render frame
        // (200/s), so it stops being a per-frame allocation and config-read point.
        SelfSupervisor.sweep(now);
        // one heartbeat + entity scan per second (same root-cause fix as the server gate: pending() must not
        // accelerate this scan to every tick during an incident — see LagSentinel.serverTick)
        if (lastSecondSnapshotNs == 0L || now - lastSecondSnapshotNs >= 1_000_000_000L) {
            lastSecondSnapshotNs = now;
            logClientSecondSnapshot(mc, player);
            AreaEntityMonitor.finish("client", System.nanoTime());
            if (lastCostSummaryNs == 0L) { lastCostSummaryNs = now; CLIENT_SUMMARY_COST.take(); }
            else if (now - lastCostSummaryNs >= 30_000_000_000L) {
                lastCostSummaryNs = now;
                String cost = CLIENT_SUMMARY_COST.take();
                DiagnosticsLog.log("DIAG_SELF_COST side=client window_ms=" + CLIENT_SUMMARY_COST.wallMs() + cost
                        + " note=measured_inside_this_mod_all_threads_log_is_part_of_tick_and_events");
            }
        }
    } finally { SelfCost.end(SelfCost.CLIENT, selfCostStart); }
    }

    private static final SelfCost.Window CLIENT_COST = new SelfCost.Window();
    private static final SelfCost.Window CLIENT_SUMMARY_COST = new SelfCost.Window();
    private static long lastCostSummaryNs;

    private static void logClientSecondSnapshot(Minecraft mc, LocalPlayer player) {
        SelfSupervisor.run("sound_deduplicator", () -> SoundDeduplicator.flush(System.nanoTime(), false));
        SelfSupervisor.run("memory_check", () -> DiagnosticsLog.checkMemory("client"));
        // a client-only install has no server scan: this is where its archive watcher runs
        SelfSupervisor.run("warning_system", () -> WarningSystem.scanArchives(mc.gameDirectory.toPath(), System.nanoTime()));
        SelfSupervisor.run("capacity_assessor", () -> CapacityAssessor.observeFrame("client", mc.getFps(), PhaseTracker.client()));
        DiagnosticsLog.log("CLIENT_HEARTBEAT ticks=" + clientTicks + " fps=" + mc.getFps()
                + " phase=" + PhaseTracker.client() + CLIENT_COST.take()
                + " render_distance=" + mc.options.renderDistance().get()
                + " simulation_distance=" + mc.options.simulationDistance().get()
                + " screen=" + (mc.screen == null ? "none" : mc.screen.getClass().getName())
                + " " + DiagnosticsLog.runtimeStats());

        // 1.0.0 privacy: CLIENT_PLAYER_SNAPSHOT was removed entirely - it described the player
        // (name, dimension, health, food, air, experience, selected slot, the full inventory). The log
        // no longer describes the person playing.

        if (mc.level != null) {
            long count = 0L;
            String dimension = mc.level.dimension().location().toString();
            long scanNs = System.nanoTime();
            int radius = mc.options.renderDistance().get();
            final LocalPlayer playerF = player;
            SelfSupervisor.run("area_entity_monitor", () -> AreaEntityMonitor.begin("client", playerF == null ? java.util.List.of()
                    : java.util.List.of(AreaEntityMonitor.Observer.of(playerF, radius)), scanNs));
            SelfSupervisor.run("entity_snapshot_tracker", () -> clientEntityTracker.begin("client", scanNs, "dimension=" + dimension));
            for (Entity entity : mc.level.entitiesForRendering()) {
                count++;
                final Entity entityF = entity;
                SelfSupervisor.run("entity_snapshot_tracker", () -> clientEntityTracker.record("client", entityF));
            }
            SelfSupervisor.run("entity_snapshot_tracker", () -> clientEntityTracker.end("client"));
            SelfSupervisor.run("area_entity_monitor", () -> AreaEntityMonitor.end("client"));
            SelfSupervisor.run("combat_log_aggregator", () -> CombatLogAggregator.flush(System.nanoTime()));
            SelfSupervisor.run("entity_lifecycle_aggregator", () -> EntityLifecycleAggregator.flush("client"));
            // 1.0.0 privacy: the client world snapshot no longer names the dimension - it is the
            // world the player is in. The server-side WORLD_SNAPSHOT keeps its per-level dimension names.
            DiagnosticsLog.log("WORLD_SNAPSHOT side=client entities=" + count);
        }
    }

    @SubscribeEvent
    public static void renderTick(TickEvent.RenderTickEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.phase != TickEvent.Phase.END) return;
        long now = System.nanoTime();
        lastRenderNs = now;
        long frameStartNs = previousFrameNs;
        long ms = (now - frameStartNs) / 1_000_000L;
        previousFrameNs = now;
        frameNo++;
        // 1.10.2: a paused render loop (loading screen, window dragged, debugger break) is not a 42 s frame.
        // 1.10.1 logged max_ms=42812 of that kind as a CLIENT_HITCH and ran stack attribution on it.
        // 1.18.0: a gap over 10 s with a LIVE world is a freeze incident - the 2026-12-09 session lost an
        // 11 s pause_gap exactly here. The gap record stays honest, the stall-watchdog slices inside the
        // gap carry the attribution, and CLIENT_FREEZE names the whole freeze once.
        if (frameStartNs == 0L || ms >= FRAME_GAP_MS) {
            Minecraft mcGap = Minecraft.getInstance();
            boolean liveWorld = frameStartNs != 0L && mcGap.player != null;
            DiagnosticsLog.log("CLIENT_FRAME_GAP frame=" + frameNo + " duration_ms=" + ms
                    + (liveWorld
                        ? " note=frame_gap_over_10s_with_a_live_world_freeze_incident_follows"
                        : " note=frame_gap_over_10s_no_live_world_no_incident"));
            if (liveWorld) {
                String attribution = SelfSupervisor.get("stack_sampler", () -> StackSampler.describeClient(frameStartNs, now));
                if (attribution == null) attribution = "top_mod=unknown reason=stack_sampler_failed";
                final String attributionFinal = attribution;
                DiagnosticsLog.log("CLIENT_FREEZE id=CFR-" + frameNo + " end_ns=" + now + " duration_ms=" + ms
                        + " phase=" + PhaseTracker.client()
                        + " screen=" + (mcGap.screen == null ? "none" : mcGap.screen.getClass().getName())
                        + " " + attribution
                        + " note=the_stall_watchdog_slices_inside_this_window_carry_the_evidence");
                // the warning layer gets the whole freeze, not only the 2-3 s slices it saw before
                SelfSupervisor.run("warning_system", () -> WarningSystem.hitch("client", frameStartNs, now, attributionFinal));
            }
            return;
        }
        // Record every slow frame, including consecutive ones; entity context is independently deduplicated.
        if (ms >= 100L) {
            Minecraft mc = Minecraft.getInstance();
            String attribution = SelfSupervisor.get("stack_sampler", () -> StackSampler.describeClient(frameStartNs, now));
            if (attribution == null) attribution = "top_mod=unknown reason=stack_sampler_failed";
            final long frameDurationMs = ms;
            final String attributionFinal = attribution;
            final long frameStartFinal = frameStartNs;
            final long frameEndFinal = now;
            DiagnosticsLog.log("CLIENT_HITCH frame=" + frameNo + " duration_ms=" + ms + " fps=" + mc.getFps()
                    + " screen=" + (mc.screen == null ? "none" : mc.screen.getClass().getName())
                    + " phase=" + PhaseTracker.client());
            SelfSupervisor.run("entity_snapshot_tracker", () -> EntitySnapshotTracker.incident("client", frameStartNs, now, "CLIENT_HITCH"));
            // what the client thread was running during this frame, from the stack samples
            DiagnosticsLog.log("HITCH_ATTRIBUTION side=client duration_ms=" + ms + " frame=" + frameNo
                    + " phase=" + PhaseTracker.client()
                    + " screen=" + (mc.screen == null ? "none" : mc.screen.getClass().getName())
                    + " " + attribution);
            // hardware versus mod (1.10.0): the same verdict the server hitches get
            String verdictLine = SelfSupervisor.get("capacity_assessor",
                    () -> CapacityAssessor.fullVerdictLine("client", frameDurationMs, attributionFinal, PhaseTracker.client()));
            if (verdictLine != null) DiagnosticsLog.log(verdictLine);
            // from 200 ms the hitch becomes an orange (or red above 2 s) warning record; under 200 ms it stays an ordinary hitch record
            if (ms >= 200L) SelfSupervisor.run("warning_system", () -> WarningSystem.hitch("client", frameStartFinal, frameEndFinal, attributionFinal));
        }
        CoreIntegrity.noteClientTick(now);
    } finally { SelfCost.end(SelfCost.CLIENT, selfCostStart); }
    }

    @SubscribeEvent
    public static void sound(PlaySoundEvent event) {
        final long selfCostStart = SelfCost.begin();
        try {
        if (event.getSound() == null) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        SoundInstance sound = event.getSound();
        String id = String.valueOf(sound.getLocation());
        if (id.equals("minecraft:entity.generic.explode"))
            AreaEntityMonitor.explosionSound(mc.level.dimension().location().toString(), sound.getX(), sound.getY(), sound.getZ(), id);
        if (!DiagnosticsConfig.logSounds()) return;
        String guess = id.contains(":") ? id.substring(0, id.indexOf(':')) : "unknown";
        if (!SoundDeduplicator.accept(id, System.nanoTime())) return;
        // 1.0.0 privacy: sound_pos, distance_to_player and player_pos were removed - a sound
        // line used to carry the player's exact position. Which sound played is world state, where the
        // listener stood is not.
        DiagnosticsLog.log("SOUND_PLAY id=" + id + " namespace_guess=" + guess
                + " category=" + sound.getSource());
    } finally { SelfCost.end(SelfCost.CLIENT, selfCostStart); }
    }

    private static void logLoadedMods() {
        if (!DiagnosticsLog.claimOnce("loaded_mod_list")) return;
        DiagnosticsLog.log("CLIENT_MOD_LIST_BEGIN count=" + ModList.get().getMods().size());
        ModList.get().getMods().stream()
                .sorted(Comparator.comparing((IModInfo m) -> m.getModId()))
                .forEach(m -> DiagnosticsLog.log("MOD_LOADED id=" + m.getModId()
                        + " name=" + DiagnosticsLog.clean(m.getDisplayName())
                        + " version=" + DiagnosticsLog.clean(m.getVersion().toString())));
        DiagnosticsLog.log("CLIENT_MOD_LIST_END");
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
