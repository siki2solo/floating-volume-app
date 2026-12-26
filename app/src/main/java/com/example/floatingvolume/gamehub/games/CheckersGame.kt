package com.example.floatingvolume.gamehub.games

import com.example.floatingvolume.gamehub.GameSynthAudio
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin Checkers / Draughts engine (zero android.* imports).
 * Supports American 8x8 and International 10x10 (flying kings, backward captures),
 * mandatory forced-capture, multi-jump chain continuity, and alpha-beta AI.
 */
class CheckersEngine(
    val international: Boolean = false
) {
    val size: Int = if (international) 10 else 8
    // 0 = empty, 1 = P1 man (moves up), 2 = P1 king, -1 = P2 man (moves down), -2 = P2 king
    val board = IntArray(size * size)
    var turn: Int = 1 // 1 = P1 (Cyan), -1 = P2 (Amber)
        private set
    var lockedChainSq: Int = -1 // non-negative when mid multi-jump
        private set
    var winner: Int = 0 // 0 none, 1 P1, -1 P2
        private set
    var moveCount: Int = 0
        private set

    data class Move(val from: Int, val to: Int, val captured: Int = -1)
    private data class StateSnapshot(val board: IntArray, val turn: Int, val locked: Int, val winner: Int, val moves: Int)
    private val undoStack = ArrayDeque<StateSnapshot>()

    init { reset() }

    fun idx(r: Int, c: Int): Int = r * size + c
    fun inBounds(r: Int, c: Int): Boolean = r in 0 until size && c in 0 until size

    fun reset() {
        board.fill(0)
        val rowsPerSide = if (international) 4 else 3
        for (r in 0 until rowsPerSide) {
            for (c in 0 until size) {
                if ((r + c) % 2 == 1) board[idx(r, c)] = -1
            }
        }
        for (r in size - rowsPerSide until size) {
            for (c in 0 until size) {
                if ((r + c) % 2 == 1) board[idx(r, c)] = 1
            }
        }
        turn = 1; lockedChainSq = -1; winner = 0; moveCount = 0
        undoStack.clear()
    }

    fun capturedCount(byPlayer: Int): Int {
        val perSide = if (international) 20 else 12
        val oppAlive = board.count { (byPlayer == 1 && it < 0) || (byPlayer == -1 && it > 0) }
        return perSide - oppAlive
    }

    fun legalMoves(player: Int = turn, onlyFrom: Int = lockedChainSq): List<Move> {
        val captures = ArrayList<Move>()
        val quiet = ArrayList<Move>()
        for (r in 0 until size) {
            for (c in 0 until size) {
                val sq = idx(r, c)
                if (onlyFrom >= 0 && sq != onlyFrom) continue
                val p = board[sq]
                if (p == 0 || (p > 0) != (player > 0)) continue
                val isKing = abs(p) == 2
                val dirs = if (isKing) arrayOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)
                    else if (player > 0) arrayOf(-1 to -1, -1 to 1) else arrayOf(1 to -1, 1 to 1)

                // Captures (International allows men to capture backwards too)
                val capDirs = if (isKing || international) arrayOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1) else dirs
                for ((dr, dc) in capDirs) {
                    if (isKing && international) {
                        // Flying king capture
                        var nr = r + dr; var nc = c + dc
                        while (inBounds(nr, nc) && board[idx(nr, nc)] == 0) { nr += dr; nc += dc }
                        if (inBounds(nr, nc) && board[idx(nr, nc)] != 0 && (board[idx(nr, nc)] > 0) != (player > 0)) {
                            val capSq = idx(nr, nc)
                            var lr = nr + dr; var lc = nc + dc
                            while (inBounds(lr, lc) && board[idx(lr, lc)] == 0) {
                                captures.add(Move(sq, idx(lr, lc), capSq))
                                lr += dr; lc += dc
                            }
                        }
                    } else {
                        val mr = r + dr; val mc = c + dc
                        val lr = r + dr * 2; val lc = c + dc * 2
                        if (inBounds(lr, lc) && board[idx(lr, lc)] == 0) {
                            val mp = board[idx(mr, mc)]
                            if (mp != 0 && (mp > 0) != (player > 0)) {
                                captures.add(Move(sq, idx(lr, lc), idx(mr, mc)))
                            }
                        }
                    }
                }
                if (onlyFrom < 0) {
                    for ((dr, dc) in dirs) {
                        if (isKing && international) {
                            var nr = r + dr; var nc = c + dc
                            while (inBounds(nr, nc) && board[idx(nr, nc)] == 0) {
                                quiet.add(Move(sq, idx(nr, nc)))
                                nr += dr; nc += dc
                            }
                        } else {
                            val nr = r + dr; val nc = c + dc
                            if (inBounds(nr, nc) && board[idx(nr, nc)] == 0) {
                                quiet.add(Move(sq, idx(nr, nc)))
                            }
                        }
                    }
                }
            }
        }
        return if (captures.isNotEmpty()) captures else quiet
    }

    fun applyMove(move: Move, recordUndo: Boolean = true): Boolean {
        val legal = legalMoves()
        val matched = legal.firstOrNull { it.from == move.from && it.to == move.to } ?: return false
        if (recordUndo) {
            if (undoStack.size > 40) undoStack.removeFirst()
            undoStack.addLast(StateSnapshot(board.copyOf(), turn, lockedChainSq, winner, moveCount))
        }
        var piece = board[matched.from]
        board[matched.from] = 0
        if (matched.captured >= 0) board[matched.captured] = 0
        val toR = matched.to / size
        var promoted = false
        if (piece == 1 && toR == 0) { piece = 2; promoted = true }
        if (piece == -1 && toR == size - 1) { piece = -2; promoted = true }
        board[matched.to] = piece
        moveCount++

        if (matched.captured >= 0 && !promoted) {
            val followUps = legalMoves(turn, onlyFrom = matched.to).filter { it.captured >= 0 }
            if (followUps.isNotEmpty()) {
                lockedChainSq = matched.to
                return true
            }
        }
        lockedChainSq = -1
        turn = -turn
        if (legalMoves(turn, -1).isEmpty()) {
            winner = -turn
        }
        return true
    }

    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val s = undoStack.removeLast()
        s.board.copyInto(board)
        turn = s.turn; lockedChainSq = s.locked; winner = s.winner; moveCount = s.moves
        return true
    }

    private fun evaluate(): Int {
        var score = 0
        for (i in board.indices) {
            val p = board[i]
            if (p == 0) continue
            val r = i / size
            val adv = if (p > 0) (size - 1 - r) else r
            val v = if (abs(p) == 2) 320 else 100 + adv * 6
            score += if (p > 0) v else -v
        }
        return score
    }

    fun chooseAiMove(level: Int): Move? {
        val moves = legalMoves()
        if (moves.isEmpty()) return null
        val depth = level.coerceIn(1, 4)
        if (depth == 1 && moves.size > 1) return moves.maxByOrNull { if (it.captured >= 0) 100 else 1 }
        val maximizing = turn > 0
        var bestMove = moves[0]
        var bestVal = if (maximizing) Int.MIN_VALUE else Int.MAX_VALUE
        for (m in moves) {
            val snap = StateSnapshot(board.copyOf(), turn, lockedChainSq, winner, moveCount)
            applyMove(m, recordUndo = false)
            val v = alphaBeta(depth - 1, -100000, 100000)
            snap.board.copyInto(board); turn = snap.turn; lockedChainSq = snap.locked; winner = snap.winner; moveCount = snap.moves
            if (maximizing && v > bestVal) { bestVal = v; bestMove = m }
            if (!maximizing && v < bestVal) { bestVal = v; bestMove = m }
        }
        return bestMove
    }

    private fun alphaBeta(depth: Int, alphaIn: Int, betaIn: Int): Int {
        if (winner != 0) return if (winner > 0) 90000 + depth else -90000 - depth
        if (depth == 0) return evaluate()
        val moves = legalMoves()
        if (moves.isEmpty()) return if (turn > 0) -90000 else 90000
        var alpha = alphaIn; var beta = betaIn
        val maximizing = turn > 0
        var best = if (maximizing) Int.MIN_VALUE else Int.MAX_VALUE
        for (m in moves) {
            val snap = StateSnapshot(board.copyOf(), turn, lockedChainSq, winner, moveCount)
            applyMove(m, recordUndo = false)
            val v = alphaBeta(depth - 1, alpha, beta)
            snap.board.copyInto(board); turn = snap.turn; lockedChainSq = snap.locked; winner = snap.winner; moveCount = snap.moves
            if (maximizing) {
                best = max(best, v); alpha = max(alpha, best)
            } else {
                best = min(best, v); beta = min(beta, best)
            }
            if (beta <= alpha) break
        }
        return best
    }
}

