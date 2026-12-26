package com.example.floatingvolume.gamehub.chess

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Interactive Canvas Chessboard View:
 * - Tap-to-move with legal destination dots & last-move highlights
 * - Optional Eval Bar, Threat/Best arrows, flipped board, coordinates toggle
 * - Coordinate Trainer click callback mode
 */
class ChessBoardView(context: Context) : View(context) {

    var position: ChessRules.Position = ChessRules.parseFen(ChessRules.START_FEN)!!
        set(value) {
            field = value
            legalFromSelected = if (selectedSq >= 0) ChessRules.generateLegalMoves(value).filter { it.from == selectedSq } else emptyList()
            invalidate()
        }

    var flipped: Boolean = false
        set(value) { field = value; invalidate() }
    var showCoords: Boolean = true
        set(value) { field = value; invalidate() }
    var showPieces: Boolean = true
        set(value) { field = value; invalidate() }
    var showEvalBar: Boolean = false
        set(value) { field = value; invalidate() }
    var evalCpWhite: Int = 0
        set(value) { field = value; invalidate() }
    var paletteId: String = "amoled_cyan"
        set(value) { field = value; invalidate() }
    var pieceStyleId: String = "staunton"
        set(value) { field = value; invalidate() }
    var lastMove: ChessRules.Move? = null
        set(value) { field = value; invalidate() }
    var bestArrowUci: String? = null
        set(value) { field = value; invalidate() }
    var threatArrowUci: String? = null
        set(value) { field = value; invalidate() }
    var interactive: Boolean = true
    var squareTapListener: ((Int) -> Unit)? = null
    var onMoveSelected: ((ChessRules.Move) -> Unit)? = null

