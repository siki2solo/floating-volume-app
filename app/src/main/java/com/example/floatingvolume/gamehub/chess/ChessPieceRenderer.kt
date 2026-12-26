package com.example.floatingvolume.gamehub.chess

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Procedural vector Chess piece & board palette renderer (0 PNGs, sharp at every DPI).
 * Supports 6 board palettes, 4 piece styles, arrows, and move-classification badges.
 */
object ChessPieceRenderer {

    data class BoardPalette(val id: String, val label: String, val light: Int, val dark: Int, val highlight: Int, val accent: Int)

    val PALETTES: List<BoardPalette> = listOf(
        BoardPalette("amoled_cyan", "AMOLED Cyan", Color.parseColor("#2A3447"), Color.parseColor("#111722"), Color.parseColor("#5506B6D4"), Color.parseColor("#06B6D4")),
        BoardPalette("wood", "Classic Wood", Color.parseColor("#F0D9B5"), Color.parseColor("#B58863"), Color.parseColor("#66F59E0B"), Color.parseColor("#D97706")),
        BoardPalette("green", "Tournament", Color.parseColor("#EEEED2"), Color.parseColor("#769656"), Color.parseColor("#66FACC15"), Color.parseColor("#10B981")),
        BoardPalette("ice", "Ice Slate", Color.parseColor("#E2E8F0"), Color.parseColor("#64748B"), Color.parseColor("#6638BDF8"), Color.parseColor("#0EA5E9")),
        BoardPalette("coral", "Coral", Color.parseColor("#FFE4E1"), Color.parseColor("#C26D6D"), Color.parseColor("#66FB7185"), Color.parseColor("#F43F5E")),
        BoardPalette("hc", "High Contrast", Color.parseColor("#FFFFFF"), Color.parseColor("#1E293B"), Color.parseColor("#8806B6D4"), Color.parseColor("#06B6D4"))
    )

    fun paletteById(id: String): BoardPalette = PALETTES.firstOrNull { it.id == id } ?: PALETTES.first()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    fun drawPiece(canvas: Canvas, piece: Int, cx: Float, cy: Float, size: Float, styleId: String = "staunton") {
        if (piece == ChessRules.EMPTY) return
        val white = ChessRules.isWhitePiece(piece)
        val glyph = when (ChessRules.pieceType(piece)) {
            1 -> "♟"
            2 -> "♞"
            3 -> "♝"
            4 -> "♜"
            5 -> "♛"
            6 -> "♚"
            else -> ""
        }
        val fillCol = when (styleId) {
            "minimal_cyan" -> if (white) Color.parseColor("#E0F2FE") else Color.parseColor("#0E7490")
            "hc" -> if (white) Color.WHITE else Color.BLACK
            else -> if (white) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        }
        val outCol = when (styleId) {
            "minimal_cyan" -> if (white) Color.parseColor("#06B6D4") else Color.parseColor("#67E8F9")
            "hc" -> if (white) Color.BLACK else Color.WHITE
            else -> if (white) Color.parseColor("#0F172A") else Color.parseColor("#94A3B8")
        }

        // Crisp Neo disc backing on neo/minimal_cyan modes
        if (styleId == "neo" || styleId == "minimal_cyan") {
            fillPaint.color = if (white) Color.argb(46, 255, 255, 255) else Color.argb(80, 0, 0, 0)
            canvas.drawCircle(cx, cy, size * 0.40f, fillPaint)
        }

        glyphPaint.textSize = size * 0.78f
        val fm = glyphPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f

        glyphPaint.style = Paint.Style.STROKE
        glyphPaint.strokeWidth = (size * 0.055f).coerceAtLeast(1.8f)
        glyphPaint.color = outCol
        canvas.drawText(glyph, cx, baseline, glyphPaint)

        glyphPaint.style = Paint.Style.FILL
        glyphPaint.color = fillCol
        canvas.drawText(glyph, cx, baseline, glyphPaint)
    }

    fun drawArrow(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, thickness: Float) {
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val head = thickness * 3.1f
        val endX = x2 - (cos(angle) * head * 0.65f).toFloat()
        val endY = y2 - (sin(angle) * head * 0.65f).toFloat()
        strokePaint.color = color
        strokePaint.strokeWidth = thickness
        strokePaint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(x1, y1, endX, endY, strokePaint)

        val p = Path().apply {
            moveTo(x2, y2)
            lineTo((x2 - head * cos(angle - 0.52)).toFloat(), (y2 - head * sin(angle - 0.52)).toFloat())
            lineTo((x2 - head * cos(angle + 0.52)).toFloat(), (y2 - head * sin(angle + 0.52)).toFloat())
            close()
        }
        fillPaint.color = color
        canvas.drawPath(p, fillPaint)
    }

    fun drawBadge(canvas: Canvas, x: Float, y: Float, radius: Float, text: String, hexColor: String) {
        fillPaint.color = Color.parseColor(hexColor)
        canvas.drawCircle(x, y, radius, fillPaint)
        glyphPaint.style = Paint.Style.FILL
        glyphPaint.color = Color.WHITE
        glyphPaint.textSize = radius * 1.15f
        val fm = glyphPaint.fontMetrics
        canvas.drawText(text, x, y - (fm.ascent + fm.descent) * 0.5f, glyphPaint)
    }
}
