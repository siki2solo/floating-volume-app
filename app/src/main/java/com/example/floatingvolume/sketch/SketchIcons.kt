package com.example.floatingvolume.sketch

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Tiny pure-Canvas drawable factory for Ferrite Sketch and the main header Sketch button.
 * Zero multi-DPI PNG assets, zero XML vector inflation overhead.
 */
object SketchIcons {
    enum class Kind {
        BRUSH,
        RECOLOR,
        ERASER,
        OFFSET_BRUSH,
        EYEDROPPER,
        PAN,
        FILL,
        LASSO_FILL,
        LINE,
        ARROW,
        SHAPE,
        SELECTION,
        TEXT,
        IMAGE,
        BLUR,
        LIQUIFY,
        MOSAIC,
        UNDO,
        REDO,
        LAYERS,
        GRID,
        RESIZE,
        SAVE,
        EXPORT,
        MEMORY,
        SETTINGS,
        CLEAR,
        PALETTE,
        CLOSE,
        STYLUS,
        VIDEO,
        PIXEL_ART,
        BANNER,
        GESTURE,
        SYMMETRY,
        REFERENCE,
        ADJUST,
        FAVORITE,
        DUPLICATE,
        MERGE,
        ALPHA_LOCK,
        LOCK
    }

    fun create(kind: Kind, color: Int): Drawable = SketchVectorDrawable(kind, color)