    private var selectedSq: Int = -1
    private var legalFromSelected: List<ChessRules.Move> = emptyList()
    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val coordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f }

    private fun boardGeometry(): FloatArray {
        val evalW = if (showEvalBar) (width * 0.055f).coerceAtLeast(18f) else 0f
        val availW = width - evalW
        val side = min(availW, height.toFloat()).coerceAtLeast(80f)
        val left = evalW + (availW - side) * 0.5f
        val top = (height - side) * 0.5f
        return floatArrayOf(left, top, side, side / 8f, evalW)
    }

    private fun sqCenter(sq: Int, left: Float, top: Float, cell: Float): Pair<Float, Float> {
        val f = sq and 7
        val r = sq shr 3
        val col = if (flipped) 7 - f else f
        val row = if (flipped) r else 7 - r
        return (left + (col + 0.5f) * cell) to (top + (row + 0.5f) * cell)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val g = boardGeometry()
        val left = g[0]; val top = g[1]; val side = g[2]; val cell = g[3]; val evalW = g[4]
        val pal = ChessPieceRenderer.paletteById(paletteId)

        if (showEvalBar && evalW > 0f) {
            val clamped = evalCpWhite.coerceIn(-900, 900)
            val whiteFrac = (0.5f + (clamped / 1800f)).coerceIn(0.05f, 0.95f)
            val barTop = top
            val barH = side
            paint.color = Color.parseColor("#1E293B")
            canvas.drawRect(0f, barTop, evalW - 4f, barTop + barH, paint)
            paint.color = Color.parseColor("#F8FAFC")
            val wh = barH * whiteFrac
            canvas.drawRect(0f, barTop + barH - wh, evalW - 4f, barTop + barH, paint)
        }

        val inCheckSq = if (ChessRules.isInCheck(position, position.whiteToMove)) position.kingSquare(position.whiteToMove) else -1

        for (r in 0..7) {
            for (f in 0..7) {
                val sq = ChessRules.sq(f, r)
                val col = if (flipped) 7 - f else f
                val row = if (flipped) r else 7 - r
                val x = left + col * cell
                val y = top + row * cell
                val isLight = ((f + r) and 1) == 1
                paint.color = if (isLight) pal.light else pal.dark
                canvas.drawRect(x, y, x + cell, y + cell, paint)

                val isLast = lastMove != null && (lastMove!!.from == sq || lastMove!!.to == sq)
                if (isLast || sq == selectedSq) {
                    paint.color = pal.highlight
                    canvas.drawRect(x, y, x + cell, y + cell, paint)
                }
                if (sq == inCheckSq) {
                    paint.color = Color.argb(145, 239, 68, 68)
                    canvas.drawRect(x, y, x + cell, y + cell, paint)
                }

                if (showCoords) {
                    coordPaint.textSize = (cell * 0.22f).coerceAtLeast(12f)
                    coordPaint.color = if (isLight) pal.dark else pal.light
                    if (col == 0) canvas.drawText(('1' + r).toString(), x + cell * 0.06f, y + cell * 0.24f, coordPaint)
                    if (row == 7) canvas.drawText(('a' + f).toString(), x + cell * 0.78f, y + cell * 0.92f, coordPaint)
                }

                if (showPieces) {
                    ChessPieceRenderer.drawPiece(canvas, position.board[sq], x + cell * 0.5f, y + cell * 0.5f, cell, pieceStyleId)
                }
            }
        }

        // Legal destination dots
        paint.color = pal.accent
        for (m in legalFromSelected) {
            val (cx, cy) = sqCenter(m.to, left, top, cell)
            val rad = if (position.board[m.to] != ChessRules.EMPTY) cell * 0.34f else cell * 0.14f
            paint.style = if (position.board[m.to] != ChessRules.EMPTY) Paint.Style.STROKE else Paint.Style.FILL
            paint.strokeWidth = cell * 0.07f
            paint.alpha = 185
            canvas.drawCircle(cx, cy, rad, paint)
        }
        paint.style = Paint.Style.FILL
        paint.alpha = 255

        // Best & Threat arrows
        bestArrowUci?.takeIf { it.length >= 4 }?.let { uci ->
            val f = ChessRules.parseSquare(uci.substring(0, 2))
            val t = ChessRules.parseSquare(uci.substring(2, 4))
            if (f >= 0 && t >= 0) {
                val (x1, y1) = sqCenter(f, left, top, cell)
                val (x2, y2) = sqCenter(t, left, top, cell)
                ChessPieceRenderer.drawArrow(canvas, x1, y1, x2, y2, Color.argb(210, 16, 185, 129), cell * 0.12f)
            }
        }
        threatArrowUci?.takeIf { it.length >= 4 }?.let { uci ->
            val f = ChessRules.parseSquare(uci.substring(0, 2))
            val t = ChessRules.parseSquare(uci.substring(2, 4))
            if (f >= 0 && t >= 0) {
                val (x1, y1) = sqCenter(f, left, top, cell)
                val (x2, y2) = sqCenter(t, left, top, cell)
                ChessPieceRenderer.drawArrow(canvas, x1, y1, x2, y2, Color.argb(200, 239, 68, 68), cell * 0.10f)
            }
        }
        @Suppress("UNUSED_VARIABLE")
        val unusedRect = rect
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_UP) return true
        val g = boardGeometry()
        val left = g[0]; val top = g[1]; val side = g[2]; val cell = g[3]
        if (event.x < left || event.x > left + side || event.y < top || event.y > top + side) return false
        val col = ((event.x - left) / cell).toInt().coerceIn(0, 7)
        val row = ((event.y - top) / cell).toInt().coerceIn(0, 7)
        val file = if (flipped) 7 - col else col
        val rank = if (flipped) row else 7 - row
        val sq = ChessRules.sq(file, rank)

        squareTapListener?.let {
            it(sq)
            return true
        }
        if (!interactive) return false

        val matched = legalFromSelected.firstOrNull { it.to == sq && (it.promo == 0 || it.promo == 5) }
        if (matched != null) {
            selectedSq = -1
            legalFromSelected = emptyList()
            onMoveSelected?.invoke(matched)
            invalidate()
            return true
        }
        val p = position.board[sq]
        val isOwn = if (position.whiteToMove) ChessRules.isWhitePiece(p) else ChessRules.isBlackPiece(p)
        if (isOwn) {
            selectedSq = sq
            legalFromSelected = ChessRules.generateLegalMoves(position).filter { it.from == sq }
        } else {
            selectedSq = -1
            legalFromSelected = emptyList()
        }
        invalidate()
        return true
    }
}
