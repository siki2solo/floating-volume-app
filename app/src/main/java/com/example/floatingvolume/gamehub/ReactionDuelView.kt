package com.example.floatingvolume.gamehub

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.random.Random

/**
 * Pure-Kotlin 2-Player Split-Screen Reaction Duel state machine (zero android.* imports).
 */
class ReactionDuelEngine(val targetWins: Int = 3) {
    enum class Phase { IDLE, WAITING, GO, ROUND_OVER, MATCH_OVER }
    enum class Player { NONE, P1, P2 }

    data class TapOutcome(
        val phase: Phase,
        val winner: Player,
        val foulBy: Player,
        val reactionMs: Int
    )

    var p1Score: Int = 0
        private set
    var p2Score: Int = 0
        private set
    var phase: Phase = Phase.IDLE
        private set
    var goAtMs: Long = 0L
        private set
    var lastWinner: Player = Player.NONE
        private set
    var lastFoul: Player = Player.NONE
        private set
    var lastReactionMs: Int = 0
        private set

    fun startRound(): Boolean {
        if (phase == Phase.MATCH_OVER) return false
        phase = Phase.WAITING
        lastWinner = Player.NONE
        lastFoul = Player.NONE
        lastReactionMs = 0
        goAtMs = 0L
        return true
    }

    fun triggerGo(nowMs: Long): Boolean {
        if (phase != Phase.WAITING) return false
        phase = Phase.GO
        goAtMs = nowMs
        return true
    }

    fun onTap(player: Player, nowMs: Long): TapOutcome {
        if (player == Player.NONE) return TapOutcome(phase, lastWinner, lastFoul, lastReactionMs)
        when (phase) {
            Phase.WAITING -> {
                val opp = if (player == Player.P1) Player.P2 else Player.P1
                if (opp == Player.P1) p1Score++ else p2Score++
                lastWinner = opp
                lastFoul = player
                lastReactionMs = 0
                phase = if (p1Score >= targetWins || p2Score >= targetWins) Phase.MATCH_OVER else Phase.ROUND_OVER
            }
            Phase.GO -> {
                if (player == Player.P1) p1Score++ else p2Score++
                lastWinner = player
                lastFoul = Player.NONE
                lastReactionMs = (nowMs - goAtMs).toInt().coerceAtLeast(1)
                phase = if (p1Score >= targetWins || p2Score >= targetWins) Phase.MATCH_OVER else Phase.ROUND_OVER
            }
            else -> Unit
        }
        return TapOutcome(phase, lastWinner, lastFoul, lastReactionMs)
    }

    fun resetMatch() {
        p1Score = 0
        p2Score = 0
        phase = Phase.IDLE
        goAtMs = 0L
        lastWinner = Player.NONE
        lastFoul = Player.NONE
        lastReactionMs = 0
    }
}

/**
 * Face-to-face 2-Player Split-Screen Reaction Duel Canvas View.
 * Top half (Player 2) renders upside-down (180 deg) for effortless shared-device play.
 */
