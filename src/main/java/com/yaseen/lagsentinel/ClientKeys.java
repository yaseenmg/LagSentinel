package com.yaseen.lagsentinel;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.lwjgl.glfw.GLFW;

/**
 * The "Copy Last Warning" key (unbound by default — set it in Options, Controls): pressing it copies the FULL log
 * line of the most recent warning to the clipboard, so a player can send it for analysis without opening the log
 * file and searching. The full line is the English log text with every detail field, exactly what the report spec
 * wants an AI or a developer to see.
 *
 * The "Manual Log Mark" key (session-11 report 3.4): stamps {@code MANUAL_MARK time=...} into the log the moment
 * it is pressed — "I clicked the furnace at 04:58:01" — so a manual test can be correlated with the log without
 * guessing the time afterwards.
 */
@Mod.EventBusSubscriber(modid = LagSentinel.MODID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
final class ClientKeys {
    static final KeyMapping COPY_LAST_WARNING = new KeyMapping(
            "key.lagsentinel.copy_last_warning", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN,
            "key.categories.lagsentinel");
    static final KeyMapping MANUAL_MARK = new KeyMapping(
            "key.lagsentinel.manual_mark", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN,
            "key.categories.lagsentinel");

    @SubscribeEvent
    static void register(RegisterKeyMappingsEvent event) {
        event.register(COPY_LAST_WARNING);
        event.register(MANUAL_MARK);
    }

    /** Called once per client tick from ClientDiagnostics: fires the copy / the manual mark when pressed. */
    static void tick(Minecraft mc) {
        while (COPY_LAST_WARNING.consumeClick()) {
            String line = WarningSystem.lastWarningLine();
            if (line == null || mc.player == null) continue;
            mc.keyboardHandler.setClipboard(line);
            DiagnosticsLog.log("WARNING_COPIED side=client note=last_warning_line_copied_to_clipboard");
        }
        while (MANUAL_MARK.consumeClick()) {
            String time = java.time.LocalTime.now(java.time.ZoneOffset.UTC)
                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
            DiagnosticsLog.log("MANUAL_MARK time=" + time + " side=client note=user_pressed_the_manual_mark_key");
        }
    }

    private ClientKeys() {}
}
