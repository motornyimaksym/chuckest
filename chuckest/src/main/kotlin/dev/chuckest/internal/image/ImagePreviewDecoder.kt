package dev.chuckest.internal.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Bounded static image preview decoder (F044/F045).
 *
 * - Reads dimensions first via [BitmapFactory.Options.inJustDecodeBounds];
 * - downscales with `inSampleSize` so the decoded bitmap never exceeds
 * [MAX_LONG_EDGE] px on its long edge (documented memory bound:
 * ≤ 2048×2048 ARGB_8888 ≈ 16 MB worst case);
 * - returns `null` for corrupt/truncated/unsupported bytes (caller shows an
 * explicit fallback state, never a fake success);
 * - estimates a single alpha-aware luminance value with
 * [LuminanceEstimator] (Palette substitute — the algorithm and its bounded
 * sampling are documented in the KDoc of that object).
 *
 * Only framework-supported formats are decoded (PNG/JPEG/WebP via
 * [BitmapFactory]); no Glide/Coil/Palette or custom codecs.
 */
internal object ImagePreviewDecoder {

    /** Preview long-edge bound in pixels (F044 memory budget). */
    const val MAX_LONG_EDGE: Int = 2048
    const val MAX_BITMAP_BYTES: Long = MAX_LONG_EDGE.toLong() * MAX_LONG_EDGE * 4

    /** Result of a bounded decode. */
    data class Preview(
        val bitmap: Bitmap,
        val luminance: Double,
    )

    /**
     * Decodes [bytes] into a bounded [Preview].
     *
     * @return null when the bytes are not decodable or empty.
     */
    fun decode(bytes: ByteArray): Preview? {
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while ((longEdge.toLong() + sample - 1L) / sample > MAX_LONG_EDGE) sample *= 2

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
            ?: return null
        if (bitmap.width > MAX_LONG_EDGE || bitmap.height > MAX_LONG_EDGE ||
            bitmap.allocationByteCount.toLong() > MAX_BITMAP_BYTES) {
            bitmap.recycle()
            return null
        }
        return Preview(bitmap, LuminanceEstimator.estimate(bitmap))
    }
}

/**
 * Bounded alpha-aware luminance estimation, replacing the pinned upstream
 * `Palette`-based path (F045).
 *
 * Upstream replaces transparent pixels with magenta, asks Palette for the
 * dominant swatch, then computes `ColorUtils.calculateLuminance` of it. Here,
 * to avoid Palette (dependency contract) while staying deterministic and
 * bounded:
 *
 * 1. the bitmap is downscaled to at most 64×64 (≤ 4096 pixels);
 * 2. every pixel is composite over a mid-gray (128) backdrop using its alpha
 * channel (so transparency contributes honestly);
 * 3. the average sRGB relative luminance (Rec. 709 coefficients on
 * gamma-decoded channels, same math as `ColorUtils.calculateLuminance`)
 * is returned in [0, 1].
 *
 * This is an intentionally different algorithm (documented deviation): the
 * threshold contract (dark/light checkerboard split at 0.25, upstream
 * `LUMINANCE_THRESHOLD`) is preserved.
 */
internal object LuminanceEstimator {

    const val SAMPLE_MAX_EDGE: Int = 64
    const val ALPHA_SUBSTITUTE_GRAY: Int = 128

    /** Estimates average luminance of [bitmap]; alpha is composited over gray. */
    fun estimate(bitmap: Bitmap): Double {
        val scaled = if (maxOf(bitmap.width, bitmap.height) > SAMPLE_MAX_EDGE) {
            val scale = SAMPLE_MAX_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height)
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        val pixels = IntArray(scaled.width * scaled.height)
        scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
        if (scaled !== bitmap) scaled.recycle()
        return estimate(pixels)
    }

    /**
     * Pure estimator over packed ARGB pixels (unit-testable on the JVM).
     */
    fun estimate(pixels: IntArray): Double {
        if (pixels.isEmpty()) return 0.0
        var sum = 0.0
        for (argb in pixels) {
            val a = (argb ushr 24) and 0xFF
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val invA = 255 - a
            val sr = (r * a + ALPHA_SUBSTITUTE_GRAY * invA) / 255
            val sg = (g * a + ALPHA_SUBSTITUTE_GRAY * invA) / 255
            val sb = (b * a + ALPHA_SUBSTITUTE_GRAY * invA) / 255
            sum += relativeLuminance(sr, sg, sb)
        }
        return sum / pixels.size
    }

    /** sRGB → linear → Rec. 709 luma (same math as ColorUtils.calculateLuminance). */
    private fun relativeLuminance(r: Int, g: Int, b: Int): Double {
        val rLin = srgbToLinear(r / 255.0)
        val gLin = srgbToLinear(g / 255.0)
        val bLin = srgbToLinear(b / 255.0)
        return 0.2126 * rLin + 0.7152 * gLin + 0.0722 * bLin
    }

    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
}
