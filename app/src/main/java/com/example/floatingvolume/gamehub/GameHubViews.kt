package com.example.floatingvolume.gamehub

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

/**
/**
 * Pure-Kotlin 2048 game engine (supports 4x4 Classic & 5x5 Mega + 5-step undo + move metadata for Choreographer animation).
 */
class Game2048Engine(
    private val rng: (Int) -> Int = { bound -> Random.nextInt(bound) },
    val gridSize: Int = 4
) {
    enum class Direction { LEFT, RIGHT, UP, DOWN }

    data class TileMove(val fromIdx: Int, val toIdx: Int, val value: Int, val merged: Boolean, val spawned: Boolean)
    private data class HistorySnapshot(val board: IntArray, val score: Int)

    private val cellCount = gridSize * gridSize

    var board: IntArray = IntArray(cellCount)
        private set
    var score: Int = 0
        private set
    var bestScore: Int = 0
        private set
    var canUndo: Boolean = false
        private set
    var gameOver: Boolean = false
        private set
    var lastMoves: List<TileMove> = emptyList()
        private set
    var lastMaxMergeValue: Int = 0
        private set

    private var undoBoard: IntArray = IntArray(cellCount)
    private var undoScore: Int = 0
    private val undoStack = ArrayDeque<HistorySnapshot>(5)

    init {
        require(gridSize in 4..5) { "Grid size must be 4 or 5" }
        reset(keepBest = true)
    }

    fun undoDepth(): Int = undoStack.size

    fun reset(keepBest: Boolean = true) {
        board = IntArray(cellCount)
        score = 0
        if (!keepBest) bestScore = 0
        canUndo = false
        undoBoard = IntArray(cellCount)
        undoScore = 0
        undoStack.clear()
        lastMoves = emptyList()
        lastMaxMergeValue = 0
        gameOver = false
        val movesOut = ArrayList<TileMove>(2)
        spawnRandomTile(movesOut)
        spawnRandomTile(movesOut)
        lastMoves = movesOut
    }

    fun setBoardForTest(cells: IntArray, scoreVal: Int = 0, bestVal: Int = 0) {
        require(cells.size == cellCount) { "Board must have $cellCount cells" }
        board = cells.copyOf()
        score = scoreVal.coerceAtLeast(0)
        bestScore = max(bestVal.coerceAtLeast(0), score)
        canUndo = false
        undoBoard = IntArray(cellCount)
        undoScore = 0
        undoStack.clear()
        lastMoves = emptyList()
        lastMaxMergeValue = 0
        gameOver = computeGameOver(board)
    }

    fun move(direction: Direction): Boolean {
        if (gameOver) return false
        val prevBoard = board.copyOf()
        val prevScore = score
        var gained = 0
        var maxMerged = 0
        val next = IntArray(cellCount)
        val moves = ArrayList<TileMove>(cellCount)

        for (i in 0 until gridSize) {
            val lineIndices = IntArray(gridSize) { j ->
                when (direction) {
                    Direction.LEFT -> i * gridSize + j
                    Direction.RIGHT -> i * gridSize + (gridSize - 1 - j)
                    Direction.UP -> j * gridSize + i
                    Direction.DOWN -> (gridSize - 1 - j) * gridSize + i
                }
            }
            val lineValues = IntArray(gridSize) { j -> board[lineIndices[j]] }
            val nonZero = ArrayList<Pair<Int, Int>>(gridSize) // idxInBoard to value
            for (j in 0 until gridSize) {
                if (lineValues[j] != 0) nonZero.add(lineIndices[j] to lineValues[j])
            }
            var read = 0
            var write = 0
            while (read < nonZero.size) {
                val targetBoardIdx = lineIndices[write]
                if (read + 1 < nonZero.size && nonZero[read].second == nonZero[read + 1].second) {
                    val mergedVal = nonZero[read].second * 2
                    next[targetBoardIdx] = mergedVal
                    gained += mergedVal
                    if (mergedVal > maxMerged) maxMerged = mergedVal
                    moves.add(TileMove(nonZero[read].first, targetBoardIdx, mergedVal, merged = true, spawned = false))
                    moves.add(TileMove(nonZero[read + 1].first, targetBoardIdx, mergedVal, merged = true, spawned = false))
                    write++
                    read += 2
                } else {
                    val v = nonZero[read].second
                    next[targetBoardIdx] = v
                    moves.add(TileMove(nonZero[read].first, targetBoardIdx, v, merged = false, spawned = false))
                    write++
                    read += 1
                }
            }
        }

        val changed = !next.contentEquals(prevBoard)
        if (!changed) return false

        if (undoStack.size >= 5) undoStack.removeFirst()
        undoStack.addLast(HistorySnapshot(prevBoard, prevScore))
        undoBoard = prevBoard
        undoScore = prevScore
        canUndo = true
        board = next
        score = prevScore + gained
        lastMaxMergeValue = maxMerged
        if (score > bestScore) bestScore = score
        spawnRandomTile(moves)
        lastMoves = moves
        gameOver = computeGameOver(board)
        return true
    }

    fun undo(): Boolean {
        if (undoStack.isNotEmpty()) {
            val snap = undoStack.removeLast()
            board = snap.board.copyOf()
            score = snap.score
            canUndo = undoStack.isNotEmpty()
            undoBoard = undoStack.lastOrNull()?.board ?: IntArray(cellCount)
            undoScore = undoStack.lastOrNull()?.score ?: 0
            lastMoves = emptyList()
            lastMaxMergeValue = 0
            gameOver = computeGameOver(board)
            return true
        }
        if (!canUndo) return false
        board = undoBoard.copyOf()
        score = undoScore
        canUndo = false
        lastMoves = emptyList()
        lastMaxMergeValue = 0
        gameOver = computeGameOver(board)
        return true
    }

    fun maxTile(): Int = board.maxOrNull() ?: 0

    fun serialize(): String {
        val boardCsv = board.joinToString(",")
        val undoCsv = undoBoard.joinToString(",")
        val hasUndoFlag = if (canUndo) 1 else 0
        return "v1|$score|$bestScore|$hasUndoFlag|$undoScore|$boardCsv|$undoCsv"
    }

    fun deserialize(raw: String?): Boolean {
        if (raw.isNullOrBlank()) {
            reset(keepBest = true)
            return false
        }
        val parts = raw.split("|")
        if (parts.size != 7 || parts[0] != "v1") {
            reset(keepBest = true)
            return false
        }
        val parsedScore = parts[1].toIntOrNull()
        val parsedBest = parts[2].toIntOrNull()
        val parsedHasUndo = parts[3].toIntOrNull()
        val parsedUndoScore = parts[4].toIntOrNull()
        val parsedBoard = parseBoardCsv(parts[5])
        val parsedUndoBoard = parseBoardCsv(parts[6])

        if (parsedScore == null || parsedScore < 0 ||
            parsedBest == null || parsedBest < 0 ||
            parsedHasUndo == null || (parsedHasUndo != 0 && parsedHasUndo != 1) ||
            parsedUndoScore == null || parsedUndoScore < 0 ||
            parsedBoard == null || parsedUndoBoard == null
        ) {
            reset(keepBest = true)
            return false
        }

        board = parsedBoard
        score = parsedScore
        bestScore = max(parsedBest, parsedScore)
        undoStack.clear()
        canUndo = parsedHasUndo == 1
        undoScore = parsedUndoScore
        undoBoard = parsedUndoBoard
        if (canUndo) {
            undoStack.addLast(HistorySnapshot(parsedUndoBoard, parsedUndoScore))
        }
        lastMoves = emptyList()
        lastMaxMergeValue = 0
        gameOver = computeGameOver(board)
        return true
    }

    private fun parseBoardCsv(csv: String): IntArray? {
        val tokens = csv.split(",")
        if (tokens.size != cellCount) return null
        val out = IntArray(cellCount)
        for (i in 0 until cellCount) {
            val v = tokens[i].toIntOrNull() ?: return null
            if (v < 0 || (v > 0 && !isPowerOfTwo(v))) return null
            out[i] = v
        }
        return out
    }

    private fun isPowerOfTwo(n: Int): Boolean = n > 0 && (n and (n - 1)) == 0

    private fun spawnRandomTile(movesOut: MutableList<TileMove>) {
        val empties = IntArray(cellCount)
        var n = 0
        for (i in 0 until cellCount) {
            if (board[i] == 0) empties[n++] = i
        }
        if (n == 0) return
        val pick = empties[rng(n).coerceIn(0, n - 1)]
        val value = if (rng(10) == 9) 4 else 2
        board[pick] = value
        movesOut.add(TileMove(pick, pick, value, merged = false, spawned = true))
    }

    private fun computeGameOver(cells: IntArray): Boolean {
        for (i in 0 until cellCount) {
            if (cells[i] == 0) return false
        }
        for (r in 0 until gridSize) {
            for (c in 0 until gridSize) {
                val v = cells[r * gridSize + c]
                if (c < gridSize - 1 && v == cells[r * gridSize + c + 1]) return false
                if (r < gridSize - 1 && v == cells[(r + 1) * gridSize + c]) return false
            }
        }
        return true
    }
}

/**
 * Pure-Kotlin Reaction Trainer state machine (zero android.* and zero org.json dependencies).
 */
class ReactionTrainerEngine {

    enum class State { IDLE, WAITING, READY, TOO_EARLY, RESULT }
    enum class TapOutcome { STARTED, FALSE_START, MEASURED, IGNORED }

    var state: State = State.IDLE
        private set
    var lastMs: Long? = null
        private set
    var bestMs: Long? = null
        private set
    var falseStartCount: Int = 0
        private set
    private val recentList = ArrayList<Long>(10)
    private var readyAtNanos: Long = 0L

    fun recentResults(): List<Long> = recentList.takeLast(5)
    fun allRecentResults(): List<Long> = recentList.toList()

    fun rollingAverageMs(): Long? {
        val lastFive = recentResults()
        if (lastFive.isEmpty()) return null
        return lastFive.sum() / lastFive.size
    }

    fun medianMs(): Long? {
        if (recentList.isEmpty()) return null
        val sorted = recentList.sorted()
        return sorted[sorted.size / 2]
    }

    fun tierLabel(): String {
        val ms = lastMs ?: bestMs ?: return "Ready"
        return when {
            ms < 190L -> "Lightning"
            ms < 250L -> "Crisp"
            ms < 330L -> "Solid"
            else -> "Steady"
        }
    }

    fun startRound(): State {
        state = State.WAITING
        readyAtNanos = 0L
        return state
    }

    fun onSignalShown(nowNanos: Long): State {
        if (state != State.WAITING) return state
        readyAtNanos = nowNanos
        state = State.READY
        return state
    }

    fun onTap(nowNanos: Long): TapOutcome {
        return when (state) {
            State.IDLE, State.TOO_EARLY, State.RESULT -> {
                startRound()
                TapOutcome.STARTED
            }
            State.WAITING -> {
                state = State.TOO_EARLY
                falseStartCount += 1
                readyAtNanos = 0L
                TapOutcome.FALSE_START
            }
            State.READY -> {
                val elapsedMs = ((nowNanos - readyAtNanos) / 1_000_000L).coerceAtLeast(1L)
                lastMs = elapsedMs
                val curBest = bestMs
                if (curBest == null || elapsedMs < curBest) {
                    bestMs = elapsedMs
                }
                if (recentList.size >= 10) {
                    recentList.removeAt(0)
                }
                recentList.add(elapsedMs)
                state = State.RESULT
                readyAtNanos = 0L
                TapOutcome.MEASURED
            }
        }
    }

    fun cancelRound() {
        state = State.IDLE
        readyAtNanos = 0L
    }

    fun resetStats() {
        state = State.IDLE
        lastMs = null
        bestMs = null
        falseStartCount = 0
        recentList.clear()
        readyAtNanos = 0L
    }

    fun serialize(): String {
        val bestStr = bestMs?.toString() ?: ""
        val listStr = recentList.joinToString(",")
        return "v1|$bestStr|$listStr|$falseStartCount"
    }

    fun deserialize(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val parts = raw.split("|")
        if ((parts.size != 3 && parts.size != 4) || parts[0] != "v1") return false
        val parsedBest = if (parts[1].isBlank()) null else parts[1].toLongOrNull()?.takeIf { it > 0L }
        val parsedRecent = if (parts[2].isBlank()) {
            emptyList()
        } else {
            parts[2].split(",").mapNotNull { it.toLongOrNull()?.takeIf { v -> v > 0L } }.takeLast(10)
        }
        falseStartCount = if (parts.size == 4) parts[3].toIntOrNull()?.coerceAtLeast(0) ?: 0 else 0
        bestMs = parsedBest
        recentList.clear()
        recentList.addAll(parsedRecent)
        if (recentList.isNotEmpty()) {
            lastMs = recentList.last()
        }
        return true
    }
}

