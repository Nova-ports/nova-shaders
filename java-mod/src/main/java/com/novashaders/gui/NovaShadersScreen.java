package com.novashaders.gui;

import com.novashaders.ModConfig;
import com.novashaders.ScaleManager;
import com.novashaders.pack.ShaderpackManager;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.awt.Desktop;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Nova Shaders settings screen — Iris-style shaderpack picker plus the
 * governor controls. Open via Video Settings (Nova Shaders button) or F8.
 *
 * <p>Layout is hand-drawn for the pack list (scrollable, click to apply);
 * actions use vanilla Button/AbstractSliderButton widgets so focus,
 * narration and gamepad navigation keep working.</p>
 */
public final class NovaShadersScreen extends Screen {

    private final Screen parent;
    private List<Path> packs = List.of();
    private int scrollOffset = 0;

    // Toggle buttons: labels are refreshed in place. Never call
    // rebuildWidgets() from a click handler — the event loop is iterating
    // the children list at that moment, which breaks button handling.
    private Button modeBtn, minScaleBtn, tierBtn, autoRetierBtn, hudBtn;

    // Layout (recomputed in init/render from width/height)
    private int listX, listY, listW, listBottom;
    private static final int ROW_H = 14;

    public NovaShadersScreen(Screen parent) {
        super(Component.literal("Nova Shaders"));
        this.parent = parent;
    }

    // ------------------------------------------------------------------ init

    @Override
    protected void init() {
        super.init();
        packs = ShaderpackManager.listShaderpacks();
        ModConfig cfg = ScaleManager.config();
        if (cfg == null) return;

        listX = 16;
        listY = 36;
        listW = Math.min(200, Math.max(120, width / 3));
        listBottom = height - 44;

        int rx = listX + listW + 16;
        int rw = Math.max(140, Math.min(210, width - rx - 16));
        int y = 96;

        modeBtn = addRenderableWidget(Button.builder(
                Component.literal("Mode: " + modeLabel(cfg.mode)),
                btn -> {
                    ScaleManager.cycleMode();
                    refreshLabels();
                }).bounds(rx, y, rw, 20).build());
        y += 26;

        minScaleBtn = addRenderableWidget(Button.builder(
                Component.literal("Min scale: " + String.format(Locale.ROOT, "%.2f", cfg.minScale)),
                btn -> {
                    cfg.minScale = nextMinScale(cfg.minScale);
                    cfg.save(ScaleManager.gameDir());
                    ScaleManager.recreateGovernor();
                    refreshLabels();
                }).bounds(rx, y, rw, 20).build());
        y += 26;

        tierBtn = addRenderableWidget(Button.builder(
                Component.literal("Pack quality: " + tierLabel(cfg.shaderpackTier)),
                btn -> {
                    cfg.shaderpackTier = nextTierSetting(cfg.shaderpackTier);
                    cfg.save(ScaleManager.gameDir());
                    String active = ShaderpackManager.activeName();
                    if (active != null && minecraft != null) {
                        ShaderpackManager.enableNamed(minecraft, active); // rebuild at new tier
                    }
                    refreshLabels();
                }).bounds(rx, y, rw, 20).build());
        y += 26;

        autoRetierBtn = addRenderableWidget(Button.builder(
                Component.literal("Pack auto-tiers: " + (cfg.autoRetier ? "on" : "off")),
                btn -> {
                    cfg.autoRetier = !cfg.autoRetier;
                    cfg.save(ScaleManager.gameDir());
                    refreshLabels();
                }).bounds(rx, y, rw, 20).build());
        y += 26;

        hudBtn = addRenderableWidget(Button.builder(
                Component.literal("HUD: " + (cfg.showHud ? "on" : "off")),
                btn -> {
                    cfg.showHud = !cfg.showHud;
                    cfg.save(ScaleManager.gameDir());
                    refreshLabels();
                }).bounds(rx, y, rw, 20).build());
        y += 30;

        // Sliders (Iris-style) ------------------------------------------------
        double fpsValue = (cfg.targetFps - 30.0) / (240.0 - 30.0);
        addRenderableWidget(new FpsSlider(rx, y, rw, 20, clamp01(fpsValue)));
        y += 26;
        double fixedValue = (cfg.fixedScale - 0.5) / 0.5;
        addRenderableWidget(new FixedScaleSlider(rx, y, rw, 20, clamp01(fixedValue)));

        // Bottom row ---------------------------------------------------------
        int by = height - 24;
        addRenderableWidget(Button.builder(
                Component.literal("Shaderpacks folder"),
                btn -> openShaderpacksFolder())
                .bounds(16, by, 130, 20).build());
        addRenderableWidget(Button.builder(
                Component.literal("Refresh"),
                btn -> packs = ShaderpackManager.listShaderpacks())
                .bounds(150, by, 90, 20).build());
        addRenderableWidget(Button.builder(
                Component.literal("Done"),
                btn -> onClose())
                .bounds(width - 110, by, 94, 20).build());
    }