@SuppressLint("ViewConstructor")
class ReactionDuelView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onMatchEvent: (p1Score: Int, p2Score: Int, matchWinner: ReactionDuelEngine.Player, reactionMs: Int) -> Unit
) : View(context) {

    val engine = ReactionDuelEngine(targetWins = 3)
    private val handler = Handler(Looper.getMainLooper())
    private val goRunnable = Runnable {
        if (engine.triggerGo(SystemClock.elapsedRealtime())) {
            invalidate()
        }
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 4f }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
    }
    private val rect = RectF()

    fun beginNextRound() {
        handler.removeCallbacks(goRunnable)
        if (engine.phase == ReactionDuelEngine.Phase.MATCH_OVER) {
            engine.resetMatch()
        }
        if (engine.startRound()) {
            val delayMs = Random.nextLong(1400L, 3600L)
            handler.postDelayed(goRunnable, delayMs)
        }
        invalidate()
    }

    fun resetDuel() {
        handler.removeCallbacks(goRunnable)
        engine.resetMatch()
        invalidate()
    }

    fun release() {
        handler.removeCallbacks(goRunnable)
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val idx = event.actionIndex
            val y = event.getY(idx)
            when (engine.phase) {
                ReactionDuelEngine.Phase.IDLE,
                ReactionDuelEngine.Phase.ROUND_OVER,
                ReactionDuelEngine.Phase.MATCH_OVER -> {
                    beginNextRound()
                }
                ReactionDuelEngine.Phase.WAITING,
                ReactionDuelEngine.Phase.GO -> {
                    handler.removeCallbacks(goRunnable)
                    val player = if (y < height * 0.5f) ReactionDuelEngine.Player.P2 else ReactionDuelEngine.Player.P1
                    val out = engine.onTap(player, SystemClock.elapsedRealtime())
                    val winMatch = if (out.phase == ReactionDuelEngine.Phase.MATCH_OVER) out.winner else ReactionDuelEngine.Player.NONE
                    onMatchEvent(engine.p1Score, engine.p2Score, winMatch, out.reactionMs)
                    if (!readOnlyDecoy) {
                        GameSynthAudio.vibrateIfEnabled(context, if (out.foulBy != ReactionDuelEngine.Player.NONE) 36L else 18L)
                    }
                    invalidate()
                }
            }
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val density = resources.displayMetrics.density
        val midY = h * 0.5f

        drawHalf(canvas, isTopP2 = true, w = w, halfH = midY, offsetY = 0f, density = density)
        drawHalf(canvas, isTopP2 = false, w = w, halfH = h - midY, offsetY = midY, density = density)

        linePaint.color = Color.parseColor(if (darkMode) "#262D40" else "#CBD5E1")
        linePaint.strokeWidth = 3f * density
        canvas.drawLine(0f, midY, w, midY, linePaint)
    }

    private fun drawHalf(
        canvas: Canvas,
        isTopP2: Boolean,
        w: Float,
        halfH: Float,
        offsetY: Float,
        density: Float
    ) {
        val me = if (isTopP2) ReactionDuelEngine.Player.P2 else ReactionDuelEngine.Player.P1
        val fill = when (engine.phase) {
            ReactionDuelEngine.Phase.IDLE -> if (darkMode) "#0E0E12" else "#F8FAFC"
            ReactionDuelEngine.Phase.WAITING -> if (darkMode) "#2D1215" else "#FEE2E2"
            ReactionDuelEngine.Phase.GO -> "#10B981"
            ReactionDuelEngine.Phase.ROUND_OVER,
            ReactionDuelEngine.Phase.MATCH_OVER -> when {
                engine.lastFoul == me -> "#EF4444"
                engine.lastWinner == me -> "#06B6D4"
                else -> if (darkMode) "#111520" else "#E2E8F0"
            }
        }
        bgPaint.color = Color.parseColor(fill)
        rect.set(0f, offsetY, w, offsetY + halfH)
        canvas.drawRect(rect, bgPaint)

        canvas.save()
        if (isTopP2) {
            canvas.rotate(180f, w * 0.5f, offsetY + halfH * 0.5f)
        }
        val fg = if (engine.phase == ReactionDuelEngine.Phase.GO || engine.lastWinner == me || engine.lastFoul == me) {
            Color.WHITE
        } else {
            Color.parseColor(if (darkMode) "#F8FAFC" else "#0F172A")
        }
        val myScore = if (isTopP2) engine.p2Score else engine.p1Score
        val oppScore = if (isTopP2) engine.p1Score else engine.p2Score
        val mainTxt = when (engine.phase) {
            ReactionDuelEngine.Phase.IDLE -> if (isTopP2) "P2 · TAP TO START" else "P1 · TAP TO START"
            ReactionDuelEngine.Phase.WAITING -> "WAIT FOR GREEN..."
            ReactionDuelEngine.Phase.GO -> "TAP NOW!"
            ReactionDuelEngine.Phase.ROUND_OVER -> when {
                engine.lastFoul == me -> "FALSE START!"
                engine.lastWinner == me -> if (engine.lastReactionMs > 0) "ROUND WON · ${engine.lastReactionMs}ms" else "OPPONENT FOUL · +1"
                else -> "TOO SLOW"
            }
            ReactionDuelEngine.Phase.MATCH_OVER -> if (engine.lastWinner == me) "MATCH WINNER!" else "MATCH OVER"
        }
        val subTxt = "SCORE $myScore : $oppScore (First to ${engine.targetWins})" +
            if (engine.phase == ReactionDuelEngine.Phase.ROUND_OVER || engine.phase == ReactionDuelEngine.Phase.MATCH_OVER) " · Tap for next" else ""

        val cx = w * 0.5f
        val cy = offsetY + halfH * 0.5f
        titlePaint.color = fg
        titlePaint.textSize = 20f * density
        canvas.drawText(mainTxt, cx, cy - 4f * density, titlePaint)
        subPaint.color = fg
        subPaint.alpha = 205
        subPaint.textSize = 12f * density
        canvas.drawText(subTxt, cx, cy + 20f * density, subPaint)
        canvas.restore()
    }
}
