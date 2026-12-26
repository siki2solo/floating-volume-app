package com.example.floatingvolume.gamehub.games

import com.example.floatingvolume.gamehub.AchievementEngine
import com.example.floatingvolume.gamehub.GameJuice
import com.example.floatingvolume.gamehub.GameSynthAudio
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Pure-Kotlin Nonogram / Picross engine (zero android.* imports).
 * Supports 5x5 / 10x10 / 15x15 + Daily seeds + bundled pixel-art shapes.
 */
class NonogramEngine(
    val size: Int,
    val title: String,
    val target: BooleanArray
) {
    // 0 = empty, 1 = filled, 2 = crossed (X)
    val state = IntArray(size * size)
    var mistakes: Int = 0
        private set
    var solved: Boolean = false
        private set

    fun idx(r: Int, c: Int): Int = r * size + c

    fun reset() {
        state.fill(0); mistakes = 0; solved = false
    }

    fun rowClue(r: Int): List<Int> = computeLineClue((0 until size).map { target[idx(r, it)] })
    fun colClue(c: Int): List<Int> = computeLineClue((0 until size).map { target[idx(it, c)] })

    fun isRowSolved(r: Int): Boolean =
        (0 until size).all { c -> (state[idx(r, c)] == 1) == target[idx(r, c)] }

    fun isColSolved(c: Int): Boolean =
        (0 until size).all { r -> (state[idx(r, c)] == 1) == target[idx(r, c)] }

    /** Paint cell: fillMode=true paints Fill (1), false paints Cross (2). Returns true if mistake. */
    fun paint(r: Int, c: Int, fillMode: Boolean, checkMistakes: Boolean = true, autoCross: Boolean = true): Boolean {
        if (solved || r !in 0 until size || c !in 0 until size) return false
        val i = idx(r, c)
        val want = if (fillMode) 1 else 2
        if (state[i] == want) {
            state[i] = 0
            return false
        }
        var isMistake = false
        if (fillMode && checkMistakes && !target[i]) {
            mistakes++
            state[i] = 2
            isMistake = true
        } else {
            state[i] = want
        }
        if (autoCross) {
            if (isRowSolved(r)) {
                for (cc in 0 until size) if (!target[idx(r, cc)]) state[idx(r, cc)] = 2
            }
            if (isColSolved(c)) {
                for (rr in 0 until size) if (!target[idx(rr, c)]) state[idx(rr, c)] = 2
            }
        }
        if (checkWin()) solved = true
        return isMistake
    }

    fun checkWin(): Boolean {
        for (i in target.indices) {
            if (target[i] && state[i] != 1) return false
            if (!target[i] && state[i] == 1) return false
        }
        return true
    }

    companion object {
        fun computeLineClue(line: List<Boolean>): List<Int> {
            val out = ArrayList<Int>()
            var run = 0
            for (b in line) {
                if (b) run++
                else if (run > 0) { out.add(run); run = 0 }
            }
            if (run > 0) out.add(run)
            return if (out.isEmpty()) listOf(0) else out
        }

        private fun fromAscii(name: String, rows: List<String>): NonogramEngine {
            val n = rows.size
            val arr = BooleanArray(n * n)
            for (r in 0 until n) for (c in 0 until n) arr[r * n + c] = rows[r][c] == '#'
            return NonogramEngine(n, name, arr)
        }

        val PACK_5X5: List<NonogramEngine> get() = listOf(
            fromAscii("Heart", listOf(".#.#.", "#####", "#####", ".###.", "..#..")),
            fromAscii("Diamond", listOf("..#..", ".###.", "#####", ".###.", "..#..")),
            fromAscii("Anchor", listOf("..#..", ".###.", "..#..", "#.#.#", ".###.")),
            fromAscii("Cup", listOf("#####", "#...#", ".###.", "..#..", ".###.")),
            fromAscii("Cross", listOf("..#..", "..#..", "#####", "..#..", "..#.."))
        )

        fun generate(size: Int, seed: Long = 0L): NonogramEngine {
            if (size == 5 && seed == 0L) return PACK_5X5.random()
            val rng = if (seed != 0L) Random(seed) else Random(System.nanoTime())
            val arr = BooleanArray(size * size)
            // Symmetric pixel-art pattern for pleasant visual shapes
            for (r in 0 until size) {
                for (c in 0 until (size + 1) / 2) {
                    val on = rng.nextFloat() < 0.56f
                    arr[r * size + c] = on
                    arr[r * size + (size - 1 - c)] = on
                }
            }
            // Guarantee non-empty grid
            if (arr.none { it }) arr[0] = true
            return NonogramEngine(size, "${size}x${size} Pattern", arr)
        }

        fun daily(yyyymmdd: Int = AchievementEngine.computeTodayYyyyMmDd()): NonogramEngine =
            generate(10, seed = AchievementEngine.computeDailySeed(yyyymmdd))
    }
}

