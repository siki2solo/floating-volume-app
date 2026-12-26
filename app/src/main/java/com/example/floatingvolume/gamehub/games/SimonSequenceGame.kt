package com.example.floatingvolume.gamehub.games

import com.example.floatingvolume.gamehub.GameSynthAudio
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import kotlin.math.min
import kotlin.random.Random

/**
 * Pure-Kotlin Neon Simon audio-memory sequence engine (zero android.* imports).
 * Supports Classic (4 pads), Expanded (6 pads), Reverse Mode, and Speed Rush.
 */
class SimonEngine(
    val padCount: Int = 4,
    val reverseMode: Boolean = false,
    val speedRush: Boolean = false,
    seed: Long = 0L
) {
    enum class Phase { IDLE, SHOWING, INPUT, GAME_OVER }

    val sequence = ArrayList<Int>()
    var inputIndex: Int = 0
        private set
    var bestScore: Int = 0
        private set
    var phase: Phase = Phase.IDLE
        private set

    private val rng = if (seed != 0L) Random(seed) else Random(System.nanoTime())

    fun start(): Int {
        sequence.clear()
        inputIndex = 0
        phase = Phase.SHOWING
        return appendNext()
    }

    fun appendNext(): Int {
        val next = rng.nextInt(padCount.coerceIn(4, 6))
        sequence.add(next)
        inputIndex = 0
        phase = Phase.SHOWING
        return next
    }

    fun round(): Int = sequence.size
    fun score(): Int = (sequence.size - if (phase == Phase.GAME_OVER) 1 else 0).coerceAtLeast(0)

    fun setAwaitingInput() {
        if (phase != Phase.GAME_OVER) {
            phase = Phase.INPUT
            inputIndex = 0
        }
    }

    /** Returns: 0 = correct continue, 1 = round cleared, -1 = wrong pad (game over). */
    fun submitPad(pad: Int): Int {
        if (phase != Phase.INPUT) return 0
        val expectedIdx = if (reverseMode) (sequence.size - 1 - inputIndex) else inputIndex
        if (expectedIdx !in sequence.indices || sequence[expectedIdx] != pad) {
            phase = Phase.GAME_OVER
            if (score() > bestScore) bestScore = score()
            return -1
        }
        inputIndex++
        if (inputIndex >= sequence.size) {
            if (sequence.size > bestScore) bestScore = sequence.size
            return 1
        }
        return 0
    }

    fun stepDelayMs(): Long {
        val base = if (speedRush) 380L else 560L
        val ramp = (sequence.size - 1).coerceAtLeast(0) * 26L
        return (base - ramp).coerceIn(170L, base)
    }
}

class SimonView(
    context: Context,
    private val darkMode: Boolean,
    private val onStateChanged: (SimonEngine) -> Unit
) : View(context) {
    var engine: SimonEngine = SimonEngine(4)
        private set
    var blindfold: Boolean = false
        set(value) { field = value; invalidate() }

    private var litPad: Int = -1
    private val handler = Handler(Looper.getMainLooper())
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }
    private val padRects = ArrayList<RectF>()

    private val padColors = intArrayOf(
        Color.parseColor("#06B6D4"),
        Color.parseColor("#10B981"),
        Color.parseColor("#F59E0B"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#818CF8"),
        Color.parseColor("#22D3EE")
    )

    fun startNew(newEngine: SimonEngine) {
        release()
        engine = newEngine
        engine.start()
        onStateChanged(engine)
        playSequence()
    }

    fun replaySequence() {
        if (engine.sequence.isEmpty()) return
        release()
        playSequence(onlyFlash = true)
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        litPad = -1
    }

    private fun flashPad(pad: Int, durationMs: Long) {
        litPad = pad
        GameSynthAudio.play(context, GameSynthAudio.SoundEvent.PegPing(pad.toFloat() / (engine.padCount - 1).coerceAtLeast(1)))
        GameSynthAudio.vibrateIfEnabled(context, 16L)
        invalidate()
        handler.postDelayed({
            litPad = -1
            invalidate()
        }, durationMs)
    }

    private fun playSequence(onlyFlash: Boolean = false) {
        val delay = engine.stepDelayMs()
        val gap = (delay * 0.35f).toLong().coerceAtLeast(90L)
        engine.sequence.forEachIndexed { idx, pad ->
            handler.postDelayed({
                flashPad(pad, delay - 40L)
            }, 300L + idx * (delay + gap))
        }
        if (!onlyFlash) {
            handler.postDelayed({
                engine.setAwaitingInput()
                onStateChanged(engine)
                invalidate()
            }, 340L + engine.sequence.size * (delay + gap))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return super.onTouchEvent(event)
        if (engine.phase != SimonEngine.Phase.INPUT) return true
        val hit = padRects.indexOfFirst { it.contains(event.x, event.y) }
        if (hit < 0) return true
        flashPad(hit, 220L)
        when (engine.submitPad(hit)) {
            1 -> {
                onStateChanged(engine)
                handler.postDelayed({
                    engine.appendNext()
                    onStateChanged(engine)
                    playSequence()
                }, 480L)
            }
            -1 -> {
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.LifeLost)
                GameSynthAudio.vibrateIfEnabled(context, 80L)
                onStateChanged(engine)
            }
            else -> onStateChanged(engine)
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        padRects.clear()
        val cols = 2
        val rows = if (engine.padCount > 4) 3 else 2
        val padGap = 14f * density
        val maxW = width - 32f * density
        val maxH = height - 64f * density
        val cellW = (maxW - padGap * (cols - 1)) / cols
        val cellH = (maxH - padGap * (rows - 1)) / rows
        val side = min(cellW, cellH)
        val totalW = side * cols + padGap * (cols - 1)
        val totalH = side * rows + padGap * (rows - 1)
        val ox = (width - totalW) * 0.5f
        val oy = (height - totalH) * 0.5f

        for (i in 0 until engine.padCount) {
            val r = i / cols; val c = i % cols
            val rect = RectF(ox + c * (side + padGap), oy + r * (side + padGap), ox + c * (side + padGap) + side, oy + r * (side + padGap) + side)
            padRects.add(rect)
            val isLit = (i == litPad) && !blindfold
            val base = padColors[i % padColors.size]
            paint.color = if (isLit) base else Color.argb(if (darkMode) 75 else 95, Color.red(base), Color.green(base), Color.blue(base))
            canvas.drawRoundRect(rect, 22f * density, 22f * density, paint)
            if (isLit) {
                paint.color = Color.argb(70, 255, 255, 255)
                canvas.drawRoundRect(rect, 22f * density, 22f * density, paint)
            }
            textPaint.color = if (isLit) Color.WHITE else (if (darkMode) Color.parseColor("#CBD5E1") else Color.parseColor("#0F172A"))
            textPaint.textSize = 22f * density
            canvas.drawText("${i + 1}", rect.centerX(), rect.centerY() + 8f * density, textPaint)
        }
    }
}
