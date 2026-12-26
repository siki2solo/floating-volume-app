package com.example.floatingvolume.gamehub.games

import com.example.floatingvolume.gamehub.GameJuice
import com.example.floatingvolume.gamehub.GameSynthAudio
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin Connect 4 — Neon Gravity engine (zero android.* imports).
 * Supports 7x6 Classic & 8x7 Wide, alpha-beta AI (Easy..Master), and 2P pass-and-play.
 */
class ConnectFourEngine(
    val cols: Int = 7,
    val rows: Int = 6
) {
    val grid = IntArray(rows * cols) // 0 empty, 1 P1 Cyan, 2 P2 Magenta
    var turn: Int = 1
        private set
    var winner: Int = 0 // 0 none, 1 P1, 2 P2, 3 draw
        private set
    var winningCells: List<Pair<Int, Int>> = emptyList()
        private set
    var lastDrop: Pair<Int, Int>? = null
        private set

    fun idx(r: Int, c: Int): Int = r * cols + c

    fun reset() {
        grid.fill(0); turn = 1; winner = 0; winningCells = emptyList(); lastDrop = null
    }

    fun canDrop(col: Int): Boolean = winner == 0 && col in 0 until cols && grid[idx(0, col)] == 0

    fun drop(col: Int): Int {
        if (!canDrop(col)) return -1
        for (r in rows - 1 downTo 0) {
            if (grid[idx(r, col)] == 0) {
                grid[idx(r, col)] = turn
                lastDrop = r to col
                val winLine = findWinLine(turn)
                if (winLine.isNotEmpty()) {
                    winner = turn
                    winningCells = winLine
                } else if (grid.none { it == 0 }) {
                    winner = 3
                } else {
                    turn = if (turn == 1) 2 else 1
                }
                return r
            }
        }
        return -1
    }

    fun findWinLine(player: Int): List<Pair<Int, Int>> {
        val dirs = arrayOf(0 to 1, 1 to 0, 1 to 1, 1 to -1)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (grid[idx(r, c)] != player) continue
                for ((dr, dc) in dirs) {
                    val line = ArrayList<Pair<Int, Int>>(4)
                    for (k in 0 until 4) {
                        val nr = r + dr * k; val nc = c + dc * k
                        if (nr !in 0 until rows || nc !in 0 until cols || grid[idx(nr, nc)] != player) break
                        line.add(nr to nc)
                    }
                    if (line.size == 4) return line
                }
            }
        }
        return emptyList()
    }

    private fun undoCol(col: Int) {
        for (r in 0 until rows) {
            if (grid[idx(r, col)] != 0) { grid[idx(r, col)] = 0; break }
        }
    }

    private fun scoreWindow(p: Int, opp: Int, cntP: Int, cntO: Int, cntE: Int): Int {
        return when {
            cntP == 4 -> 10000
            cntP == 3 && cntE == 1 -> 50
            cntP == 2 && cntE == 2 -> 8
            cntO == 3 && cntE == 1 -> -80
            else -> 0
        }
    }

    private fun evaluate(forPlayer: Int): Int {
        val opp = if (forPlayer == 1) 2 else 1
        var score = 0
        val center = cols / 2
        for (r in 0 until rows) if (grid[idx(r, center)] == forPlayer) score += 6
        val dirs = arrayOf(0 to 1, 1 to 0, 1 to 1, 1 to -1)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                for ((dr, dc) in dirs) {
                    if (r + dr * 3 !in 0 until rows || c + dc * 3 !in 0 until cols) continue
                    var cp = 0; var co = 0; var ce = 0
                    for (k in 0 until 4) {
                        when (grid[idx(r + dr * k, c + dc * k)]) {
                            forPlayer -> cp++
                            opp -> co++
                            else -> ce++
                        }
                    }
                    score += scoreWindow(forPlayer, opp, cp, co, ce)
                }
            }
        }
        return score
    }

    fun chooseAiColumn(depthLevel: Int): Int {
        val valid = (0 until cols).filter { grid[idx(0, it)] == 0 }
        if (valid.isEmpty()) return -1
        val ai = turn
        val opp = if (ai == 1) 2 else 1
        // Immediate win check
        for (c in valid) {
            val r = dropRaw(c, ai)
            val won = findWinLine(ai).isNotEmpty()
            grid[idx(r, c)] = 0
            if (won) return c
        }
        // Immediate block check
        for (c in valid) {
            val r = dropRaw(c, opp)
            val oppWon = findWinLine(opp).isNotEmpty()
            grid[idx(r, c)] = 0
            if (oppWon) return c
        }
        val depth = depthLevel.coerceIn(1, 5)
        val ordered = valid.sortedBy { kotlin.math.abs(it - cols / 2) }
        var bestCol = ordered[0]
        var bestScore = Int.MIN_VALUE
        for (c in ordered) {
            val r = dropRaw(c, ai)
            val v = -negamax(depth - 1, -1000000, 1000000, opp)
            grid[idx(r, c)] = 0
            if (v > bestScore) { bestScore = v; bestCol = c }
        }
        return bestCol
    }

    private fun dropRaw(col: Int, player: Int): Int {
        for (r in rows - 1 downTo 0) {
            if (grid[idx(r, col)] == 0) { grid[idx(r, col)] = player; return r }
        }
        return 0
    }

    private fun negamax(depth: Int, alphaIn: Int, betaIn: Int, player: Int): Int {
        val opp = if (player == 1) 2 else 1
        if (findWinLine(opp).isNotEmpty()) return -90000 - depth
        val valid = (0 until cols).filter { grid[idx(0, it)] == 0 }
        if (valid.isEmpty()) return 0
        if (depth == 0) return evaluate(player)
        var alpha = alphaIn
        var best = Int.MIN_VALUE
        for (c in valid.sortedBy { kotlin.math.abs(it - cols / 2) }) {
            val r = dropRaw(c, player)
            val v = -negamax(depth - 1, -betaIn, -alpha, opp)
            grid[idx(r, c)] = 0
            best = max(best, v)
            alpha = max(alpha, v)
            if (alpha >= betaIn) break
        }
        return best
    }
}