    // --------------------------------------------------------------- rendering

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        Font f = this.font;
        ModConfig cfg = ScaleManager.config();

        // Title
        String title = "Nova Shaders";
        graphics.text(f, title, (width - f.width(title)) / 2, 10, 0xFFFFFFFF);

        // --- Pack list panel ---
        graphics.fill(listX - 4, listY - 4, listX + listW + 4, listBottom + 4, 0xB0000000);
        graphics.text(f, "Shaderpack (standalone, no Iris)", listX, listY - 12, 0xFFAAAAAA);

        int total = packs.size() + 1; // + "(no pack)"
        int visible = Math.max(1, (listBottom - listY) / ROW_H);
        scrollOffset = clamp(scrollOffset, 0, Math.max(0, total - visible));

        for (int row = 0; row < visible; row++) {
            int idx = scrollOffset + row;
            if (idx >= total) break;
            int ry = listY + row * ROW_H;
            String label;
            boolean selected;
            if (idx == 0) {
                label = "(no pack)";
                selected = !ShaderpackManager.isActive();
            } else {
                label = packs.get(idx - 1).getFileName().toString();
                selected = label.equals(ShaderpackManager.activeName());
            }
            boolean hover = mouseX >= listX && mouseX < listX + listW && mouseY >= ry && mouseY < ry + ROW_H;
            if (selected) {
                graphics.fill(listX, ry, listX + listW, ry + ROW_H, 0xFF31527A);
            } else if (hover) {
                graphics.fill(listX, ry, listX + listW, ry + ROW_H, 0xFF2A2A3A);
            }
            String shown = truncate(f, (selected ? "> " : "  ") + label, listW - 6);
            graphics.text(f, shown, listX + 3, ry + 3, 0xFFFFFFFF);
        }

        // Scrollbar hint
        if (total > visible) {
            double frac = (double) scrollOffset / Math.max(1, total - visible);
            int thumbY = listY + (int) ((listBottom - listY - 12) * frac);
            graphics.fill(listX + listW - 3, thumbY, listX + listW - 1, thumbY + 12, 0xFF888888);
        }

