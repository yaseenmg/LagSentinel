package com.yaseen.lagsentinel;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;

/** Client-side hook that opens the notice when the title screen is first shown. */
public final class WelcomeScreenEvents {
    private static boolean shownThisLaunch;

    private WelcomeScreenEvents() {}

    /** Called once per client tick from the client entry point. */
    public static void onClientTick(Minecraft mc) {
        if (shownThisLaunch || !(mc.gui.screen() instanceof TitleScreen title)) return;
        shownThisLaunch = true;

        // Always show once per launch; an older hide=true no longer suppresses the notice.
        mc.gui.setScreen(new WelcomeScreen(title));
    }
}