class ConnectFourView(
    context: Context,
    private val darkMode: Boolean,
    private val onStateChanged: (ConnectFourEngine) -> Unit
) : View(context) {
    var engine: ConnectFourEngine = ConnectFourEngine(7, 6)
        private set
    var vsAi: Boolean = true
    var aiDepth: Int = 3
    private var hoverCol: Int = 3
    private var animRow: Float = -1f
    private var animCol: Int = -1
    private var animTargetRow: Int = -1
    private var animVel: Float = 0f
    private var animPlayer: Int = 1

    private val juice = GameJuice()
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val boardRect = RectF()

    fun startNew(newEngine: ConnectFourEngine) {
        engine = newEngine
        hoverCol = engine.cols / 2
        animRow = -1f
        onStateChanged(engine)
        invalidate()
    }

    private fun geometry(): Triple<Float, Float, Float> {
        val w = width - 20f * density
        val h = height - 48f * density
        val cs = min(w / engine.cols, h / engine.rows)
        val bw = cs * engine.cols
        val bh = cs * engine.rows
        return Triple((width - bw) * 0.5f, (height - bh) * 0.5f + 16f * density, cs)
    }

    private fun animateAndDrop(col: Int) {
        val p = engine.turn
        val r = engine.drop(col)
        if (r < 0) return
        animCol = col; animTargetRow = r; animRow = -0.6f; animVel = 0f; animPlayer = p
        val pitchNorm = (engine.rows - r).toFloat() / engine.rows.toFloat()
        GameSynthAudio.play(context, GameSynthAudio.SoundEvent.PegPing(pitchNorm))
        GameSynthAudio.vibrateIfEnabled(context, 14L)
        if (engine.winner == 1 || engine.winner == 2) {
            juice.spawnConfetti(width * 0.5f, height * 0.35f, 30)
            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Victory2048)
        }
        onStateChanged(engine)
        invalidate()
        if (vsAi && engine.winner == 0 && engine.turn == 2) {
            postDelayed({
                if (engine.winner == 0 && engine.turn == 2) {
                    val aiCol = engine.chooseAiColumn(aiDepth)
                    if (aiCol >= 0) animateAndDrop(aiCol)
                }
            }, 320L)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val (ox, _, cs) = geometry()
        val col = ((event.x - ox) / cs).toInt().coerceIn(0, engine.cols - 1)
        hoverCol = col
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> { invalidate(); return true }
            MotionEvent.ACTION_UP -> {
                if (engine.winner == 0 && (!vsAi || engine.turn == 1) && animRow < 0f) {
                    animateAndDrop(col)
                }
                return true
            }
        }
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val (ox, oy, cs) = geometry()
        val bw = cs * engine.cols
        val bh = cs * engine.rows

        // Hover disc preview
        if (engine.winner == 0 && (!vsAi || engine.turn == 1)) {
            paint.color = if (engine.turn == 1) Color.argb(130, 6, 182, 212) else Color.argb(130, 236, 72, 153)
            canvas.drawCircle(ox + (hoverCol + 0.5f) * cs, oy - cs * 0.38f, cs * 0.34f, paint)
        }

        // Board frame
        paint.color = if (darkMode) Color.parseColor("#0F172A") else Color.parseColor("#1E3A8A")
        boardRect.set(ox - 4f * density, oy - 4f * density, ox + bw + 4f * density, oy + bh + 4f * density)
        canvas.drawRoundRect(boardRect, 14f * density, 14f * density, paint)

        for (r in 0 until engine.rows) {
            for (c in 0 until engine.cols) {
                val cx = ox + (c + 0.5f) * cs
                val cy = oy + (r + 0.5f) * cs
                val v = engine.grid[engine.idx(r, c)]
                val hiddenForAnim = (animRow >= 0f && c == animCol && r == animTargetRow)
                paint.color = when {
                    hiddenForAnim || v == 0 -> if (darkMode) Color.parseColor("#020617") else Color.parseColor("#E2E8F0")
                    v == 1 -> Color.parseColor("#06B6D4")
                    else -> Color.parseColor("#EC4899")
                }
                canvas.drawCircle(cx, cy, cs * 0.39f, paint)
            }
        }

        // Falling disc physics step
        if (animRow >= 0f) {
            animVel += 0.14f
            animRow += animVel
            if (animRow >= animTargetRow.toFloat()) {
                animRow = animTargetRow.toFloat()
                if (animVel > 0.25f) animVel = -animVel * 0.32f
                else animRow = -1f
            }
            if (animRow >= 0f) {
                paint.color = if (animPlayer == 1) Color.parseColor("#06B6D4") else Color.parseColor("#EC4899")
                canvas.drawCircle(ox + (animCol + 0.5f) * cs, oy + (animRow + 0.5f) * cs, cs * 0.39f, paint)
                postInvalidateOnAnimation()
            }
        }

        // Winning neon beam
        if (engine.winningCells.size == 4) {
            val first = engine.winningCells.first()
            val last = engine.winningCells.last()
            stroke.color = Color.parseColor("#FDE047")
            stroke.strokeWidth = 6f * density
            stroke.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(
                ox + (first.second + 0.5f) * cs, oy + (first.first + 0.5f) * cs,
                ox + (last.second + 0.5f) * cs, oy + (last.first + 0.5f) * cs,
                stroke
            )
        }
        juice.draw(canvas, density)
    }
}
