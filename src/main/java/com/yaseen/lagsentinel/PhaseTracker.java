package com.yaseen.lagsentinel;

/**
 * Tells in which phase the game is, so a reader of the log can tell loading work from a real problem.
 *
 * Client phases: menu, world_loading, settling (first seconds in a world), steady.
 * Server phases: starting, settling (first seconds after the server is ready), steady, none.
 * Hitches and stalls outside "steady" are usually loading work (recipes, class loading, chunk generation).
 */
final class PhaseTracker {
    private static final String[] LOADING_SCREENS = {
            "LevelLoadingScreen", "ProgressScreen", "ReceivingLevelScreen", "ConnectScreen",
            "GenericDirtMessageScreen", "CreateWorldScreen", "DownloadingTerrainScreen"};

    private static final int SERVER_NONE = 0;
    private static final int SERVER_STARTING = 1;
    private static final int SERVER_READY = 2;

    private static volatile int serverState = SERVER_NONE;
    private static volatile long serverReadyNs;

    private static volatile String clientPhase = "menu";
    private static long clientJoinNs;

    private PhaseTracker() {}

    // ------------------------------------------------------------------ server

    static void serverStarting() {
        serverReadyNs = 0L;
        serverState = SERVER_STARTING;
    }

    static void serverReady(long nowNs) {
        serverReadyNs = nowNs;
        serverState = SERVER_READY;
    }

    static void serverStopped() {
        serverState = SERVER_NONE;
        serverReadyNs = 0L;
    }

    static String server() {
        return server(System.nanoTime(), DiagnosticsConfig.settlingSeconds());
    }

    static String server(long nowNs, int settlingSeconds) {
        int state = serverState;
        if (state == SERVER_NONE) return "none";
        if (state == SERVER_STARTING) return "starting";
        return nowNs - serverReadyNs < settlingSeconds * 1_000_000_000L ? "settling" : "steady";
    }

    // ------------------------------------------------------------------ client

    /** Called once per client tick (client thread only). */
    static void clientTick(boolean inWorld, String screenClassName, long nowNs) {
        clientTick(inWorld, screenClassName, nowNs, DiagnosticsConfig.settlingSeconds());
    }

    static void clientTick(boolean inWorld, String screenClassName, long nowNs, int settlingSeconds) {
        if (isLoadingScreen(screenClassName)) {
            clientPhase = "world_loading";
            if (!inWorld) clientJoinNs = 0L;
            return;
        }
        if (!inWorld) {
            clientJoinNs = 0L;
            clientPhase = "menu";
            return;
        }
        if (clientJoinNs == 0L) clientJoinNs = nowNs;
        clientPhase = nowNs - clientJoinNs < settlingSeconds * 1_000_000_000L ? "settling" : "steady";
    }

    static String client() {
        return clientPhase;
    }

    private static boolean isLoadingScreen(String screenClassName) {
        if (screenClassName == null) return false;
        for (String name : LOADING_SCREENS) {
            if (screenClassName.endsWith(name)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ shared

    /** Phase for a watchdog monitor name such as "server_tick" or "client_render". */
    static String forMonitor(String monitorName) {
        return monitorName != null && monitorName.startsWith("server") ? server() : client();
    }
}
