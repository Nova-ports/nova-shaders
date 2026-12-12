package com.novashaders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hand-rolled config at {@code <gameDir>/config/novashaders.json}.
 * Deliberately dependency-free: no JSON library assumptions beyond what
 * Minecraft itself ships, and the file stays human-editable.
 */
public final class ModConfig {

    public enum Mode {
        AUTO, FIXED, OFF;

        public static Mode fromString(String s, Mode fallback) {
            if (s == null) return fallback;
            return switch (s.trim().toLowerCase()) {
                case "auto" -> AUTO;
                case "fixed" -> FIXED;
                case "off" -> OFF;
                default -> fallback;
            };
        }

        public Mode next() {
            return switch (this) {
                case AUTO -> FIXED;
                case FIXED -> OFF;
                case OFF -> AUTO;
            };
        }
    }

    public Mode mode = Mode.AUTO;
    public double targetFps = 60.0;
    public double minScale = 0.50;
    public double fixedScale = 0.85;
    public boolean showHud = true;
    /** Standalone Iris-pack file/folder name from shaderpacks/ ("" = none). */
    public String shaderpack = "";
    /** -1 = auto (current governor tier at enable time), else 0..3. */
    public int shaderpackTier = -1;
    /** Rebuild the active pack with a cheaper tier when the governor stays low. */
    public boolean autoRetier = true;

    private static final Pattern MODE_P = Pattern.compile("\"mode\"\\s*:\\s*\"(\\w+)\"");
    private static final Pattern FPS_P = Pattern.compile("\"targetFps\"\\s*:\\s*([0-9.]+)");
    private static final Pattern MIN_P = Pattern.compile("\"minScale\"\\s*:\\s*([0-9.]+)");
    private static final Pattern FIXED_P = Pattern.compile("\"fixedScale\"\\s*:\\s*([0-9.]+)");
    private static final Pattern HUD_P = Pattern.compile("\"showHud\"\\s*:\\s*(true|false)");
    private static final Pattern PACK_P = Pattern.compile("\"shaderpack\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern PACK_TIER_P = Pattern.compile("\"shaderpackTier\"\\s*:\\s*(-?\\d+)");
    private static final Pattern RETIER_P = Pattern.compile("\"autoRetier\"\\s*:\\s*(true|false)");

    public static ModConfig load(Path gameDir) {
        ModConfig cfg = new ModConfig();
        Path file = gameDir.resolve("config").resolve("novashaders.json");
        try {
            if (Files.exists(file)) {
                String text = Files.readString(file);
                cfg.mode = Mode.fromString(group(text, MODE_P), cfg.mode);
                cfg.targetFps = parseDouble(group(text, FPS_P), cfg.targetFps);
                cfg.minScale = clamp(parseDouble(group(text, MIN_P), cfg.minScale), 0.25, 1.0);
                cfg.fixedScale = clamp(parseDouble(group(text, FIXED_P), cfg.fixedScale), 0.25, 1.0);
                String hud = group(text, HUD_P);
                if (hud != null) cfg.showHud = Boolean.parseBoolean(hud);
                String pack = group(text, PACK_P);
                if (pack != null) cfg.shaderpack = pack;
                String packTier = group(text, PACK_TIER_P);
                if (packTier != null) {
                    try {
                        cfg.shaderpackTier = Integer.parseInt(packTier);
                    } catch (NumberFormatException ignored) {
                    }
                }
                String retier = group(text, RETIER_P);
                if (retier != null) cfg.autoRetier = Boolean.parseBoolean(retier);
            } else {
                cfg.save(gameDir);
            }
        } catch (IOException e) {
            NovaShadersMod.LOGGER.warn("Could not read novashaders.json, using defaults: {}", e.getMessage());
        }
        return cfg;
    }

    public void save(Path gameDir) {
        Path file = gameDir.resolve("config").resolve("novashaders.json");
        String json = """
                {
                  "mode": "%s",
                  "targetFps": %s,
                  "minScale": %s,
                  "fixedScale": %s,
                  "showHud": %s,
                  "shaderpack": "%s",
                  "shaderpackTier": %d,
                  "autoRetier": %s
                }
                """.formatted(mode.name().toLowerCase(),
                trimNum(targetFps), trimNum(minScale), trimNum(fixedScale), showHud,
                shaderpack == null ? "" : shaderpack.replace("\\", "\\\\").replace("\"", "\\\""),
                shaderpackTier, autoRetier);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, json);
        } catch (IOException e) {
            NovaShadersMod.LOGGER.warn("Could not write novashaders.json: {}", e.getMessage());
        }
    }

    private static String group(String text, Pattern p) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static double parseDouble(String s, double fallback) {
        if (s == null) return fallback;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String trimNum(double v) {
        return v == Math.floor(v) ? Long.toString(Math.round(v)) : Double.toString(v);
    }
}
