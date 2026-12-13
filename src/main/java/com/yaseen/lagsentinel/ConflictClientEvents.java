package com.yaseen.lagsentinel;

import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.minecraft.server.packs.PackType;

/** Client-only resource reload hook; called from the client entry point so a dedicated server never loads it. */
public final class ConflictClientEvents {
    private ConflictClientEvents() {}

    public static void register() {
        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(new ConflictReloadListener(true));
    }
}
