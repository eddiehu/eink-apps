package com.epod.utilities;

/**
 * Pure-Java Weber-Fechner logarithmic mapping between linear UI slider progress
 * (0..maxProgress) and Android screen brightness (1..255).
 *
 * <p>Zero Android imports so this class is directly JVM unit-testable.
 */
public final class BrightnessScale {
    public static final int MIN_BRIGHTNESS = 1;
    public static final int MAX_BRIGHTNESS = 255;
    private static final double LOG_MAX = Math.log(MAX_BRIGHTNESS);

    private BrightnessScale() {}

    /**
     * Maps slider progress in {@code [0, maxProgress]} to brightness in {@code [1, 255]}
     * via {@code round(255^(progress / maxProgress))}.
     */
    public static int progressToBrightness(int progress, int maxProgress) {
        if (maxProgress <= 0) {
            return MIN_BRIGHTNESS;
        }
        int clamped = Math.max(0, Math.min(maxProgress, progress));
        double t = clamped / (double) maxProgress;
        int brightness = (int) Math.round(Math.pow(MAX_BRIGHTNESS, t));
        return clampBrightness(brightness);
    }

    /**
     * Inverse mapping from brightness in {@code [1, 255]} to slider progress in
     * {@code [0, maxProgress]} via {@code round(ln(brightness) / ln(255) * maxProgress)}.
     */
    public static int brightnessToProgress(int brightness, int maxProgress) {
        if (maxProgress <= 0) {
            return 0;
        }
        int clamped = clampBrightness(brightness);
        int progress = (int) Math.round((Math.log(clamped) / LOG_MAX) * maxProgress);
        return Math.max(0, Math.min(maxProgress, progress));
    }

    public static int clampBrightness(int brightness) {
        return Math.max(MIN_BRIGHTNESS, Math.min(MAX_BRIGHTNESS, brightness));
    }
}