class CheckersView(
    context: Context,
    private val darkMode: Boolean,
    private val onStateChanged: (CheckersEngine) -> Unit
) : View(context) {
    var engine: CheckersEngine = CheckersEngine(false)
        private set
    var vsAi: Boolean = true
    var aiLevel: Int = 2
    private var selectedSq: Int = -1
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val crownText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun startNew(newEngine: CheckersEngine) {
        engine = newEngine
        selectedSq = -1
        onStateChanged(engine)
        invalidate()
    }

    fun undoMove() {
        engine.undo()
        if (vsAi && engine.turn < 0) engine.undo()
        selectedSq = -1
        onStateChanged(engine)
        invalidate()
    }

    private fun geometry(): Triple<Float, Float, Float> {
        val side = min(width, height) - 16f * density
        return Triple((width - side) * 0.5f, (height - side) * 0.5f, side / engine.size)
    }

    private fun maybeRunAi() {
        if (!vsAi || engine.winner != 0 || engine.turn >= 0) return
        postDelayed({
            if (engine.winner == 0 && engine.turn < 0) {
                val mv = engine.chooseAiMove(aiLevel)
                if (mv != null) {
                    engine.applyMove(mv)
                    GameSynthAudio.play(context, if (mv.captured >= 0) GameSynthAudio.SoundEvent.BrickHit(1) else GameSynthAudio.SoundEvent.PaddleHit)
                    onStateChanged(engine)
                    invalidate()
                    if (engine.lockedChainSq >= 0) maybeRunAi()
                }
            }
        }, 260L)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN || engine.winner != 0) return super.onTouchEvent(event)
        if (vsAi && engine.turn < 0) return true
        val (ox, oy, cs) = geometry()
        val c = ((event.x - ox) / cs).toInt()
        val r = ((event.y - oy) / cs).toInt()
        if (!engine.inBounds(r, c)) return true
        val sq = engine.idx(r, c)
        val legal = engine.legalMoves()
        val match = if (selectedSq >= 0) legal.firstOrNull { it.from == selectedSq && it.to == sq } else null
        if (match != null) {
            engine.applyMove(match)
            selectedSq = engine.lockedChainSq
            GameSynthAudio.play(context, if (match.captured >= 0) GameSynthAudio.SoundEvent.BrickHit(0) else GameSynthAudio.SoundEvent.PaddleHit)
            GameSynthAudio.vibrateIfEnabled(context, if (match.captured >= 0) 24L else 12L)
            onStateChanged(engine)
            invalidate()
            if (engine.winner == 0) maybeRunAi()
        } else {
            val p = engine.board[sq]
            if (p != 0 && (p > 0) == (engine.turn > 0) && legal.any { it.from == sq }) {
                selectedSq = sq
                invalidate()
            } else {
                selectedSq = -1
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val (ox, oy, cs) = geometry()
        val legal = engine.legalMoves()
        val targets = if (selectedSq >= 0) legal.filter { it.from == selectedSq }.map { it.to }.toSet() else emptySet()
        val forcedOrigins = if (legal.any { it.captured >= 0 }) legal.map { it.from }.toSet() else emptySet()

        crownText.textSize = cs * 0.42f
        val fm = crownText.fontMetrics
        val yOff = -(fm.ascent + fm.descent) * 0.5f

        for (r in 0 until engine.size) {
            for (c in 0 until engine.size) {
                val sq = engine.idx(r, c)
                val x = ox + c * cs
                val y = oy + r * cs
                val darkSq = (r + c) % 2 == 1
                paint.color = if (darkSq) {
                    if (darkMode) Color.parseColor("#111A2C") else Color.parseColor("#475569")
                } else {
                    if (darkMode) Color.parseColor("#1E293B") else Color.parseColor("#E2E8F0")
                }
                canvas.drawRect(x, y, x + cs, y + cs, paint)
                if (sq == selectedSq || sq in forcedOrigins) {
                    stroke.color = if (sq == selectedSq) Color.parseColor("#06B6D4") else Color.parseColor("#F59E0B")
                    stroke.strokeWidth = 2.4f * density
                    canvas.drawRect(x + 2f, y + 2f, x + cs - 2f, y + cs - 2f, stroke)
                }
                if (sq in targets) {
                    paint.color = Color.argb(140, 6, 182, 212)
                    canvas.drawCircle(x + cs * 0.5f, y + cs * 0.5f, cs * 0.16f, paint)
                }
                val p = engine.board[sq]
                if (p != 0) {
                    val isP1 = p > 0
                    val rad = cs * 0.36f
                    paint.color = if (isP1) Color.parseColor("#06B6D4") else Color.parseColor("#F59E0B")
                    canvas.drawCircle(x + cs * 0.5f, y + cs * 0.5f, rad, paint)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = 1.6f * density
                    canvas.drawCircle(x + cs * 0.5f, y + cs * 0.5f, rad * 0.78f, stroke)
                    if (abs(p) == 2) {
                        crownText.color = Color.parseColor("#0F172A")
                        canvas.drawText("K", x + cs * 0.5f, y + cs * 0.5f + yOff, crownText)
                    }
                }
            }
        }
    }
}
