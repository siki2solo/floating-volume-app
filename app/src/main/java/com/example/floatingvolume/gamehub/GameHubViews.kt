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
 * Pure-Kotlin 2048 game engine (zero android.* and zero org.json dependencies).
 */
class Game2048Engine(
    private val rng: (Int) -> Int = { bound -> Random.nextInt(bound) }
) {
    enum class Direction { LEFT, RIGHT, UP, DOWN }

    var board: IntArray = IntArray(16)
        private set
    var score: Int = 0
        private set
    var bestScore: Int = 0
        private set
    var canUndo: Boolean = false
        private set
    var gameOver: Boolean = false
        private set

    private var undoBoard: IntArray = IntArray(16)
    private var undoScore: Int = 0

    init {
        reset(keepBest = true)
    }

    fun reset(keepBest: Boolean = true) {
        board = IntArray(16)
        score = 0
        if (!keepBest) bestScore = 0
        canUndo = false
        undoBoard = IntArray(16)
        undoScore = 0
        gameOver = false
        spawnRandomTile()
        spawnRandomTile()
    }

    fun setBoardForTest(cells: IntArray, scoreVal: Int = 0, bestVal: Int = 0) {
        require(cells.size == 16) { "Board must have 16 cells" }
        board = cells.copyOf()
        score = scoreVal.coerceAtLeast(0)
        bestScore = max(bestVal.coerceAtLeast(0), score)
        canUndo = false
        undoBoard = IntArray(16)
        undoScore = 0
        gameOver = computeGameOver(board)
    }

    fun move(direction: Direction): Boolean {
        if (gameOver) return false
        val prevBoard = board.copyOf()
        val prevScore = score
        var gained = 0
        val next = IntArray(16)

        for (i in 0..3) {
            val line = IntArray(4) { j ->
                when (direction) {
                    Direction.LEFT -> board[i * 4 + j]
                    Direction.RIGHT -> board[i * 4 + (3 - j)]
                    Direction.UP -> board[j * 4 + i]
                    Direction.DOWN -> board[(3 - j) * 4 + i]
                }
            }
            val (merged, delta) = slideAndMergeLine(line)
            gained += delta
            for (j in 0..3) {
                val targetIdx = when (direction) {
                    Direction.LEFT -> i * 4 + j
                    Direction.RIGHT -> i * 4 + (3 - j)
                    Direction.UP -> j * 4 + i
                    Direction.DOWN -> (3 - j) * 4 + i
                }
                next[targetIdx] = merged[j]
            }
        }

        val changed = !next.contentEquals(prevBoard)
        if (!changed) return false

        undoBoard = prevBoard
        undoScore = prevScore
        canUndo = true
        board = next
        score = prevScore + gained
        if (score > bestScore) bestScore = score
        spawnRandomTile()
        gameOver = computeGameOver(board)
        return true
    }

    fun undo(): Boolean {
        if (!canUndo) return false
        board = undoBoard.copyOf()
        score = undoScore
        canUndo = false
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
        canUndo = parsedHasUndo == 1
        undoScore = parsedUndoScore
        undoBoard = parsedUndoBoard
        gameOver = computeGameOver(board)
        return true
    }

    private fun parseBoardCsv(csv: String): IntArray? {
        val tokens = csv.split(",")
        if (tokens.size != 16) return null
        val out = IntArray(16)
        for (i in 0..15) {
            val v = tokens[i].toIntOrNull() ?: return null
            if (v < 0 || (v > 0 && !isPowerOfTwo(v))) return null
            out[i] = v
        }
        return out
    }

    private fun isPowerOfTwo(n: Int): Boolean = n > 0 && (n and (n - 1)) == 0

    private fun slideAndMergeLine(input: IntArray): Pair<IntArray, Int> {
        val nonZero = IntArray(4)
        var count = 0
        for (v in input) {
            if (v != 0) nonZero[count++] = v
        }
        val out = IntArray(4)
        var read = 0
        var write = 0
        var gained = 0
        while (read < count) {
            if (read + 1 < count && nonZero[read] == nonZero[read + 1]) {
                val merged = nonZero[read] * 2
                out[write++] = merged
                gained += merged
                read += 2
            } else {
                out[write++] = nonZero[read]
                read += 1
            }
        }
        return out to gained
    }

    private fun spawnRandomTile() {
        val empties = IntArray(16)
        var n = 0
        for (i in 0..15) {
            if (board[i] == 0) empties[n++] = i
        }
        if (n == 0) return
        val pick = empties[rng(n).coerceIn(0, n - 1)]
        val value = if (rng(10) == 9) 4 else 2
        board[pick] = value
    }

    private fun computeGameOver(cells: IntArray): Boolean {
        for (i in 0..15) {
            if (cells[i] == 0) return false
        }
        for (r in 0..3) {
            for (c in 0..3) {
                val v = cells[r * 4 + c]
                if (c < 3 && v == cells[r * 4 + c + 1]) return false
                if (r < 3 && v == cells[(r + 1) * 4 + c]) return false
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
    private val recentList = ArrayList<Long>(5)
    private var readyAtNanos: Long = 0L

    fun recentResults(): List<Long> = recentList.toList()

    fun rollingAverageMs(): Long? {
        if (recentList.isEmpty()) return null
        return recentList.sum() / recentList.size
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
                readyAtNanos = 0L
                TapOutcome.FALSE_START
            }
            State.READY -> {
                val elapsedMs = ((nowNanos - readyAtNanos) / 1_000_000L).coerceAtLeast(1L)
                lastMs = elapsedMs
                if (bestMs == null || elapsedMs < bestMs!!) {
                    bestMs = elapsedMs
                }
                if (recentList.size >= 5) {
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
        recentList.clear()
        readyAtNanos = 0L
    }

    fun serialize(): String {
        val bestStr = bestMs?.toString() ?: ""
        val listStr = recentList.joinToString(",")
        return "v1|$bestStr|$listStr"
    }

    fun deserialize(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val parts = raw.split("|")
        if (parts.size != 3 || parts[0] != "v1") return false
        val parsedBest = if (parts[1].isBlank()) null else parts[1].toLongOrNull()?.takeIf { it > 0L }
        val parsedRecent = if (parts[2].isBlank()) {
            emptyList()
        } else {
            parts[2].split(",").mapNotNull { it.toLongOrNull()?.takeIf { v -> v > 0L } }.takeLast(5)
        }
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
 * Multi-touch & Dead-Pixel color cycler canvas view.
 */
@SuppressLint("ViewConstructor")
class TouchTestView(
    context: Context,
    private var darkMode: Boolean,
    private val onStatsUpdated: (activePointers: Int, estHz: Int, refreshHz: Int) -> Unit,
    private val onDeadPixelModeChanged: (Boolean) -> Unit
) : View(context) {

    private data class PointerPoint(val id: Int, var x: Float, var y: Float)

    private val pointers = LinkedHashMap<Int, PointerPoint>()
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
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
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
            }
        }
        lastEventNanos = nowNanos

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                pointers[id] = PointerPoint(id, event.getX(idx), event.getY(idx))
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val pt = pointers[id]
                    if (pt != null) {
                        pt.x = event.getX(i)
                        pt.y = event.getY(i)
                    } else {
                        pointers[id] = PointerPoint(id, event.getX(i), event.getY(i))
                    }
                }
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
            canvas.drawText(label, pt.x.coerceIn(60f * density, width - 60f * density), max(22f * density, pt.y - 36f * density), textPaint)
        }
    }
}

/**
 * Pure Canvas 2048 board view with auto-save/resume, API 29+ 200dp-capped gesture exclusion rects,
 * and Duress read-only decoy support.
 */
@SuppressLint("ViewConstructor")
class Game2048View(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStateChanged: (score: Int, best: Int, canUndo: Boolean, gameOver: Boolean) -> Unit
) : View(context) {

    private val engine = Game2048Engine()
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private var downX = 0f
    private var downY = 0f
    private var swipeHandled = false

    private val boardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    init {
        if (!readOnlyDecoy) {
            engine.deserialize(prefs.getString(KEY_2048_STATE, null))
        }
        emitState()
    }

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun undoMove() {
        if (engine.undo()) {
            vibrateMerge(12L)
            persistIfAllowed()
            emitState()
            invalidate()
        }
    }

    fun restartGame() {
        engine.reset(keepBest = !readOnlyDecoy)
        persistIfAllowed()
        emitState()
        invalidate()
    }

    fun saveNow() {
        persistIfAllowed()
    }

    private fun persistIfAllowed() {
        if (readOnlyDecoy) return
        prefs.edit().putString(KEY_2048_STATE, engine.serialize()).apply()
    }

    private fun emitState() {
        onStateChanged(engine.score, engine.bestScore, engine.canUndo, engine.gameOver)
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
        // Android enforces <= 200dp cumulative exclusion height per edge on API 29+.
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
                        vibrateMerge(14L)
                        persistIfAllowed()
                        emitState()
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val density = resources.displayMetrics.density
        val pad = 10f * density
        val gap = 8f * density
        val boardRectLeft = (width - size) * 0.5f
        val boardRectTop = (height - size) * 0.5f

        boardBgPaint.color = Color.parseColor(if (darkMode) "#0E0E12" else "#CBD5E1")
        rect.set(boardRectLeft, boardRectTop, boardRectLeft + size, boardRectTop + size)
        canvas.drawRoundRect(rect, 16f * density, 16f * density, boardBgPaint)

        val cellSize = (size - pad * 2f - gap * 3f) / 4f
        for (r in 0..3) {
            for (c in 0..3) {
                val value = engine.board[r * 4 + c]
                val left = boardRectLeft + pad + c * (cellSize + gap)
                val top = boardRectTop + pad + r * (cellSize + gap)
                rect.set(left, top, left + cellSize, top + cellSize)
                cellPaint.color = tileBackgroundColor(value, darkMode)
                canvas.drawRoundRect(rect, 10f * density, 10f * density, cellPaint)

                if (value > 0) {
                    val label = value.toString()
                    val scaleFactor = when {
                        label.length <= 2 -> 0.40f
                        label.length == 3 -> 0.34f
                        else -> 0.28f
                    }
                    textPaint.textSize = cellSize * scaleFactor
                    textPaint.color = tileTextColor(value, darkMode)
                    val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
                    canvas.drawText(label, rect.centerX(), baseline, textPaint)
                }
            }
        }

        if (engine.gameOver) {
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

    private fun vibrateMerge(durationMs: Long) {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    companion object {
        const val KEY_2048_STATE = "game2048_state"
    }
}

/**
 * Monotonic Reaction Trainer view (1.5-4.5s random delay, #06B6D4 flash, false-start guard,
 * rolling last-5 average, and lifecycle-safe Handler cleanup).
 */
@SuppressLint("ViewConstructor")
class ReactionGameView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStatsChanged: (lastMs: Long?, avg5Ms: Long?, bestMs: Long?, state: ReactionTrainerEngine.State) -> Unit
) : View(context) {

    private val engine = ReactionTrainerEngine()
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val showSignalRunnable = Runnable {
        engine.onSignalShown(SystemClock.elapsedRealtimeNanos())
        vibratePulse(18L)
        emitStats()
        invalidate()
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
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

    fun resetStats() {
        handler.removeCallbacks(showSignalRunnable)
        engine.resetStats()
        if (!readOnlyDecoy) {
            prefs.edit().remove(KEY_REACTION_STATS).apply()
        }
        emitStats()
        invalidate()
    }

    fun pause() {
        handler.removeCallbacks(showSignalRunnable)
        if (engine.state == ReactionTrainerEngine.State.WAITING || engine.state == ReactionTrainerEngine.State.READY) {
            engine.cancelRound()
            emitStats()
            invalidate()
        }
    }

    fun release() {
        handler.removeCallbacks(showSignalRunnable)
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            when (engine.onTap(SystemClock.elapsedRealtimeNanos())) {
                ReactionTrainerEngine.TapOutcome.STARTED -> {
                    handler.removeCallbacks(showSignalRunnable)
                    val delayMs = Random.nextLong(1_500L, 4_501L)
                    handler.postDelayed(showSignalRunnable, delayMs)
                }
                ReactionTrainerEngine.TapOutcome.FALSE_START -> {
                    handler.removeCallbacks(showSignalRunnable)
                    vibratePulse(35L)
                }
                ReactionTrainerEngine.TapOutcome.MEASURED -> {
                    handler.removeCallbacks(showSignalRunnable)
                    if (!readOnlyDecoy) {
                        prefs.edit().putString(KEY_REACTION_STATS, engine.serialize()).apply()
                    }
                    vibratePulse(14L)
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

        val (bgHex, strokeHex, title, subtitle, textHex) = when (engine.state) {
            ReactionTrainerEngine.State.IDLE -> Quint(
                if (darkMode) "#0E0E12" else "#FFFFFF",
                if (darkMode) "#262D40" else "#CBD5E1",
                "Tap to Start",
                "Wait for cyan flash, then tap fast",
                if (darkMode) "#F8FAFC" else "#0F172A"
            )
            ReactionTrainerEngine.State.WAITING -> Quint(
                if (darkMode) "#1C140A" else "#FEF3C7",
                "#F59E0B",
                "Wait...",
                "Hold steady until cyan",
                if (darkMode) "#FDE68A" else "#92400E"
            )
            ReactionTrainerEngine.State.READY -> Quint(
                "#06B6D4",
                "#67E8F9",
                "TAP NOW",
                "Go!",
                "#000000"
            )
            ReactionTrainerEngine.State.TOO_EARLY -> Quint(
                if (darkMode) "#260B10" else "#FEE2E2",
                "#EF4444",
                "Too early!",
                "Tap to try again",
                if (darkMode) "#FCA5A5" else "#991B1B"
            )
            ReactionTrainerEngine.State.RESULT -> Quint(
                if (darkMode) "#06211A" else "#D1FAE5",
                "#10B981",
                "${engine.lastMs ?: 0} ms",
                "Tap to go again",
                if (darkMode) "#6EE7B7" else "#065F46"
            )
        }

        bgPaint.color = Color.parseColor(bgHex)
        strokePaint.color = Color.parseColor(strokeHex)
        strokePaint.strokeWidth = 2f * density
        canvas.drawRoundRect(cardRect, 18f * density, 18f * density, bgPaint)
        canvas.drawRoundRect(cardRect, 18f * density, 18f * density, strokePaint)

        titlePaint.color = Color.parseColor(textHex)
        titlePaint.textSize = 28f * density
        canvas.drawText(title, cardRect.centerX(), cardRect.centerY() - 4f * density, titlePaint)

        subPaint.color = Color.parseColor(textHex)
        subPaint.alpha = 205
        subPaint.textSize = 12f * density
        canvas.drawText(subtitle, cardRect.centerX(), cardRect.centerY() + 26f * density, subPaint)
    }

    private fun vibratePulse(durationMs: Long) {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private data class Quint(val a: String, val b: String, val c: String, val d: String, val e: String)

    companion object {
        const val KEY_REACTION_STATS = "reaction_stats"
    }
}

/**
 * Pure-Kotlin Neon Snake engine (zero android.* and zero org.json.* dependencies).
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

    enum class StepResult { MOVED, ATE_FOOD, COLLIDED_WALL, COLLIDED_SELF, WON, GAME_OVER }

    data class Cell(val x: Int, val y: Int)

    var body: List<Cell> = emptyList()
        private set
    var food: Cell? = null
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
        direction = Direction.RIGHT
        queuedDirection = Direction.RIGHT
        score = 0
        foodEaten = 0
        if (!keepBest) bestScore = 0
        gameOver = false
        won = false
        food = spawnFoodAvoidingOccupied()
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
        direction = heading
        queuedDirection = heading
        food = foodCell
        score = scoreVal.coerceAtLeast(0)
        bestScore = max(bestVal.coerceAtLeast(0), score)
        foodEaten = eatenCount.coerceAtLeast(0)
        gameOver = false
        won = false
    }

    fun queueDirection(next: Direction): Boolean {
        if (gameOver) return false
        // Guard against 180-degree reversal into the snake neck relative to current committed heading.
        if (next.isOpposite(direction)) return false
        queuedDirection = next
        return true
    }

    fun tickIntervalMs(): Long {
        val interval = 200L - (foodEaten * 8L)
        return interval.coerceIn(88L, 200L)
    }

    fun step(): StepResult {
        if (gameOver) return StepResult.GAME_OVER
        if (!queuedDirection.isOpposite(direction)) {
            direction = queuedDirection
        }
        val head = body.first()
        val nextHead = Cell(head.x + direction.dx, head.y + direction.dy)
        if (nextHead.x !in 0 until cols || nextHead.y !in 0 until rows) {
            gameOver = true
            return StepResult.COLLIDED_WALL
        }
        val willEat = (food != null && nextHead == food)
        val selfTargets = if (willEat) body else body.dropLast(1)
        if (selfTargets.contains(nextHead)) {
            gameOver = true
            return StepResult.COLLIDED_SELF
        }
        val nextBody = ArrayList<Cell>(body.size + if (willEat) 1 else 0)
        nextBody.add(nextHead)
        val copyCount = if (willEat) body.size else body.size - 1
        for (i in 0 until copyCount) {
            nextBody.add(body[i])
        }
        body = nextBody

        if (willEat) {
            foodEaten += 1
            score += 10
            if (score > bestScore) bestScore = score
            val nextFood = spawnFoodAvoidingOccupied()
            food = nextFood
            if (nextFood == null) {
                won = true
                gameOver = true
                return StepResult.WON
            }
            return StepResult.ATE_FOOD
        }
        return StepResult.MOVED
    }

    private fun spawnFoodAvoidingOccupied(): Cell? {
        val occupied = body.toHashSet()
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
 * Fixed-timestep accumulator with <= 50ms dt clamping yields identical physics on 60Hz & 120Hz displays.
 */
class MarbleDropEngine {

    data class Peg(val x: Float, val y: Float, val radius: Float, var hitFlash: Float = 0f)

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
        val x: Float
    )

    val fieldWidth: Float = 100f
    val fieldHeight: Float = 140f
    val marbleRadius: Float = 2.5f
    val pegRadius: Float = 2.0f
    val bucketTopY: Float = 123f
    val bucketPoints: IntArray = intArrayOf(10, 30, 100, 30, 10)
    val maxActiveMarbles: Int = 3
    val maxPendingQueue: Int = 5

    val pegs: List<Peg> = buildPegLayout()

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

    fun setAimX(rawX: Float) {
        aimX = rawX.coerceIn(MIN_AIM_X, MAX_AIM_X)
    }

    fun setHighScore(value: Int) {
        highScore = max(highScore, value.coerceAtLeast(0))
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
        // Decay peg flash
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

            // Peg collisions
            val minDist = marbleRadius + pegRadius
            for (pIdx in pegs.indices) {
                val p = pegs[pIdx]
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
                        // Deterministic nudge so vertical dead-center never stalls atop a peg.
                        nx = if ((m.id + pIdx) % 2 == 0) 0.45f else -0.45f
                        ny = -0.89f
                    }
                    val overlap = minDist - dist
                    m.x += nx * overlap
                    m.y += ny * overlap
                    val vn = m.vx * nx + m.vy * ny
                    if (vn < 0f) {
                        m.vx -= (1f + PEG_RESTITUTION) * vn * nx
                        m.vy -= (1f + PEG_RESTITUTION) * vn * ny
                        // Slight deterministic side kick prevents endless crest bouncing.
                        if (abs(m.vx) < 8.0f) {
                            m.vx += if (dx >= 0f) 10.0f else -10.0f
                        }
                        m.vx = m.vx.coerceIn(-90f, 90f)
                        m.vy = m.vy.coerceIn(-110f, 240f)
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
                val multiplier = max(1, nextCombo)
                val awarded = basePts * multiplier
                score += awarded
                if (score > highScore) highScore = score
                eventsOut.add(BucketEvent(bIdx, basePts, awarded, combo, m.x))
                iterator.remove()
            }
        }

        // Refill active slots from FIFO pending queue
        while (activeList.size < maxActiveMarbles && pendingQueue.isNotEmpty()) {
            spawnMarble(pendingQueue.removeFirst())
        }
    }

    private fun spawnMarble(x: Float) {
        val id = nextMarbleId++
        totalDrops += 1
        // Tiny deterministic micro-bias avoids unnatural straight-column deadlocks.
        val initialVx = if (id % 2 == 0) 4.0f else -4.0f
        activeList.add(Marble(id = id, x = x, y = 10f, vx = initialVx, vy = 8f))
    }

    private fun buildPegLayout(): List<Peg> {
        val out = ArrayList<Peg>()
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
 * Choreographer-driven 60/120Hz Neon Snake Canvas view with API 29+ 200dp gesture exclusion,
 * AMOLED/Light parity, isolated high-score persistence, and 0 MB standby teardown.
 */
@SuppressLint("ViewConstructor")
class SnakeGameView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStateChanged: (score: Int, best: Int, speedPct: Int, gameOver: Boolean, won: Boolean) -> Unit
) : View(context), Choreographer.FrameCallback {

    private val engine = SnakeEngine()
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private var running = false
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    private var tickAccumMs = 0L
    private var pulsePhase = 0f

    private var downX = 0f
    private var downY = 0f
    private var swipeHandled = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val snakePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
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
        }
        emitState()
    }

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun restartGame() {
        engine.reset(keepBest = !readOnlyDecoy)
        tickAccumMs = 0L
        lastFrameNanos = 0L
        emitState()
        resume()
        invalidate()
    }

    fun resume() {
        if (engine.gameOver) return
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
        if (lastFrameNanos == 0L) {
            lastFrameNanos = frameTimeNanos
        }
        val dtMs = ((frameTimeNanos - lastFrameNanos) / 1_000_000L).coerceIn(0L, 50L)
        lastFrameNanos = frameTimeNanos
        pulsePhase += dtMs * 0.006f
        tickAccumMs += dtMs

        val interval = engine.tickIntervalMs()
        if (tickAccumMs >= interval) {
            tickAccumMs -= interval
            val result = engine.step()
            when (result) {
                SnakeEngine.StepResult.ATE_FOOD -> {
                    CrosshairOverlayController.vibrateTick(context, 16L)
                    saveHighScoreIfAllowed()
                    emitState()
                }
                SnakeEngine.StepResult.WON -> {
                    CrosshairOverlayController.vibrateTick(context, 36L)
                    saveHighScoreIfAllowed()
                    running = false
                    emitState()
                }
                SnakeEngine.StepResult.COLLIDED_WALL,
                SnakeEngine.StepResult.COLLIDED_SELF -> {
                    CrosshairOverlayController.vibrateTick(context, 40L)
                    saveHighScoreIfAllowed()
                    running = false
                    emitState()
                }
                else -> Unit
            }
        }
        invalidate()
        if (running) scheduleNextFrame()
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
        if (!hasWindowFocus) {
            pause()
        } else if (!engine.gameOver) {
            resume()
        }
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        if (width <= 0 || height <= 0) return

        val pad = 6f * density
        val availW = (width - pad * 2f).coerceAtLeast(10f)
        val availH = (height - pad * 2f).coerceAtLeast(10f)
        val cellSize = min(availW / engine.cols, availH / engine.rows)
        val boardW = cellSize * engine.cols
        val boardH = cellSize * engine.rows
        val ox = (width - boardW) * 0.5f
        val oy = (height - boardH) * 0.5f

        bgPaint.color = Color.parseColor(if (darkMode) "#05070B" else "#FFFFFF")
        rect.set(ox, oy, ox + boardW, oy + boardH)
        canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)

        gridPaint.strokeWidth = 1f * density
        gridPaint.color = Color.parseColor(if (darkMode) "#131926" else "#E2E8F0")
        for (c in 1 until engine.cols) {
            val x = ox + c * cellSize
            canvas.drawLine(x, oy, x, oy + boardH, gridPaint)
        }
        for (r in 1 until engine.rows) {
            val y = oy + r * cellSize
            canvas.drawLine(ox, y, ox + boardW, y, gridPaint)
        }
        // Border
        gridPaint.strokeWidth = 1.6f * density
        gridPaint.color = Color.parseColor(if (darkMode) "#262D40" else "#CBD5E1")
        canvas.drawRoundRect(rect, 14f * density, 14f * density, gridPaint)

        // Food gem
        engine.food?.let { f ->
            val fx = ox + (f.x + 0.5f) * cellSize
            val fy = oy + (f.y + 0.5f) * cellSize
            val pulse = 0.34f + 0.06f * kotlin.math.sin(pulsePhase)
            foodPaint.color = Color.parseColor(if (darkMode) "#EC4899" else "#E11D48")
            canvas.drawCircle(fx, fy, cellSize * pulse, foodPaint)
            foodPaint.color = Color.argb(75, 236, 72, 153)
            canvas.drawCircle(fx, fy, cellSize * (pulse + 0.14f), foodPaint)
        }

        // Snake segments
        val body = engine.body
        for (i in body.indices.reversed()) {
            val seg = body[i]
            val inset = if (i == 0) cellSize * 0.07f else cellSize * 0.12f
            val left = ox + seg.x * cellSize + inset
            val top = oy + seg.y * cellSize + inset
            rect.set(left, top, left + cellSize - inset * 2f, top + cellSize - inset * 2f)
            snakePaint.color = when {
                i == 0 -> Color.parseColor("#06B6D4")
                i % 2 == 0 -> Color.parseColor(if (darkMode) "#0891B2" else "#0284C7")
                else -> Color.parseColor(if (darkMode) "#10B981" else "#059669")
            }
            canvas.drawRoundRect(rect, cellSize * 0.28f, cellSize * 0.28f, snakePaint)
            if (i == 0) {
                // Orientation eyes
                val ecx = rect.centerX()
                val ecy = rect.centerY()
                val eyeOffset = cellSize * 0.17f
                val eyeR = (cellSize * 0.08f).coerceAtLeast(1.8f)
                snakePaint.color = Color.parseColor("#000000")
                val dx = engine.direction.dx * eyeOffset * 0.7f
                val dy = engine.direction.dy * eyeOffset * 0.7f
                val px = -engine.direction.dy * eyeOffset
                val py = engine.direction.dx * eyeOffset
                canvas.drawCircle(ecx + dx + px, ecy + dy + py, eyeR, snakePaint)
                canvas.drawCircle(ecx + dx - px, ecy + dy - py, eyeR, snakePaint)
            }
        }

        if (engine.gameOver) {
            bgPaint.color = Color.argb(190, 0, 0, 0)
            rect.set(ox, oy, ox + boardW, oy + boardH)
            canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)
            textPaint.color = Color.parseColor("#F8FAFC")
            textPaint.textSize = 20f * density
            canvas.drawText(if (engine.won) "Board Cleared!" else "Game Over", rect.centerX(), rect.centerY() - 8f * density, textPaint)
            textPaint.color = Color.parseColor("#06B6D4")
            textPaint.textSize = 12f * density
            canvas.drawText("Tap to play again", rect.centerX(), rect.centerY() + 18f * density, textPaint)
        }
    }

    companion object {
        const val KEY_SNAKE_HIGH_SCORE = "snake_high_score"
    }
}

/**
 * Choreographer-driven 60/120Hz Doodle Marble Drop Canvas view.
 * Touch-only aim & drop (zero accelerometer/sensors), fixed-timestep dt clamping (<= 50ms),
 * AMOLED/Light parity, isolated high-score persistence, and 0 MB standby teardown.
 */
@SuppressLint("ViewConstructor")
class MarbleDropView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStateChanged: (score: Int, highScore: Int, combo: Int, active: Int, queued: Int) -> Unit
) : View(context), Choreographer.FrameCallback {

    private data class FloatingPopup(var x: Float, var y: Float, val text: String, var life: Float, val colorHex: String)

    private val engine = MarbleDropEngine()
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val popups = ArrayList<FloatingPopup>()
    private var running = false
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    private var lastPegCount = 0
    private var lastPegHapticMs = 0L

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

    fun resetGame() {
        engine.reset(keepHighScore = !readOnlyDecoy)
        popups.clear()
        lastPegCount = 0
        emitState()
        invalidate()
    }

    fun resume() {
        running = true
        if (engine.activeCount() > 0 || engine.queuedCount() > 0 || popups.isNotEmpty()) {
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
        popups.clear()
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
        if (lastFrameNanos == 0L) {
            lastFrameNanos = frameTimeNanos
        }
        val dtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.050f)
        lastFrameNanos = frameTimeNanos

        val events = engine.step(dtSec)
        if (engine.pegHitCount > lastPegCount) {
            lastPegCount = engine.pegHitCount
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastPegHapticMs >= 75L) {
                lastPegHapticMs = nowMs
                CrosshairOverlayController.vibrateTick(context, 8L)
            }
        }
        if (events.isNotEmpty()) {
            saveHighScoreIfAllowed()
            for (ev in events) {
                val color = when {
                    ev.basePoints >= 100 -> "#10B981"
                    ev.basePoints >= 30 -> "#06B6D4"
                    else -> "#94A3B8"
                }
                val label = if (ev.combo > 1) "+${ev.awardedPoints} x${ev.combo}" else "+${ev.awardedPoints}"
                popups.add(FloatingPopup(ev.x, engine.bucketTopY - 4f, label, 1.0f, color))
                CrosshairOverlayController.vibrateTick(context, if (ev.basePoints >= 100) 28L else 14L)
            }
            emitState()
        }

        val pIt = popups.iterator()
        while (pIt.hasNext()) {
            val p = pIt.next()
            p.y -= dtSec * 24f
            p.life -= dtSec * 1.15f
            if (p.life <= 0f) pIt.remove()
        }

        invalidate()
        val anyFlashing = engine.pegs.any { it.hitFlash > 0f }
        if (running && (engine.activeCount() > 0 || engine.queuedCount() > 0 || popups.isNotEmpty() || anyFlashing)) {
            scheduleNextFrame()
        } else {
            lastFrameNanos = 0L
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running && (engine.activeCount() > 0 || engine.queuedCount() > 0)) {
            scheduleNextFrame()
        }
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
                    CrosshairOverlayController.vibrateTick(context, 12L)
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

        strokePaint.strokeWidth = 1.6f * density
        strokePaint.color = Color.parseColor(if (darkMode) "#262D40" else "#CBD5E1")
        canvas.drawRoundRect(rect, 14f * density, 14f * density, strokePaint)

        // Aim guide line + preview marble at top
        val aimPxX = ox + engine.aimX * scale
        val aimPxY = oy + 10f * scale
        strokePaint.strokeWidth = 1.2f * density
        strokePaint.color = Color.argb(95, 6, 182, 212)
        var dashY = aimPxY + engine.marbleRadius * scale * 1.4f
        val maxDashY = oy + 24f * scale
        while (dashY < maxDashY) {
            canvas.drawLine(aimPxX, dashY, aimPxX, min(dashY + 4f * density, maxDashY), strokePaint)
            dashY += 8f * density
        }
        marblePaint.color = Color.argb(190, 6, 182, 212)
        canvas.drawCircle(aimPxX, aimPxY, engine.marbleRadius * scale, marblePaint)

        // Pegs
        for (peg in engine.pegs) {
            val px = ox + peg.x * scale
            val py = oy + peg.y * scale
            val pr = peg.radius * scale
            pegPaint.color = if (peg.hitFlash > 0.05f) {
                Color.argb(
                    (180 + (75 * peg.hitFlash).roundToInt()).coerceAtMost(255),
                    6, 182, 212
                )
            } else {
                Color.parseColor(if (darkMode) "#334155" else "#94A3B8")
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
            val pts = engine.bucketPoints[i]
            val bx = ox + i * bw * scale
            val fillHex = when {
                pts >= 100 -> if (darkMode) "#062A20" else "#D1FAE5"
                pts >= 30 -> if (darkMode) "#071B24" else "#ECFEFF"
                else -> if (darkMode) "#111520" else "#F1F5F9"
            }
            val labelHex = when {
                pts >= 100 -> if (darkMode) "#10B981" else "#059669"
                pts >= 30 -> if (darkMode) "#06B6D4" else "#0891B2"
                else -> if (darkMode) "#94A3B8" else "#475569"
            }
            bgPaint.color = Color.parseColor(fillHex)
            rect.set(bx + 2f * density, btTop, bx + bw * scale - 2f * density, btBot)
            canvas.drawRoundRect(rect, 6f * density, 6f * density, bgPaint)
            textPaint.color = Color.parseColor(labelHex)
            val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(pts.toString(), rect.centerX(), baseline, textPaint)
        }

        // Active marbles
        for (m in engine.activeMarbles()) {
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

        // Score popups
        textPaint.textSize = 12f * density
        for (p in popups) {
            val col = Color.parseColor(p.colorHex)
            textPaint.color = Color.argb((255 * p.life).roundToInt().coerceIn(0, 255), Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawText(p.text, ox + p.x * scale, oy + p.y * scale, textPaint)
        }
    }

    companion object {
        const val KEY_MARBLE_HIGH_SCORE = "marble_high_score"
    }
}
