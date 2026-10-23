package dev.chuckest.internal.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the Palette-replacement luminance estimator (F045).
 * The estimator is pure over packed ARGB pixels; the bitmap path is covered
 * by the device tests (ImagePreviewTest).
 */
class LuminanceEstimatorTest {

    private fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        (a shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun whiteIsNearOne() {
        val y = LuminanceEstimator.estimate(intArrayOf(argb(255, 255, 255, 255)))
        assertEquals(1.0, y, 0.02)
    }

    @Test
    fun blackIsNearZero() {
        val y = LuminanceEstimator.estimate(intArrayOf(argb(255, 0, 0, 0)))
        assertEquals(0.0, y, 0.02)
    }

    @Test
    fun midGrayMatchesRec709LinearLuma() {
        // Rec. 709 linear of 128/255: ((0.502 + 0.055) / 1.055)^2.4 ≈ 0.216
        val y = LuminanceEstimator.estimate(intArrayOf(argb(255, 128, 128, 128)))
        assertEquals(0.216, y, 0.01)
    }

    @Test
    fun pureRedIsOnlyTheRedChannel() {
        val y = LuminanceEstimator.estimate(intArrayOf(argb(255, 255, 0, 0)))
        assertEquals(0.2126, y, 0.01)
    }

    @Test
    fun fullyTransparentCompositesOverMidGray() {
        val transparent = LuminanceEstimator.estimate(intArrayOf(argb(0, 0, 0, 0)))
        val gray = LuminanceEstimator.estimate(intArrayOf(argb(255, 128, 128, 128)))
        assertEquals(gray, transparent, 1e-9)
    }

    @Test
    fun halfTransparentBlackIsBetweenBlackAndGray() {
        val half = LuminanceEstimator.estimate(intArrayOf(argb(128, 0, 0, 0)))
        val black = LuminanceEstimator.estimate(intArrayOf(argb(255, 0, 0, 0)))
        val gray = LuminanceEstimator.estimate(intArrayOf(argb(255, 128, 128, 128)))
        assertTrue("half-transparent black darker than gray", half < gray)
        assertTrue("half-transparent black brighter than black", half > black)
    }

    @Test
    fun averageOverManyPixelsIsMeanOfIndividualLuminances() {
        val pixels = IntArray(100) { if (it % 2 == 0) argb(255, 255, 255, 255) else argb(255, 0, 0, 0) }
        val avg = LuminanceEstimator.estimate(pixels)
        val white = LuminanceEstimator.estimate(intArrayOf(argb(255, 255, 255, 255)))
        val black = LuminanceEstimator.estimate(intArrayOf(argb(255, 0, 0, 0)))
        assertEquals((white + black) / 2.0, avg, 1e-9)
    }

    @Test
    fun emptyPixelArrayIsZero() {
        assertEquals(0.0, LuminanceEstimator.estimate(IntArray(0)), 0.0)
    }
}