    private class SketchVectorDrawable(
        private val kind: Kind,
        private val tintColor: Int
    ) : Drawable() {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = tintColor
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = tintColor
        }
        private val path = Path()
        private val rect = RectF()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 1f || h <= 1f) return
            val s = minOf(w, h)
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val sw = (s * 0.088f).coerceAtLeast(1.4f)
            strokePaint.strokeWidth = sw
            path.reset()

            when (kind) {
                Kind.BRUSH -> {
                    path.moveTo(cx + s * 0.30f, cy - s * 0.30f)
                    path.lineTo(cx - s * 0.04f, cy + s * 0.04f)
                    canvas.drawPath(path, strokePaint)
                    path.reset()
                    path.moveTo(cx - s * 0.02f, cy + s * 0.06f)
                    path.quadTo(cx - s * 0.24f, cy + s * 0.06f, cx - s * 0.32f, cy + s * 0.32f)
                    path.quadTo(cx - s * 0.06f, cy + s * 0.26f, cx + s * 0.04f, cy + s * 0.02f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                    // Subtle handle cap
                    path.reset()
                    path.moveTo(cx + s * 0.16f, cy - s * 0.20f)
                    path.lineTo(cx + s * 0.26f, cy - s * 0.10f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.RECOLOR -> {
                    canvas.drawCircle(cx - s * 0.08f, cy + s * 0.08f, s * 0.22f, strokePaint)
                    path.moveTo(cx + s * 0.08f, cy - s * 0.08f)
                    path.lineTo(cx + s * 0.30f, cy - s * 0.30f)
                    canvas.drawPath(path, strokePaint)
                    canvas.drawCircle(cx - s * 0.08f, cy + s * 0.08f, s * 0.08f, fillPaint)
                }
                Kind.ERASER -> {
                    path.moveTo(cx - s * 0.18f, cy + s * 0.24f)
                    path.lineTo(cx - s * 0.30f, cy + s * 0.12f)
                    path.lineTo(cx + s * 0.08f, cy - s * 0.26f)
                    path.lineTo(cx + s * 0.30f, cy - s * 0.04f)
                    path.lineTo(cx + s * 0.02f, cy + s * 0.24f)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(cx - s * 0.18f, cy + s * 0.24f, cx + s * 0.28f, cy + s * 0.24f, strokePaint)
                }
                Kind.OFFSET_BRUSH -> {
                    canvas.drawCircle(cx, cy, s * 0.22f, strokePaint)
                    canvas.drawLine(cx - s * 0.34f, cy, cx - s * 0.14f, cy, strokePaint)
                    canvas.drawLine(cx + s * 0.14f, cy, cx + s * 0.34f, cy, strokePaint)
                    canvas.drawLine(cx, cy - s * 0.34f, cx, cy - s * 0.14f, strokePaint)
                    canvas.drawLine(cx, cy + s * 0.14f, cx, cy + s * 0.34f, strokePaint)
                    canvas.drawCircle(cx, cy, s * 0.05f, fillPaint)
                }
                Kind.EYEDROPPER -> {
                    path.moveTo(cx - s * 0.26f, cy + s * 0.26f)
                    path.lineTo(cx - s * 0.16f, cy + s * 0.08f)
                    path.lineTo(cx + s * 0.10f, cy - s * 0.18f)
                    path.lineTo(cx + s * 0.22f, cy - s * 0.06f)
                    path.lineTo(cx - s * 0.04f, cy + s * 0.20f)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                    canvas.drawCircle(cx + s * 0.20f, cy - s * 0.20f, s * 0.09f, fillPaint)
                }
                Kind.PAN -> {
                    canvas.drawLine(cx - s * 0.30f, cy, cx + s * 0.30f, cy, strokePaint)
                    canvas.drawLine(cx, cy - s * 0.30f, cx, cy + s * 0.30f, strokePaint)
                    canvas.drawLine(cx - s * 0.30f, cy, cx - s * 0.18f, cy - s * 0.10f, strokePaint)
                    canvas.drawLine(cx - s * 0.30f, cy, cx - s * 0.18f, cy + s * 0.10f, strokePaint)
                    canvas.drawLine(cx + s * 0.30f, cy, cx + s * 0.18f, cy - s * 0.10f, strokePaint)
                    canvas.drawLine(cx + s * 0.30f, cy, cx + s * 0.18f, cy + s * 0.10f, strokePaint)
                    canvas.drawLine(cx, cy - s * 0.30f, cx - s * 0.10f, cy - s * 0.18f, strokePaint)
                    canvas.drawLine(cx, cy - s * 0.30f, cx + s * 0.10f, cy - s * 0.18f, strokePaint)
                    canvas.drawLine(cx, cy + s * 0.30f, cx - s * 0.10f, cy + s * 0.18f, strokePaint)
                    canvas.drawLine(cx, cy + s * 0.30f, cx + s * 0.10f, cy + s * 0.18f, strokePaint)
                }
                Kind.FILL -> {
                    path.moveTo(cx - s * 0.26f, cy + s * 0.02f)
                    path.lineTo(cx, cy - s * 0.24f)
                    path.lineTo(cx + s * 0.24f, cy)
                    path.lineTo(cx - s * 0.02f, cy + s * 0.26f)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                    canvas.drawCircle(cx + s * 0.26f, cy + s * 0.24f, s * 0.08f, fillPaint)
                }
                Kind.LASSO_FILL -> {
                    rect.set(cx - s * 0.28f, cy - s * 0.24f, cx + s * 0.22f, cy + s * 0.18f)
                    canvas.drawOval(rect, strokePaint)
                    canvas.drawCircle(cx + s * 0.16f, cy + s * 0.22f, s * 0.10f, fillPaint)
                }
                Kind.LINE -> {
                    canvas.drawLine(cx - s * 0.28f, cy + s * 0.26f, cx + s * 0.28f, cy - s * 0.26f, strokePaint)
                    canvas.drawCircle(cx - s * 0.28f, cy + s * 0.26f, s * 0.06f, fillPaint)
                    canvas.drawCircle(cx + s * 0.28f, cy - s * 0.26f, s * 0.06f, fillPaint)
                }
                Kind.ARROW -> {
                    canvas.drawLine(cx - s * 0.28f, cy + s * 0.26f, cx + s * 0.24f, cy - s * 0.24f, strokePaint)
                    path.moveTo(cx + s * 0.02f, cy - s * 0.26f)
                    path.lineTo(cx + s * 0.26f, cy - s * 0.26f)
                    path.lineTo(cx + s * 0.26f, cy - s * 0.02f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.SHAPE -> {
                    rect.set(cx - s * 0.28f, cy - s * 0.24f, cx + s * 0.08f, cy + s * 0.12f)
                    canvas.drawRect(rect, strokePaint)
                    canvas.drawCircle(cx + s * 0.14f, cy + s * 0.14f, s * 0.17f, fillPaint)
                }
                Kind.SELECTION -> {
                    val d = s * 0.26f
                    canvas.drawLine(cx - d, cy - d, cx - d * 0.35f, cy - d, strokePaint)
                    canvas.drawLine(cx + d * 0.35f, cy - d, cx + d, cy - d, strokePaint)
                    canvas.drawLine(cx - d, cy + d, cx - d * 0.35f, cy + d, strokePaint)
                    canvas.drawLine(cx + d * 0.35f, cy + d, cx + d, cy + d, strokePaint)
                    canvas.drawLine(cx - d, cy - d, cx - d, cy - d * 0.35f, strokePaint)
                    canvas.drawLine(cx - d, cy + d * 0.35f, cx - d, cy + d, strokePaint)
                    canvas.drawLine(cx + d, cy - d, cx + d, cy - d * 0.35f, strokePaint)
                    canvas.drawLine(cx + d, cy + d * 0.35f, cx + d, cy + d, strokePaint)
                }
                Kind.TEXT -> {
                    canvas.drawLine(cx - s * 0.26f, cy - s * 0.24f, cx + s * 0.26f, cy - s * 0.24f, strokePaint)
                    canvas.drawLine(cx, cy - s * 0.24f, cx, cy + s * 0.28f, strokePaint)
                    canvas.drawLine(cx - s * 0.12f, cy + s * 0.28f, cx + s * 0.12f, cy + s * 0.28f, strokePaint)
                }
                Kind.IMAGE -> {
                    rect.set(cx - s * 0.28f, cy - s * 0.22f, cx + s * 0.28f, cy + s * 0.24f)
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, strokePaint)
                    path.moveTo(cx - s * 0.20f, cy + s * 0.16f)
                    path.lineTo(cx - s * 0.04f, cy - s * 0.02f)
                    path.lineTo(cx + s * 0.08f, cy + s * 0.10f)
                    path.lineTo(cx + s * 0.18f, cy)
                    path.lineTo(cx + s * 0.24f, cy + s * 0.16f)
                    canvas.drawPath(path, strokePaint)
                    canvas.drawCircle(cx - s * 0.12f, cy - s * 0.08f, s * 0.05f, fillPaint)
                }
                Kind.BLUR -> {
                    canvas.drawCircle(cx, cy, s * 0.26f, strokePaint)
                    canvas.drawCircle(cx, cy, s * 0.13f, strokePaint)
                    canvas.drawCircle(cx, cy, s * 0.04f, fillPaint)
                }
                Kind.LIQUIFY -> {
                    path.moveTo(cx - s * 0.28f, cy - s * 0.06f)
                    path.quadTo(cx - s * 0.10f, cy - s * 0.28f, cx, cy)
                    path.quadTo(cx + s * 0.10f, cy + s * 0.28f, cx + s * 0.28f, cy + s * 0.04f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.MOSAIC -> {
                    val q = s * 0.18f
                    rect.set(cx - q * 1.4f, cy - q * 1.4f, cx - q * 0.2f, cy - q * 0.2f)
                    canvas.drawRect(rect, fillPaint)
                    rect.set(cx + q * 0.2f, cy - q * 1.4f, cx + q * 1.4f, cy - q * 0.2f)
                    canvas.drawRect(rect, strokePaint)
                    rect.set(cx - q * 1.4f, cy + q * 0.2f, cx - q * 0.2f, cy + q * 1.4f)
                    canvas.drawRect(rect, strokePaint)
                    rect.set(cx + q * 0.2f, cy + q * 0.2f, cx + q * 1.4f, cy + q * 1.4f)
                    canvas.drawRect(rect, fillPaint)
                }
                Kind.UNDO -> {
                    rect.set(cx - s * 0.18f, cy - s * 0.10f, cx + s * 0.28f, cy + s * 0.28f)
                    canvas.drawArc(rect, 180f, 180f, false, strokePaint)
                    canvas.drawLine(cx - s * 0.24f, cy - s * 0.08f, cx + s * 0.04f, cy - s * 0.08f, strokePaint)
                    path.moveTo(cx - s * 0.12f, cy - s * 0.24f)
                    path.lineTo(cx - s * 0.28f, cy - s * 0.08f)
                    path.lineTo(cx - s * 0.12f, cy + s * 0.08f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.REDO -> {
                    rect.set(cx - s * 0.28f, cy - s * 0.10f, cx + s * 0.18f, cy + s * 0.28f)
                    canvas.drawArc(rect, 180f, 180f, false, strokePaint)
                    canvas.drawLine(cx - s * 0.04f, cy - s * 0.08f, cx + s * 0.24f, cy - s * 0.08f, strokePaint)
                    path.moveTo(cx + s * 0.12f, cy - s * 0.24f)
                    path.lineTo(cx + s * 0.28f, cy - s * 0.08f)
                    path.lineTo(cx + s * 0.12f, cy + s * 0.08f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.LAYERS -> {
                    path.moveTo(cx, cy - s * 0.28f)
                    path.lineTo(cx + s * 0.30f, cy - s * 0.10f)
                    path.lineTo(cx, cy + s * 0.06f)
                    path.lineTo(cx - s * 0.30f, cy - s * 0.10f)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                    path.reset()
                    path.moveTo(cx - s * 0.28f, cy + s * 0.08f)
                    path.lineTo(cx, cy + s * 0.24f)
                    path.lineTo(cx + s * 0.28f, cy + s * 0.08f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.GRID -> {
                    val d = s * 0.26f
                    canvas.drawLine(cx - d, cy - d / 3f, cx + d, cy - d / 3f, strokePaint)
                    canvas.drawLine(cx - d, cy + d / 3f, cx + d, cy + d / 3f, strokePaint)
                    canvas.drawLine(cx - d / 3f, cy - d, cx - d / 3f, cy + d, strokePaint)
                    canvas.drawLine(cx + d / 3f, cy - d, cx + d / 3f, cy + d, strokePaint)
                }
                Kind.RESIZE -> {
                    val d = s * 0.28f
                    canvas.drawLine(cx - d, cy - d, cx - d * 0.4f, cy - d, strokePaint)
                    canvas.drawLine(cx - d, cy - d, cx - d, cy - d * 0.4f, strokePaint)
                    canvas.drawLine(cx + d, cy + d, cx + d * 0.4f, cy + d, strokePaint)
                    canvas.drawLine(cx + d, cy + d, cx + d, cy + d * 0.4f, strokePaint)
                    canvas.drawLine(cx - d, cy - d, cx + d, cy + d, strokePaint)
                }
                Kind.SAVE -> {
                    rect.set(cx - s * 0.26f, cy - s * 0.26f, cx + s * 0.26f, cy + s * 0.26f)
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, strokePaint)
                    rect.set(cx - s * 0.14f, cy - s * 0.26f, cx + s * 0.14f, cy - s * 0.04f)
                    canvas.drawRect(rect, strokePaint)
                    rect.set(cx - s * 0.14f, cy + s * 0.06f, cx + s * 0.14f, cy + s * 0.26f)
                    canvas.drawRect(rect, fillPaint)
                }
                Kind.EXPORT -> {
                    canvas.drawLine(cx, cy + s * 0.08f, cx, cy - s * 0.28f, strokePaint)
                    path.moveTo(cx - s * 0.16f, cy - s * 0.12f)
                    path.lineTo(cx, cy - s * 0.28f)
                    path.lineTo(cx + s * 0.16f, cy - s * 0.12f)
                    canvas.drawPath(path, strokePaint)
                    path.reset()
                    path.moveTo(cx - s * 0.26f, cy + s * 0.06f)
                    path.lineTo(cx - s * 0.26f, cy + s * 0.26f)
                    path.lineTo(cx + s * 0.26f, cy + s * 0.26f)
                    path.lineTo(cx + s * 0.26f, cy + s * 0.06f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.MEMORY -> {
                    rect.set(cx - s * 0.22f, cy - s * 0.20f, cx + s * 0.22f, cy + s * 0.20f)
                    canvas.drawRoundRect(rect, s * 0.05f, s * 0.05f, strokePaint)
                    canvas.drawLine(cx - s * 0.14f, cy - s * 0.30f, cx - s * 0.14f, cy - s * 0.20f, strokePaint)
                    canvas.drawLine(cx + s * 0.14f, cy - s * 0.30f, cx + s * 0.14f, cy - s * 0.20f, strokePaint)
                    canvas.drawLine(cx - s * 0.14f, cy + s * 0.20f, cx - s * 0.14f, cy + s * 0.30f, strokePaint)
                    canvas.drawLine(cx + s * 0.14f, cy + s * 0.20f, cx + s * 0.14f, cy + s * 0.30f, strokePaint)
                    rect.set(cx - s * 0.10f, cy - s * 0.08f, cx + s * 0.10f, cy + s * 0.08f)
                    canvas.drawRect(rect, fillPaint)
                }
                Kind.SETTINGS -> {
                    canvas.drawCircle(cx, cy, s * 0.14f, strokePaint)
                    for (i in 0 until 8) {
                        val a = Math.toRadians(i * 45.0)
                        val r1 = s * 0.20f
                        val r2 = s * 0.30f
                        canvas.drawLine(
                            cx + (Math.cos(a) * r1).toFloat(),
                            cy + (Math.sin(a) * r1).toFloat(),
                            cx + (Math.cos(a) * r2).toFloat(),
                            cy + (Math.sin(a) * r2).toFloat(),
                            strokePaint
                        )
                    }
                }
                Kind.CLEAR -> {
                    canvas.drawLine(cx - s * 0.22f, cy - s * 0.16f, cx + s * 0.22f, cy - s * 0.16f, strokePaint)
                    path.moveTo(cx - s * 0.16f, cy - s * 0.16f)
                    path.lineTo(cx - s * 0.12f, cy + s * 0.26f)
                    path.lineTo(cx + s * 0.12f, cy + s * 0.26f)
                    path.lineTo(cx + s * 0.16f, cy - s * 0.16f)
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(cx - s * 0.08f, cy - s * 0.26f, cx + s * 0.08f, cy - s * 0.26f, strokePaint)
                }
                Kind.PALETTE -> {
                    canvas.drawCircle(cx, cy, s * 0.28f, strokePaint)
                    canvas.drawCircle(cx - s * 0.10f, cy - s * 0.08f, s * 0.055f, fillPaint)
                    canvas.drawCircle(cx + s * 0.08f, cy - s * 0.10f, s * 0.055f, fillPaint)
                    canvas.drawCircle(cx + s * 0.12f, cy + s * 0.06f, s * 0.055f, fillPaint)
                }
                Kind.CLOSE -> {
                    canvas.drawLine(cx - s * 0.22f, cy - s * 0.22f, cx + s * 0.22f, cy + s * 0.22f, strokePaint)
                    canvas.drawLine(cx + s * 0.22f, cy - s * 0.22f, cx - s * 0.22f, cy + s * 0.22f, strokePaint)
                }
                Kind.STYLUS -> {
                    path.moveTo(cx - s * 0.26f, cy + s * 0.26f)
                    path.lineTo(cx + s * 0.20f, cy - s * 0.28f)
                    path.lineTo(cx + s * 0.30f, cy - s * 0.18f)
                    path.lineTo(cx - s * 0.12f, cy + s * 0.28f)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                }
                Kind.VIDEO -> {
                    rect.set(cx - s * 0.28f, cy - s * 0.18f, cx + s * 0.12f, cy + s * 0.18f)
                    canvas.drawRoundRect(rect, s * 0.05f, s * 0.05f, strokePaint)
                    path.moveTo(cx + s * 0.12f, cy - s * 0.06f)
                    path.lineTo(cx + s * 0.30f, cy - s * 0.16f)
                    path.lineTo(cx + s * 0.30f, cy + s * 0.16f)
                    path.lineTo(cx + s * 0.12f, cy + s * 0.06f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                Kind.PIXEL_ART -> {
                    val step = s * 0.15f
                    for (r in -1..1) {
                        for (c in -1..1) {
                            if ((r + c) % 2 == 0) {
                                rect.set(
                                    cx + c * step - step * 0.44f,
                                    cy + r * step - step * 0.44f,
                                    cx + c * step + step * 0.44f,
                                    cy + r * step + step * 0.44f
                                )
                                canvas.drawRect(rect, fillPaint)
                            }
                        }
                    }
                }
                Kind.BANNER -> {
                    rect.set(cx - s * 0.30f, cy - s * 0.18f, cx + s * 0.30f, cy + s * 0.18f)
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, strokePaint)
                    canvas.drawLine(cx - s * 0.16f, cy, cx + s * 0.16f, cy, strokePaint)
                }
                Kind.GESTURE -> {
                    canvas.drawCircle(cx, cy - s * 0.12f, s * 0.12f, strokePaint)
                    path.moveTo(cx, cy)
                    path.lineTo(cx, cy + s * 0.28f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.SYMMETRY -> {
                    canvas.drawLine(cx, cy - s * 0.30f, cx, cy + s * 0.30f, strokePaint)
                    path.moveTo(cx - s * 0.08f, cy - s * 0.18f)
                    path.lineTo(cx - s * 0.30f, cy)
                    path.lineTo(cx - s * 0.08f, cy + s * 0.18f)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                    path.reset()
                    path.moveTo(cx + s * 0.08f, cy - s * 0.18f)
                    path.lineTo(cx + s * 0.30f, cy)
                    path.lineTo(cx + s * 0.08f, cy + s * 0.18f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                Kind.REFERENCE -> {
                    rect.set(cx - s * 0.28f, cy - s * 0.22f, cx + s * 0.28f, cy + s * 0.22f)
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, strokePaint)
                    canvas.drawCircle(cx + s * 0.12f, cy - s * 0.06f, s * 0.07f, fillPaint)
                    canvas.drawLine(cx - s * 0.18f, cy + s * 0.08f, cx + s * 0.02f, cy - s * 0.06f, strokePaint)
                }
                Kind.ADJUST -> {
                    canvas.drawLine(cx - s * 0.26f, cy - s * 0.18f, cx + s * 0.26f, cy - s * 0.18f, strokePaint)
                    canvas.drawCircle(cx - s * 0.08f, cy - s * 0.18f, s * 0.08f, fillPaint)
                    canvas.drawLine(cx - s * 0.26f, cy, cx + s * 0.26f, cy, strokePaint)
                    canvas.drawCircle(cx + s * 0.12f, cy, s * 0.08f, fillPaint)
                    canvas.drawLine(cx - s * 0.26f, cy + s * 0.18f, cx + s * 0.26f, cy + s * 0.18f, strokePaint)
                    canvas.drawCircle(cx - s * 0.02f, cy + s * 0.18f, s * 0.08f, fillPaint)
                }
                Kind.FAVORITE -> {
                    for (i in 0 until 10) {
                        val a = Math.toRadians(i * 36.0 - 90.0)
                        val r = if (i % 2 == 0) s * 0.30f else s * 0.13f
                        val px = cx + (Math.cos(a) * r).toFloat()
                        val py = cy + (Math.sin(a) * r).toFloat()
                        if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                    canvas.drawPath(path, strokePaint)
                }
                Kind.DUPLICATE -> {
                    rect.set(cx - s * 0.26f, cy - s * 0.14f, cx + s * 0.10f, cy + s * 0.26f)
                    canvas.drawRoundRect(rect, s * 0.05f, s * 0.05f, strokePaint)
                    rect.set(cx - s * 0.10f, cy - s * 0.26f, cx + s * 0.26f, cy + s * 0.14f)
                    canvas.drawRoundRect(rect, s * 0.05f, s * 0.05f, strokePaint)
                }
                Kind.MERGE -> {
                    canvas.drawLine(cx, cy - s * 0.28f, cx, cy + s * 0.10f, strokePaint)
                    path.moveTo(cx - s * 0.16f, cy - s * 0.06f)
                    path.lineTo(cx, cy + s * 0.12f)
                    path.lineTo(cx + s * 0.16f, cy - s * 0.06f)
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(cx - s * 0.24f, cy + s * 0.26f, cx + s * 0.24f, cy + s * 0.26f, strokePaint)
                }
                Kind.ALPHA_LOCK -> {
                    val step = s * 0.15f
                    for (r in -1..1) {
                        for (c in -1..1) {
                            rect.set(
                                cx + c * step - step * 0.42f,
                                cy + r * step - step * 0.42f,
                                cx + c * step + step * 0.42f,
                                cy + r * step + step * 0.42f
                            )
                            canvas.drawRect(rect, if ((r + c) % 2 == 0) fillPaint else strokePaint)
                        }
                    }
                }
                Kind.LOCK -> {
                    rect.set(cx - s * 0.22f, cy - s * 0.04f, cx + s * 0.22f, cy + s * 0.28f)
                    canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, strokePaint)
                    rect.set(cx - s * 0.14f, cy - s * 0.26f, cx + s * 0.14f, cy - s * 0.02f)
                    canvas.drawArc(rect, 180f, 180f, false, strokePaint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