/**
 * Pure-Kotlin Gaming quick-toggle preset save/restore state machine (zero android.* dependencies).
 */
object GameHubPreferencesLogic {

    const val GAMING_PRESET_ID = "gaming"
    const val GAMING_DEFAULT_COLOR_HEX = "#06B6D4"
    const val FALLBACK_PRESET_ID = "custom"

    data class ToggleState(
        val gamingActive: Boolean,
        val activePresetId: String,
        val savedPreviousPresetId: String
    )

    fun activateGaming(currentActiveId: String?, savedPrevId: String?, alreadyActive: Boolean): ToggleState {
        val cleanActive = currentActiveId?.trim().orEmpty().ifEmpty { FALLBACK_PRESET_ID }
        val cleanPrev = savedPrevId?.trim().orEmpty()
        // Idempotent when already active: never clobber the original pre-gaming preset ID with "gaming".
        val preservedPrev = if (alreadyActive || cleanActive == GAMING_PRESET_ID) {
            if (cleanPrev.isNotEmpty() && cleanPrev != GAMING_PRESET_ID) cleanPrev else FALLBACK_PRESET_ID
        } else {
            cleanActive
        }
        return ToggleState(
            gamingActive = true,
            activePresetId = GAMING_PRESET_ID,
            savedPreviousPresetId = preservedPrev
        )
    }

    fun deactivateGaming(savedPrevId: String?): ToggleState {
        val restoreId = savedPrevId?.trim().orEmpty()
            .takeIf { it.isNotEmpty() && it != GAMING_PRESET_ID }
            ?: FALLBACK_PRESET_ID
        return ToggleState(
            gamingActive = false,
            activePresetId = restoreId,
            savedPreviousPresetId = restoreId
        )
    }

    fun toggleGaming(currentActiveId: String?, savedPrevId: String?, currentlyActive: Boolean): ToggleState {
        return if (currentlyActive || currentActiveId == GAMING_PRESET_ID) {
            deactivateGaming(savedPrevId)
        } else {
            activateGaming(currentActiveId, savedPrevId, alreadyActive = false)
        }
    }
}

/**
 * Multi-touch velocity ribbon tracer, Hz sparkline & Dead-Pixel color cycler canvas view.
 */
@SuppressLint("ViewConstructor")
class TouchTestView(
    context: Context,
    private var darkMode: Boolean,
    private val onStatsUpdated: (activePointers: Int, estHz: Int, refreshHz: Int) -> Unit,
    private val onDeadPixelModeChanged: (Boolean) -> Unit
) : View(context) {

    private data class TrailPt(val x: Float, val y: Float)
    private data class PointerPoint(
        val id: Int,
        var x: Float,
        var y: Float,
        val trail: ArrayDeque<TrailPt> = ArrayDeque(16)
    )

    private val pointers = LinkedHashMap<Int, PointerPoint>()
    private val hzSamples = ArrayDeque<Int>(30)
    private var maxPointersSeen = 0

    private val pointerColors = intArrayOf(
        Color.parseColor("#06B6D4"),
        Color.parseColor("#10B981"),
        Color.parseColor("#F59E0B"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#3B82F6"),
        Color.parseColor("#A855F7")
    )
    private val deadPixelColors = intArrayOf(
        Color.BLACK,
        Color.WHITE,
        Color.RED,
        Color.GREEN,
        Color.BLUE,
        Color.parseColor("#808080")
    )
    private val deadPixelNames = arrayOf("Black", "White", "Red", "Green", "Blue", "Gray")

    private var deadPixelMode = false
    private var deadPixelIndex = 0
    private var showDeadPixelHint = false
    private var lastEventNanos = 0L
    private var estimatedTouchHz = 0
    private val hideHintRunnable = Runnable {
        showDeadPixelHint = false
        invalidate()
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillRect = RectF()

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun isDeadPixelMode(): Boolean = deadPixelMode

    fun setDeadPixelMode(enabled: Boolean) {
        if (deadPixelMode == enabled) return
        deadPixelMode = enabled
        pointers.clear()
        removeCallbacks(hideHintRunnable)
        if (enabled) {
            deadPixelIndex = 0
            showDeadPixelHint = true
            postDelayed(hideHintRunnable, 2_400L)
        } else {
            showDeadPixelHint = false
        }
        onDeadPixelModeChanged(enabled)
        invalidate()
    }

    fun queryRefreshRateHz(): Int {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
        }
        return (display?.refreshRate ?: 60f).roundToInt().coerceAtLeast(30)
    }

    fun queryResolutionLabel(): String {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return "—"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            "${b.width()}×${b.height()}"
        } else {
            val p = android.graphics.Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay?.getRealSize(p)
            "${p.x}×${p.y}"
        }
    }

    fun release() {
        removeCallbacks(hideHintRunnable)
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (deadPixelMode) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                deadPixelIndex = (deadPixelIndex + 1) % deadPixelColors.size
                invalidate()
            }
            return true
        }

        val nowNanos = SystemClock.elapsedRealtimeNanos()
        if (event.actionMasked == MotionEvent.ACTION_MOVE && lastEventNanos > 0L) {
            val dtNs = nowNanos - lastEventNanos
            if (dtNs in 500_000L..100_000_000L) {
                val instantHz = (1_000_000_000L / dtNs).toInt().coerceIn(30, 1000)
                estimatedTouchHz = if (estimatedTouchHz == 0) instantHz else ((estimatedTouchHz * 3 + instantHz) / 4)
                if (hzSamples.size >= 30) hzSamples.removeFirst()
                hzSamples.addLast(estimatedTouchHz)
            }
        }
        lastEventNanos = nowNanos

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val pt = PointerPoint(id, event.getX(idx), event.getY(idx))
                pt.trail.addLast(TrailPt(pt.x, pt.y))
                pointers[id] = pt
                if (pointers.size > maxPointersSeen) maxPointersSeen = pointers.size
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val nx = event.getX(i)
                    val ny = event.getY(i)
                    val pt = pointers[id]
                    if (pt != null) {
                        pt.x = nx
                        pt.y = ny
                        if (pt.trail.size >= 16) pt.trail.removeFirst()
                        pt.trail.addLast(TrailPt(nx, ny))
                    } else {
                        val np = PointerPoint(id, nx, ny)
                        np.trail.addLast(TrailPt(nx, ny))
                        pointers[id] = np
                    }
                }
                if (pointers.size > maxPointersSeen) maxPointersSeen = pointers.size
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val id = event.getPointerId(event.actionIndex)
                pointers.remove(id)
                if (pointers.isEmpty()) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                pointers.clear()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        onStatsUpdated(pointers.size, estimatedTouchHz, queryRefreshRateHz())
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        if (deadPixelMode) {
            canvas.drawColor(deadPixelColors[deadPixelIndex])
            if (showDeadPixelHint) {
                val hint = "${deadPixelNames[deadPixelIndex]} · Tap to cycle · Back to exit"
                textPaint.textSize = 12f * density
                val tw = textPaint.measureText(hint)
                val padX = 14f * density
                val padY = 8f * density
                val cx = width * 0.5f
                val cy = height - 42f * density
                pillRect.set(cx - tw * 0.5f - padX, cy - 12f * density - padY, cx + tw * 0.5f + padX, cy + 8f * density + padY)
                pillPaint.color = Color.argb(190, 14, 14, 18)
                canvas.drawRoundRect(pillRect, 16f * density, 16f * density, pillPaint)
                textPaint.color = Color.WHITE
                canvas.drawText(hint, cx, cy, textPaint)
            }
            return
        }

        // Background + subtle crosshair grid
        canvas.drawColor(Color.parseColor(if (darkMode) "#05070B" else "#F1F5F9"))
        linePaint.strokeWidth = 1f * density
        linePaint.color = Color.parseColor(if (darkMode) "#151A25" else "#E2E8F0")
        val step = 44f * density
        var gx = step
        while (gx < width) {
            canvas.drawLine(gx, 0f, gx, height.toFloat(), linePaint)
            gx += step
        }
        var gy = step
        while (gy < height) {
            canvas.drawLine(0f, gy, width.toFloat(), gy, linePaint)
            gy += step
        }

        // Live Hz Sparkline + Max Fingers pill in top bar
        if (hzSamples.isNotEmpty() || maxPointersSeen > 0) {
            val boxW = 144f * density
            val boxH = 26f * density
            pillRect.set(10f * density, 10f * density, 10f * density + boxW, 10f * density + boxH)
            pillPaint.color = Color.argb(180, if (darkMode) 14 else 255, if (darkMode) 14 else 255, if (darkMode) 18 else 255)
            canvas.drawRoundRect(pillRect, 8f * density, 8f * density, pillPaint)
            val maxHz = (hzSamples.maxOrNull() ?: 120).coerceAtLeast(120).toFloat()
            val barW = 2.6f * density
            var sx = pillRect.left + 8f * density
            for (hz in hzSamples) {
                val frac = (hz / maxHz).coerceIn(0.1f, 1f)
                val barH = (boxH - 8f * density) * frac
                linePaint.color = Color.parseColor("#06B6D4")
                linePaint.strokeWidth = barW
                canvas.drawLine(sx, pillRect.bottom - 4f * density, sx, pillRect.bottom - 4f * density - barH, linePaint)
                sx += barW + 1.4f * density
            }
            val rightLabel = "MAX ${maxPointersSeen}pt"
            textPaint.textSize = 10f * density
            val rw = textPaint.measureText(rightLabel) + 16f * density
            pillRect.set(width - 10f * density - rw, 10f * density, width - 10f * density, 10f * density + boxH)
            canvas.drawRoundRect(pillRect, 8f * density, 8f * density, pillPaint)
            textPaint.color = Color.parseColor("#10B981")
            canvas.drawText(rightLabel, pillRect.centerX(), pillRect.centerY() + 3.5f * density, textPaint)
        }

        if (pointers.isEmpty()) {
            textPaint.textSize = 13f * density
            textPaint.color = Color.parseColor(if (darkMode) "#64748B" else "#475569")
            canvas.drawText("Touch with 1 or more fingers to test", width * 0.5f, height * 0.5f, textPaint)
            textPaint.textSize = 11f * density
            canvas.drawText(
                "${queryRefreshRateHz()} Hz · ${queryResolutionLabel()}",
                width * 0.5f,
                height * 0.5f + 22f * density,
                textPaint
            )
            return
        }

        for (pt in pointers.values) {
            val c = pointerColors[abs(pt.id) % pointerColors.size]
            // Velocity ribbon trail
            if (pt.trail.size >= 2) {
                var prev: TrailPt? = null
                var idx = 0
                val n = pt.trail.size
                for (cur in pt.trail) {
                    if (prev != null) {
                        val f = idx.toFloat() / n.toFloat()
                        linePaint.strokeWidth = (2f + 7f * f) * density
                        linePaint.color = Color.argb((175 * f).roundToInt(), Color.red(c), Color.green(c), Color.blue(c))
                        canvas.drawLine(prev.x, prev.y, cur.x, cur.y, linePaint)
                    }
                    prev = cur
                    idx++
                }
            }

            linePaint.strokeWidth = 1.2f * density
            linePaint.color = Color.argb(95, Color.red(c), Color.green(c), Color.blue(c))
            canvas.drawLine(0f, pt.y, width.toFloat(), pt.y, linePaint)
            canvas.drawLine(pt.x, 0f, pt.x, height.toFloat(), linePaint)

            ringPaint.strokeWidth = 3f * density
            ringPaint.color = c
            canvas.drawCircle(pt.x, pt.y, 28f * density, ringPaint)
            dotPaint.color = c
            canvas.drawCircle(pt.x, pt.y, 6f * density, dotPaint)

            textPaint.textSize = 11f * density
            textPaint.color = if (darkMode) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
            val label = "P${pt.id + 1} (${pt.x.roundToInt()},${pt.y.roundToInt()})"
            canvas.drawText(label, pt.x.coerceIn(60f * density, width - 60f * density), max(46f * density, pt.y - 36f * density), textPaint)
        }
    }
}

/**
 * Choreographer-animated Canvas 2048 board view supporting 4x4 Classic & 5x5 Mega,
 * 5-step undo, merge particles, victory banner, API 29+ gesture exclusion rects, and Duress decoy mode.
 */
