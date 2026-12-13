package com.epod.utilities;

/**
 * Pure Java 11 zero-dependency unit test suite for BrightnessScale.
 */
public final class BrightnessScaleTest {
    private static int passed = 0;

    public static void main(String[] args) {
        testEndpoints();
        testMonotonicityAndPerceptualCurve();
        testDefaultsRoundTrip();
        testOutOfRangeClamping();
        System.out.println("ALL " + passed + " BRIGHTNESS SCALE TESTS PASSED");
    }

    private static void testEndpoints() {
        assertEquals(1, BrightnessScale.progressToBrightness(0, 100), "progress 0 -> brightness 1");
        assertEquals(255, BrightnessScale.progressToBrightness(100, 100), "progress max -> brightness 255");
        assertEquals(0, BrightnessScale.brightnessToProgress(1, 100), "brightness 1 -> progress 0");
        assertEquals(100, BrightnessScale.brightnessToProgress(255, 100), "brightness 255 -> progress max");
    }

    private static void testMonotonicityAndPerceptualCurve() {
        int prev = 0;
        for (int p = 0; p <= 100; p++) {
            int b = BrightnessScale.progressToBrightness(p, 100);
            assertTrue(b >= 1 && b <= 255, "brightness in [1, 255] at progress " + p);
            assertTrue(b >= prev, "monotonic non-decreasing at progress " + p);
            prev = b;
        }
        int midpoint = BrightnessScale.progressToBrightness(50, 100);
        assertTrue(midpoint < 25, "midpoint perceptual brightness < 25, got " + midpoint);
    }

    private static void testDefaultsRoundTrip() {
        int[] defaults = {1, 4, 8, 14, 255};
        for (int b : defaults) {
            int progress = BrightnessScale.brightnessToProgress(b, 100);
            int roundTrip = BrightnessScale.progressToBrightness(progress, 100);
            assertEquals(b, roundTrip, "round-trip for brightness " + b + " via progress " + progress);
        }
    }

    private static void testOutOfRangeClamping() {
        assertEquals(1, BrightnessScale.progressToBrightness(-10, 100), "negative progress clamps to 1");
        assertEquals(255, BrightnessScale.progressToBrightness(250, 100), "oversized progress clamps to 255");
        assertEquals(0, BrightnessScale.brightnessToProgress(-5, 100), "brightness < 1 clamps to 0");
        assertEquals(0, BrightnessScale.brightnessToProgress(0, 100), "brightness 0 clamps to 0");
        assertEquals(100, BrightnessScale.brightnessToProgress(999, 100), "brightness > 255 clamps to max");
        assertEquals(1, BrightnessScale.progressToBrightness(50, 0), "non-positive maxProgress returns 1");
        assertEquals(0, BrightnessScale.brightnessToProgress(14, 0), "non-positive maxProgress returns 0");
    }

    private static void assertEquals(int expected, int actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + ": expected " + expected + ", got " + actual);
        }
        passed++;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
        passed++;
    }
}
