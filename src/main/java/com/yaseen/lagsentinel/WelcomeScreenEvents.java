package com.yaseen.lagsentinel;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** Client-side Forge subscriber that opens the notice when the title screen is first requested. */
@Mod.EventBusSubscriber(
        modid = LagSentinel.MODID,
        bus = Mod.EventBusSubscriber.Bus.FORGE,
        value = Dist.CLIENT
)
public final class WelcomeScreenEvents {
    private static boolean shownThisLaunch;

    private WelcomeScreenEvents() {}

    @SubscribeEvent
    public static void onScreenOpening(ScreenEvent.Opening event) {
        if (shownThisLaunch || !(event.getNewScreen() instanceof TitleScreen)) return;
        shownThisLaunch = true;

        // Always show once per launch; an older hide=true no longer suppresses the notice.
        event.setNewScreen(new WelcomeScreen(event.getNewScreen()));
    }

    /** Fallback when the initial title screen is installed without a ScreenEvent.Opening. */
    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || shownThisLaunch) return;
        Minecraft mc = Minecraft.getInstance();
        if (!(mc.screen instanceof TitleScreen title)) return;
        shownThisLaunch = true;
        mc.setScreen(new WelcomeScreen(title));
    }
}