@SuppressLint("ViewConstructor")
class Game2048View(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStateChanged: (score: Int, best: Int, canUndo: Boolean, gameOver: Boolean) -> Unit
) : View(context), Choreographer.FrameCallback {

    private var engine = Game2048Engine(gridSize = 4)
    private var dailySeedActive = false
    private val juice = GameJuice()
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private var downX = 0f
    private var downY = 0f
    private var swipeHandled = false

    private var animProgress = 1f
    private var animActive = false
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    private var activeMoves: List<Game2048Engine.TileMove> = emptyList()
    private var victoryReached = false
    private var victoryDismissed = false

    private val boardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    init {
        val savedGrid = if (!readOnlyDecoy && prefs.getInt(KEY_2048_GRID_SIZE, 4) == 5) 5 else 4
        if (savedGrid == 5) {
            engine = Game2048Engine(gridSize = 5)
        }
        if (!readOnlyDecoy) {
            engine.deserialize(prefs.getString(stateKeyFor(engine.gridSize), null))
        }
        victoryReached = engine.maxTile() >= 2048
        victoryDismissed = victoryReached
        emitState()
    }

    fun gridSize(): Int = engine.gridSize
    fun isDailyMode(): Boolean = dailySeedActive

    fun startDailyChallenge(yyyymmdd: Int) {
        dailySeedActive = true
        val seed = AchievementEngine.computeDailySeed(yyyymmdd)
        val best = engine.bestScore
        engine = Game2048Engine(gridSize = engine.gridSize, rng = AchievementEngine.dailySeedRng(seed))
        if (!readOnlyDecoy && best > engine.bestScore) {
            engine.deserialize(null)
        }
        activeMoves = emptyList()
        animProgress = 0f
        animActive = true
        victoryReached = false
        victoryDismissed = false
        juice.clear()
        emitState()
        scheduleFrame()
        invalidate()
    }

    fun setGridSize(size: Int) {
        val target = if (size == 5) 5 else 4
        if (target == engine.gridSize) return
        dailySeedActive = false
        persistIfAllowed()
        if (!readOnlyDecoy) {
            prefs.edit().putInt(KEY_2048_GRID_SIZE, target).apply()
        }
        engine = Game2048Engine(gridSize = target)
        if (!readOnlyDecoy) {
            engine.deserialize(prefs.getString(stateKeyFor(target), null))
        }
        activeMoves = emptyList()
        animProgress = 1f
        animActive = false
        juice.clear()
        victoryReached = engine.maxTile() >= 2048
        victoryDismissed = victoryReached
        emitState()
        invalidate()
    }

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun undoMove() {
        if (engine.undo()) {
            activeMoves = emptyList()
            animProgress = 1f
            animActive = false
            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Swipe)
            GameSynthAudio.vibrateIfEnabled(context, 12L)
            persistIfAllowed()
            emitState()
            invalidate()
        }
    }

    fun restartGame() {
        if (dailySeedActive) {
            dailySeedActive = false
            engine = Game2048Engine(gridSize = engine.gridSize)
            if (!readOnlyDecoy) {
                engine.deserialize(prefs.getString(stateKeyFor(engine.gridSize), null))
            }
            engine.reset(keepBest = !readOnlyDecoy)
        } else {
            engine.reset(keepBest = !readOnlyDecoy)
        }
        activeMoves = engine.lastMoves
        animProgress = 0f
        animActive = true
        victoryReached = false
        victoryDismissed = false
        juice.clear()
        persistIfAllowed()
        emitState()
        scheduleFrame()
        invalidate()
    }

    fun saveNow() {
        persistIfAllowed()
    }

    fun release() {
        cancelFrame()
        juice.clear()
    }

    private fun stateKeyFor(size: Int): String = if (size == 5) KEY_2048_STATE_5X5 else KEY_2048_STATE

    private fun persistIfAllowed() {
        if (readOnlyDecoy || dailySeedActive) return
        prefs.edit().putString(stateKeyFor(engine.gridSize), engine.serialize()).apply()
    }

    private fun emitState() {
        onStateChanged(engine.score, engine.bestScore, engine.canUndo, engine.gameOver)
    }

    private fun scheduleFrame() {
        if (frameScheduled || !isAttachedToWindow) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun cancelFrame() {
        if (!frameScheduled) return
        Choreographer.getInstance().removeFrameCallback(this)
        frameScheduled = false
        lastFrameNanos = 0L
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (!isAttachedToWindow) return
        if (lastFrameNanos == 0L) lastFrameNanos = frameTimeNanos
        val dtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.050f)
        lastFrameNanos = frameTimeNanos

        if (animActive) {
            animProgress = (animProgress + dtSec / 0.12f).coerceAtMost(1f)
            if (animProgress >= 1f) {
                animActive = false
            }
        }
        juice.step(dtSec)
        invalidate()
        if (animActive || juice.hasActiveEffects()) {
            scheduleFrame()
        } else {
            lastFrameNanos = 0L
        }
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val size = if (h > 0 && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            min(w, h)
        } else {
            w
        }
        setMeasuredDimension(size, size)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateSystemGestureExclusionRects()
    }

    private fun updateSystemGestureExclusionRects() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val density = resources.displayMetrics.density
        val stripWidth = (36f * density).roundToInt().coerceAtMost(w / 4)
        val maxHeightPx = (200f * density).roundToInt()
        val rectHeight = min(h, maxHeightPx)
        val topPx = (h - rectHeight) / 2
        val bottomPx = topPx + rectHeight
        systemGestureExclusionRects = listOf(
            Rect(0, topPx, stripWidth, bottomPx),
            Rect((w - stripWidth).coerceAtLeast(0), topPx, w, bottomPx)
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val threshold = 24f * resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (victoryReached && !victoryDismissed) {
                    victoryDismissed = true
                    invalidate()
                    return true
                }
                downX = event.x
                downY = event.y
                swipeHandled = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (swipeHandled) return true
                val dx = event.x - downX
                val dy = event.y - downY
                if (max(abs(dx), abs(dy)) >= threshold) {
                    val dir = if (abs(dx) >= abs(dy)) {
                        if (dx > 0) Game2048Engine.Direction.RIGHT else Game2048Engine.Direction.LEFT
                    } else {
                        if (dy > 0) Game2048Engine.Direction.DOWN else Game2048Engine.Direction.UP
                    }
                    swipeHandled = true
                    if (engine.move(dir)) {
                        activeMoves = engine.lastMoves
                        animProgress = 0f
                        animActive = true
                        spawnMergeJuice(activeMoves)
                        if (engine.lastMaxMergeValue > 0) {
                            val tier = kotlin.math.log2(engine.lastMaxMergeValue.toDouble()).toInt()
                            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.MergeStep(tier))
                            GameSynthAudio.vibrateIfEnabled(context, 16L)
                        } else {
                            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Swipe)
                            GameSynthAudio.vibrateIfEnabled(context, 10L)
                        }
                        if (!victoryReached && engine.maxTile() >= 2048) {
                            victoryReached = true
                            victoryDismissed = false
                            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Victory2048)
                            juice.spawnConfetti(width * 0.5f, height * 0.4f, count = 32)
                        }
                        if (!readOnlyDecoy) {
                            val mx = engine.maxTile()
                            if (mx >= 1024 || engine.score >= 4000 || (dailySeedActive && engine.score >= 500) || engine.gameOver) {
                                AchievementStore.recordMetric(context, "2048", engine.score, mx, isDailySeed = dailySeedActive)
                            }
                            if (engine.gameOver && engine.score > 0) {
                                LeaderboardStore.submitScore(
                                    context = context,
                                    boardId = LeaderboardStore.BOARD_2048,
                                    score = engine.score,
                                    detail = if (dailySeedActive) "Daily ${engine.gridSize}x${engine.gridSize}" else "${engine.gridSize}x${engine.gridSize} max $mx",
                                    isDaily = dailySeedActive
                                )
                            }
                        }
                        persistIfAllowed()
                        emitState()
                        scheduleFrame()
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun spawnMergeJuice(moves: List<Game2048Engine.TileMove>) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val density = resources.displayMetrics.density
        val n = engine.gridSize
        val pad = 10f * density
        val gap = (if (n == 5) 6f else 8f) * density
        val boardLeft = (width - size) * 0.5f
        val boardTop = (height - size) * 0.5f
        val cellSize = (size - pad * 2f - gap * (n - 1)) / n

        val seenMerged = HashSet<Int>()
        for (m in moves) {
            if (!m.merged || !seenMerged.add(m.toIdx)) continue
            val r = m.toIdx / n
            val c = m.toIdx % n
            val cx = boardLeft + pad + c * (cellSize + gap) + cellSize * 0.5f
            val cy = boardTop + pad + r * (cellSize + gap) + cellSize * 0.5f
            val col = tileBackgroundColor(m.value, darkMode)
            juice.spawnBurst(cx, cy, col, count = 8, speedMin = 40f, speedMax = 140f, sizePx = 3.2f * density, gravity = 0f, lifeSec = 0.34f)
            if (m.value >= 16) {
                juice.spawnPopup(cx, cy - cellSize * 0.2f, "+${m.value}", Color.WHITE, scale = 0.88f, lifeSec = 0.55f)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val density = resources.displayMetrics.density
        val n = engine.gridSize
        val pad = 10f * density
        val gap = (if (n == 5) 6f else 8f) * density
        val boardRectLeft = (width - size) * 0.5f
        val boardRectTop = (height - size) * 0.5f

        boardBgPaint.color = Color.parseColor(if (darkMode) "#0E0E12" else "#CBD5E1")
        rect.set(boardRectLeft, boardRectTop, boardRectLeft + size, boardRectTop + size)
        canvas.drawRoundRect(rect, 16f * density, 16f * density, boardBgPaint)

        val cellSize = (size - pad * 2f - gap * (n - 1)) / n
        // Draw empty background slots first
        cellPaint.color = tileBackgroundColor(0, darkMode)
        for (r in 0 until n) {
            for (c in 0 until n) {
                val left = boardRectLeft + pad + c * (cellSize + gap)
                val top = boardRectTop + pad + r * (cellSize + gap)
                rect.set(left, top, left + cellSize, top + cellSize)
                canvas.drawRoundRect(rect, 9f * density, 9f * density, cellPaint)
            }
        }

        val ease = GameJuice.easeOutCubic(animProgress)
        if (animActive && activeMoves.isNotEmpty()) {
            val drawnSpawned = HashSet<Int>()
            for (m in activeMoves) {
                val r0 = m.fromIdx / n
                val c0 = m.fromIdx % n
                val r1 = m.toIdx / n
                val c1 = m.toIdx % n
                val x0 = boardRectLeft + pad + c0 * (cellSize + gap)
                val y0 = boardRectTop + pad + r0 * (cellSize + gap)
                val x1 = boardRectLeft + pad + c1 * (cellSize + gap)
                val y1 = boardRectTop + pad + r1 * (cellSize + gap)
                val cx = x0 + (x1 - x0) * ease
                val cy = y0 + (y1 - y0) * ease
                val tileScale = when {
                    m.spawned -> GameJuice.easeOutBack(animProgress)
                    m.merged && animProgress > 0.65f -> {
                        val sub = (animProgress - 0.65f) / 0.35f
                        1f + 0.14f * kotlin.math.sin(sub * kotlin.math.PI.toFloat())
                    }
                    else -> 1f
                }
                if (m.spawned) drawnSpawned.add(m.toIdx)
                val displayVal = if (m.merged && animProgress < 0.65f) m.value / 2 else m.value
                drawTile(canvas, cx, cy, cellSize, tileScale, displayVal, density)
            }
        } else {
            for (r in 0 until n) {
                for (c in 0 until n) {
                    val value = engine.board[r * n + c]
                    if (value > 0) {
                        val left = boardRectLeft + pad + c * (cellSize + gap)
                        val top = boardRectTop + pad + r * (cellSize + gap)
                        drawTile(canvas, left, top, cellSize, 1f, value, density)
                    }
                }
            }
        }

        juice.draw(canvas, density)

        if (victoryReached && !victoryDismissed) {
            boardBgPaint.color = Color.argb(195, 6, 40, 32)
            rect.set(boardRectLeft, boardRectTop, boardRectLeft + size, boardRectTop + size)
            canvas.drawRoundRect(rect, 16f * density, 16f * density, boardBgPaint)
            textPaint.color = Color.parseColor("#6EE7B7")
            textPaint.textSize = 24f * density
            canvas.drawText("2048 Reached!", rect.centerX(), rect.centerY() - 8f * density, textPaint)
            textPaint.color = Color.WHITE
            textPaint.textSize = 12f * density
            canvas.drawText("Tap to keep playing", rect.centerX(), rect.centerY() + 18f * density, textPaint)
        } else if (engine.gameOver) {
            boardBgPaint.color = Color.argb(190, 0, 0, 0)
            rect.set(boardRectLeft, boardRectTop, boardRectLeft + size, boardRectTop + size)
            canvas.drawRoundRect(rect, 16f * density, 16f * density, boardBgPaint)
            textPaint.color = Color.parseColor("#F8FAFC")
            textPaint.textSize = 22f * density
            canvas.drawText("No moves left", rect.centerX(), rect.centerY() - 8f * density, textPaint)
            textPaint.textSize = 12f * density
            textPaint.color = Color.parseColor("#06B6D4")
            canvas.drawText("Tap Undo or New Game", rect.centerX(), rect.centerY() + 18f * density, textPaint)
        }
    }

    private fun drawTile(
        canvas: Canvas,
        left: Float,
        top: Float,
        cellSize: Float,
        scale: Float,
        value: Int,
        density: Float
    ) {
        val half = cellSize * 0.5f * scale
        val cx = left + cellSize * 0.5f
        val cy = top + cellSize * 0.5f
        rect.set(cx - half, cy - half, cx + half, cy + half)
        cellPaint.color = tileBackgroundColor(value, darkMode)
        canvas.drawRoundRect(rect, 9f * density, 9f * density, cellPaint)

        val label = value.toString()
        val scaleFactor = when {
            label.length <= 2 -> 0.40f
            label.length == 3 -> 0.34f
            else -> 0.27f
        }
        textPaint.textSize = (cellSize * scaleFactor * scale).coerceAtLeast(8f)
        textPaint.color = tileTextColor(value, darkMode)
        val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(label, rect.centerX(), baseline, textPaint)
    }

    private fun tileBackgroundColor(value: Int, dark: Boolean): Int {
        return Color.parseColor(
            when (value) {
                0 -> if (dark) "#161B26" else "#E2E8F0"
                2 -> if (dark) "#1E293B" else "#FFFFFF"
                4 -> if (dark) "#1E3A5F" else "#E0F2FE"
                8 -> "#0891B2"
                16 -> "#06B6D4"
                32 -> "#2563EB"
                64 -> "#4F46E5"
                128 -> "#7C3AED"
                256 -> "#9333EA"
                512 -> "#DB2777"
                1024 -> "#EA580C"
                else -> "#10B981"
            }
        )
    }

    private fun tileTextColor(value: Int, dark: Boolean): Int {
        return if (value <= 4 && !dark) Color.parseColor("#0F172A")
        else if (value == 2 && dark) Color.parseColor("#E2E8F0")
        else Color.WHITE
    }

    companion object {
        const val KEY_2048_STATE = "game2048_state"
        const val KEY_2048_STATE_5X5 = "game2048_state_5x5"
        const val KEY_2048_GRID_SIZE = "game2048_grid_size"
    }
}

