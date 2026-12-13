package com.yaseen.lagsentinel;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** Kept in a client-only subscriber so the dedicated server never loads client classes. */
@Mod.EventBusSubscriber(modid=LagSentinel.MODID,bus=Mod.EventBusSubscriber.Bus.MOD,value=Dist.CLIENT)
public final class ConflictClientEvents {
    private ConflictClientEvents() {}
    @SubscribeEvent public static void register(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener(new ConflictReloadListener(true));
    }
}
