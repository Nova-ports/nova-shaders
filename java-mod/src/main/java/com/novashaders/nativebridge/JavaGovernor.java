package com.novashaders.nativebridge;

/**
 * Pure-Java mirror of the Rust governor ({@code rust-core/src/governor.rs}).
 * Used only when the native library cannot be loaded (e.g. a Java-only
 * build without the .dll embedded). The algorithm is identical: EMA of
 * frame times, dead-band around the target, 20-frame cooldown between
 * steps, scale clamped to [minScale, 1.0].
 */
public final class JavaGovernor implements RustNative.GovernorBridge {

    private static final int COOLDOWN_FRAMES = 20;
    private static final double EMA_ALPHA = 0.05;

    private final double targetMs;
    private final double minScale;
    private double emaMs;
    private double scale = 1.0;
    private int cooldown = 0;

    public JavaGovernor(double targetFps, double minScale) {
        double fps = (targetFps > 1.0 && Double.isFinite(targetFps)) ? targetFps : 60.0;
        this.targetMs = 1000.0 / fps;
        this.emaMs = targetMs;
        this.minScale = Math.max(0.25, Math.min(1.0, minScale));
    }

    @Override
    public synchronized double update(double frameMs) {
        if (!Double.isFinite(frameMs) || frameMs <= 0.0) return scale;
        double clamped = Math.min(frameMs, targetMs * 2.5);
        emaMs += (clamped - emaMs) * EMA_ALPHA;
        if (cooldown > 0) {
            cooldown--;
            return scale;
        }
        if (emaMs > targetMs * 1.15 && scale > minScale) {
            scale = Math.max(minScale, scale * 0.92);
            cooldown = COOLDOWN_FRAMES;
        } else if (emaMs < targetMs * 0.90 && scale < 1.0) {
            scale = Math.min(1.0, scale * 1.04);
            cooldown = COOLDOWN_FRAMES;
        }
        return scale;
    }

    @Override
    public double scale() {
        return scale;
    }

    @Override
    public int tier() {
        if (scale >= 0.995) return 0;
        if (scale >= 0.85) return 1;
        if (scale >= 0.70) return 2;
        return 3;
    }

    @Override
    public double emaMs() {
        return emaMs;
    }
}