/**
 * Monotonic Reaction Trainer view supporting Classic Flash, Target Aim, and Go/No-Go modes,
 * radar ring sweep, tier badge, 10-attempt sparkline, and procedural audio feedback.
 */
@SuppressLint("ViewConstructor")
class ReactionGameView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStatsChanged: (lastMs: Long?, avg5Ms: Long?, bestMs: Long?, state: ReactionTrainerEngine.State) -> Unit
) : View(context), Choreographer.FrameCallback {

    enum class Mode(val label: String) {
        CLASSIC("Classic"),
        TARGET_AIM("Target Aim"),
        GO_NOGO("Go / No-Go")
    }

    private val engine = ReactionTrainerEngine()
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )

    var mode: Mode = Mode.CLASSIC
        private set
    private var targetX = 0f
    private var targetY = 0f
    private var targetR = 40f
    private var isNoGoDecoy = false
    private var sweepPhase = 0f
    private var frameScheduled = false
    private var lastFrameNanos = 0L

    private val noGoDismissRunnable = Runnable {
        if (engine.state == ReactionTrainerEngine.State.READY && isNoGoDecoy) {
            engine.cancelRound()
            isNoGoDecoy = false
            emitStats()
            invalidate()
        }
    }

    private val showSignalRunnable = Runnable {
        isNoGoDecoy = (mode == Mode.GO_NOGO && Random.nextInt(100) < 35)
        if (mode == Mode.TARGET_AIM && width > 120 && height > 180) {
            val density = resources.displayMetrics.density
            targetR = 34f * density
            val pad = targetR + 24f * density
            val availW = max(10f, width - pad * 2f)
            val availH = max(10f, height - pad * 2f - 60f * density)
            targetX = pad + Random.nextFloat() * availW
            targetY = pad + Random.nextFloat() * availH
        }
        engine.onSignalShown(SystemClock.elapsedRealtimeNanos())
        if (isNoGoDecoy) {
            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.CountdownTick)
            handler.postDelayed(noGoDismissRunnable, 1_300L)
        } else {
            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.ReactGo)
            GameSynthAudio.vibrateIfEnabled(context, 18L)
        }
        emitStats()
        invalidate()
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val cardRect = RectF()

    init {
        if (!readOnlyDecoy) {
            engine.deserialize(prefs.getString(KEY_REACTION_STATS, null))
        }
        emitStats()
    }

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun setMode(next: Mode) {
        if (mode == next) return
        pause()
        mode = next
        invalidate()
    }

    fun medianMs(): Long? = engine.medianMs()
    fun falseStarts(): Int = engine.falseStartCount
    fun tierLabel(): String = engine.tierLabel()

    fun resetStats() {
        handler.removeCallbacks(showSignalRunnable)
        handler.removeCallbacks(noGoDismissRunnable)
        isNoGoDecoy = false
        cancelRadar()
        engine.resetStats()
        if (!readOnlyDecoy) {
            prefs.edit().remove(KEY_REACTION_STATS).apply()
        }
        emitStats()
        invalidate()
    }

    fun pause() {
        handler.removeCallbacks(showSignalRunnable)
        handler.removeCallbacks(noGoDismissRunnable)
        isNoGoDecoy = false
        cancelRadar()
        if (engine.state == ReactionTrainerEngine.State.WAITING || engine.state == ReactionTrainerEngine.State.READY) {
            engine.cancelRound()
            emitStats()
            invalidate()
        }
    }

    fun release() {
        handler.removeCallbacks(showSignalRunnable)
        handler.removeCallbacks(noGoDismissRunnable)
        cancelRadar()
    }

    private fun scheduleRadar() {
        if (frameScheduled || !isAttachedToWindow) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun cancelRadar() {
        if (!frameScheduled) return
        Choreographer.getInstance().removeFrameCallback(this)
        frameScheduled = false
        lastFrameNanos = 0L
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (!isAttachedToWindow || engine.state != ReactionTrainerEngine.State.WAITING) return
        if (lastFrameNanos == 0L) lastFrameNanos = frameTimeNanos
        val dt = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.050f)
        lastFrameNanos = frameTimeNanos
        sweepPhase = (sweepPhase + dt * 1.4f) % 1f
        invalidate()
        if (engine.state == ReactionTrainerEngine.State.WAITING) scheduleRadar()
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (engine.state == ReactionTrainerEngine.State.READY) {
                if (isNoGoDecoy) {
                    handler.removeCallbacks(noGoDismissRunnable)
                    isNoGoDecoy = false
                    engine.cancelRound()
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.ReactFalse)
                    GameSynthAudio.vibrateIfEnabled(context, 40L)
                    emitStats()
                    invalidate()
                    return true
                }
                if (mode == Mode.TARGET_AIM && width > 120 && height > 180) {
                    val dx = event.x - targetX
                    val dy = event.y - targetY
                    if (dx * dx + dy * dy > (targetR * 1.35f) * (targetR * 1.35f)) {
                        return true // missed target circle
                    }
                }
            }
            val prevBest = engine.bestMs
            when (engine.onTap(SystemClock.elapsedRealtimeNanos())) {
                ReactionTrainerEngine.TapOutcome.STARTED -> {
                    handler.removeCallbacks(showSignalRunnable)
                    handler.removeCallbacks(noGoDismissRunnable)
                    isNoGoDecoy = false
                    val delayMs = Random.nextLong(1_400L, 4_201L)
                    handler.postDelayed(showSignalRunnable, delayMs)
                    scheduleRadar()
                }
                ReactionTrainerEngine.TapOutcome.FALSE_START -> {
                    handler.removeCallbacks(showSignalRunnable)
                    cancelRadar()
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.ReactFalse)
                    GameSynthAudio.vibrateIfEnabled(context, 35L)
                }
                ReactionTrainerEngine.TapOutcome.MEASURED -> {
                    handler.removeCallbacks(showSignalRunnable)
                    handler.removeCallbacks(noGoDismissRunnable)
                    cancelRadar()
                    if (!readOnlyDecoy) {
                        prefs.edit().putString(KEY_REACTION_STATS, engine.serialize()).apply()
                    }
                    val curLastMs = engine.lastMs
                    val isNewPb = curLastMs != null && (prevBest == null || curLastMs < prevBest)
                    GameSynthAudio.play(
                        context,
                        if (isNewPb) GameSynthAudio.SoundEvent.ReactPb else GameSynthAudio.SoundEvent.PaddleHit
                    )
                    GameSynthAudio.vibrateIfEnabled(context, 16L)
                }
                ReactionTrainerEngine.TapOutcome.IGNORED -> Unit
            }
            emitStats()
            invalidate()
            return true
        }
        return super.onTouchEvent(event)
    }

    private fun emitStats() {
        onStatsChanged(engine.lastMs, engine.rollingAverageMs(), engine.bestMs, engine.state)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        val pad = 4f * density
        cardRect.set(pad, pad, width - pad, height - pad)

        val (bgHex, strokeHex, title, subtitle, textHex) = when {
            engine.state == ReactionTrainerEngine.State.IDLE -> Quint(
                if (darkMode) "#0E0E12" else "#FFFFFF",
                if (darkMode) "#262D40" else "#CBD5E1",
                "Tap to Start",
                when (mode) {
                    Mode.CLASSIC -> "Wait for cyan flash, then tap fast"
                    Mode.TARGET_AIM -> "Hit the cyan target circle on flash"
                    Mode.GO_NOGO -> "Tap CYAN only · Hold on RED decoy"
                },
                if (darkMode) "#F8FAFC" else "#0F172A"
            )
            engine.state == ReactionTrainerEngine.State.WAITING -> Quint(
                if (darkMode) "#1C140A" else "#FEF3C7",
                "#F59E0B",
                "Wait...",
                "Hold steady until cyan",
                if (darkMode) "#FDE68A" else "#92400E"
            )
            engine.state == ReactionTrainerEngine.State.READY && isNoGoDecoy -> Quint(
                "#EF4444",
                "#FCA5A5",
                "NO-GO!",
                "Do NOT tap red!",
                "#FFFFFF"
            )
            engine.state == ReactionTrainerEngine.State.READY && mode == Mode.TARGET_AIM -> Quint(
                if (darkMode) "#071B24" else "#ECFEFF",
                "#06B6D4",
                "",
                "",
                "#06B6D4"
            )
            engine.state == ReactionTrainerEngine.State.READY -> Quint(
                "#06B6D4",
                "#67E8F9",
                "TAP NOW",
                "Go!",
                "#000000"
            )
            engine.state == ReactionTrainerEngine.State.TOO_EARLY -> Quint(
                if (darkMode) "#260B10" else "#FEE2E2",
                "#EF4444",
                "Too early!",
                "Tap to try again",
                if (darkMode) "#FCA5A5" else "#991B1B"
            )
            else -> Quint(
                if (darkMode) "#06211A" else "#D1FAE5",
                "#10B981",
                "${engine.lastMs ?: 0} ms",
                "${engine.tierLabel()} · Tap to go again",
                if (darkMode) "#6EE7B7" else "#065F46"
            )
        }

        bgPaint.color = Color.parseColor(bgHex)
        strokePaint.color = Color.parseColor(strokeHex)
        strokePaint.strokeWidth = 2f * density
        canvas.drawRoundRect(cardRect, 18f * density, 18f * density, bgPaint)
        canvas.drawRoundRect(cardRect, 18f * density, 18f * density, strokePaint)

        if (engine.state == ReactionTrainerEngine.State.WAITING) {
            val r = min(cardRect.width(), cardRect.height()) * (0.14f + 0.28f * sweepPhase)
            strokePaint.color = Color.argb(((1f - sweepPhase) * 140f).roundToInt(), 245, 158, 11)
            strokePaint.strokeWidth = 2f * density
            canvas.drawCircle(cardRect.centerX(), cardRect.centerY(), r, strokePaint)
        }

        if (engine.state == ReactionTrainerEngine.State.READY && mode == Mode.TARGET_AIM && !isNoGoDecoy) {
            bgPaint.color = Color.argb(65, 6, 182, 212)
            canvas.drawCircle(targetX, targetY, targetR * 1.35f, bgPaint)
            bgPaint.color = Color.parseColor("#06B6D4")
            canvas.drawCircle(targetX, targetY, targetR, bgPaint)
            bgPaint.color = Color.WHITE
            canvas.drawCircle(targetX, targetY, targetR * 0.28f, bgPaint)
        }

        if (title.isNotEmpty()) {
            titlePaint.color = Color.parseColor(textHex)
            titlePaint.textSize = 28f * density
            canvas.drawText(title, cardRect.centerX(), cardRect.centerY() - 10f * density, titlePaint)
        }
        if (subtitle.isNotEmpty()) {
            subPaint.color = Color.parseColor(textHex)
            subPaint.alpha = 210
            subPaint.textSize = 12f * density
            canvas.drawText(subtitle, cardRect.centerX(), cardRect.centerY() + 20f * density, subPaint)
        }

        // 10-attempt sparkline bar chart at bottom
        val recents = engine.allRecentResults()
        if (recents.isNotEmpty() && engine.state != ReactionTrainerEngine.State.READY) {
            val maxSample = (recents.maxOrNull() ?: 400L).coerceAtLeast(250L).toFloat()
            val chartH = 38f * density
            val bottomY = cardRect.bottom - 14f * density
            val slotW = 14f * density
            val totalW = recents.size * slotW
            var bx = cardRect.centerX() - totalW * 0.5f + 2f * density
            for (ms in recents) {
                val frac = (ms / maxSample).coerceIn(0.18f, 1f)
                val h = chartH * frac
                barPaint.color = when {
                    ms < 200L -> Color.parseColor("#10B981")
                    ms < 280L -> Color.parseColor("#06B6D4")
                    else -> Color.parseColor("#F59E0B")
                }
                canvas.drawRoundRect(bx, bottomY - h, bx + 9f * density, bottomY, 3f * density, 3f * density, barPaint)
                bx += slotW
            }
        }
    }

    private data class Quint(val a: String, val b: String, val c: String, val d: String, val e: String)

    companion object {
        const val KEY_REACTION_STATS = "reaction_stats"
    }
}

