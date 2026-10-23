package dev.chuckest.internal.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Paint.Style.FILL
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader.TileMode.REPEAT
import android.graphics.drawable.Drawable

/**
 * Repeatable checkerboard pattern drawable (F045), a platform-only
 * port of the pinned upstream `ChessboardDrawable` (same tiled BitmapShader
 * pattern, no AndroidX). Placed behind preview images so transparency is
 * visible; the square pair is chosen by the image's estimated luminance
 * (dark squares on light images, light squares on dark images).
 */
internal class CheckerboardDrawable(
    evenColor: Int,
    oddColor: Int,
    squareSize: Int,
) : Drawable() {

    private val chessboardPaint = Paint().apply {
        val side = squareSize * 2
        val patternBitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        patternBitmap.eraseColor(evenColor)

        color = oddColor
        style = FILL
        val patternCanvas = Canvas(patternBitmap)
        val squareRect = Rect(squareSize, 0, 2 * squareSize, squareSize)
        patternCanvas.drawRect(squareRect, this)
        squareRect.offsetTo(0, squareSize)
        patternCanvas.drawRect(squareRect, this)

        reset()
        shader = BitmapShader(patternBitmap, REPEAT, REPEAT)
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPaint(chessboardPaint)
    }

    override fun setAlpha(alpha: Int) {
        chessboardPaint.alpha = alpha
    }

    override fun getOpacity(): Int =
        if (chessboardPaint.colorFilter == null) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT

    override fun setColorFilter(colorFilter: ColorFilter?) {
        chessboardPaint.colorFilter = colorFilter
    }

    companion object {
        /** Upstream luminance threshold for choosing the checkerboard tint. */
        const val LUMINANCE_THRESHOLD: Double = 0.25

        fun createPattern(
            context: Context,
            evenColorRes: Int,
            oddColorRes: Int,
            sizeRes: Int,
        ): CheckerboardDrawable {
            @Suppress("DEPRECATION")
            val evenColor = context.resources.getColor(evenColorRes)
            @Suppress("DEPRECATION")
            val oddColor = context.resources.getColor(oddColorRes)
            val size = context.resources.getDimensionPixelSize(sizeRes)
            return CheckerboardDrawable(evenColor, oddColor, size)
        }
    }
}