        // --- Status panel (right) ---
        int rx = listX + listW + 16;
        int sy = 36;
        String active = ShaderpackManager.isActive()
                ? ShaderpackManager.activeName()
                : (ShaderpackManager.isPending() ? "building…" : "none (upscale only)");
        double scale = ScaleManager.scale();
        String[] lines = {
                "Active: " + active,
                String.format(Locale.ROOT, "Scale: %.2f (%.0f%% pixels)", scale, scale * scale * 100),
                "Governor tier: " + ScaleManager.tierName(),
                String.format(Locale.ROOT, "Frame: %.1f ms · target %.1f ms (%.0f FPS)",
                        ScaleManager.emaMs(),
                        cfg != null && cfg.targetFps > 0 ? 1000.0 / cfg.targetFps : 16.7,
                        cfg != null ? cfg.targetFps : 60),
                "Core: " + (ScaleManager.nativeActive()
                        ? "Rust " + com.novashaders.nativebridge.RustNative.version()
                        : "Java-fallback"),
                "F6 — mode · F7 — next pack · F8 — this screen"
        };
        for (String line : lines) {
            graphics.text(f, line, rx, sy, 0xFFCCCCCC);
            sy += 12;
        }
    }

    // ------------------------------------------------------------------- input

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) return true;
        if (event.button() != 0) return false;
        double mx = event.x();
        double my = event.y();
        if (mx < listX || mx >= listX + listW || my < listY || my >= listBottom) return false;

        int idx = scrollOffset + (int) ((my - listY) / ROW_H);
        ModConfig cfg = ScaleManager.config();
        if (idx == 0) {
            ShaderpackManager.disable(minecraft);
            if (cfg != null) {
                cfg.shaderpack = "";
                cfg.save(ScaleManager.gameDir());
            }
        } else if (idx - 1 < packs.size()) {
            String name = packs.get(idx - 1).getFileName().toString();
            ShaderpackManager.enableNamed(minecraft, name);
            if (cfg != null) {
                cfg.shaderpack = name;
                cfg.save(ScaleManager.gameDir());
            }
        }
        return true;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        if (mouseX >= listX && mouseX < listX + listW && mouseY >= listY && mouseY < listBottom) {
            int total = packs.size() + 1;
            int visible = Math.max(1, (listBottom - listY) / ROW_H);
            scrollOffset = clamp(scrollOffset - (int) Math.signum(vertical), 0, Math.max(0, total - visible));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical);
    }

    @Override
    public void onClose() {
        if (minecraft != null) {
            minecraft.setScreen(parent);
        }
    }

    // ----------------------------------------------------------------- helpers

    /** Update toggle-button labels in place (safe inside click handlers). */
    private void refreshLabels() {
        ModConfig cfg = ScaleManager.config();
        if (cfg == null) return;
        if (modeBtn != null) {
            modeBtn.setMessage(Component.literal("Mode: " + modeLabel(cfg.mode)));
        }
        if (minScaleBtn != null) {
            minScaleBtn.setMessage(Component.literal(
                    "Min scale: " + String.format(Locale.ROOT, "%.2f", cfg.minScale)));
        }
        if (tierBtn != null) {
            tierBtn.setMessage(Component.literal("Pack quality: " + tierLabel(cfg.shaderpackTier)));
        }
        if (autoRetierBtn != null) {
            autoRetierBtn.setMessage(Component.literal(
                    "Pack auto-tiers: " + (cfg.autoRetier ? "on" : "off")));
        }
        if (hudBtn != null) {
            hudBtn.setMessage(Component.literal("HUD: " + (cfg.showHud ? "on" : "off")));
        }
    }

    private void openShaderpacksFolder() {
        try {
            Path dir = ScaleManager.gameDir().resolve("shaderpacks");
            Files.createDirectories(dir);
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(dir.toFile());
            }
        } catch (Throwable ignored) {
            // no-op: folder still exists for manual navigation
        }
    }

    private static String modeLabel(ModConfig.Mode mode) {
        return switch (mode) {
            case AUTO -> "auto";
            case FIXED -> "fixed";
            case OFF -> "off";
        };
    }

    private static String tierLabel(int tierSetting) {
        return switch (tierSetting) {
            case 0 -> "Ultra";
            case 1 -> "Balanced";
            case 2 -> "Lite";
            case 3 -> "Potato";
            default -> "Auto";
        };
    }

    private static int nextTierSetting(int cur) {
        return switch (cur) {
            case -1 -> 0;
            case 0 -> 1;
            case 1 -> 2;
            case 2 -> 3;
            default -> -1;
        };
    }

    private static double nextMinScale(double cur) {
        double[] steps = {0.35, 0.50, 0.60, 0.70, 0.85};
        for (double s : steps) {
            if (cur < s - 1e-9) return s;
        }
        return steps[0];
    }

    private static String truncate(Font font, String text, int maxWidth) {
        if (font.width(text) <= maxWidth) return text;
        String suffix = "..";
        String t = text;
        while (!t.isEmpty() && font.width(t + suffix) > maxWidth) {
            t = t.substring(0, t.length() - 1);
        }
        return t + suffix;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    // ----------------------------------------------------------------- sliders

    private static final class FpsSlider extends AbstractSliderButton {
        FpsSlider(int x, int y, int w, int h, double value) {
            super(x, y, w, h, Component.literal(""), value);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            double fps = 30.0 + this.value * (240.0 - 30.0);
            setMessage(Component.literal("Target: " + Math.round(fps) + " FPS"));
        }

        @Override
        protected void applyValue() {
            ModConfig cfg = ScaleManager.config();
            if (cfg == null) return;
            cfg.targetFps = Math.round(30.0 + this.value * (240.0 - 30.0));
            cfg.save(ScaleManager.gameDir());
            ScaleManager.recreateGovernor();
            updateMessage();
        }
    }

    private static final class FixedScaleSlider extends AbstractSliderButton {
        FixedScaleSlider(int x, int y, int w, int h, double value) {
            super(x, y, w, h, Component.literal(""), value);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            double scale = 0.5 + this.value * 0.5;
            setMessage(Component.literal(String.format(Locale.ROOT, "Fixed scale: %.2f", scale)));
        }

        @Override
        protected void applyValue() {
            ModConfig cfg = ScaleManager.config();
            if (cfg == null) return;
            cfg.fixedScale = 0.5 + this.value * 0.5;
            cfg.save(ScaleManager.gameDir());
            updateMessage();
        }
    }
}
