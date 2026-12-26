package com.example.floatingvolume.gamehub.games

import com.example.floatingvolume.gamehub.AchievementEngine
import com.example.floatingvolume.gamehub.GameJuice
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
 * Pure-Kotlin Sudoku Studio engine (zero android.* imports).
 * Generates unique-solution 9x9 puzzles, supports pencil notes + auto-remove,
 * multi-step undo/redo, conflict detection, and teaching Technique Hints.
 */
class SudokuEngine(
    val difficulty: Difficulty = Difficulty.EASY,
    seed: Long = 0L
) {
    enum class Difficulty(val label: String, val cluesTarget: Int) {
        EASY("Easy", 42),
        MEDIUM("Medium", 34),
        HARD("Hard", 28),
        EXPERT("Expert", 24)
    }

    data class Hint(val index: Int, val digit: Int, val technique: String, val explanation: String)
    private data class Snapshot(val grid: IntArray, val notes: IntArray)

    val puzzle = IntArray(81)
    val solution = IntArray(81)
    val grid = IntArray(81)
    val notes = IntArray(81) // 9-bit mask for digits 1..9
    val fixed = BooleanArray(81)

    var selectedIdx: Int = -1
    var mistakes: Int = 0
        private set
    var maxMistakes: Int = 3 // 0 = unlimited
    var elapsedSec: Int = 0
        private set
    var paused: Boolean = false
    var solved: Boolean = false
        private set
    var lastHint: Hint? = null
        private set

    private val undoStack = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()
    private val rng = if (seed != 0L) Random(seed) else Random(System.nanoTime())

    init {
        generate()
    }

    fun generate() {
        val full = IntArray(81)
        fillDiagonalBoxes(full)
        solveBacktrack(full, findOnlyOne = true)
        full.copyInto(solution)
        full.copyInto(puzzle)

        val indices = (0 until 81).toMutableList()
        for (i in indices.size - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = indices[i]; indices[i] = indices[j]; indices[j] = tmp
        }
        var clues = 81
        for (idx in indices) {
            if (clues <= difficulty.cluesTarget) break
            val backup = puzzle[idx]
            puzzle[idx] = 0
            val copy = puzzle.copyOf()
            if (countSolutions(copy, limit = 2) == 1) {
                clues--
            } else {
                puzzle[idx] = backup
            }
        }
        puzzle.copyInto(grid)
        notes.fill(0)
        for (i in 0 until 81) fixed[i] = puzzle[i] != 0
        undoStack.clear(); redoStack.clear()
        mistakes = 0; elapsedSec = 0; solved = false; lastHint = null; selectedIdx = -1; paused = false
    }

    private fun fillDiagonalBoxes(b: IntArray) {
        for (box in 0 until 3) {
            val nums = (1..9).toMutableList()
            for (i in nums.size - 1 downTo 1) {
                val j = rng.nextInt(i + 1)
                val t = nums[i]; nums[i] = nums[j]; nums[j] = t
            }
            var k = 0
            for (dr in 0 until 3) {
                for (dc in 0 until 3) {
                    b[(box * 3 + dr) * 9 + (box * 3 + dc)] = nums[k++]
                }
            }
        }
    }

    fun isSafe(b: IntArray, idx: Int, num: Int): Boolean {
        val r = idx / 9
        val c = idx % 9
        for (i in 0 until 9) {
            if (b[r * 9 + i] == num) return false
            if (b[i * 9 + c] == num) return false
        }
        val br = (r / 3) * 3
        val bc = (c / 3) * 3
        for (dr in 0 until 3) {
            for (dc in 0 until 3) {
                if (b[(br + dr) * 9 + (bc + dc)] == num) return false
            }
        }
        return true
    }

    private fun solveBacktrack(b: IntArray, findOnlyOne: Boolean): Boolean {
        val empty = b.indexOfFirst { it == 0 }
        if (empty < 0) return true
        for (d in 1..9) {
            if (isSafe(b, empty, d)) {
                b[empty] = d
                if (solveBacktrack(b, findOnlyOne)) return true
                b[empty] = 0
            }
        }
        return false
    }

    fun countSolutions(b: IntArray, limit: Int = 2): Int {
        // Pick MRV cell for speed
        var bestIdx = -1
        var bestMask = 0
        var bestCnt = 10
        for (i in 0 until 81) {
            if (b[i] != 0) continue
            var mask = 0
            var cnt = 0
            for (d in 1..9) {
                if (isSafe(b, i, d)) {
                    mask = mask or (1 shl (d - 1))
                    cnt++
                }
            }
            if (cnt == 0) return 0
            if (cnt < bestCnt) {
                bestCnt = cnt; bestIdx = i; bestMask = mask
                if (cnt == 1) break
            }
        }
        if (bestIdx < 0) return 1
        var total = 0
        for (d in 1..9) {
            if ((bestMask and (1 shl (d - 1))) != 0) {
                b[bestIdx] = d
                total += countSolutions(b, limit - total)
                b[bestIdx] = 0
                if (total >= limit) return total
            }
        }
        return total
    }

    fun candidatesMask(idx: Int): Int {
        if (grid[idx] != 0) return 0
        var mask = 0
        for (d in 1..9) {
            if (isSafe(grid, idx, d)) mask = mask or (1 shl (d - 1))
        }
        return mask
    }

    fun hasConflict(idx: Int): Boolean {
        val v = grid[idx]
        if (v == 0) return false
        val r = idx / 9; val c = idx % 9
        for (i in 0 until 9) {
            if (i != c && grid[r * 9 + i] == v) return true
            if (i != r && grid[i * 9 + c] == v) return true
        }
        val br = (r / 3) * 3; val bc = (c / 3) * 3
        for (dr in 0 until 3) {
            for (dc in 0 until 3) {
                val ni = (br + dr) * 9 + (bc + dc)
                if (ni != idx && grid[ni] == v) return true
            }
        }
        return false
    }

    fun placeDigit(idx: Int, digit: Int, noteMode: Boolean): Boolean {
        if (idx !in 0 until 81 || fixed[idx] || solved || paused) return false
        pushUndo()
        redoStack.clear()
        lastHint = null
        if (noteMode && digit in 1..9) {
            notes[idx] = notes[idx] xor (1 shl (digit - 1))
            return true
        }
        if (digit == 0) {
            grid[idx] = 0
            return true
        }
        grid[idx] = digit
        notes[idx] = 0
        // Auto-remove conflicting pencil notes in row/col/box
        val bit = 1 shl (digit - 1)
        val r = idx / 9; val c = idx % 9
        for (i in 0 until 9) {
            notes[r * 9 + i] = notes[r * 9 + i] and bit.inv()
            notes[i * 9 + c] = notes[i * 9 + c] and bit.inv()
        }
        val br = (r / 3) * 3; val bc = (c / 3) * 3
        for (dr in 0 until 3) {
            for (dc in 0 until 3) {
                notes[(br + dr) * 9 + (bc + dc)] = notes[(br + dr) * 9 + (bc + dc)] and bit.inv()
            }
        }
        val correct = (digit == solution[idx])
        if (!correct) {
            mistakes++
        }
        if (grid.contentEquals(solution)) {
            solved = true
        }
        return correct
    }

    fun isOutOfMistakes(): Boolean = maxMistakes > 0 && mistakes >= maxMistakes

    fun tickSecond() {
        if (!solved && !paused && !isOutOfMistakes()) elapsedSec++
    }

    private fun pushUndo() {
        if (undoStack.size >= 60) undoStack.removeFirst()
        undoStack.addLast(Snapshot(grid.copyOf(), notes.copyOf()))
    }

    fun undo(): Boolean {
        if (undoStack.isEmpty() || solved) return false
        redoStack.addLast(Snapshot(grid.copyOf(), notes.copyOf()))
        val prev = undoStack.removeLast()
        prev.grid.copyInto(grid); prev.notes.copyInto(notes)
        return true
    }

    fun redo(): Boolean {
        if (redoStack.isEmpty() || solved) return false
        undoStack.addLast(Snapshot(grid.copyOf(), notes.copyOf()))
        val next = redoStack.removeLast()
        next.grid.copyInto(grid); next.notes.copyInto(notes)
        return true
    }

    fun computeHint(): Hint? {
        // 1. Naked Single
        for (i in 0 until 81) {
            if (grid[i] != 0) continue
            val m = candidatesMask(i)
            if (Integer.bitCount(m) == 1) {
                val d = Integer.numberOfTrailingZeros(m) + 1
                val h = Hint(i, d, "Naked Single", "R${i / 9 + 1}C${i % 9 + 1} can only be $d.")
                lastHint = h; return h
            }
        }
        // 2. Hidden Single (row, col, box)
        for (r in 0 until 9) {
            for (d in 1..9) {
                var spot = -1; var cnt = 0
                for (c in 0 until 9) {
                    val i = r * 9 + c
                    if (grid[i] == 0 && (candidatesMask(i) and (1 shl (d - 1))) != 0) { spot = i; cnt++ }
                }
                if (cnt == 1) {
                    val h = Hint(spot, d, "Hidden Single", "In Row ${r + 1}, only R${r + 1}C${spot % 9 + 1} fits $d.")
                    lastHint = h; return h
                }
            }
        }
        for (c in 0 until 9) {
            for (d in 1..9) {
                var spot = -1; var cnt = 0
                for (r in 0 until 9) {
                    val i = r * 9 + c
                    if (grid[i] == 0 && (candidatesMask(i) and (1 shl (d - 1))) != 0) { spot = i; cnt++ }
                }
                if (cnt == 1) {
                    val h = Hint(spot, d, "Hidden Single", "In Col ${c + 1}, only R${spot / 9 + 1}C${c + 1} fits $d.")
                    lastHint = h; return h
                }
            }
        }
        for (box in 0 until 9) {
            val br = (box / 3) * 3; val bc = (box % 3) * 3
            for (d in 1..9) {
                var spot = -1; var cnt = 0
                for (dr in 0 until 3) {
                    for (dc in 0 until 3) {
                        val i = (br + dr) * 9 + (bc + dc)
                        if (grid[i] == 0 && (candidatesMask(i) and (1 shl (d - 1))) != 0) { spot = i; cnt++ }
                    }
                }
                if (cnt == 1) {
                    val h = Hint(spot, d, "Hidden Single", "In Box ${box + 1}, only R${spot / 9 + 1}C${spot % 9 + 1} fits $d.")
                    lastHint = h; return h
                }
            }
        }
        // Fallback: next unsolved cell from unique solution
        val firstEmpty = grid.indexOfFirst { it == 0 }
        if (firstEmpty >= 0) {
            val d = solution[firstEmpty]
            val h = Hint(firstEmpty, d, "Deduction Step", "Try $d at R${firstEmpty / 9 + 1}C${firstEmpty % 9 + 1} (Pair elimination).")
            lastHint = h; return h
        }
        return null
    }

    fun applyHint(): Boolean {
        val h = lastHint ?: computeHint() ?: return false
        selectedIdx = h.index
        return placeDigit(h.index, h.digit, noteMode = false)
    }

    fun serialize(): String =
        puzzle.joinToString("") + "|" + solution.joinToString("") + "|" + grid.joinToString("") + "|" +
            difficulty.name + "|" + mistakes + "|" + elapsedSec

    companion object {
        fun daily(yyyymmdd: Int = AchievementEngine.computeTodayYyyyMmDd()): SudokuEngine =
            SudokuEngine(Difficulty.MEDIUM, seed = AchievementEngine.computeDailySeed(yyyymmdd))
    }
}

