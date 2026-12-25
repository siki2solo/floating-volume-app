package com.example.floatingvolume.gamehub

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import kotlin.math.min

/**
 * Pure Canvas drawable factory for Ferrite header quick-controls and Game Hub tabs.
 * Avoids emoji font variance and extra vector/bitmap asset sprawl.
 */
object GameHubIcons {

    enum class Kind {
        GAMEPAD,
        CROSSHAIR,
        TOUCH_LOCK,
        SCREEN_TEST,
        GAME_2048,
        REACTION,
        SNAKE,
        MARBLE_DROP,
        BRICK_BREAKER,
        SFX_ON,
        SFX_OFF,
        HAPTICS,
        PLAY,
        PAUSE,
        BACK,
        UNDO,
        RESET,
        CLOSE
    }

    fun create(kind: Kind, color: Int, strokeWidthRatio: Float = 0.09f): Drawable =
        VectorIconDrawable(kind, color, strokeWidthRatio)

    private class VectorIconDrawable(
        private val kind: Kind,
        private val color: Int,
        private val strokeWidthRatio: Float
    ) : Drawable() {

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = this@VectorIconDrawable.color
        }

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = this@VectorIconDrawable.color
        }

        private val rect = RectF()
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val s = min(w, h)
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val sw = (s * strokeWidthRatio).coerceAtLeast(1.8f)
            strokePaint.strokeWidth = sw

            when (kind) {
                Kind.GAMEPAD -> drawGamepad(canvas, cx, cy, s, sw)
                Kind.CROSSHAIR -> drawCrosshair(canvas, cx, cy, s, sw)
                Kind.TOUCH_LOCK -> drawTouchLock(canvas, cx, cy, s, sw)
                Kind.SCREEN_TEST -> drawScreenTest(canvas, cx, cy, s, sw)
                Kind.GAME_2048 -> drawGame2048(canvas, cx, cy, s, sw)
                Kind.REACTION -> drawReaction(canvas, cx, cy, s, sw)
                Kind.SNAKE -> drawSnake(canvas, cx, cy, s, sw)
                Kind.MARBLE_DROP -> drawMarbleDrop(canvas, cx, cy, s, sw)
                Kind.BRICK_BREAKER -> drawBrickBreaker(canvas, cx, cy, s, sw)
                Kind.SFX_ON -> drawSfx(canvas, cx, cy, s, sw, muted = false)
                Kind.SFX_OFF -> drawSfx(canvas, cx, cy, s, sw, muted = true)
                Kind.HAPTICS -> drawHaptics(canvas, cx, cy, s, sw)
                Kind.PLAY -> drawPlay(canvas, cx, cy, s)
                Kind.PAUSE -> drawPause(canvas, cx, cy, s)
                Kind.BACK -> drawBack(canvas, cx, cy, s)
                Kind.UNDO -> drawUndo(canvas, cx, cy, s)
                Kind.RESET -> drawReset(canvas, cx, cy, s)
                Kind.CLOSE -> drawClose(canvas, cx, cy, s)
            }
        }

        private fun drawGamepad(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            val hw = s * 0.43f
            val hh = s * 0.28f
            rect.set(cx - hw, cy - hh, cx + hw, cy + hh)
            canvas.drawRoundRect(rect, hh * 0.92f, hh * 0.92f, strokePaint)
            // D-pad on left
            val dx = cx - hw * 0.46f
            val arm = s * 0.11f
            canvas.drawLine(dx - arm, cy, dx + arm, cy, strokePaint)
            canvas.drawLine(dx, cy - arm, dx, cy + arm, strokePaint)
            // Two action dots on right
            val rx = cx + hw * 0.45f
            val r = (sw * 0.72f).coerceAtLeast(s * 0.055f)
            canvas.drawCircle(rx - s * 0.075f, cy + s * 0.055f, r, fillPaint)
            canvas.drawCircle(rx + s * 0.075f, cy - s * 0.055f, r, fillPaint)
        }

        private fun drawCrosshair(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            val r = s * 0.27f
            val inner = s * 0.17f
            val outer = s * 0.42f
            canvas.drawCircle(cx, cy, r, strokePaint)
            canvas.drawLine(cx - outer, cy, cx - inner, cy, strokePaint)
            canvas.drawLine(cx + inner, cy, cx + outer, cy, strokePaint)
            canvas.drawLine(cx, cy - outer, cx, cy - inner, strokePaint)
            canvas.drawLine(cx, cy + inner, cx, cy + outer, strokePaint)
            canvas.drawCircle(cx, cy, (sw * 0.7f).coerceAtLeast(s * 0.055f), fillPaint)
        }

        private fun drawTouchLock(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            // Outer screen frame + inner padlock
            val hw = s * 0.36f
            val hh = s * 0.42f
            rect.set(cx - hw, cy - hh, cx + hw, cy + hh)
            canvas.drawRoundRect(rect, s * 0.11f, s * 0.11f, strokePaint)
            // Padlock body
            val bw = s * 0.18f
            val bh = s * 0.14f
            val by = cy + s * 0.08f
            rect.set(cx - bw, by - bh * 0.55f, cx + bw, by + bh * 0.9f)
            canvas.drawRoundRect(rect, s * 0.045f, s * 0.045f, fillPaint)
            // Shackle
            val sr = s * 0.10f
            rect.set(cx - sr, by - bh * 0.55f - sr * 1.1f, cx + sr, by - bh * 0.55f + sr * 0.7f)
            canvas.drawArc(rect, 180f, 180f, false, strokePaint)
            // Tiny status dot at bottom of screen
            canvas.drawCircle(cx, cy + hh - s * 0.09f, (sw * 0.38f).coerceAtLeast(1.2f), fillPaint)
        }

        private fun drawScreenTest(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            val r = s * 0.38f
            rect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawRoundRect(rect, s * 0.12f, s * 0.12f, strokePaint)
            canvas.drawCircle(cx - s * 0.14f, cy - s * 0.12f, s * 0.09f, fillPaint)
            canvas.drawCircle(cx + s * 0.15f, cy + s * 0.13f, s * 0.09f, strokePaint)
            val prev = strokePaint.strokeWidth
            strokePaint.strokeWidth = sw * 0.65f
            canvas.drawLine(cx - s * 0.18f, cy + s * 0.18f, cx + s * 0.18f, cy - s * 0.18f, strokePaint)
            strokePaint.strokeWidth = prev
        }

        private fun drawGame2048(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            val half = s * 0.36f
            val gap = s * 0.055f
            val cell = (half * 2f - gap) * 0.5f
            for (row in 0..1) {
                for (col in 0..1) {
                    val left = cx - half + col * (cell + gap)
                    val top = cy - half + row * (cell + gap)
                    rect.set(left, top, left + cell, top + cell)
                    if (row == 0 && col == 0 || row == 1 && col == 1) {
                        canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, fillPaint)
                    } else {
                        val prev = strokePaint.strokeWidth
                        strokePaint.strokeWidth = (sw * 0.85f).coerceAtLeast(1.5f)
                        canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, strokePaint)
                        strokePaint.strokeWidth = prev
                    }
                }
            }
        }

        private fun drawReaction(canvas: Canvas, cx: Float, cy: Float, s: Float, @Suppress("UNUSED_PARAMETER") sw: Float) {
            path.reset()
            path.moveTo(cx + s * 0.08f, cy - s * 0.40f)
            path.lineTo(cx - s * 0.22f, cy + s * 0.04f)
            path.lineTo(cx + s * 0.02f, cy + s * 0.04f)
            path.lineTo(cx - s * 0.08f, cy + s * 0.40f)
            path.lineTo(cx + s * 0.24f, cy - s * 0.05f)
            path.lineTo(cx - s * 0.01f, cy - s * 0.05f)
            path.close()
            canvas.drawPath(path, fillPaint)
        }

        private fun drawBack(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            val d = s * 0.24f
            path.reset()
            path.moveTo(cx + d * 0.45f, cy - d)
            path.lineTo(cx - d * 0.55f, cy)
            path.lineTo(cx + d * 0.45f, cy + d)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawUndo(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            val r = s * 0.26f
            rect.set(cx - r, cy - r * 0.65f, cx + r, cy + r * 1.15f)
            canvas.drawArc(rect, -165f, 235f, false, strokePaint)
            path.reset()
            path.moveTo(cx - r - s * 0.02f, cy - r * 0.45f)
            path.lineTo(cx - r + s * 0.04f, cy - r * 0.95f)
            path.moveTo(cx - r - s * 0.02f, cy - r * 0.45f)
            path.lineTo(cx - r + s * 0.14f, cy - r * 0.28f)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawReset(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            val r = s * 0.28f
            rect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(rect, -35f, 290f, false, strokePaint)
            path.reset()
            path.moveTo(cx + r * 0.72f, cy - r * 0.72f)
            path.lineTo(cx + r * 0.86f, cy - r * 0.12f)
            path.lineTo(cx + r * 0.22f, cy - r * 0.24f)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawClose(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            val d = s * 0.26f
            canvas.drawLine(cx - d, cy - d, cx + d, cy + d, strokePaint)
            canvas.drawLine(cx + d, cy - d, cx - d, cy + d, strokePaint)
        }

        private fun drawSnake(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            path.reset()
            path.moveTo(cx - s * 0.34f, cy + s * 0.24f)
            path.lineTo(cx - s * 0.06f, cy + s * 0.24f)
            path.cubicTo(
                cx + s * 0.14f, cy + s * 0.24f,
                cx + s * 0.14f, cy,
                cx - s * 0.04f, cy
            )
            path.cubicTo(
                cx - s * 0.22f, cy,
                cx - s * 0.22f, cy - s * 0.24f,
                cx + s * 0.04f, cy - s * 0.24f
            )
            path.lineTo(cx + s * 0.22f, cy - s * 0.24f)
            val prev = strokePaint.strokeWidth
            strokePaint.strokeWidth = (sw * 1.15f).coerceAtLeast(2.2f)
            canvas.drawPath(path, strokePaint)
            strokePaint.strokeWidth = prev
            // Head + food dot
            canvas.drawCircle(cx + s * 0.25f, cy - s * 0.24f, (sw * 0.85f).coerceAtLeast(s * 0.075f), fillPaint)
            canvas.drawCircle(cx + s * 0.28f, cy + s * 0.24f, (sw * 0.65f).coerceAtLeast(s * 0.055f), fillPaint)
        }

        private fun drawMarbleDrop(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            val dotR = (sw * 0.58f).coerceAtLeast(s * 0.05f)
            // Top falling marble
            canvas.drawCircle(cx, cy - s * 0.32f, (sw * 0.85f).coerceAtLeast(s * 0.085f), fillPaint)
            // Staggered peg triangle
            canvas.drawCircle(cx - s * 0.14f, cy - s * 0.05f, dotR, fillPaint)
            canvas.drawCircle(cx + s * 0.14f, cy - s * 0.05f, dotR, fillPaint)
            canvas.drawCircle(cx - s * 0.26f, cy + s * 0.14f, dotR, fillPaint)
            canvas.drawCircle(cx, cy + s * 0.14f, dotR, fillPaint)
            canvas.drawCircle(cx + s * 0.26f, cy + s * 0.14f, dotR, fillPaint)
            // Bottom bucket tray
            path.reset()
            path.moveTo(cx - s * 0.34f, cy + s * 0.26f)
            path.lineTo(cx - s * 0.34f, cy + s * 0.38f)
            path.lineTo(cx + s * 0.34f, cy + s * 0.38f)
            path.lineTo(cx + s * 0.34f, cy + s * 0.26f)
            canvas.drawPath(path, strokePaint)
        }

        private fun drawBrickBreaker(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float) {
            val bw = s * 0.22f
            val bh = s * 0.11f
            val gap = s * 0.05f
            for (r in 0..1) {
                for (c in -1..1) {
                    val left = cx + c * (bw + gap) - bw * 0.5f
                    val top = cy - s * 0.34f + r * (bh + gap)
                    rect.set(left, top, left + bw, top + bh)
                    canvas.drawRoundRect(rect, s * 0.03f, s * 0.03f, if ((r + c) % 2 == 0) fillPaint else strokePaint)
                }
            }
            // Ball
            canvas.drawCircle(cx + s * 0.12f, cy + s * 0.08f, (sw * 0.85f).coerceAtLeast(s * 0.075f), fillPaint)
            // Paddle
            rect.set(cx - s * 0.26f, cy + s * 0.26f, cx + s * 0.26f, cy + s * 0.35f)
            canvas.drawRoundRect(rect, s * 0.045f, s * 0.045f, fillPaint)
        }

        private fun drawSfx(canvas: Canvas, cx: Float, cy: Float, s: Float, sw: Float, muted: Boolean) {
            path.reset()
            path.moveTo(cx - s * 0.34f, cy - s * 0.12f)
            path.lineTo(cx - s * 0.16f, cy - s * 0.12f)
            path.lineTo(cx + s * 0.06f, cy - s * 0.32f)
            path.lineTo(cx + s * 0.06f, cy + s * 0.32f)
            path.lineTo(cx - s * 0.16f, cy + s * 0.12f)
            path.lineTo(cx - s * 0.34f, cy + s * 0.12f)
            path.close()
            canvas.drawPath(path, fillPaint)
            if (muted) {
                canvas.drawLine(cx + s * 0.16f, cy - s * 0.14f, cx + s * 0.38f, cy + s * 0.14f, strokePaint)
                canvas.drawLine(cx + s * 0.38f, cy - s * 0.14f, cx + s * 0.16f, cy + s * 0.14f, strokePaint)
            } else {
                val r1 = s * 0.18f
                rect.set(cx + s * 0.02f, cy - r1, cx + s * 0.02f + r1 * 1.4f, cy + r1)
                canvas.drawArc(rect, -48f, 96f, false, strokePaint)
                val r2 = s * 0.30f
                rect.set(cx - s * 0.04f, cy - r2, cx - s * 0.04f + r2 * 1.4f, cy + r2)
                canvas.drawArc(rect, -48f, 96f, false, strokePaint)
            }
            @Suppress("UNUSED_VARIABLE")
            val unusedSw = sw
        }

        private fun drawHaptics(canvas: Canvas, cx: Float, cy: Float, s: Float, @Suppress("UNUSED_PARAMETER") sw: Float) {
            rect.set(cx - s * 0.16f, cy - s * 0.28f, cx + s * 0.16f, cy + s * 0.28f)
            canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, strokePaint)
            canvas.drawLine(cx - s * 0.28f, cy - s * 0.14f, cx - s * 0.34f, cy, strokePaint)
            canvas.drawLine(cx - s * 0.34f, cy, cx - s * 0.28f, cy + s * 0.14f, strokePaint)
            canvas.drawLine(cx + s * 0.28f, cy - s * 0.14f, cx + s * 0.34f, cy, strokePaint)
            canvas.drawLine(cx + s * 0.34f, cy, cx + s * 0.28f, cy + s * 0.14f, strokePaint)
        }

        private fun drawPlay(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            path.reset()
            path.moveTo(cx - s * 0.18f, cy - s * 0.28f)
            path.lineTo(cx + s * 0.28f, cy)
            path.lineTo(cx - s * 0.18f, cy + s * 0.28f)
            path.close()
            canvas.drawPath(path, fillPaint)
        }

        private fun drawPause(canvas: Canvas, cx: Float, cy: Float, s: Float) {
            val w = s * 0.12f
            val h = s * 0.28f
            rect.set(cx - s * 0.20f, cy - h, cx - s * 0.20f + w, cy + h)
            canvas.drawRoundRect(rect, s * 0.03f, s * 0.03f, fillPaint)
            rect.set(cx + s * 0.08f, cy - h, cx + s * 0.08f + w, cy + h)
            canvas.drawRoundRect(rect, s * 0.03f, s * 0.03f, fillPaint)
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
