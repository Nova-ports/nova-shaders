package com.novashaders.nativebridge;

/**
 * Pure-Java mirror of the Rust governor ({@code rust-core/src/governor.rs}).
 * Used only when the native library cannot be loaded (e.g. a Java-only
 * build without the .dll embedded). Algorithm-identical: slow+fast EMA
 * blend, severity-scaled down-steps with short cooldown, gentle up-steps
 * with long cooldown, dead-band around the target.
 */
public final class JavaGovernor implements RustNative.GovernorBridge {

    private static final int COOLDOWN_DOWN_FRAMES = 10;
    private static final int COOLDOWN_UP_FRAMES = 24;
    private static final double EMA_ALPHA = 0.05;
    private static final double EMA_FAST_ALPHA = 0.20;

    private final double targetMs;
    private final double minScale;
    private double emaMs;
    private double emaFastMs;
    private double scale = 1.0;
    private int cooldown = 0;

    public JavaGovernor(double targetFps, double minScale) {
        double fps = (targetFps > 1.0 && Double.isFinite(targetFps)) ? targetFps : 60.0;
        this.targetMs = 1000.0 / fps;
        this.emaMs = targetMs;
        this.emaFastMs = targetMs;
        this.minScale = Math.max(0.25, Math.min(1.0, minScale));
    }

    @Override
    public synchronized double update(double frameMs) {
        if (!Double.isFinite(frameMs) || frameMs <= 0.0) return scale;
        double clamped = Math.min(frameMs, targetMs * 2.2);
        emaMs += (clamped - emaMs) * EMA_ALPHA;
        emaFastMs += (clamped - emaFastMs) * EMA_FAST_ALPHA;
        if (cooldown > 0) {
            cooldown--;
            return scale;
        }
        double effective = emaMs * 0.65 + emaFastMs * 0.35;
        double ratio = effective / targetMs;
        if (ratio > 1.15 && scale > minScale) {
            double factor = ratio >= 2.0 ? 0.82 : ratio >= 1.5 ? 0.88 : 0.93;
            scale = Math.max(minScale, scale * factor);
            cooldown = COOLDOWN_DOWN_FRAMES;
        } else if (ratio < 0.90 && scale < 1.0) {
            scale = Math.min(1.0, scale * 1.03);
            cooldown = COOLDOWN_UP_FRAMES;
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