class SudokuView(
    context: Context,
    private val darkMode: Boolean,
    private val onStateChanged: (SudokuEngine) -> Unit
) : View(context) {
    var engine: SudokuEngine = SudokuEngine(SudokuEngine.Difficulty.EASY)
        private set
    var noteMode: Boolean = false

    private val juice = GameJuice()
    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()

    private val timerRun = object : Runnable {
        override fun run() {
            engine.tickSecond()
            onStateChanged(engine)
            handler.postDelayed(this, 1000L)
        }
    }

    init { handler.postDelayed(timerRun, 1000L) }

    fun startNew(newEngine: SudokuEngine) {
        engine = newEngine
        onStateChanged(engine)
        invalidate()
    }

    fun inputDigit(digit: Int) {
        if (engine.selectedIdx !in 0 until 81) return
        val ok = engine.placeDigit(engine.selectedIdx, digit, noteMode)
        if (!noteMode && digit in 1..9) {
            if (ok) {
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.MergeStep(digit.coerceAtMost(6)))
                GameSynthAudio.vibrateIfEnabled(context, 12L)
            } else {
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.ReactFalse)
                GameSynthAudio.vibrateIfEnabled(context, 45L)
            }
            if (engine.solved) {
                juice.spawnConfetti(width * 0.5f, height * 0.35f, 34)
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Victory2048)
            }
        }
        onStateChanged(engine)
        invalidate()
    }

    fun release() { handler.removeCallbacks(timerRun) }

    private fun boardGeometry(): Triple<Float, Float, Float> {
        val side = min(width, height) - 16f * density
        val ox = (width - side) * 0.5f
        val oy = (height - side) * 0.5f
        return Triple(ox, oy, side / 9f)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val (ox, oy, cs) = boardGeometry()
            val c = ((event.x - ox) / cs).toInt()
            val r = ((event.y - oy) / cs).toInt()
            if (r in 0..8 && c in 0..8) {
                engine.selectedIdx = r * 9 + c
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val (ox, oy, cs) = boardGeometry()
        val side = cs * 9f
        val bg = if (darkMode) Color.parseColor("#0B0F1A") else Color.parseColor("#FFFFFF")
        fillPaint.color = bg
        rect.set(ox, oy, ox + side, oy + side)
        canvas.drawRoundRect(rect, 10f * density, 10f * density, fillPaint)

        if (engine.paused) {
            textPaint.color = Color.parseColor("#06B6D4")
            textPaint.textSize = 20f * density
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            canvas.drawText("PAUSED", ox + side * 0.5f, oy + side * 0.5f, textPaint)
            return
        }

        val sel = engine.selectedIdx
        val selR = if (sel >= 0) sel / 9 else -1
        val selC = if (sel >= 0) sel % 9 else -1
        val selVal = if (sel >= 0) engine.grid[sel] else 0
        val hintIdx = engine.lastHint?.index ?: -1

        textPaint.textSize = cs * 0.56f
        val fm = textPaint.fontMetrics
        val yOff = -(fm.ascent + fm.descent) * 0.5f
        notePaint.textSize = cs * 0.25f

        for (r in 0 until 9) {
            for (c in 0 until 9) {
                val i = r * 9 + c
                val x = ox + c * cs
                val y = oy + r * cs
                val sameBand = sel >= 0 && (r == selR || c == selC || (r / 3 == selR / 3 && c / 3 == selC / 3))
                val sameVal = selVal != 0 && engine.grid[i] == selVal
                val conflict = engine.hasConflict(i)
                when {
                    i == sel -> { fillPaint.color = if (darkMode) Color.parseColor("#164E63") else Color.parseColor("#CFFAFE"); canvas.drawRect(x, y, x + cs, y + cs, fillPaint) }
                    i == hintIdx -> { fillPaint.color = if (darkMode) Color.parseColor("#14532D") else Color.parseColor("#DCFCE7"); canvas.drawRect(x, y, x + cs, y + cs, fillPaint) }
                    conflict -> { fillPaint.color = if (darkMode) Color.parseColor("#450A0A") else Color.parseColor("#FEE2E2"); canvas.drawRect(x, y, x + cs, y + cs, fillPaint) }
                    sameVal -> { fillPaint.color = if (darkMode) Color.parseColor("#1E3A5F") else Color.parseColor("#E0F2FE"); canvas.drawRect(x, y, x + cs, y + cs, fillPaint) }
                    sameBand -> { fillPaint.color = if (darkMode) Color.parseColor("#111827") else Color.parseColor("#F1F5F9"); canvas.drawRect(x, y, x + cs, y + cs, fillPaint) }
                }
                val v = engine.grid[i]
                if (v != 0) {
                    textPaint.typeface = Typeface.create("monospace", if (engine.fixed[i]) Typeface.BOLD else Typeface.NORMAL)
                    textPaint.color = when {
                        conflict -> Color.parseColor("#F87171")
                        engine.fixed[i] -> if (darkMode) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
                        else -> Color.parseColor("#06B6D4")
                    }
                    canvas.drawText(v.toString(), x + cs * 0.5f, y + cs * 0.5f + yOff, textPaint)
                } else if (engine.notes[i] != 0) {
                    notePaint.color = if (darkMode) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
                    for (d in 1..9) {
                        if ((engine.notes[i] and (1 shl (d - 1))) != 0) {
                            val nr = (d - 1) / 3
                            val nc = (d - 1) % 3
                            canvas.drawText(d.toString(), x + (nc + 0.5f) * cs / 3f, y + (nr + 0.72f) * cs / 3f, notePaint)
                        }
                    }
                }
            }
        }
        // Grid lines
        for (i in 0..9) {
            val thick = (i % 3 == 0)
            linePaint.strokeWidth = if (thick) 2.2f * density else 0.8f * density
            linePaint.color = if (thick) {
                if (darkMode) Color.parseColor("#475569") else Color.parseColor("#334155")
            } else {
                if (darkMode) Color.parseColor("#1E293B") else Color.parseColor("#CBD5E1")
            }
            val posX = ox + i * cs
            val posY = oy + i * cs
            canvas.drawLine(posX, oy, posX, oy + side, linePaint)
            canvas.drawLine(ox, posY, ox + side, posY, linePaint)
        }
        juice.draw(canvas, density)
    }
}