/**
 * Pure-Kotlin Neon Snake engine (zero android.* and zero org.json.* dependencies).
 * Supports wrap-around walls, sub-cell interpolation prevBody snapshot, timed Golden Star & Frost Berry bonuses, and level progression.
 */
class SnakeEngine(
    val cols: Int = 14,
    val rows: Int = 18,
    private val rng: (Int) -> Int = { bound -> Random.nextInt(bound) }
) {
    enum class Direction(val dx: Int, val dy: Int) {
        UP(0, -1),
        DOWN(0, 1),
        LEFT(-1, 0),
        RIGHT(1, 0);

        fun isOpposite(other: Direction): Boolean = dx == -other.dx && dy == -other.dy
    }

    enum class StepResult { MOVED, ATE_FOOD, ATE_GOLDEN, ATE_FROST, COLLIDED_WALL, COLLIDED_SELF, WON, GAME_OVER }
    enum class BonusKind { NONE, GOLDEN_STAR, FROST_BERRY }

    data class Cell(val x: Int, val y: Int)

    var wallsWrapAround: Boolean = false
    var body: List<Cell> = emptyList()
        private set
    var prevBody: List<Cell> = emptyList()
        private set
    var food: Cell? = null
        private set
    var bonusFood: Cell? = null
        private set
    var bonusKind: BonusKind = BonusKind.NONE
        private set
    var bonusTicksLeft: Int = 0
        private set
    var frostTicksLeft: Int = 0
        private set
    var direction: Direction = Direction.RIGHT
        private set
    private var queuedDirection: Direction = Direction.RIGHT
    var score: Int = 0
        private set
    var bestScore: Int = 0
        private set
    var foodEaten: Int = 0
        private set
    var level: Int = 1
        private set
    var gameOver: Boolean = false
        private set
    var won: Boolean = false
        private set

    init {
        require(cols >= 4 && rows >= 4) { "Snake grid must be at least 4x4" }
        reset(keepBest = true)
    }

    fun reset(keepBest: Boolean = true) {
        val midX = (cols / 2).coerceIn(2, cols - 2)
        val midY = (rows / 2).coerceIn(1, rows - 2)
        body = listOf(
            Cell(midX, midY),
            Cell(midX - 1, midY),
            Cell(midX - 2, midY)
        )
        prevBody = body
        direction = Direction.RIGHT
        queuedDirection = Direction.RIGHT
        score = 0
        foodEaten = 0
        level = 1
        bonusFood = null
        bonusKind = BonusKind.NONE
        bonusTicksLeft = 0
        frostTicksLeft = 0
        if (!keepBest) bestScore = 0
        gameOver = false
        won = false
        food = spawnCellAvoidingOccupied()
    }

    fun setBestScore(value: Int) {
        bestScore = max(bestScore, value.coerceAtLeast(0))
    }

    fun setStateForTest(
        bodyCells: List<Cell>,
        heading: Direction,
        foodCell: Cell?,
        scoreVal: Int = 0,
        bestVal: Int = 0,
        eatenCount: Int = 0
    ) {
        require(bodyCells.isNotEmpty()) { "Snake body cannot be empty" }
        body = bodyCells.toList()
        prevBody = body
        direction = heading
        queuedDirection = heading
        food = foodCell
        bonusFood = null
        bonusKind = BonusKind.NONE
        bonusTicksLeft = 0
        frostTicksLeft = 0
        score = scoreVal.coerceAtLeast(0)
        bestScore = max(bestVal.coerceAtLeast(0), score)
        foodEaten = eatenCount.coerceAtLeast(0)
        level = 1 + (foodEaten / 5)
        gameOver = false
        won = false
    }

    fun queueDirection(next: Direction): Boolean {
        if (gameOver) return false
        if (next.isOpposite(direction)) return false
        queuedDirection = next
        return true
    }

    fun tickIntervalMs(): Long {
        val base = (200L - (foodEaten * 8L)).coerceIn(88L, 200L)
        return if (frostTicksLeft > 0) min(240L, (base * 1.45f).toLong()) else base
    }

    fun step(): StepResult {
        if (gameOver) return StepResult.GAME_OVER
        prevBody = body
        if (!queuedDirection.isOpposite(direction)) {
            direction = queuedDirection
        }
        val head = body.first()
        var nx = head.x + direction.dx
        var ny = head.y + direction.dy
        if (nx !in 0 until cols || ny !in 0 until rows) {
            if (!wallsWrapAround) {
                gameOver = true
                return StepResult.COLLIDED_WALL
            }
            nx = (nx + cols) % cols
            ny = (ny + rows) % rows
        }
        val nextHead = Cell(nx, ny)
        val willEatMain = (food != null && nextHead == food)
        val willEatBonus = (bonusFood != null && nextHead == bonusFood)
        val grow = willEatMain || willEatBonus
        val selfTargets = if (grow) body else body.dropLast(1)
        if (selfTargets.contains(nextHead)) {
            gameOver = true
            return StepResult.COLLIDED_SELF
        }
        val nextBody = ArrayList<Cell>(body.size + if (grow) 1 else 0)
        nextBody.add(nextHead)
        val copyCount = if (grow) body.size else body.size - 1
        for (i in 0 until copyCount) {
            nextBody.add(body[i])
        }
        body = nextBody

        if (frostTicksLeft > 0) frostTicksLeft--
        if (bonusFood != null && !willEatBonus) {
            bonusTicksLeft--
            if (bonusTicksLeft <= 0) {
                bonusFood = null
                bonusKind = BonusKind.NONE
            }
        }

        if (willEatBonus) {
            val eatenKind = bonusKind
            bonusFood = null
            bonusKind = BonusKind.NONE
            bonusTicksLeft = 0
            return if (eatenKind == BonusKind.GOLDEN_STAR) {
                score += 30
                if (score > bestScore) bestScore = score
                StepResult.ATE_GOLDEN
            } else {
                score += 15
                frostTicksLeft = 18
                if (score > bestScore) bestScore = score
                StepResult.ATE_FROST
            }
        }

        if (willEatMain) {
            foodEaten += 1
            score += 10
            level = 1 + (foodEaten / 5)
            if (score > bestScore) bestScore = score
            val nextFood = spawnCellAvoidingOccupied()
            food = nextFood
            if (nextFood == null) {
                won = true
                gameOver = true
                return StepResult.WON
            }
            if (bonusFood == null && foodEaten % 5 == 0) {
                bonusFood = spawnCellAvoidingOccupied(extraExcluded = nextFood)
                if (bonusFood != null) {
                    bonusKind = if (foodEaten % 10 == 0) BonusKind.FROST_BERRY else BonusKind.GOLDEN_STAR
                    bonusTicksLeft = 28
                }
            }
            return StepResult.ATE_FOOD
        }
        return StepResult.MOVED
    }

    private fun spawnCellAvoidingOccupied(extraExcluded: Cell? = null): Cell? {
        val occupied = body.toHashSet()
        extraExcluded?.let { occupied.add(it) }
        bonusFood?.let { occupied.add(it) }
        val free = ArrayList<Cell>(cols * rows)
        for (y in 0 until rows) {
            for (x in 0 until cols) {
                val c = Cell(x, y)
                if (!occupied.contains(c)) free.add(c)
            }
        }
        if (free.isEmpty()) return null
        val idx = rng(free.size).coerceIn(0, free.size - 1)
        return free[idx]
    }
}

/**
 * Pure-Kotlin Doodle Marble Drop physics engine (zero android.* and zero org.json.* dependencies).
 * Supports Classic Pyramid, Twin Funnel, & Bumper Diamond layouts, Golden 3x Fever mode, and spring bumpers.
 */
class MarbleDropEngine {

    enum class BoardLayout(val label: String) {
        CLASSIC("Classic"),
        TWIN_FUNNEL("Funnel"),
        BUMPER_DIAMOND("Bumpers")
    }

    data class Peg(
        val x: Float,
        val y: Float,
        val radius: Float,
        var hitFlash: Float = 0f,
        val spring: Boolean = false
    )

    data class Marble(
        val id: Int,
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var lastHitPegIndex: Int = -1
    )

    data class BucketEvent(
        val bucketIndex: Int,
        val basePoints: Int,
        val awardedPoints: Int,
        val combo: Int,
        val x: Float,
        val feverTriggered: Boolean = false
    )

    val fieldWidth: Float = 100f
    val fieldHeight: Float = 140f
    val marbleRadius: Float = 2.5f
    val pegRadius: Float = 2.0f
    val bucketTopY: Float = 123f
    val bucketPoints: IntArray = intArrayOf(10, 30, 100, 30, 10)
    val maxActiveMarbles: Int = 3
    val maxPendingQueue: Int = 5

    var layout: BoardLayout = BoardLayout.CLASSIC
        private set
    var pegs: List<Peg> = buildPegLayout(BoardLayout.CLASSIC)
        private set

    var feverPegX: Float = 50f
        private set
    val feverPegY: Float = 17f
    val feverPegRadius: Float = 2.8f
    var feverTimerSec: Float = 0f
        private set
    private var feverPegPhase = 0f

    private val activeList = ArrayList<Marble>(maxActiveMarbles)
    private val pendingQueue = ArrayDeque<Float>()
    private var nextMarbleId = 1
    private var accumulatorSec = 0f

    var aimX: Float = 50f
        private set
    var score: Int = 0
        private set
    var highScore: Int = 0
        private set
    var combo: Int = 0
        private set
    var totalDrops: Int = 0
        private set
    var pegHitCount: Int = 0
        private set

    fun activeMarbles(): List<Marble> = activeList.toList()
    fun activeCount(): Int = activeList.size
    fun queuedCount(): Int = pendingQueue.size
    fun isFeverActive(): Boolean = feverTimerSec > 0f

    fun setAimX(rawX: Float) {
        aimX = rawX.coerceIn(MIN_AIM_X, MAX_AIM_X)
    }

    fun setHighScore(value: Int) {
        highScore = max(highScore, value.coerceAtLeast(0))
    }

    fun setBoardLayout(next: BoardLayout) {
        if (layout == next) return
        layout = next
        pegs = buildPegLayout(next)
        activeList.clear()
        pendingQueue.clear()
        feverTimerSec = 0f
    }

    fun reset(keepHighScore: Boolean = true) {
        activeList.clear()
        pendingQueue.clear()
        accumulatorSec = 0f
        score = 0
        combo = 0
        totalDrops = 0
        pegHitCount = 0
        aimX = 50f
        feverTimerSec = 0f
        if (!keepHighScore) highScore = 0
        for (peg in pegs) peg.hitFlash = 0f
    }

    fun queueDrop(rawX: Float = aimX): Boolean {
        val x = rawX.coerceIn(MIN_AIM_X, MAX_AIM_X)
        aimX = x
        if (activeList.size + pendingQueue.size >= maxActiveMarbles + maxPendingQueue) {
            return false
        }
        if (activeList.size < maxActiveMarbles) {
            spawnMarble(x)
        } else {
            pendingQueue.addLast(x)
        }
        return true
    }

    fun previewTrajectory(startX: Float, steps: Int = 18): List<Pair<Float, Float>> {
        val pts = ArrayList<Pair<Float, Float>>(steps)
        var px = startX.coerceIn(MIN_AIM_X, MAX_AIM_X)
        var py = 10f
        val vx = 0f
        var vy = 8f
        val dt = 0.024f
        for (i in 0 until steps) {
            vy += GRAVITY * dt
            px += vx * dt
            py += vy * dt
            pts.add(px to py)
        }
        return pts
    }

