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
import android.view.ScaleGestureDetector
import android.view.View
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Pure-Kotlin Minesweeper Pro engine (zero android.* imports).
 * Supports Classic (safe first tap clearing), No-Guess constraint-verified boards,
 * flood-fill zero expansion, chord tap, 3BV efficiency metric, and casual Shield.
 */
class MinesweeperEngine(
    val rows: Int = 9,
    val cols: Int = 9,
    mineCount: Int = 10,
    val noGuessMode: Boolean = false,
    val shieldAvailable: Boolean = false,
    private val rngSeed: Long = 0L
) {
    enum class Status { READY, PLAYING, WON, LOST }
    enum class TapOutcome { NONE, REVEALED, FLAGGED, UNFLAGGED, CHORDED, SHIELD_USED, WON, LOST }

    val minesTotal: Int = mineCount.coerceIn(1, max(1, rows * cols - 9))
    val mines = BooleanArray(rows * cols)
    val revealed = BooleanArray(rows * cols)
    val flagged = BooleanArray(rows * cols)
    val adj = IntArray(rows * cols)

    var status: Status = Status.READY
        private set
    var shieldLeft: Int = if (shieldAvailable) 1 else 0
        private set
    var elapsedSec: Int = 0
        private set
    var generatedWithSolver: Boolean = false
        private set
    var lastExplodedIdx: Int = -1
        private set
    var clicksCount: Int = 0
        private set

    private var firstTapDone = false
    private val rng: Random = if (rngSeed != 0L) Random(rngSeed) else Random(System.nanoTime())

    fun idx(r: Int, c: Int): Int = r * cols + c
    fun inBounds(r: Int, c: Int): Boolean = r in 0 until rows && c in 0 until cols

    fun flagsCount(): Int = flagged.count { it }
    fun minesRemaining(): Int = minesTotal - flagsCount()
    fun revealedCount(): Int = revealed.count { it }

    fun reset(newSeed: Long = 0L) {
        mines.fill(false)
        revealed.fill(false)
        flagged.fill(false)
        adj.fill(0)
        status = Status.READY
        shieldLeft = if (shieldAvailable) 1 else 0
        elapsedSec = 0
        firstTapDone = false
        generatedWithSolver = false
        lastExplodedIdx = -1
        clicksCount = 0
        if (newSeed != 0L) {
            val fresh = Random(newSeed)
            placeMinesInternal(rows / 2, cols / 2, fresh, skipAssignFirstTap = true)
            firstTapDone = false
        }
    }

    fun tickSecond() {
        if (status == Status.PLAYING) elapsedSec++
    }

    fun generateBoard(safeR: Int, safeC: Int) {
        if (firstTapDone) return
        val maxAttempts = if (noGuessMode) 48 else 1
        var solved = false
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            placeMinesInternal(safeR, safeC, rng, skipAssignFirstTap = false)
            if (!noGuessMode || isLogicallySolvable(safeR, safeC)) {
                solved = true
                break
            }
        }
        generatedWithSolver = noGuessMode && solved
        firstTapDone = true
        status = Status.PLAYING
    }

    private fun placeMinesInternal(safeR: Int, safeC: Int, rGen: Random, skipAssignFirstTap: Boolean) {
        mines.fill(false)
        adj.fill(0)
        val candidates = ArrayList<Int>(rows * cols)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val safeZone = abs(r - safeR) <= 1 && abs(c - safeC) <= 1
                if (!safeZone || rows * cols - 9 < minesTotal) {
                    if (!(r == safeR && c == safeC)) {
                        candidates.add(idx(r, c))
                    }
                }
            }
        }
        // Fisher-Yates shuffle
        for (i in candidates.size - 1 downTo 1) {
            val j = rGen.nextInt(i + 1)
            val tmp = candidates[i]
            candidates[i] = candidates[j]
            candidates[j] = tmp
        }
        val toPlace = min(minesTotal, candidates.size)
        for (i in 0 until toPlace) {
            mines[candidates[i]] = true
        }
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (mines[idx(r, c)]) {
                    adj[idx(r, c)] = -1
                    continue
                }
                var cnt = 0
                for (dr in -1..1) {
                    for (dc in -1..1) {
                        val nr = r + dr
                        val nc = c + dc
                        if (inBounds(nr, nc) && mines[idx(nr, nc)]) cnt++
                    }
                }
                adj[idx(r, c)] = cnt
            }
        }
        if (!skipAssignFirstTap) {
            firstTapDone = true
        }
    }

    /**
     * Constraint-propagation solver verifying the board can be cleared from (safeR, safeC)
     * without guessing (single-cell rule + paired subset rule).
     */
    fun isLogicallySolvable(safeR: Int, safeC: Int): Boolean {
        val simRev = BooleanArray(rows * cols)
        val simFlag = BooleanArray(rows * cols)
        val q = ArrayDeque<Int>()
        val start = idx(safeR, safeC)
        if (mines[start]) return false
        simRev[start] = true
        q.add(start)
        while (q.isNotEmpty()) {
            val cur = q.removeFirst()
            val cr = cur / cols
            val cc = cur % cols
            if (adj[cur] == 0) {
                for (dr in -1..1) {
                    for (dc in -1..1) {
                        val nr = cr + dr
                        val nc = cc + dc
                        if (inBounds(nr, nc)) {
                            val ni = idx(nr, nc)
                            if (!simRev[ni] && !mines[ni]) {
                                simRev[ni] = true
                                q.add(ni)
                            }
                        }
                    }
                }
            }
        }
        val targetSafe = rows * cols - minesTotal
        var changed = true
        while (changed) {
            changed = false
            // Pass 1: basic single-cell constraint
            val constraints = ArrayList<Pair<Set<Int>, Int>>()
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val i = idx(r, c)
                    if (!simRev[i] || adj[i] <= 0) continue
                    val hidden = LinkedHashSet<Int>()
                    var fl = 0
                    for (dr in -1..1) {
                        for (dc in -1..1) {
                            val nr = r + dr
                            val nc = c + dc
                            if (!inBounds(nr, nc)) continue
                            val ni = idx(nr, nc)
                            if (simFlag[ni]) fl++
                            else if (!simRev[ni]) hidden.add(ni)
                        }
                    }
                    if (hidden.isEmpty()) continue
                    val rem = adj[i] - fl
                    if (rem == 0) {
                        hidden.forEach { ni ->
                            if (!simRev[ni]) {
                                simRev[ni] = true
                                if (adj[ni] == 0) floodIntoSim(ni, simRev)
                                changed = true
                            }
                        }
                    } else if (rem == hidden.size) {
                        hidden.forEach { ni ->
                            if (!simFlag[ni]) {
                                simFlag[ni] = true
                                changed = true
                            }
                        }
                    } else {
                        constraints.add(hidden to rem)
                    }
                }
            }
            // Pass 2: subset difference deduction
            if (!changed && constraints.size >= 2) {
                outer@ for (a in 0 until constraints.size) {
                    val (setA, valA) = constraints[a]
                    for (b in 0 until constraints.size) {
                        if (a == b) continue
                        val (setB, valB) = constraints[b]
                        if (setA.size < setB.size && setB.containsAll(setA)) {
                            val diff = setB.filter { it !in setA }
                            val diffMines = valB - valA
                            if (diffMines == 0) {
                                diff.forEach { ni ->
                                    if (!simRev[ni]) {
                                        simRev[ni] = true
                                        if (adj[ni] == 0) floodIntoSim(ni, simRev)
                                        changed = true
                                    }
                                }
                                break@outer
                            } else if (diffMines == diff.size) {
                                diff.forEach { ni ->
                                    if (!simFlag[ni]) {
                                        simFlag[ni] = true
                                        changed = true
                                    }
                                }
                                break@outer
                            }
                        }
                    }
                }
            }
        }
        return simRev.count { it } >= targetSafe
    }

    private fun floodIntoSim(start: Int, simRev: BooleanArray) {
        val q = ArrayDeque<Int>()
        q.add(start)
        while (q.isNotEmpty()) {
            val cur = q.removeFirst()
            val cr = cur / cols
            val cc = cur % cols
            if (adj[cur] != 0) continue
            for (dr in -1..1) {
                for (dc in -1..1) {
                    val nr = cr + dr
                    val nc = cc + dc
                    if (inBounds(nr, nc)) {
                        val ni = idx(nr, nc)
                        if (!simRev[ni] && !mines[ni]) {
                            simRev[ni] = true
                            if (adj[ni] == 0) q.add(ni)
                        }
                    }
                }
            }
        }
    }

    fun toggleFlag(r: Int, c: Int): TapOutcome {
        if (!inBounds(r, c)) return TapOutcome.NONE
        if (status != Status.READY && status != Status.PLAYING) return TapOutcome.NONE
        val i = idx(r, c)
        if (revealed[i]) return TapOutcome.NONE
        flagged[i] = !flagged[i]
        clicksCount++
        return if (flagged[i]) TapOutcome.FLAGGED else TapOutcome.UNFLAGGED
    }

    fun reveal(r: Int, c: Int): TapOutcome {
        if (!inBounds(r, c)) return TapOutcome.NONE
        if (status == Status.WON || status == Status.LOST) return TapOutcome.NONE
        val i = idx(r, c)
        if (flagged[i]) return TapOutcome.NONE
        if (!firstTapDone) {
            generateBoard(r, c)
        }
        clicksCount++
        if (revealed[i]) {
            return chord(r, c)
        }
        if (mines[i]) {
            if (shieldLeft > 0) {
                shieldLeft--
                flagged[i] = true
                return TapOutcome.SHIELD_USED
            }
            lastExplodedIdx = i
            revealed[i] = true
            status = Status.LOST
            revealAllMines()
            return TapOutcome.LOST
        }
        floodReveal(i)
        if (checkWin()) {
            status = Status.WON
            return TapOutcome.WON
        }
        return TapOutcome.REVEALED
    }

    fun chord(r: Int, c: Int): TapOutcome {
        if (!inBounds(r, c) || status != Status.PLAYING) return TapOutcome.NONE
        val i = idx(r, c)
        if (!revealed[i] || adj[i] <= 0) return TapOutcome.NONE
        var fl = 0
        for (dr in -1..1) {
            for (dc in -1..1) {
                val nr = r + dr
                val nc = c + dc
                if (inBounds(nr, nc) && flagged[idx(nr, nc)]) fl++
            }
        }
        if (fl != adj[i]) return TapOutcome.NONE
        var hitMine = false
        var anyRevealed = false
        for (dr in -1..1) {
            for (dc in -1..1) {
                val nr = r + dr
                val nc = c + dc
                if (!inBounds(nr, nc)) continue
                val ni = idx(nr, nc)
                if (flagged[ni] || revealed[ni]) continue
                if (mines[ni]) {
                    if (shieldLeft > 0) {
                        shieldLeft--
                        flagged[ni] = true
                        return TapOutcome.SHIELD_USED
                    }
                    hitMine = true
                    lastExplodedIdx = ni
                    revealed[ni] = true
                } else {
                    floodReveal(ni)
                    anyRevealed = true
                }
            }
        }
        if (hitMine) {
            status = Status.LOST
            revealAllMines()
            return TapOutcome.LOST
        }
        if (checkWin()) {
            status = Status.WON
            return TapOutcome.WON
        }
        return if (anyRevealed) TapOutcome.CHORDED else TapOutcome.NONE
    }

    private fun floodReveal(start: Int) {
        val q = ArrayDeque<Int>()
        revealed[start] = true
        q.add(start)
        while (q.isNotEmpty()) {
            val cur = q.removeFirst()
            if (adj[cur] != 0) continue
            val cr = cur / cols
            val cc = cur % cols
            for (dr in -1..1) {
                for (dc in -1..1) {
                    val nr = cr + dr
                    val nc = cc + dc
                    if (!inBounds(nr, nc)) continue
                    val ni = idx(nr, nc)
                    if (!revealed[ni] && !flagged[ni] && !mines[ni]) {
                        revealed[ni] = true
                        if (adj[ni] == 0) q.add(ni)
                    }
                }
            }
        }
    }

    private fun revealAllMines() {
        for (i in mines.indices) {
            if (mines[i]) revealed[i] = true
        }
    }

    private fun checkWin(): Boolean {
        var safeLeft = 0
        for (i in mines.indices) {
            if (!mines[i] && !revealed[i]) safeLeft++
        }
        if (safeLeft == 0) {
            for (i in mines.indices) {
                if (mines[i]) flagged[i] = true
            }
            return true
        }
        return false
    }

    /** Estimates 3BV (Bechtel's Board Benchmark Value) for efficiency tracking. */
    fun compute3bv(): Int {
        val visited = BooleanArray(rows * cols)
        var bv = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val i = idx(r, c)
                if (!mines[i] && adj[i] == 0 && !visited[i]) {
                    bv++
                    val q = ArrayDeque<Int>()
                    visited[i] = true
                    q.add(i)
                    while (q.isNotEmpty()) {
                        val cur = q.removeFirst()
                        val cr = cur / cols
                        val cc = cur % cols
                        if (adj[cur] != 0) continue
                        for (dr in -1..1) {
                            for (dc in -1..1) {
                                val nr = cr + dr
                                val nc = cc + dc
                                if (!inBounds(nr, nc)) continue
                                val ni = idx(nr, nc)
                                if (!visited[ni] && !mines[ni]) {
                                    visited[ni] = true
                                    if (adj[ni] == 0) q.add(ni)
                                }
                            }
                        }
                    }
                }
            }
        }
        for (i in mines.indices) {
            if (!mines[i] && adj[i] > 0 && !visited[i]) bv++
        }
        return max(1, bv)
    }

    fun threeBvPerSec(): Float = compute3bv().toFloat() / max(1, elapsedSec).toFloat()

    companion object {
        fun daily(yyyymmdd: Int = AchievementEngine.computeTodayYyyyMmDd()): MinesweeperEngine {
            val seed = AchievementEngine.computeDailySeed(yyyymmdd)
            return MinesweeperEngine(rows = 12, cols = 12, mineCount = 24, noGuessMode = true, shieldAvailable = false, rngSeed = seed)
        }
    }
}

