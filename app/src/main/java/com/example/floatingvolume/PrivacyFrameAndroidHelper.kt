package com.example.floatingvolume

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import kotlin.math.roundToInt

/**
 * Android Bitmap adapter for PrivacyFrameGuard (v7.7 Pass 1).
 * Zero AI, MediaPipe, or LiteRT imports — safe for both full and core flavors.
 *
 * Implements single-copy in-place #E4E9EF redaction and zero-full-alloc 32x32 luma check.
 */
object PrivacyFrameAndroidHelper {
    /**
     * Paints the union of pre-capture and post-capture sensitive rects (+4 dp padding)
     * in #E4E9EF onto a single mutable ARGB_8888 Bitmap (zero duplicate full-res copy).
     */
    fun redactInPlaceSingleCopy(
        source: Bitmap,
        preRects: List<PrivacyFrameGuard.SensitiveRect>,
        postRects: List<PrivacyFrameGuard.SensitiveRect>,
        density: Float,
        allowMutateSource: Boolean = false
    ): Bitmap {
        val padPx = (PrivacyFrameGuard.DEFAULT_REDACT_PAD_DP * density.coerceAtLeast(1f)).roundToInt()
        val regions = PrivacyFrameGuard.FrameRedactorMath.unionAndPadRects(
            preRects = preRects,
            postRects = postRects,
            padPx = padPx,
            maxWidth = source.width,
            maxHeight = source.height
        )
        if (regions.isEmpty()) return source

        val target = if (allowMutateSource && source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        }

        val canvas = Canvas(target)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = PrivacyFrameGuard.REDACT_COLOR_ARGB
        }
        for (r in regions) {
            canvas.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), paint)
        }
        return target
    }

    /**
     * Two-signal FLAG_SECURE check sampling a 32x32 strided grid directly from a Bitmap
     * without copying full-resolution pixel arrays.
     */
    fun isBitmapLikelyFlagSecure(
        bitmap: Bitmap,
        captureErrorCode: Int = 0,
        isSecureError: Boolean = false
    ): Boolean {
        if (isSecureError || captureErrorCode < 0) return true
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        var tempSoft: Bitmap? = null
        return try {
            val readable = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                bitmap.config == Bitmap.Config.HARDWARE
            ) {
                tempSoft = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return false
                tempSoft
            } else {
                bitmap
            }
            val grid = PrivacyFrameGuard.LUMA_SAMPLE_GRID
            val samples = IntArray(grid * grid)
            val w = readable.width
            val h = readable.height
            var idx = 0
            for (gy in 0 until grid) {
                val y = ((gy.toLong() * (h - 1).coerceAtLeast(0)) / (grid - 1).coerceAtLeast(1)).toInt()
                    .coerceIn(0, h - 1)
                for (gx in 0 until grid) {
                    val x = ((gx.toLong() * (w - 1).coerceAtLeast(0)) / (grid - 1).coerceAtLeast(1)).toInt()
                        .coerceIn(0, w - 1)
                    samples[idx++] = readable.getPixel(x, y)
                }
            }
            PrivacyFrameGuard.FlagSecureDetector.isLikelyBlankOrSecure(samples, grid, grid)
        } catch (_: Throwable) {
            false
        } finally {
            tempSoft?.let { if (!it.isRecycled) it.recycle() }
        }
    }
}