    fun step(rawDtSeconds: Float): List<BucketEvent> {
        val clampedDt = rawDtSeconds.coerceIn(0f, MAX_DT_SECONDS)
        if (clampedDt == 0f) return emptyList()
        accumulatorSec += clampedDt
        val events = ArrayList<BucketEvent>()

        while (accumulatorSec >= FIXED_STEP_SECONDS) {
            accumulatorSec -= FIXED_STEP_SECONDS
            stepFixed(FIXED_STEP_SECONDS, events)
        }
        return events
    }

    private fun stepFixed(dt: Float, eventsOut: MutableList<BucketEvent>) {
        // Move golden fever peg gently horizontally
        feverPegPhase += dt * 1.45f
        feverPegX = 50f + kotlin.math.sin(feverPegPhase) * 28f
        if (feverTimerSec > 0f) {
            feverTimerSec = (feverTimerSec - dt).coerceAtLeast(0f)
        }

        for (peg in pegs) {
            if (peg.hitFlash > 0f) {
                peg.hitFlash = (peg.hitFlash - dt * 3.8f).coerceAtLeast(0f)
            }
        }

        val iterator = activeList.iterator()
        while (iterator.hasNext()) {
            val m = iterator.next()
            m.vy += GRAVITY * dt
            m.x += m.vx * dt
            m.y += m.vy * dt

            // Left / right walls
            if (m.x - marbleRadius < WALL_PAD) {
                m.x = WALL_PAD + marbleRadius
                m.vx = abs(m.vx) * WALL_RESTITUTION
            } else if (m.x + marbleRadius > fieldWidth - WALL_PAD) {
                m.x = fieldWidth - WALL_PAD - marbleRadius
                m.vx = -abs(m.vx) * WALL_RESTITUTION
            }

            // Moving Fever Peg collision
            run {
                val dx = m.x - feverPegX
                val dy = m.y - feverPegY
                val minD = marbleRadius + feverPegRadius
                if (dx * dx + dy * dy < minD * minD) {
                    val dist = sqrt(dx * dx + dy * dy).coerceAtLeast(0.01f)
                    val nx = dx / dist
                    val ny = dy / dist
                    m.x += nx * (minD - dist)
                    m.y += ny * (minD - dist)
                    val vn = m.vx * nx + m.vy * ny
                    if (vn < 0f) {
                        m.vx -= 1.65f * vn * nx
                        m.vy -= 1.65f * vn * ny
                    }
                    feverTimerSec = 10f
                }
            }

            // Regular / Spring peg collisions
            for (pIdx in pegs.indices) {
                val p = pegs[pIdx]
                val minDist = marbleRadius + p.radius
                val dx = m.x - p.x
                val dy = m.y - p.y
                val distSq = dx * dx + dy * dy
                if (distSq < minDist * minDist) {
                    val dist = sqrt(distSq)
                    val nx: Float
                    val ny: Float
                    if (dist > 0.001f) {
                        nx = dx / dist
                        ny = dy / dist
                    } else {
                        nx = if ((m.id + pIdx) % 2 == 0) 0.45f else -0.45f
                        ny = -0.89f
                    }
                    val overlap = minDist - dist
                    m.x += nx * overlap
                    m.y += ny * overlap
                    val vn = m.vx * nx + m.vy * ny
                    if (vn < 0f) {
                        val restitution = if (p.spring) 0.92f else PEG_RESTITUTION
                        m.vx -= (1f + restitution) * vn * nx
                        m.vy -= (1f + restitution) * vn * ny
                        if (abs(m.vx) < 8.0f) {
                            m.vx += if (dx >= 0f) 10.0f else -10.0f
                        }
                        m.vx = m.vx.coerceIn(-96f, 96f)
                        m.vy = m.vy.coerceIn(-125f, 240f)
                        p.hitFlash = 1f
                        if (m.lastHitPegIndex != pIdx) {
                            pegHitCount += 1
                            m.lastHitPegIndex = pIdx
                        }
                    }
                }
            }

            // Bucket capture
            if (m.y >= bucketTopY) {
                val bw = fieldWidth / bucketPoints.size
                val bIdx = (m.x / bw).toInt().coerceIn(0, bucketPoints.size - 1)
                val basePts = bucketPoints[bIdx]
                val nextCombo = if (basePts >= 30) (combo + 1).coerceAtMost(5) else 0
                combo = nextCombo
                val multiplier = max(1, nextCombo) * (if (feverTimerSec > 0f) 3 else 1)
                val awarded = basePts * multiplier
                score += awarded
                if (score > highScore) highScore = score
                eventsOut.add(BucketEvent(bIdx, basePts, awarded, combo, m.x, feverTimerSec > 0f))
                iterator.remove()
            }
        }

        while (activeList.size < maxActiveMarbles && pendingQueue.isNotEmpty()) {
            spawnMarble(pendingQueue.removeFirst())
        }
    }

    private fun spawnMarble(x: Float) {
        val id = nextMarbleId++
        totalDrops += 1
        val initialVx = if (id % 2 == 0) 4.0f else -4.0f
        activeList.add(Marble(id = id, x = x, y = 10f, vx = initialVx, vy = 8f))
    }

    private fun buildPegLayout(target: BoardLayout): List<Peg> {
        val out = ArrayList<Peg>()
        when (target) {
            BoardLayout.CLASSIC -> {
                val rowYs = floatArrayOf(28f, 44f, 60f, 76f, 92f, 108f)
                for (r in rowYs.indices) {
                    val even = r % 2 == 0
                    val count = if (even) 5 else 4
                    val startX = if (even) 18f else 26f
                    val spacing = 16.0f
                    for (c in 0 until count) {
                        out.add(Peg(x = startX + c * spacing, y = rowYs[r], radius = pegRadius))
                    }
                }
            }
            BoardLayout.TWIN_FUNNEL -> {
                val ys = floatArrayOf(30f, 46f, 62f, 78f, 94f, 108f)
                for (r in ys.indices) {
                    val spread = 32f - r * 3.8f
                    out.add(Peg(x = 50f - spread, y = ys[r], radius = pegRadius))
                    out.add(Peg(x = 50f + spread, y = ys[r], radius = pegRadius))
                    if (r >= 2) {
                        out.add(Peg(x = 50f, y = ys[r] + (if (r % 2 == 0) 4f else -4f), radius = pegRadius * 1.15f, spring = (r == 4)))
                    }
                }
            }
            BoardLayout.BUMPER_DIAMOND -> {
                val rows = listOf(
                    listOf(50f),
                    listOf(34f, 66f),
                    listOf(18f, 50f, 82f),
                    listOf(34f, 66f),
                    listOf(22f, 50f, 78f),
                    listOf(38f, 62f)
                )
                val rowYs = floatArrayOf(28f, 44f, 60f, 76f, 92f, 107f)
                for (r in rows.indices) {
                    for (px in rows[r]) {
                        val isSpring = (r == 2 && px == 50f) || (r == 4 && (px == 22f || px == 78f))
                        out.add(Peg(x = px, y = rowYs[r], radius = if (isSpring) 2.7f else pegRadius, spring = isSpring))
                    }
                }
            }
        }
        return out
    }

    companion object {
        const val MAX_DT_SECONDS = 0.050f
        const val FIXED_STEP_SECONDS = 1f / 120f
        private const val GRAVITY = 320f
        private const val WALL_RESTITUTION = 0.60f
        private const val PEG_RESTITUTION = 0.48f
        private const val WALL_PAD = 1.5f
        const val MIN_AIM_X = 8f
        const val MAX_AIM_X = 92f
    }
}

/**
 * Choreographer-driven 60/120Hz Neon Snake Canvas view with sub-cell interpolation,
 * continuous ribbon body, 3-2-1-GO countdown, Wrap/Walls, Pause/D-pad, Golden Star & Frost Berry,
 * and procedural audio + particles.
 */
