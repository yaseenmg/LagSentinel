package com.yaseen.lagsentinel;

import net.minecraft.ChatFormatting;
import com.mojang.blaze3d.Blaze3D;
import net.minecraft.util.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

/** Once-per-launch diagnostic notice, with optional reporting destination and a full-width Continue button.
 * Destination preferences are read-only; no hide preference is read or written. */
final class WelcomeScreen extends Screen {
    private static final Identifier PANEL = Identifier.fromNamespaceAndPath(LagSentinel.MODID, "textures/gui/welcome_panel.png");
    private static final Identifier ICON = Identifier.fromNamespaceAndPath(LagSentinel.MODID, "textures/gui/welcome_icon.png");
    private static final int PANEL_MAX_WIDTH = 440;
    private static final int PAD_X = 26, PAD_TOP = 22, PAD_BOTTOM = 24;
    private static final int FRAME_CORNER = 30;
    private static final int TEXT_LINE_STEP = 11;
    private static final int BUTTONS_TEXT_GAP = 14;
    private static final long FADE_MS = 1200L;
    private static final int TEAL = 0x3FB6A8, WHITE = 0xFFFFFF, GREY = 0xC4D0D6, DIM = 0x8A9AA4;
    private static final int YELLOW = 0xE8C478, YELLOW_SOFT = 0xD6C496, GREEN = 0x68CB90;

    private final Screen next;
    private final List<AbstractWidget> fadeWidgets = new ArrayList<>();
    private int[] panelSize = {0, 0}, iconSize = {0, 0};
    private long openedAt = -1L;
    private boolean soundPlayed;

    // layout, filled by layout()
    private int panelLeft, panelTop, panelW, panelH, innerLeft, innerW;
    private int titleY, rule1Y, explainY, rule2Y, instructionY, adviceY, reportY, rule3Y, warnY, footerY;
    private List<FormattedCharSequence> explain = List.of(), instruction = List.of(), advice = List.of(), report = List.of(),
            warnHead = List.of(), warnBody = List.of(), footer = List.of();
    private String reportUrl = "";

    WelcomeScreen(Screen next) {
        super(Component.literal("LagSentinel"));
        this.next = next;
    }

    // ------------------------------------------------------------------ content (wording lives here)

    private static final String[] EXPLAIN = {
            "Records lag, freezes and crashes while you play.",
            "Nothing appears in chat or on screen during play.",
            "If you had lag or a crash, send us the file below."
    };
    private static final String EXPERT_TIP = "If you're an expert, you can read the file yourself, or send it to an AI assistant to find out what caused the lag, freeze, or crash.";
    private static final String WARN_HEAD = "Close the game first, then send both files.";
    private static final String WARN_BODY = "After a crash, send it before you launch the game again. Old logs are deleted the next time the game starts.";
    private static final String PRIVACY = "Player snapshots, actions and inventory are not recorded. Identity, UUID, world/dimension and coordinate fields are redacted before a record is retained or written. The log includes mod, timing and system-state details.";

