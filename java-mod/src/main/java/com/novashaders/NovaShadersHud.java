package com.novashaders;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import com.novashaders.pack.ShaderpackManager;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.Locale;

/**
 * Small overlay: mode, current render scale (and the pixel saving it
 * implies), quality tier and smoothed frame time. Drawn only while a
 * world is loaded and {@code showHud} is on.
 */
public final class NovaShadersHud implements HudElement {

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        ModConfig cfg = ScaleManager.config();
        if (cfg == null || !cfg.showHud) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.font == null || mc.player == null) return;

        double scale = ScaleManager.scale();
        double pctPixels = scale * scale * 100.0;
        String line = String.format(Locale.ROOT,
                "Nova Shaders [%s%s]  scale %.2f (%.0f%% px)  tier %s  frame %.1f ms",
                cfg.mode.name().toLowerCase(),
                ScaleManager.nativeActive() ? "" : " java-fallback",
                scale, pctPixels, ScaleManager.tierName(), ScaleManager.emaMs());
        if (ShaderpackManager.isActive()) {
            line += "  ·  pack: " + ShaderpackManager.activeName();
        }
        if (cfg.mode == ModConfig.Mode.OFF && scale >= 0.999) {
            line += "  ·  press F6 to enable";
        }

        Font font = mc.font;
        int pad = 4;
        int w = font.width(line) + pad * 2;
        int h = 14;
        graphics.fill(4, 4, 4 + w, 4 + h, 0x66000000);
        graphics.text(font, line, 4 + pad, 4 + 3, 0xFFFFFFFF);
    }
}