class NonogramView(
    context: Context,
    private val darkMode: Boolean,
    private val onStateChanged: (NonogramEngine) -> Unit
) : View(context) {
    var engine: NonogramEngine = NonogramEngine.PACK_5X5.first()
        private set
    var fillMode: Boolean = true
    var mistakeCheck: Boolean = true

    private val juice = GameJuice()
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private var scaleFactor = 1f
    private var lastPaintKey = -1
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1f, 2.5f)
            invalidate(); return true
        }
    })

    fun startNew(newEngine: NonogramEngine) {
        engine = newEngine
        scaleFactor = 1f
        onStateChanged(engine)
        invalidate()
    }

    private fun metrics(): FloatArray {
        val marginRatio = if (engine.size >= 15) 0.28f else 0.24f
        val side = (min(width, height) - 16f * density) * scaleFactor
        val cluePad = side * marginRatio
        val cs = (side - cluePad) / engine.size
        val ox = (width - side) * 0.5f + cluePad
        val oy = (height - side) * 0.5f + cluePad
        return floatArrayOf(ox, oy, cs, cluePad)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) return true
        val m = metrics()
        val ox = m[0]; val oy = m[1]; val cs = m[2]
        val c = ((event.x - ox) / cs).toInt()
        val r = ((event.y - oy) / cs).toInt()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> lastPaintKey = -1
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> Unit
        }
        if ((event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) && r in 0 until engine.size && c in 0 until engine.size) {
            val key = r * 100 + c
            if (key != lastPaintKey) {
                lastPaintKey = key
                val err = engine.paint(r, c, fillMode, checkMistakes = mistakeCheck)
                if (err) {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.ReactFalse)
                    GameSynthAudio.vibrateIfEnabled(context, 40L)
                } else {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.CountdownTick)
                }
                if (engine.solved) {
                    juice.spawnConfetti(width * 0.5f, height * 0.35f, 34)
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Victory2048)
                }
                onStateChanged(engine)
                invalidate()
            }
            return true
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val m = metrics()
        val ox = m[0]; val oy = m[1]; val cs = m[2]; val cluePad = m[3]
        val bw = cs * engine.size
        textPaint.textSize = (cs * 0.36f).coerceIn(8f * density, 14f * density)

        // Row clues
        for (r in 0 until engine.size) {
            val solved = engine.isRowSolved(r)
            textPaint.color = if (solved) Color.parseColor("#475569") else (if (darkMode) Color.parseColor("#E2E8F0") else Color.parseColor("#0F172A"))
            val text = engine.rowClue(r).joinToString(" ")
            canvas.drawText(text, ox - cluePad * 0.5f, oy + (r + 0.65f) * cs, textPaint)
        }
        // Col clues
        for (c in 0 until engine.size) {
            val solved = engine.isColSolved(c)
            textPaint.color = if (solved) Color.parseColor("#475569") else (if (darkMode) Color.parseColor("#E2E8F0") else Color.parseColor("#0F172A"))
            val clues = engine.colClue(c)
            clues.forEachIndexed { idx, num ->
                val y = oy - (clues.size - idx - 0.2f) * (textPaint.textSize * 1.15f)
                canvas.drawText(num.toString(), ox + (c + 0.5f) * cs, y, textPaint)
            }
        }
        // Cells
        for (r in 0 until engine.size) {
            for (c in 0 until engine.size) {
                val x = ox + c * cs; val y = oy + r * cs
                val st = engine.state[engine.idx(r, c)]
                paint.color = when (st) {
                    1 -> Color.parseColor("#06B6D4")
                    else -> if (darkMode) Color.parseColor("#0F172A") else Color.parseColor("#F8FAFC")
                }
                canvas.drawRect(x + 1f, y + 1f, x + cs - 1f, y + cs - 1f, paint)
                if (st == 2) {
                    stroke.color = Color.parseColor("#64748B")
                    stroke.strokeWidth = 1.6f * density
                    val pad = cs * 0.28f
                    canvas.drawLine(x + pad, y + pad, x + cs - pad, y + cs - pad, stroke)
                    canvas.drawLine(x + cs - pad, y + pad, x + pad, y + cs - pad, stroke)
                }
            }
        }
        for (i in 0..engine.size) {
            val major = (i % 5 == 0)
            stroke.strokeWidth = if (major) 2f * density else 0.7f * density
            stroke.color = if (major) Color.parseColor("#06B6D4") else (if (darkMode) Color.parseColor("#1E293B") else Color.parseColor("#CBD5E1"))
            canvas.drawLine(ox + i * cs, oy, ox + i * cs, oy + bw, stroke)
            canvas.drawLine(ox, oy + i * cs, ox + bw, oy + i * cs, stroke)
        }
        juice.draw(canvas, density)
    }
}