    private static Path logFolder() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve(DiagnosticsLog.LOG_FOLDER);
    }

    /** The newest log file if there is one (the one to send), otherwise the folder. */
    private static Path newestLogOrFolder() {
        Path dir = logFolder();
        try (Stream<Path> files = Files.isDirectory(dir) ? Files.list(dir) : Stream.<Path>empty()) {
            return files.filter(p -> p.getFileName().toString().startsWith(DiagnosticsLog.LATEST_PREFIX) && p.toString().endsWith(".txt"))
                    .max((a, b) -> Long.compare(a.toFile().lastModified(), b.toFile().lastModified())).orElse(dir);
        } catch (IOException | RuntimeException e) {
            return dir;
        }
    }

    // ------------------------------------------------------------------ layout and widgets

    @Override
    protected void init() {
        this.fadeWidgets.clear();
        this.panelSize = textureSize(PANEL);
        this.iconSize = textureSize(ICON);
        Properties prefs = readPreferences();
        String reportText = prefs.getProperty("report_text", "").trim();
        this.reportUrl = prefs.getProperty("report_url", "").trim();
        layout(false, reportText);
        if (this.panelH > this.height - 12) layout(true, reportText);
        if (this.openedAt < 0) this.openedAt = Util.getMillis();

        int by = this.buttonsY;
        add(Button.builder(Component.literal("Open folder"), b -> openFolder()).bounds(this.innerLeft, this.panelTop + by, this.innerW, 20).build());
        by += 26;
        if (!this.reportUrl.isEmpty()) {
            add(Button.builder(Component.literal("Open link"), b -> openLink()).bounds(this.innerLeft, this.panelTop + by, this.innerW, 20).build());
            by += 26;
        }
        add(Button.builder(Component.literal("Continue").withStyle(ChatFormatting.BOLD), b -> {
            DiagnosticsLog.log("WELCOME_SCREEN action=continue note=shown_again_next_launch");
            onClose();
        }).bounds(this.innerLeft, this.panelTop + this.panelH - PAD_BOTTOM - 20, this.innerW, 20).build());
    }

    private int buttonsY;

    private void add(Button button) {
        this.addRenderableWidget(button);
        this.fadeWidgets.add(button);
    }

    /** Computes every position from the wrapped text; compact drops the explanation and the privacy line on small windows. */
    private void layout(boolean compact, String reportText) {
        this.panelW = Math.min(PANEL_MAX_WIDTH, this.width - 24);
        this.panelLeft = (this.width - this.panelW) / 2;
        this.innerLeft = this.panelLeft + PAD_X;
        this.innerW = this.panelW - PAD_X * 2;

        this.explain = new ArrayList<>();
        if (!compact) {
            for (String line : EXPLAIN) this.explain = concat(this.explain, this.font.split(Component.literal(line), this.innerW));
        }
        MutableComponent open = Component.literal("Open ").withStyle(ChatFormatting.BOLD)
                .append(Component.literal(displayPath()).withStyle(Style.EMPTY.withColor(TEAL).withBold(true)))
                .append(Component.literal(".").withStyle(ChatFormatting.BOLD));
        this.instruction = concat(this.font.split(open, this.innerW), this.font.split(
                Component.literal("For conflict investigation, also send LagSentinel/conflict_detector.txt."), this.innerW));
        this.advice = this.font.split(Component.literal(EXPERT_TIP), this.innerW);
        this.report = reportText.isEmpty() ? List.of()
                : this.font.split(Component.literal("Send it to: " + reportText), this.innerW);
        this.warnHead = this.font.split(Component.literal(WARN_HEAD).withStyle(ChatFormatting.BOLD), this.innerW - 4);
        this.warnBody = this.font.split(Component.literal(WARN_BODY), this.innerW - 4);
        this.footer = compact ? List.of() : this.font.split(Component.literal(PRIVACY), this.innerW);

        int y = PAD_TOP;
        this.titleY = y;
        y += 34;
        this.rule1Y = y;
        y += 8;
        this.explainY = y;
        y += this.explain.size() * TEXT_LINE_STEP + (this.explain.isEmpty() ? 0 : 8);
        this.rule2Y = y;
        y += 8;
        this.instructionY = y;
        y += this.instruction.size() * TEXT_LINE_STEP + 6;
        this.adviceY = y;
        y += this.advice.size() * TEXT_LINE_STEP + (this.advice.isEmpty() ? 0 : 6);
        this.reportY = y;
        y += this.report.size() * TEXT_LINE_STEP + (this.report.isEmpty() ? 0 : 6);
        this.buttonsY = y + BUTTONS_TEXT_GAP;
        y = this.buttonsY + 26 * (this.reportUrl.isEmpty() ? 1 : 2) + 6;
        this.rule3Y = y;
        y += 8;
        this.warnY = y;
        y += (this.warnHead.size() + this.warnBody.size()) * TEXT_LINE_STEP + 6;
        this.footerY = y;
        y += this.footer.size() * TEXT_LINE_STEP;
        this.panelH = y + 32 + PAD_BOTTOM;
        this.panelTop = Math.max(6, (this.height - this.panelH) / 2);
    }

    private static <T> List<T> concat(List<T> a, List<T> b) {
        List<T> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private static String displayPath() {
        Path newest = newestLogOrFolder();
        return Files.isRegularFile(newest) ? DiagnosticsLog.LOG_FOLDER + "/" + newest.getFileName()
                : DiagnosticsLog.LOG_FOLDER + "/" + DiagnosticsLog.LATEST_PREFIX + "1.txt";
    }

    // ------------------------------------------------------------------ button actions

    private static void openFolder() {
        try {
            Path dir = logFolder();
            Files.createDirectories(dir);
            Blaze3D.openPath(dir);
        } catch (IOException | RuntimeException e) {
            DiagnosticsLog.log("WELCOME_SCREEN action=open_folder_failed reason=" + DiagnosticsLog.clean(e.toString()));
        }
    }

    private void openLink() {
        try {
            Blaze3D.openUri(java.net.URI.create(this.reportUrl));
        } catch (RuntimeException e) {
            DiagnosticsLog.log("WELCOME_SCREEN action=open_link_failed reason=" + DiagnosticsLog.clean(e.toString()));
        }
    }

    // ------------------------------------------------------------------ drawing

    private float alpha() {
        if (this.openedAt < 0) return 0f;
        float t = Mth.clamp((Util.getMillis() - this.openedAt) / (float) FADE_MS, 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    private static int argb(float alpha, int rgb) {
        return (Mth.clamp((int) (alpha * 255f), 0, 255) << 24) | (rgb & 0xFFFFFF);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        if (!this.soundPlayed) {
            try {
                this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.BEACON_ACTIVATE, 1.0f, 0.7f));
                this.soundPlayed = true;
            } catch (RuntimeException e) {
                this.soundPlayed = true;
                DiagnosticsLog.log("WELCOME_SCREEN sound_failed reason=" + DiagnosticsLog.clean(e.toString()));
            }
        }
        float a = alpha();
        for (AbstractWidget widget : this.fadeWidgets) widget.setAlpha(a);
        // Own the entire screen background. Do not let Screen.render() draw the
        // vanilla TitleScreen panorama over this screen's content.
        graphics.fill(0, 0, this.width, this.height, 0xFF05090C);

        int left = this.panelLeft, top = this.panelTop;
        if (this.panelSize[0] > 0) {
            nineSlice(graphics, PANEL, left, top, this.panelW, this.panelH, this.panelSize[0], this.panelSize[1], argb(a, 0xFFFFFF));
        } else {
            graphics.fill(left, top, left + this.panelW, top + this.panelH, argb(a * 0.88f, 0x101418));
            graphics.fill(left, top, left + this.panelW, top + 2, argb(a, TEAL));
        }

        int x = this.innerLeft, y = top + this.titleY;
        int textX = x;
        if (this.iconSize[0] > 0) {
            int ih = 30, iw = Math.max(1, ih * this.iconSize[0] / this.iconSize[1]);
            graphics.blit(RenderPipelines.GUI_TEXTURED, ICON, x, y + 2, 0f, 0f, iw, ih, this.iconSize[0], this.iconSize[1], this.iconSize[0], this.iconSize[1], argb(a, 0xFFFFFF));
            textX = x + iw + 8;
        }
        graphics.pose().pushMatrix();
        graphics.pose().translate((float) textX, (float) (y + 7));
        graphics.pose().scale(2.0f, 2.0f);
        text(graphics, "LagSentinel", 0, 0, WHITE, a);
        graphics.pose().popMatrix();
        drawBadge(graphics, a, left + this.panelW - PAD_X, y + 6);

        rule(graphics, top + this.rule1Y, a);
        int ty = top + this.explainY;
        for (int i = 0; i < this.explain.size(); i++) {
            graphics.text(this.font, this.explain.get(i), x, ty, argb(a, GREY), false);
            ty += TEXT_LINE_STEP;
        }
        rule(graphics, top + this.rule2Y, a);
        ty = top + this.instructionY;
        for (FormattedCharSequence part : this.instruction) {
            graphics.text(this.font, part, x, ty, argb(a, WHITE), false);
            ty += TEXT_LINE_STEP;
        }
        ty = top + this.adviceY;
        for (FormattedCharSequence part : this.advice) {
            graphics.text(this.font, part, x, ty, argb(a, GREY), false);
            ty += TEXT_LINE_STEP;
        }
        ty = top + this.reportY;
        for (FormattedCharSequence part : this.report) {
            graphics.text(this.font, part, x, ty, argb(a, GREY), false);
            ty += TEXT_LINE_STEP;
        }
        rule(graphics, top + this.rule3Y, a);
        ty = top + this.warnY;
        graphics.text(this.font, "[!]", x, ty, argb(a, YELLOW), false);
        int wx = x + 20;
        for (FormattedCharSequence part : this.warnHead) {
            graphics.text(this.font, part, wx, ty, argb(a, YELLOW), false);
            ty += TEXT_LINE_STEP;
        }
        for (FormattedCharSequence part : this.warnBody) {
            graphics.text(this.font, part, wx, ty, argb(a, YELLOW_SOFT), false);
            ty += TEXT_LINE_STEP;
        }
        ty = top + this.footerY;
        for (FormattedCharSequence part : this.footer) {
            graphics.text(this.font, part, x, ty, argb(a, DIM), false);
            ty += TEXT_LINE_STEP;
        }
        // Screen.render() also invokes renderBackground(), which draws the
        // blurred vanilla menu panorama. Rendering it here (after our panel and
        // text) was covering those elements; render only the widgets instead.
        for (Renderable renderable : this.fadeWidgets) {
            renderable.extractRenderState(graphics, mouseX, mouseY, partialTick);
        }
    }

    private void text(GuiGraphicsExtractor graphics, String text, int x, int y, int rgb, float alpha) {
        int color = argb(alpha, rgb);
        if ((color >>> 24) >= 8) graphics.text(this.font, text, x, y, color, false);
    }

    private void rule(GuiGraphicsExtractor graphics, int y, float a) {
        graphics.fill(this.innerLeft, y, this.innerLeft + this.innerW, y + 1, argb(a * 0.6f, 0x3A5862));
    }

    /** The green status pill (not a button): "● ACTIVATE", right-aligned at rightX. */
    private void drawBadge(GuiGraphicsExtractor graphics, float a, int rightX, int y) {
        int w = this.font.width("ACTIVATE") + 28, h = 16, x0 = rightX - w;
        graphics.fill(x0, y, x0 + w, y + h, argb(a, 0x68CB90));
        graphics.fill(x0 + 1, y + 1, x0 + w - 1, y + h - 1, argb(a, 0x1F4A36));
        graphics.fill(x0 + 7, y + 6, x0 + 11, y + 10, argb(a, GREEN));
        text(graphics, "ACTIVATE", x0 + 16, y + 4, 0x78E6A0, a);
    }

    private static void nineSlice(GuiGraphicsExtractor g, Identifier tex, int x, int y, int w, int h, int tw, int th, int color) {
        int s = Math.min(96, Math.min(tw, th) / 3), d = Math.min(FRAME_CORNER, Math.min(w, h) / 3);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x, y, 0f, 0f, d, d, s, s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x + w - d, y, (float) (tw - s), 0f, d, d, s, s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x, y + h - d, 0f, (float) (th - s), d, d, s, s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x + w - d, y + h - d, (float) (tw - s), (float) (th - s), d, d, s, s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x + d, y, (float) s, 0f, w - 2 * d, d, tw - 2 * s, s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x + d, y + h - d, (float) s, (float) (th - s), w - 2 * d, d, tw - 2 * s, s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x, y + d, 0f, (float) s, d, h - 2 * d, s, th - 2 * s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x + w - d, y + d, (float) (tw - s), (float) s, d, h - 2 * d, s, th - 2 * s, tw, th, color);
        g.blit(RenderPipelines.GUI_TEXTURED, tex, x + d, y + d, (float) s, (float) s, w - 2 * d, h - 2 * d, tw - 2 * s, th - 2 * s, tw, th, color);
    }

    @Override
    public boolean shouldCloseOnEsc() { return true; }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(this.next);
    }

    // ------------------------------------------------------------------ preference file + textures

    private static Path preferenceFile() {
        // Preserve only the optional destination settings from the existing configuration.
        return FabricLoader.getInstance().getConfigDir().resolve(LagSentinel.MODID + "-welcome-1.9.properties");
    }

    private static Path legacyPreferenceFile() {
        return FabricLoader.getInstance().getConfigDir().resolve(LagSentinel.MODID + "-welcome.properties");
    }

    private static Properties readPreferences() {
        Properties props = new Properties();
        Path file = preferenceFile();
        boolean currentFile = Files.isRegularFile(file);
        if (!currentFile) file = legacyPreferenceFile();
        if (Files.isRegularFile(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            } catch (IOException e) {
                // fall back to defaults
            }
        }
        props.remove("hide"); // Ignore legacy opt-out regardless of configuration version.
        return props;
    }

    /** Width/height of a texture, or {0,0} when the resource pack has none. */
    private static int[] textureSize(Identifier texture) {
        try {
            var resource = Minecraft.getInstance().getResourceManager().getResource(texture);
            if (resource.isEmpty()) return new int[] {0, 0};
            try (InputStream in = resource.get().open()) {
                java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(in);
                return image == null ? new int[] {0, 0} : new int[] {image.getWidth(), image.getHeight()};
            }
        } catch (IOException | RuntimeException | java.lang.LinkageError e) {
            return new int[] {0, 0};
        }
    }

}
