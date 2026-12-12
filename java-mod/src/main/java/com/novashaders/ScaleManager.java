package com.novashaders;

import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.novashaders.mixin.GameRendererInvoker;
import com.novashaders.nativebridge.RustNative;
import com.novashaders.pack.ShaderpackManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.resources.Identifier;

import java.nio.file.Path;

/**
 * Owns the dynamic-resolution state machine.
 *
 * <p>Frame pacing is measured in {@code GameRenderer.render} TAIL (see the
 * mixin) on the render thread, so resizing the main render target here is
 * always safe. The upscale+sharpen post pass engages automatically whenever
 * the applied scale drops below 100% and disengages at native resolution.</p>
 */
public final class ScaleManager {

    public static final Identifier UPSCALE_POST_EFFECT =
            Identifier.fromNamespaceAndPath(NovaShadersMod.MOD_ID, "upscale");
    /** Single-pass variant (no sharpen taps) used near native scale. */
    public static final Identifier UPSCALE_LIGHT_POST_EFFECT =
            Identifier.fromNamespaceAndPath(NovaShadersMod.MOD_ID, "upscale_light");

    private static ModConfig config;
    private static RustNative.GovernorBridge governor;
    private static Path gameDir;

    private static double desiredScale = 1.0;
    private static double appliedScale = 1.0;
    private static long lastFrameNanos = 0L;
    private static boolean postEffectErrorLogged = false;

    private ScaleManager() {
    }

    public static void init(ModConfig cfg, Path dir) {
        config = cfg;
        gameDir = dir;
        governor = RustNative.newGovernor(cfg);
    }

    public static ModConfig config() {
        return config;
    }

    public static Path gameDir() {
        return gameDir;
    }

    public static double scale() {
        return appliedScale;
    }

    public static double emaMs() {
        return governor != null ? governor.emaMs() : 0.0;
    }

    public static int tier() {
        return governor != null ? governor.tier() : 0;
    }

    public static String tierName() {
        return switch (tier()) {
            case 1 -> "Balanced";
            case 2 -> "Lite";
            case 3 -> "Potato";
            default -> "Ultra";
        };
    }

    public static boolean nativeActive() {
        return RustNative.isAvailable();
    }

    /** Recreate the governor after targetFps/minScale edits (GUI sliders). */
    public static void recreateGovernor() {
        if (config != null) {
            governor = RustNative.newGovernor(config);
        }
    }

    /** Called at the tail of every rendered frame (render thread). */
    public static void onFrameEnd() {
        long now = System.nanoTime();
        if (lastFrameNanos == 0L) {
            lastFrameNanos = now;
            return;
        }
        double frameMs = (now - lastFrameNanos) / 1_000_000.0;
        lastFrameNanos = now;
        if (config == null || governor == null) return;

        desiredScale = switch (config.mode) {
            case AUTO -> governor.update(frameMs);
            case FIXED -> config.fixedScale;
            case OFF -> 1.0;
        };
        // Snap near-native scales to exactly 1.0: no target resize churn
        // and no post pass for a <3% resolution difference nobody can see.
        if (desiredScale > 0.97) {
            desiredScale = 1.0;
        }

        if (Math.abs(desiredScale - appliedScale) >= 0.015) {
            appliedScale = desiredScale;
            applyScale();
        }
        ShaderpackManager.maybeAutoRetier();
    }

    /** Called after the vanilla window resize reapplies full size. */
    public static void onWindowResized() {
        appliedScale = -1.0; // force reapply below
        appliedScale = desiredScale;
        applyScale();
    }

    public static ModConfig.Mode cycleMode() {
        if (config == null) return ModConfig.Mode.AUTO;
        config.mode = config.mode.next();
        if (gameDir != null) config.save(gameDir);
        // Recompute immediately so the switch is visible in the same frame.
        desiredScale = switch (config.mode) {
            case AUTO -> governor != null ? governor.scale() : 1.0;
            case FIXED -> config.fixedScale;
            case OFF -> 1.0;
        };
        appliedScale = desiredScale;
        applyScale();
        return config.mode;
    }

    /** Re-evaluate the active post effect (pack enable/disable hooks). */
    public static void refreshPostEffect() {
        if (config == null) return;
        applyScale();
    }

    private static void applyScale() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) return;
            Window window = mc.getWindow();
            if (window == null) return;

            int targetW = Math.max(2, (int) Math.round(window.getWidth() * appliedScale));
            int targetH = Math.max(2, (int) Math.round(window.getHeight() * appliedScale));
            RenderTarget main = mc.getMainRenderTarget();
            if (main != null && (main.width != targetW || main.height != targetH)) {
                main.resize(targetW, targetH);
            }

            GameRenderer gr = mc.gameRenderer;
            if (gr == null) return;
            // A standalone shaderpack pass owns the post slot while active;
            // otherwise our upscale pass engages below native scale. Never
            // stomp a foreign (vanilla/other-mod) effect: only replace null
            // or one of ours.
            Identifier desired = ShaderpackManager.isActive()
                    ? ShaderpackManager.PACK_POST_EFFECT
                    : (appliedScale >= 0.999 ? null
                        : appliedScale >= 0.88 ? UPSCALE_LIGHT_POST_EFFECT
                        : UPSCALE_POST_EFFECT);
            Identifier current = gr.currentPostEffect();
            boolean ours = current == null
                    || UPSCALE_POST_EFFECT.equals(current)
                    || UPSCALE_LIGHT_POST_EFFECT.equals(current)
                    || ShaderpackManager.PACK_POST_EFFECT.equals(current);
            if (desired != null && !desired.equals(current) && ours) {
                ((GameRendererInvoker) gr).novashaders$setPostEffect(desired);
            } else if (desired == null && current != null && ours) {
                gr.clearPostEffect();
            }
        } catch (Throwable t) {
            if (!postEffectErrorLogged) {
                postEffectErrorLogged = true;
                NovaShadersMod.LOGGER.warn("NovaShaders: could not apply render scale: {}", t.toString());
            }
        }
    }
}
