package com.yaseen.lagsentinel;

import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraftforge.client.event.ScreenEvent;

/** Client-side subscriber that opens the notice when the title screen is first requested. */
public final class WelcomeScreenEvents {
    private static boolean shownThisLaunch;

    WelcomeScreenEvents() {}

    public void onScreenOpening(ScreenEvent.Opening event) {
        if (shownThisLaunch || !(event.getNewScreen() instanceof TitleScreen)) return;
        shownThisLaunch = true;

        // Always show once per launch; an older hide=true no longer suppresses the notice.
        event.setNewScreen(new WelcomeScreen(event.getNewScreen()));
    }
}