@SuppressLint("ViewConstructor")
class SnakeGameView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStateChanged: (score: Int, best: Int, speedPct: Int, gameOver: Boolean, won: Boolean) -> Unit
) : View(context), Choreographer.FrameCallback {

    private val engine = SnakeEngine()
    private val juice = GameJuice()
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private var running = false
    private var paused = false
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    private var tickAccumMs = 0L
    private var pulsePhase = 0f
    private var countdownSec = 2.4f
    private var lastCountdownVal = 0
    private var prevLevel = 1

    private var downX = 0f
    private var downY = 0f
    private var swipeHandled = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val snakePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
    }
    private val foodPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    init {
        if (!readOnlyDecoy) {
            engine.setBestScore(prefs.getInt(KEY_SNAKE_HIGH_SCORE, 0))
            engine.wallsWrapAround = prefs.getBoolean(KEY_SNAKE_WRAP_WALLS, false)
        }
        emitState()
    }

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun isWrapWalls(): Boolean = engine.wallsWrapAround

    fun setWrapWalls(wrap: Boolean) {
        engine.wallsWrapAround = wrap
        if (!readOnlyDecoy) {
            prefs.edit().putBoolean(KEY_SNAKE_WRAP_WALLS, wrap).apply()
        }
        invalidate()
    }

    fun isPaused(): Boolean = paused

    fun togglePause(): Boolean {
        if (engine.gameOver) return false
        paused = !paused
        if (!paused) resume() else invalidate()
        return paused
    }

    fun steer(dir: SnakeEngine.Direction) {
        if (paused) paused = false
        engine.queueDirection(dir)
        resume()
    }

    fun restartGame() {
        engine.reset(keepBest = !readOnlyDecoy)
        tickAccumMs = 0L
        lastFrameNanos = 0L
        countdownSec = 1.6f
        lastCountdownVal = 0
        prevLevel = 1
        paused = false
        juice.clear()
        emitState()
        resume()
        invalidate()
    }

    fun resume() {
        if (paused || engine.gameOver) return
        running = true
        scheduleNextFrame()
    }

    fun pause() {
        running = false
        cancelNextFrame()
        lastFrameNanos = 0L
    }

    fun release() {
        pause()
        juice.clear()
    }

    private fun scheduleNextFrame() {
        if (frameScheduled || !isAttachedToWindow) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun cancelNextFrame() {
        if (!frameScheduled) return
        Choreographer.getInstance().removeFrameCallback(this)
        frameScheduled = false
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (!running || paused || !isAttachedToWindow) return
        if (lastFrameNanos == 0L) lastFrameNanos = frameTimeNanos
        val rawDtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.050f)
        val dtMs = (rawDtSec * 1000f).roundToInt().toLong()
        lastFrameNanos = frameTimeNanos
        pulsePhase += dtMs * 0.007f

        if (countdownSec > 0f) {
            countdownSec = (countdownSec - rawDtSec).coerceAtLeast(0f)
            val tick = kotlin.math.ceil(countdownSec.toDouble()).toInt()
            if (tick in 1..3 && tick != lastCountdownVal) {
                lastCountdownVal = tick
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.CountdownTick)
            }
            if (countdownSec <= 0f) {
                lastCountdownVal = 0
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.CountdownGo)
            }
            invalidate()
            scheduleNextFrame()
            return
        }

        val simDt = juice.step(rawDtSec)
        if (simDt > 0f) {
            tickAccumMs += (simDt * 1000f).roundToInt().toLong()
            val interval = engine.tickIntervalMs()
            if (tickAccumMs >= interval) {
                tickAccumMs -= interval
                val headBefore = engine.body.firstOrNull()
                val result = engine.step()
                val density = resources.displayMetrics.density
                val metrics = boardMetrics(density)
                when (result) {
                    SnakeEngine.StepResult.ATE_FOOD,
                    SnakeEngine.StepResult.ATE_GOLDEN,
                    SnakeEngine.StepResult.ATE_FROST -> {
                        val h = engine.body.first()
                        val hx = metrics.ox + (h.x + 0.5f) * metrics.cellSize
                        val hy = metrics.oy + (h.y + 0.5f) * metrics.cellSize
                        val col = when (result) {
                            SnakeEngine.StepResult.ATE_GOLDEN -> GameJuice.AMBER
                            SnakeEngine.StepResult.ATE_FROST -> GameJuice.CYAN
                            else -> GameJuice.PINK
                        }
                        val ptsLabel = when (result) {
                            SnakeEngine.StepResult.ATE_GOLDEN -> "+30 GOLDEN"
                            SnakeEngine.StepResult.ATE_FROST -> "+15 FROST"
                            else -> "+10"
                        }
                        juice.spawnBurst(hx, hy, col, count = 14, speedMin = 60f, speedMax = 190f, sizePx = 3.5f * density, gravity = 0f)
                        juice.spawnPopup(hx, hy, ptsLabel, col, scale = 0.95f)
                        if (engine.level > prevLevel) {
                            prevLevel = engine.level
                            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.SnakeLevelUp)
                            juice.spawnRing(hx, hy, GameJuice.EMERALD, startRadius = 6f, endRadius = 56f)
                            juice.spawnPopup(metrics.ox + metrics.boardW * 0.5f, metrics.oy + metrics.boardH * 0.35f, "LEVEL ${engine.level}", GameJuice.EMERALD, scale = 1.2f)
                        } else {
                            val sfx = when (result) {
                                SnakeEngine.StepResult.ATE_GOLDEN -> GameSynthAudio.SoundEvent.SnakeGolden
                                SnakeEngine.StepResult.ATE_FROST -> GameSynthAudio.SoundEvent.SnakeFrost
                                else -> GameSynthAudio.SoundEvent.SnakeEat
                            }
                            GameSynthAudio.play(context, sfx)
                        }
                        GameSynthAudio.vibrateIfEnabled(context, 16L)
                        saveHighScoreIfAllowed()
                        emitState()
                    }
                    SnakeEngine.StepResult.WON -> {
                        GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Victory2048)
                        GameSynthAudio.vibrateIfEnabled(context, 36L)
                        juice.spawnConfetti(metrics.ox + metrics.boardW * 0.5f, metrics.oy + metrics.boardH * 0.4f, count = 32)
                        saveHighScoreIfAllowed()
                        running = false
                        emitState()
                    }
                    SnakeEngine.StepResult.COLLIDED_WALL,
                    SnakeEngine.StepResult.COLLIDED_SELF -> {
                        val h = headBefore ?: engine.body.first()
                        val hx = metrics.ox + (h.x + 0.5f) * metrics.cellSize
                        val hy = metrics.oy + (h.y + 0.5f) * metrics.cellSize
                        juice.spawnBurst(hx, hy, GameJuice.RED, count = 24, speedMin = 80f, speedMax = 260f, sizePx = 4.5f * density, gravity = 180f)
                        juice.triggerShake(7f * density, 0.22f)
                        GameSynthAudio.play(context, GameSynthAudio.SoundEvent.SnakeCrash)
                        GameSynthAudio.vibrateIfEnabled(context, 42L)
                        saveHighScoreIfAllowed()
                        running = false
                        emitState()
                    }
                    else -> Unit
                }
            }
        }
        invalidate()
        if (running && (!engine.gameOver || juice.hasActiveEffects())) {
            scheduleNextFrame()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running && !paused) scheduleNextFrame()
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) pause() else if (!paused && !engine.gameOver) resume()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val w = width
            val h = height
            if (w > 0 && h > 0) {
                val density = resources.displayMetrics.density
                val stripW = (36f * density).roundToInt().coerceAtMost(w / 4)
                val maxH = (200f * density).roundToInt()
                val rectH = min(h, maxH)
                val topPx = (h - rectH) / 2
                systemGestureExclusionRects = listOf(
                    Rect(0, topPx, stripW, topPx + rectH),
                    Rect((w - stripW).coerceAtLeast(0), topPx, w, topPx + rectH)
                )
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val threshold = 20f * resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                swipeHandled = false
                parent?.requestDisallowInterceptTouchEvent(true)
                if (engine.gameOver) {
                    restartGame()
                } else if (paused) {
                    paused = false
                    resume()
                } else if (!running) {
                    resume()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (swipeHandled || engine.gameOver) return true
                val dx = event.x - downX
                val dy = event.y - downY
                if (max(abs(dx), abs(dy)) >= threshold) {
                    val dir = if (abs(dx) >= abs(dy)) {
                        if (dx > 0) SnakeEngine.Direction.RIGHT else SnakeEngine.Direction.LEFT
                    } else {
                        if (dy > 0) SnakeEngine.Direction.DOWN else SnakeEngine.Direction.UP
                    }
                    engine.queueDirection(dir)
                    swipeHandled = true
                    downX = event.x
                    downY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun saveHighScoreIfAllowed() {
        if (readOnlyDecoy) return
        val saved = prefs.getInt(KEY_SNAKE_HIGH_SCORE, 0)
        if (engine.bestScore > saved) {
            prefs.edit().putInt(KEY_SNAKE_HIGH_SCORE, engine.bestScore).apply()
        }
    }

    private fun emitState() {
        val speedPct = (((200f - engine.tickIntervalMs()) / 112f) * 100f).roundToInt().coerceIn(0, 100)
        onStateChanged(engine.score, engine.bestScore, speedPct, engine.gameOver, engine.won)
    }

    private data class BoardMetrics(val ox: Float, val oy: Float, val cellSize: Float, val boardW: Float, val boardH: Float)

    private fun boardMetrics(density: Float): BoardMetrics {
        val pad = 6f * density
        val availW = (width - pad * 2f).coerceAtLeast(10f)
        val availH = (height - pad * 2f).coerceAtLeast(10f)
        val cellSize = min(availW / engine.cols, availH / engine.rows)
        val boardW = cellSize * engine.cols
        val boardH = cellSize * engine.rows
        val ox = (width - boardW) * 0.5f
        val oy = (height - boardH) * 0.5f
        return BoardMetrics(ox, oy, cellSize, boardW, boardH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        if (width <= 0 || height <= 0) return

        val m = boardMetrics(density)
        canvas.save()
        canvas.translate(juice.shakeOffsetX, juice.shakeOffsetY)

        bgPaint.color = Color.parseColor(if (darkMode) "#05070B" else "#FFFFFF")
        rect.set(m.ox, m.oy, m.ox + m.boardW, m.oy + m.boardH)
        canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)

        gridPaint.strokeWidth = 1f * density
        gridPaint.color = Color.parseColor(if (darkMode) "#131926" else "#E2E8F0")
        for (c in 1 until engine.cols) {
            val x = m.ox + c * m.cellSize
            canvas.drawLine(x, m.oy, x, m.oy + m.boardH, gridPaint)
        }
        for (r in 1 until engine.rows) {
            val y = m.oy + r * m.cellSize
            canvas.drawLine(m.ox, y, m.ox + m.boardW, y, gridPaint)
        }
        // Border reflects wrap-around vs solid walls + frost tint
        gridPaint.strokeWidth = 1.8f * density
        gridPaint.color = when {
            engine.frostTicksLeft > 0 -> Color.parseColor("#38BDF8")
            engine.wallsWrapAround -> Color.parseColor("#10B981")
            else -> Color.parseColor(if (darkMode) "#262D40" else "#CBD5E1")
        }
        canvas.drawRoundRect(rect, 14f * density, 14f * density, gridPaint)

        // Food gem
        engine.food?.let { f ->
            val fx = m.ox + (f.x + 0.5f) * m.cellSize
            val fy = m.oy + (f.y + 0.5f) * m.cellSize
            val pulse = 0.34f + 0.06f * kotlin.math.sin(pulsePhase)
            foodPaint.color = Color.argb(75, 236, 72, 153)
            canvas.drawCircle(fx, fy, m.cellSize * (pulse + 0.14f), foodPaint)
            foodPaint.color = Color.parseColor(if (darkMode) "#EC4899" else "#E11D48")
            canvas.drawCircle(fx, fy, m.cellSize * pulse, foodPaint)
        }

        // Timed Bonus Food (Golden Star or Frost Berry)
        engine.bonusFood?.let { bf ->
            val bfx = m.ox + (bf.x + 0.5f) * m.cellSize
            val bfy = m.oy + (bf.y + 0.5f) * m.cellSize
            val bColor = if (engine.bonusKind == SnakeEngine.BonusKind.GOLDEN_STAR) Color.parseColor("#F59E0B") else Color.parseColor("#38BDF8")
            foodPaint.color = Color.argb(70, Color.red(bColor), Color.green(bColor), Color.blue(bColor))
            canvas.drawCircle(bfx, bfy, m.cellSize * 0.46f, foodPaint)
            foodPaint.color = bColor
            canvas.drawCircle(bfx, bfy, m.cellSize * 0.28f, foodPaint)
        }

        // Sub-cell interpolated smooth snake ribbon
        val interp = if (countdownSec > 0f || engine.gameOver) 1f
        else (tickAccumMs.toFloat() / engine.tickIntervalMs().toFloat()).coerceIn(0f, 1f)
        val body = engine.body
        val prev = engine.prevBody
        val pts = ArrayList<Pair<Float, Float>>(body.size)
        for (i in body.indices) {
            val cur = body[i]
            val p = prev.getOrElse(i) { cur }
            // Skip wrap jump interpolation
            val useInterp = abs(cur.x - p.x) <= 1 && abs(cur.y - p.y) <= 1
            val ix = if (useInterp) p.x + (cur.x - p.x) * interp else cur.x.toFloat()
            val iy = if (useInterp) p.y + (cur.y - p.y) * interp else cur.y.toFloat()
            pts.add((m.ox + (ix + 0.5f) * m.cellSize) to (m.oy + (iy + 0.5f) * m.cellSize))
        }

        // Connect adjacent segments cleanly (tapering toward tail)
        for (i in pts.size - 1 downTo 1) {
            val (x1, y1) = pts[i]
            val (x0, y0) = pts[i - 1]
            if (abs(x1 - x0) <= m.cellSize * 1.6f && abs(y1 - y0) <= m.cellSize * 1.6f) {
                val t = i.toFloat() / max(1, pts.size - 1)
                snakePaint.strokeWidth = m.cellSize * (0.76f - 0.30f * t)
                snakePaint.color = when {
                    engine.frostTicksLeft > 0 -> Color.parseColor("#38BDF8")
                    i % 2 == 0 -> Color.parseColor(if (darkMode) "#0891B2" else "#0284C7")
                    else -> Color.parseColor(if (darkMode) "#10B981" else "#059669")
                }
                canvas.drawLine(x1, y1, x0, y0, snakePaint)
            }
        }
        // Head circle + animated tongue flick + eyes
        if (pts.isNotEmpty()) {
            val (hx, hy) = pts[0]
            val headR = m.cellSize * 0.44f
            // Tongue flick every 1.4s
            if (kotlin.math.sin(pulsePhase * 1.5f) > 0.3f && !engine.gameOver) {
                val tx = hx + engine.direction.dx * headR * 1.45f
                val ty = hy + engine.direction.dy * headR * 1.45f
                gridPaint.color = Color.parseColor("#EC4899")
                gridPaint.strokeWidth = 2f * density
                canvas.drawLine(hx, hy, tx, ty, gridPaint)
            }
            snakePaint.color = Color.parseColor("#06B6D4")
            canvas.drawCircle(hx, hy, headR, snakePaint)
            val eyeOffset = m.cellSize * 0.17f
            val eyeR = (m.cellSize * 0.085f).coerceAtLeast(1.8f)
            snakePaint.color = Color.BLACK
            val dx = engine.direction.dx * eyeOffset * 0.65f
            val dy = engine.direction.dy * eyeOffset * 0.65f
            val px = -engine.direction.dy * eyeOffset
            val py = engine.direction.dx * eyeOffset
            canvas.drawCircle(hx + dx + px, hy + dy + py, eyeR, snakePaint)
            canvas.drawCircle(hx + dx - px, hy + dy - py, eyeR, snakePaint)
        }

        juice.draw(canvas, density)

        if (countdownSec > 0f && !engine.gameOver) {
            val ceiled = kotlin.math.ceil(countdownSec.toDouble()).toInt()
            textPaint.color = Color.parseColor("#06B6D4")
            textPaint.textSize = 36f * density
            canvas.drawText(if (ceiled <= 0) "GO!" else ceiled.toString(), m.ox + m.boardW * 0.5f, m.oy + m.boardH * 0.5f, textPaint)
        } else if (paused && !engine.gameOver) {
            bgPaint.color = Color.argb(170, 0, 0, 0)
            rect.set(m.ox, m.oy, m.ox + m.boardW, m.oy + m.boardH)
            canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)
            textPaint.color = Color.parseColor("#F8FAFC")
            textPaint.textSize = 20f * density
            canvas.drawText("PAUSED", rect.centerX(), rect.centerY() - 6f * density, textPaint)
            textPaint.color = Color.parseColor("#06B6D4")
            textPaint.textSize = 12f * density
            canvas.drawText("Tap to resume", rect.centerX(), rect.centerY() + 18f * density, textPaint)
        } else if (engine.gameOver) {
            bgPaint.color = Color.argb(190, 0, 0, 0)
            rect.set(m.ox, m.oy, m.ox + m.boardW, m.oy + m.boardH)
            canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)
            textPaint.color = Color.parseColor("#F8FAFC")
            textPaint.textSize = 20f * density
            canvas.drawText(if (engine.won) "Board Cleared!" else "Game Over", rect.centerX(), rect.centerY() - 8f * density, textPaint)
            textPaint.color = Color.parseColor("#06B6D4")
            textPaint.textSize = 12f * density
            canvas.drawText("Tap to play again", rect.centerX(), rect.centerY() + 18f * density, textPaint)
        }
        canvas.restore()
    }

    companion object {
        const val KEY_SNAKE_HIGH_SCORE = "snake_high_score"
        const val KEY_SNAKE_WRAP_WALLS = "snake_wrap_walls"
    }
}

/**
 * Choreographer-driven 60/120Hz Doodle Marble Drop Canvas view with 3 board layouts,
 * Golden 3x Fever mode, ring-buffer velocity trails, spring bumpers, confetti & audio synth.
 */
