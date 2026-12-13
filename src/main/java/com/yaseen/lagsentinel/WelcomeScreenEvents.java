package com.yaseen.lagsentinel;

import net.minecraft.client.gui.screens.TitleScreen;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.bus.api.SubscribeEvent;

/** Client-side subscriber that opens the notice when the title screen is first requested. */
public final class WelcomeScreenEvents {
    private static boolean shownThisLaunch;

    WelcomeScreenEvents() {}

    @SubscribeEvent
    public void onScreenOpening(ScreenEvent.Opening event) {
        if (shownThisLaunch || !(event.getNewScreen() instanceof TitleScreen)) return;
        shownThisLaunch = true;

        // Always show once per launch; an older hide=true no longer suppresses the notice.
        event.setNewScreen(new WelcomeScreen(event.getNewScreen()));
    }
}
