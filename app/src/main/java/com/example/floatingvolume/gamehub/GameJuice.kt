package com.example.floatingvolume.gamehub

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * High-frame-rate zero-churn visual effects toolkit (ParticlePool + FloatingTextPool + shake + hit-stop).
 */
class GameJuice {

    enum class ParticleShape { CIRCLE, SPARK, RING, CONFETTI }

    private class Particle {
        var active = false
        var x = 0f
        var y = 0f
        var vx = 0f
        var vy = 0f
        var gravity = 0f
        var drag = 0.96f
        var size = 4f
        var endSize = 0f
        var life = 0f
        var maxLife = 0.45f
        var color = Color.CYAN
        var rotation = 0f
        var rotSpeed = 0f
        var shape = ParticleShape.CIRCLE
    }

    private class FloatingText {
        var active = false
        var x = 0f
        var y = 0f
        var vy = -38f
        var life = 0f
        var maxLife = 0.85f
        var text = ""
        var color = Color.WHITE
        var scale = 1f
    }

    private val particles = Array(180) { Particle() }
    private var nextParticleCursor = 0

    private val popups = Array(24) { FloatingText() }
    private var nextPopupCursor = 0

    private var shakeAmp = 0f
    private var shakeTime = 0f
    private var shakeDuration = 0f
    private var hitStopSec = 0f