@SuppressLint("ViewConstructor")
class MarbleDropView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStateChanged: (score: Int, highScore: Int, combo: Int, active: Int, queued: Int) -> Unit
) : View(context), Choreographer.FrameCallback {

    private data class TrailPt(val x: Float, val y: Float)

    private val engine = MarbleDropEngine()
    private val juice = GameJuice()
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val trails = HashMap<Int, ArrayDeque<TrailPt>>()
    private var running = false
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    private var lastPegCount = 0
    private var lastPegHapticMs = 0L
    private var wasFever = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pegPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val marblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    init {
        if (!readOnlyDecoy) {
            engine.setHighScore(prefs.getInt(KEY_MARBLE_HIGH_SCORE, 0))
        }
        emitState()
    }

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun currentLayout(): MarbleDropEngine.BoardLayout = engine.layout

    fun setBoardLayout(layout: MarbleDropEngine.BoardLayout) {
        engine.setBoardLayout(layout)
        trails.clear()
        juice.clear()
        lastPegCount = 0
        wasFever = false
        emitState()
        invalidate()
    }

    fun resetGame() {
        engine.reset(keepHighScore = !readOnlyDecoy)
        trails.clear()
        juice.clear()
        lastPegCount = 0
        wasFever = false
        emitState()
        invalidate()
    }

    fun resume() {
        running = true
        if (engine.activeCount() > 0 || engine.queuedCount() > 0 || juice.hasActiveEffects() || engine.isFeverActive()) {
            scheduleNextFrame()
        }
    }

    fun pause() {
        running = false
        cancelNextFrame()
        lastFrameNanos = 0L
    }

    fun release() {
        pause()
        trails.clear()
        juice.clear()
    }

    private fun scheduleNextFrame() {
        if (frameScheduled || !isAttachedToWindow) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun cancelNextFrame() {
        if (!frameScheduled) return
        Choreographer.getInstance().removeFrameCallback(this)
        frameScheduled = false
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (!running || !isAttachedToWindow) return
        if (lastFrameNanos == 0L) lastFrameNanos = frameTimeNanos
        val dtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.050f)
        lastFrameNanos = frameTimeNanos

        val events = engine.step(dtSec)
        val (ox, oy, scale) = computeTransform()
        val density = resources.displayMetrics.density

        if (engine.isFeverActive() && !wasFever) {
            wasFever = true
            GameSynthAudio.play(context, GameSynthAudio.SoundEvent.FeverStart)
            juice.spawnConfetti(ox + engine.feverPegX * scale, oy + engine.feverPegY * scale, count = 24)
            juice.spawnPopup(ox + engine.feverPegX * scale, oy + engine.feverPegY * scale, "3x FEVER!", GameJuice.AMBER, scale = 1.15f)
        } else if (!engine.isFeverActive()) {
            wasFever = false
        }

        if (engine.pegHitCount > lastPegCount) {
            lastPegCount = engine.pegHitCount
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastPegHapticMs >= 55L) {
                lastPegHapticMs = nowMs
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.PegPing(engine.aimX / engine.fieldWidth))
                GameSynthAudio.vibrateIfEnabled(context, 8L)
            }
        }
        if (events.isNotEmpty()) {
            saveHighScoreIfAllowed()
            for (ev in events) {
                val colorInt = when {
                    ev.basePoints >= 100 -> GameJuice.EMERALD
                    ev.basePoints >= 30 -> GameJuice.CYAN
                    else -> Color.parseColor("#94A3B8")
                }
                val bx = ox + ev.x * scale
                val by = oy + (engine.bucketTopY - 4f) * scale
                val label = if (ev.feverTriggered) "+${ev.awardedPoints} 3x" else if (ev.combo > 1) "+${ev.awardedPoints} x${ev.combo}" else "+${ev.awardedPoints}"
                juice.spawnPopup(bx, by, label, colorInt, scale = if (ev.basePoints >= 100) 1.12f else 0.95f)
                if (ev.basePoints >= 100) {
                    juice.spawnConfetti(bx, by, count = 18)
                }
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.BucketHit(max(1, ev.combo)))
                GameSynthAudio.vibrateIfEnabled(context, if (ev.basePoints >= 100) 26L else 14L)
            }
            emitState()
        }

        // Track ring-buffer velocity trails
        val activeIds = HashSet<Int>()
        for (m in engine.activeMarbles()) {
            activeIds.add(m.id)
            val q = trails.getOrPut(m.id) { ArrayDeque(8) }
            if (q.size >= 8) q.removeFirst()
            q.addLast(TrailPt(m.x, m.y))
        }
        trails.keys.retainAll(activeIds)

        juice.step(dtSec)
        invalidate()
        val anyFlashing = engine.pegs.any { it.hitFlash > 0f }
        if (running && (engine.activeCount() > 0 || engine.queuedCount() > 0 || juice.hasActiveEffects() || anyFlashing || engine.isFeverActive())) {
            scheduleNextFrame()
        } else {
            scheduleNextFrame() // keep moving fever peg alive smoothly while tab visible
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running) scheduleNextFrame()
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) pause() else resume()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val (ox, _, scale) = computeTransform()
        val normX = ((event.x - ox) / scale).coerceIn(MarbleDropEngine.MIN_AIM_X, MarbleDropEngine.MAX_AIM_X)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                engine.setAimX(normX)
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                engine.setAimX(normX)
                if (engine.queueDrop(normX)) {
                    GameSynthAudio.vibrateIfEnabled(context, 12L)
                    running = true
                    emitState()
                    scheduleNextFrame()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun saveHighScoreIfAllowed() {
        if (readOnlyDecoy) return
        val saved = prefs.getInt(KEY_MARBLE_HIGH_SCORE, 0)
        if (engine.highScore > saved) {
            prefs.edit().putInt(KEY_MARBLE_HIGH_SCORE, engine.highScore).apply()
        }
    }

    private fun emitState() {
        onStateChanged(engine.score, engine.highScore, engine.combo, engine.activeCount(), engine.queuedCount())
    }

    private data class FieldTransform(val ox: Float, val oy: Float, val scale: Float)

    private fun computeTransform(): FieldTransform {
        val density = resources.displayMetrics.density
        val pad = 6f * density
        val availW = (width - pad * 2f).coerceAtLeast(10f)
        val availH = (height - pad * 2f).coerceAtLeast(10f)
        val scale = min(availW / engine.fieldWidth, availH / engine.fieldHeight)
        val fw = engine.fieldWidth * scale
        val fh = engine.fieldHeight * scale
        return FieldTransform((width - fw) * 0.5f, (height - fh) * 0.5f, scale)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val (ox, oy, scale) = computeTransform()
        val fw = engine.fieldWidth * scale
        val fh = engine.fieldHeight * scale

        bgPaint.color = Color.parseColor(if (darkMode) "#05070B" else "#FFFFFF")
        rect.set(ox, oy, ox + fw, oy + fh)
        canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)

        strokePaint.strokeWidth = 1.8f * density
        strokePaint.color = if (engine.isFeverActive()) Color.parseColor("#F59E0B") else Color.parseColor(if (darkMode) "#262D40" else "#CBD5E1")
        canvas.drawRoundRect(rect, 14f * density, 14f * density, strokePaint)

        // Ball queue capacity pips top-left
        val remaining = (engine.maxActiveMarbles + engine.maxPendingQueue) - (engine.activeCount() + engine.queuedCount())
        for (i in 0 until (engine.maxActiveMarbles + engine.maxPendingQueue)) {
            marblePaint.color = if (i < remaining) Color.parseColor("#06B6D4") else Color.parseColor(if (darkMode) "#1E293B" else "#CBD5E1")
            canvas.drawCircle(ox + 12f * density + i * 9f * density, oy + 12f * density, 3f * density, marblePaint)
        }
        if (engine.isFeverActive()) {
            textPaint.textSize = 10f * density
            textPaint.color = Color.parseColor("#F59E0B")
            canvas.drawText("3x FEVER ${engine.feverTimerSec.roundToInt()}s", ox + fw - 44f * density, oy + 15f * density, textPaint)
        }

        // Trajectory preview + aim marble
        val aimPxX = ox + engine.aimX * scale
        val aimPxY = oy + 10f * scale
        strokePaint.strokeWidth = 1.2f * density
        strokePaint.color = Color.argb(90, 6, 182, 212)
        val preview = engine.previewTrajectory(engine.aimX, 10)
        for (idx in preview.indices step 2) {
            val (px, py) = preview[idx]
            canvas.drawCircle(ox + px * scale, oy + py * scale, 1.5f * density, strokePaint)
        }
        marblePaint.color = Color.argb(190, 6, 182, 212)
        canvas.drawCircle(aimPxX, aimPxY, engine.marbleRadius * scale, marblePaint)

        // Moving Golden 3x Fever Peg
        val fpx = ox + engine.feverPegX * scale
        val fpy = oy + engine.feverPegY * scale
        val fpr = engine.feverPegRadius * scale
        pegPaint.color = Color.argb(85, 245, 158, 11)
        canvas.drawCircle(fpx, fpy, fpr * 1.6f, pegPaint)
        pegPaint.color = Color.parseColor("#F59E0B")
        canvas.drawCircle(fpx, fpy, fpr, pegPaint)

        // Pegs
        for (peg in engine.pegs) {
            val px = ox + peg.x * scale
            val py = oy + peg.y * scale
            val pr = peg.radius * scale
            pegPaint.color = when {
                peg.hitFlash > 0.05f -> Color.argb((180 + (75 * peg.hitFlash).roundToInt()).coerceAtMost(255), 6, 182, 212)
                peg.spring -> Color.parseColor("#EC4899")
                else -> Color.parseColor(if (darkMode) "#334155" else "#94A3B8")
            }
            canvas.drawCircle(px, py, pr, pegPaint)
            if (peg.hitFlash > 0.1f) {
                pegPaint.color = Color.argb((80 * peg.hitFlash).roundToInt(), 6, 182, 212)
                canvas.drawCircle(px, py, pr * 1.85f, pegPaint)
            }
        }

        // Buckets
        val bw = engine.fieldWidth / engine.bucketPoints.size
        val btTop = oy + engine.bucketTopY * scale
        val btBot = oy + fh - 3f * density
        textPaint.textSize = (11f * density).coerceAtLeast(10f)
        for (i in engine.bucketPoints.indices) {
            val pts = engine.bucketPoints[i] * (if (engine.isFeverActive()) 3 else 1)
            val bx = ox + i * bw * scale
            val fillHex = when {
                engine.isFeverActive() -> if (darkMode) "#2A1B06" else "#FEF3C7"
                engine.bucketPoints[i] >= 100 -> if (darkMode) "#062A20" else "#D1FAE5"
                engine.bucketPoints[i] >= 30 -> if (darkMode) "#071B24" else "#ECFEFF"
                else -> if (darkMode) "#111520" else "#F1F5F9"
            }
            val labelHex = when {
                engine.isFeverActive() -> "#F59E0B"
                engine.bucketPoints[i] >= 100 -> if (darkMode) "#10B981" else "#059669"
                engine.bucketPoints[i] >= 30 -> if (darkMode) "#06B6D4" else "#0891B2"
                else -> if (darkMode) "#94A3B8" else "#475569"
            }
            bgPaint.color = Color.parseColor(fillHex)
            rect.set(bx + 2f * density, btTop, bx + bw * scale - 2f * density, btBot)
            canvas.drawRoundRect(rect, 6f * density, 6f * density, bgPaint)
            textPaint.color = Color.parseColor(labelHex)
            val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(pts.toString(), rect.centerX(), baseline, textPaint)
        }

        // Trails & Active Marbles
        for (m in engine.activeMarbles()) {
            val q = trails[m.id]
            if (q != null && q.size > 1) {
                var idx = 0
                val n = q.size
                for (pt in q) {
                    val f = (idx + 1).toFloat() / n.toFloat()
                    marblePaint.color = Color.argb((75 * f).roundToInt(), 56, 189, 248)
                    canvas.drawCircle(ox + pt.x * scale, oy + pt.y * scale, engine.marbleRadius * scale * (0.4f + 0.5f * f), marblePaint)
                    idx++
                }
            }
            val mx = ox + m.x * scale
            val my = oy + m.y * scale
            val mr = engine.marbleRadius * scale
            marblePaint.color = Color.argb(65, 6, 182, 212)
            canvas.drawCircle(mx, my, mr * 1.45f, marblePaint)
            marblePaint.color = Color.parseColor(if (darkMode) "#38BDF8" else "#0284C7")
            canvas.drawCircle(mx, my, mr, marblePaint)
            marblePaint.color = Color.WHITE
            canvas.drawCircle(mx - mr * 0.28f, my - mr * 0.28f, mr * 0.25f, marblePaint)
        }

        juice.draw(canvas, density)
    }

    companion object {
        const val KEY_MARBLE_HIGH_SCORE = "marble_high_score"
    }
}