class MinesweeperView(
    context: Context,
    private val darkMode: Boolean,
    private val onStateChanged: (MinesweeperEngine) -> Unit
) : View(context) {
    var engine: MinesweeperEngine = MinesweeperEngine(9, 9, 10, noGuessMode = false, shieldAvailable = true)
        private set
    var flagMode: Boolean = false
        set(value) { field = value; invalidate() }

    private val juice = GameJuice()
    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val cellRect = RectF()

    private var scaleFactor = 1f
    private var panX = 0f
    private var panY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var dragging = false
    private var longPressFired = false
    private val longPressRun = Runnable {
        if (!dragging && engine.status == MinesweeperEngine.Status.PLAYING || engine.status == MinesweeperEngine.Status.READY) {
            val rc = hitTest(downX, downY)
            if (rc != null) {
                longPressFired = true
                handleOutcome(engine.toggleFlag(rc.first, rc.second), rc.first, rc.second)
            }
        }
    }
    private val timerRun = object : Runnable {
        override fun run() {
            if (engine.status == MinesweeperEngine.Status.PLAYING) {
                engine.tickSecond()
                onStateChanged(engine)
            }
            handler.postDelayed(this, 1000L)
        }
    }
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1f, 3.2f)
            clampPan()
            invalidate()
            return true
        }
    })

    private val numColors = intArrayOf(
        Color.TRANSPARENT,
        Color.parseColor("#38BDF8"),
        Color.parseColor("#34D399"),
        Color.parseColor("#F87171"),
        Color.parseColor("#818CF8"),
        Color.parseColor("#F59E0B"),
        Color.parseColor("#22D3EE"),
        Color.parseColor("#E879F9"),
        Color.parseColor("#94A3B8")
    )

    init {
        handler.postDelayed(timerRun, 1000L)
    }

    fun startNew(newEngine: MinesweeperEngine) {
        engine = newEngine
        scaleFactor = 1f
        panX = 0f
        panY = 0f
        onStateChanged(engine)
        invalidate()
    }

    fun release() {
        handler.removeCallbacks(timerRun)
        handler.removeCallbacks(longPressRun)
    }

    private fun baseCellSize(): Float {
        val w = (width - 16f * density).coerceAtLeast(100f)
        val h = (height - 16f * density).coerceAtLeast(100f)
        return min(w / engine.cols, h / engine.rows)
    }

    private fun cellSize(): Float = baseCellSize() * scaleFactor

    private fun origin(): Pair<Float, Float> {
        val cs = cellSize()
        val bw = cs * engine.cols
        val bh = cs * engine.rows
        return ((width - bw) * 0.5f + panX) to ((height - bh) * 0.5f + panY)
    }

    private fun clampPan() {
        val cs = cellSize()
        val bw = cs * engine.cols
        val bh = cs * engine.rows
        val maxX = max(0f, (bw - width) * 0.5f + 24f * density)
        val maxY = max(0f, (bh - height) * 0.5f + 24f * density)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
    }

    private fun hitTest(x: Float, y: Float): Pair<Int, Int>? {
        val (ox, oy) = origin()
        val cs = cellSize()
        val c = ((x - ox) / cs).toInt()
        val r = ((y - oy) / cs).toInt()
        return if (engine.inBounds(r, c)) r to c else null
    }

    private fun handleOutcome(out: MinesweeperEngine.TapOutcome, r: Int, c: Int) {
        if (out == MinesweeperEngine.TapOutcome.NONE) return
        val (ox, oy) = origin()
        val cs = cellSize()
        val cx = ox + (c + 0.5f) * cs
        val cy = oy + (r + 0.5f) * cs
        when (out) {
            MinesweeperEngine.TapOutcome.REVEALED, MinesweeperEngine.TapOutcome.CHORDED -> {
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.PegPing(c.toFloat() / max(1, engine.cols - 1)))
                GameSynthAudio.vibrateIfEnabled(context, 10L)
            }
            MinesweeperEngine.TapOutcome.FLAGGED, MinesweeperEngine.TapOutcome.UNFLAGGED -> {
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.CountdownTick)
                GameSynthAudio.vibrateIfEnabled(context, 18L)
            }
            MinesweeperEngine.TapOutcome.SHIELD_USED -> {
                juice.spawnRing(cx, cy, GameJuice.CYAN, 6f, cs * 1.8f)
                juice.spawnPopup(cx, cy, "SHIELD!", GameJuice.CYAN, 1.1f)
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.ShieldBounce)
                GameSynthAudio.vibrateIfEnabled(context, 40L)
            }
            MinesweeperEngine.TapOutcome.WON -> {
                juice.spawnConfetti(width * 0.5f, height * 0.35f, 32)
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.Victory2048)
                GameSynthAudio.vibrateIfEnabled(context, 55L)
            }
            MinesweeperEngine.TapOutcome.LOST -> {
                juice.spawnBurst(cx, cy, GameJuice.RED, 28, 70f, 260f, 4.5f * density, 180f)
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.LifeLost)
                GameSynthAudio.vibrateIfEnabled(context, 80L)
            }
            else -> Unit
        }
        onStateChanged(engine)
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                lastPanX = event.x; lastPanY = event.y
                dragging = false
                longPressFired = false
                handler.postDelayed(longPressRun, 340L)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress) {
                    handler.removeCallbacks(longPressRun)
                    dragging = true
                    return true
                }
                val dx = event.x - lastPanX
                val dy = event.y - lastPanY
                if (abs(event.x - downX) > 10f * density || abs(event.y - downY) > 10f * density) {
                    dragging = true
                    handler.removeCallbacks(longPressRun)
                }
                if (dragging && scaleFactor > 1.02f) {
                    panX += dx; panY += dy
                    clampPan()
                    invalidate()
                }
                lastPanX = event.x; lastPanY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRun)
                if (!dragging && !longPressFired) {
                    val rc = hitTest(event.x, event.y)
                    if (rc != null) {
                        val out = if (flagMode) engine.toggleFlag(rc.first, rc.second) else engine.reveal(rc.first, rc.second)
                        handleOutcome(out, rc.first, rc.second)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRun)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val (ox, oy) = origin()
        val cs = cellSize()
        val gap = (cs * 0.06f).coerceIn(1f, 3f)
        val unrevColor = if (darkMode) Color.parseColor("#182032") else Color.parseColor("#CBD5E1")
        val revColor = if (darkMode) Color.parseColor("#0A0F1A") else Color.parseColor("#F1F5F9")
        val borderColor = if (darkMode) Color.parseColor("#2A3650") else Color.parseColor("#94A3B8")
        val mineColor = Color.parseColor("#EF4444")
        val flagColor = Color.parseColor("#06B6D4")

        textPaint.textSize = cs * 0.52f
        val fm = textPaint.fontMetrics
        val textOffset = -(fm.ascent + fm.descent) * 0.5f

        for (r in 0 until engine.rows) {
            for (c in 0 until engine.cols) {
                val i = engine.idx(r, c)
                val l = ox + c * cs + gap
                val t = oy + r * cs + gap
                cellRect.set(l, t, l + cs - gap * 2f, t + cs - gap * 2f)
                val rr = (cs * 0.16f).coerceAtMost(8f)
                when {
                    engine.revealed[i] -> {
                        bgPaint.color = if (i == engine.lastExplodedIdx) Color.parseColor("#7F1D1D") else revColor
                        canvas.drawRoundRect(cellRect, rr, rr, bgPaint)
                        strokePaint.color = borderColor
                        strokePaint.strokeWidth = 1f
                        canvas.drawRoundRect(cellRect, rr, rr, strokePaint)
                        if (engine.mines[i]) {
                            bgPaint.color = mineColor
                            canvas.drawCircle(cellRect.centerX(), cellRect.centerY(), cs * 0.26f, bgPaint)
                        } else if (engine.adj[i] > 0) {
                            textPaint.color = numColors[engine.adj[i].coerceIn(1, 8)]
                            canvas.drawText(engine.adj[i].toString(), cellRect.centerX(), cellRect.centerY() + textOffset, textPaint)
                        }
                    }
                    else -> {
                        bgPaint.color = unrevColor
                        canvas.drawRoundRect(cellRect, rr, rr, bgPaint)
                        strokePaint.color = borderColor
                        strokePaint.strokeWidth = 1.2f
                        canvas.drawRoundRect(cellRect, rr, rr, strokePaint)
                        if (engine.flagged[i]) {
                            textPaint.color = flagColor
                            canvas.drawText("F", cellRect.centerX(), cellRect.centerY() + textOffset, textPaint)
                        }
                    }
                }
            }
        }
        juice.draw(canvas, density)
    }
}