    var shakeOffsetX = 0f
        private set
    var shakeOffsetY = 0f
        private set

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
        color = Color.argb(180, 0, 0, 0)
    }
    private val rect = RectF()
    private val sparkPath = Path()

    fun clear() {
        for (p in particles) p.active = false
        for (t in popups) t.active = false
        shakeAmp = 0f
        shakeTime = 0f
        shakeOffsetX = 0f
        shakeOffsetY = 0f
        hitStopSec = 0f
    }

    fun hasActiveEffects(): Boolean {
        if (shakeTime > 0f || hitStopSec > 0f) return true
        for (p in particles) if (p.active) return true
        for (t in popups) if (t.active) return true
        return false
    }

    fun triggerHitStop(durationSec: Float) {
        hitStopSec = max(hitStopSec, durationSec.coerceIn(0f, 0.08f))
    }

    fun isInHitStop(): Boolean = hitStopSec > 0f

    fun triggerShake(amplitudePx: Float, durationSec: Float = 0.14f) {
        shakeAmp = max(shakeAmp, amplitudePx.coerceIn(0f, 24f))
        shakeDuration = max(shakeDuration, durationSec.coerceIn(0.05f, 0.45f))
        shakeTime = shakeDuration
    }

    fun spawnBurst(
        x: Float,
        y: Float,
        color: Int,
        count: Int = 12,
        speedMin: Float = 60f,
        speedMax: Float = 220f,
        sizePx: Float = 5f,
        gravity: Float = 240f,
        lifeSec: Float = 0.48f,
        shape: ParticleShape = ParticleShape.CIRCLE
    ) {
        val safeCount = count.coerceIn(1, 48)
        for (i in 0 until safeCount) {
            val angle = Random.nextFloat() * (2f * PI.toFloat())
            val speed = speedMin + Random.nextFloat() * max(1f, speedMax - speedMin)
            val p = allocParticle()
            p.active = true
            p.x = x
            p.y = y
            p.vx = cos(angle) * speed
            p.vy = sin(angle) * speed
            p.gravity = gravity
            p.drag = if (shape == ParticleShape.CONFETTI) 0.94f else 0.96f
            p.size = sizePx * (0.7f + Random.nextFloat() * 0.6f)
            p.endSize = if (shape == ParticleShape.RING) sizePx * 3.8f else 0.4f
            p.maxLife = lifeSec * (0.78f + Random.nextFloat() * 0.44f)
            p.life = p.maxLife
            p.color = color
            p.rotation = Random.nextFloat() * 360f
            p.rotSpeed = (Random.nextFloat() - 0.5f) * 540f
            p.shape = shape
        }
    }

    fun spawnRing(x: Float, y: Float, color: Int, startRadius: Float = 8f, endRadius: Float = 52f, lifeSec: Float = 0.36f) {
        val p = allocParticle()
        p.active = true
        p.x = x
        p.y = y
        p.vx = 0f
        p.vy = 0f
        p.gravity = 0f
        p.drag = 1f
        p.size = startRadius
        p.endSize = endRadius
        p.maxLife = lifeSec
        p.life = lifeSec
        p.color = color
        p.rotation = 0f
        p.rotSpeed = 0f
        p.shape = ParticleShape.RING
    }

    fun spawnConfetti(x: Float, y: Float, count: Int = 22, spreadVx: Float = 260f, upwardVy: Float = 260f) {
        val colors = NEON_CONFETTI
        for (i in 0 until count.coerceIn(1, 56)) {
            val p = allocParticle()
            p.active = true
            p.x = x + (Random.nextFloat() - 0.5f) * 28f
            p.y = y
            p.vx = (Random.nextFloat() - 0.5f) * spreadVx
            p.vy = -upwardVy * (0.45f + Random.nextFloat() * 0.75f)
            p.gravity = 380f
            p.drag = 0.96f
            p.size = 7f + Random.nextFloat() * 4f
            p.endSize = 5f
            p.maxLife = 0.85f + Random.nextFloat() * 0.5f
            p.life = p.maxLife
            p.color = colors[i % colors.size]
            p.rotation = Random.nextFloat() * 360f
            p.rotSpeed = (Random.nextFloat() - 0.5f) * 720f
            p.shape = ParticleShape.CONFETTI
        }
    }

    fun spawnPopup(x: Float, y: Float, text: String, color: Int, scale: Float = 1f, lifeSec: Float = 0.82f) {
        val slot = popups[nextPopupCursor]
        nextPopupCursor = (nextPopupCursor + 1) % popups.size
        slot.active = true
        slot.x = x
        slot.y = y
        slot.vy = -52f * scale
        slot.maxLife = lifeSec
        slot.life = lifeSec
        slot.text = text
        slot.color = color
        slot.scale = scale
    }

    /**
     * Advances effects; returns effective simulation dt (0f while hit-stop freezes gameplay).
     */
    fun step(rawDtSec: Float): Float {
        val dt = rawDtSec.coerceIn(0f, 0.050f)
        if (hitStopSec > 0f) {
            hitStopSec = (hitStopSec - dt).coerceAtLeast(0f)
        }
        val simDt = if (hitStopSec > 0f) 0f else dt

        if (shakeTime > 0f) {
            shakeTime = (shakeTime - dt).coerceAtLeast(0f)
            val norm = if (shakeDuration > 0f) shakeTime / shakeDuration else 0f
            val curAmp = shakeAmp * norm * norm
            val angle = Random.nextFloat() * (2f * PI.toFloat())
            shakeOffsetX = cos(angle) * curAmp
            shakeOffsetY = sin(angle) * curAmp
            if (shakeTime <= 0f) {
                shakeAmp = 0f
                shakeOffsetX = 0f
                shakeOffsetY = 0f
            }
        }

        for (p in particles) {
            if (!p.active) continue
            p.life -= dt
            if (p.life <= 0f) {
                p.active = false
                continue
            }
            p.vy += p.gravity * dt
            val dragPow = if (dt > 0f) p.drag.toDouble().pow((dt * 60f).toDouble()).toFloat() else 1f
            p.vx *= dragPow
            p.vy *= dragPow
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.rotation += p.rotSpeed * dt
        }

        for (t in popups) {
            if (!t.active) continue
            t.life -= dt
            if (t.life <= 0f) {
                t.active = false
                continue
            }
            t.y += t.vy * dt
            t.vy *= 0.96f
        }
        return simDt
    }

    fun draw(canvas: Canvas, density: Float = 1f) {
        for (p in particles) {
            if (!p.active || p.maxLife <= 0f) continue
            val t = (1f - p.life / p.maxLife).coerceIn(0f, 1f)
            val alpha = ((1f - t * t) * 255f).roundToInt().coerceIn(0, 255)
            val r = Color.red(p.color)
            val g = Color.green(p.color)
            val b = Color.blue(p.color)
            val curSize = p.size + (p.endSize - p.size) * easeOutCubic(t)

            when (p.shape) {
                ParticleShape.CIRCLE -> {
                    fillPaint.color = Color.argb(alpha, r, g, b)
                    canvas.drawCircle(p.x, p.y, max(0.8f, curSize), fillPaint)
                }
                ParticleShape.RING -> {
                    strokePaint.color = Color.argb(alpha, r, g, b)
                    strokePaint.strokeWidth = max(1.5f, (3.2f * density) * (1f - t))
                    canvas.drawCircle(p.x, p.y, max(1f, curSize), strokePaint)
                }
                ParticleShape.SPARK -> {
                    val speed = kotlin.math.sqrt(p.vx * p.vx + p.vy * p.vy).coerceAtLeast(1f)
                    val dx = (p.vx / speed) * max(4f, curSize * 2.2f)
                    val dy = (p.vy / speed) * max(4f, curSize * 2.2f)
                    strokePaint.color = Color.argb(alpha, r, g, b)
                    strokePaint.strokeWidth = max(1.5f, curSize * 0.55f)
                    canvas.drawLine(p.x - dx, p.y - dy, p.x + dx * 0.5f, p.y + dy * 0.5f, strokePaint)
                }
                ParticleShape.CONFETTI -> {
                    canvas.save()
                    canvas.translate(p.x, p.y)
                    canvas.rotate(p.rotation)
                    fillPaint.color = Color.argb(alpha, r, g, b)
                    val hw = max(2f, curSize * 0.55f)
                    val hh = max(1.5f, curSize * 0.30f)
                    rect.set(-hw, -hh, hw, hh)
                    canvas.drawRoundRect(rect, 1.5f, 1.5f, fillPaint)
                    canvas.restore()
                }
            }
        }

        for (t in popups) {
            if (!t.active || t.maxLife <= 0f) continue
            val progress = (1f - t.life / t.maxLife).coerceIn(0f, 1f)
            val alpha = ((1f - progress * progress) * 255f).roundToInt().coerceIn(0, 255)
            val popScale = if (progress < 0.16f) easeOutBack(progress / 0.16f) else 1f
            textPaint.textSize = (13f * density * t.scale * popScale).coerceAtLeast(10f)
            shadowPaint.textSize = textPaint.textSize
            shadowPaint.alpha = (alpha * 0.65f).roundToInt()
            canvas.drawText(t.text, t.x + 1f * density, t.y + 1f * density, shadowPaint)
            textPaint.color = Color.argb(alpha, Color.red(t.color), Color.green(t.color), Color.blue(t.color))
            canvas.drawText(t.text, t.x, t.y, textPaint)
        }
    }

    private fun allocParticle(): Particle {
        val p = particles[nextParticleCursor]
        nextParticleCursor = (nextParticleCursor + 1) % particles.size
        return p
    }

    companion object {
        val CYAN: Int = Color.parseColor("#06B6D4")
        val EMERALD: Int = Color.parseColor("#10B981")
        val AMBER: Int = Color.parseColor("#F59E0B")
        val PINK: Int = Color.parseColor("#EC4899")
        val PURPLE: Int = Color.parseColor("#A855F7")
        val RED: Int = Color.parseColor("#EF4444")
        val BLUE: Int = Color.parseColor("#3B82F6")

        private val NEON_CONFETTI = intArrayOf(
            Color.parseColor("#06B6D4"),
            Color.parseColor("#10B981"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#EC4899"),
            Color.parseColor("#A855F7")
        )

        fun easeOutCubic(t: Float): Float {
            val inv = 1f - t.coerceIn(0f, 1f)
            return 1f - inv * inv * inv
        }

        fun easeOutBack(t: Float): Float {
            val x = t.coerceIn(0f, 1f) - 1f
            val c1 = 1.70158f
            val c3 = c1 + 1f
            return (1f + c3 * x * x * x + c1 * x * x).coerceAtLeast(0.1f)
        }
    }
}
