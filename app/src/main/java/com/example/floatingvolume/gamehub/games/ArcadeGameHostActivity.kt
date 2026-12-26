package com.example.floatingvolume.gamehub.games

import com.example.floatingvolume.AppLockManager
import com.example.floatingvolume.FloatingVolumeService
import com.example.floatingvolume.gamehub.AchievementEngine
import com.example.floatingvolume.gamehub.AchievementStore
import com.example.floatingvolume.gamehub.GameSynthAudio
import com.example.floatingvolume.gamehub.LeaderboardStore
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Lightweight non-exported internal Activity hosting the 6 v7.5 expansion games.
 * Frees timers, audio tracks, and views completely in onDestroy() (0 MB standby RAM).
 */
class ArcadeGameHostActivity : AppCompatActivity() {

    private var darkMode = true
    private var gameId = GAME_MINESWEEPER
    private var dailyMode = false

    private var minesView: MinesweeperView? = null
    private var sudokuView: SudokuView? = null
    private var checkersView: CheckersView? = null
    private var connectView: ConnectFourView? = null
    private var simonView: SimonView? = null
    private var nonogramView: NonogramView? = null
    private lateinit var statusTv: TextView
    private lateinit var subBar: LinearLayout

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun bgHex(): String = if (darkMode) "#000000" else "#F4F6FB"
    private fun cardHex(): String = if (darkMode) "#0E0E12" else "#FFFFFF"
    private fun strokeHex(): String = if (darkMode) "#1E293B" else "#CBD5E1"
    private fun primaryHex(): String = if (darkMode) "#F1F5F9" else "#0F172A"
    private fun secondaryHex(): String = if (darkMode) "#94A3B8" else "#475569"

    private fun pill(fill: String, stroke: String, r: Float = 12f): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            setStroke(dp(1), Color.parseColor(stroke))
            cornerRadius = r * resources.displayMetrics.density
        }

    private fun chip(label: String, accent: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor(if (accent) "#06B6D4" else primaryHex()))
            background = pill(if (accent) (if (darkMode) "#071B24" else "#ECFEFF") else cardHex(), if (accent) "#06B6D4" else strokeHex(), 10f)
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkMode = FloatingVolumeService.openCanonicalPrefs(this)
            .getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        gameId = intent.getStringExtra(EXTRA_GAME_ID) ?: GAME_MINESWEEPER
        dailyMode = intent.getBooleanExtra(EXTRA_DAILY, false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(bgHex()))
        }

        // Top header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(6))
        }
        header.addView(chip("Back") { finish() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply { marginEnd = dp(8) })
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = gameTitle(gameId) + if (dailyMode) " · DAILY" else ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor(primaryHex()))
        })
        statusTv = TextView(this).apply {
            text = "Ready"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("monospace", Typeface.NORMAL)
            setTextColor(Color.parseColor("#06B6D4"))
        }
        titleCol.addView(statusTv)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        // Controls scroll strip
        val scroller = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setPadding(dp(10), dp(2), dp(10), dp(6)) }
        subBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        scroller.addView(subBar)
        root.addView(scroller)

        val host = FrameLayout(this)
        root.addView(host, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(10))
        }
        root.addView(footer)

        when (gameId) {
            GAME_MINESWEEPER -> mountMinesweeper(host)
            GAME_SUDOKU -> mountSudoku(host, footer)
            GAME_CHECKERS -> mountCheckers(host)
            GAME_CONNECT4 -> mountConnectFour(host)
            GAME_SIMON -> mountSimon(host)
            GAME_NONOGRAM -> mountNonogram(host)
            else -> mountMinesweeper(host)
        }
        setContentView(root)
    }

    private fun gameTitle(id: String): String = when (id) {
        GAME_MINESWEEPER -> "Minesweeper Pro"
        GAME_SUDOKU -> "Sudoku Studio"
        GAME_CHECKERS -> "Checkers / Draughts"
        GAME_CONNECT4 -> "Connect 4 Neon"
        GAME_SIMON -> "Neon Simon"
        GAME_NONOGRAM -> "Nonogram / Picross"
        else -> "Arcade Game"
    }

    private fun addChip(label: String, accent: Boolean = false, onClick: () -> Unit) {
        subBar.addView(chip(label, accent, onClick), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)).apply { marginEnd = dp(6) })
    }

    private fun recordDailyIfNeeded(metricKey: String, score: Int, detail: String, lowerIsBetter: Boolean = false) {
        if (AppLockManager.isDuressSessionActive()) return
        if (dailyMode) GameHubExpansionLobby.markDailyCleared(this, metricKey)
        AchievementStore.recordMetric(this, metricKey, score, if (dailyMode) 1 else 0, isDailySeed = dailyMode)
        if (score > 0) LeaderboardStore.submitScore(this, metricKey, score, detail, isDaily = dailyMode, lowerIsBetter = lowerIsBetter)
    }

    private fun mountMinesweeper(host: FrameLayout) {
        val mv = MinesweeperView(this, darkMode) { e ->
            val modeTxt = if (e.noGuessMode) "No-Guess" else "Classic"
            statusTv.text = when (e.status) {
                MinesweeperEngine.Status.WON -> "CLEARED in ${e.elapsedSec}s · ${"%.2f".format(e.threeBvPerSec())} 3BV/s"
                MinesweeperEngine.Status.LOST -> "BOOM · Mines left ${e.minesRemaining()}"
                else -> "Mines ${e.minesRemaining()} · ${e.elapsedSec}s · $modeTxt"
            }
            if (e.status == MinesweeperEngine.Status.WON) {
                recordDailyIfNeeded("minesweeper", e.elapsedSec.coerceAtLeast(1), "${e.rows}x${e.cols} $modeTxt", lowerIsBetter = true)
            }
        }
        minesView = mv
        var noGuess = true
        addChip("Dig/Flag", true) { mv.flagMode = !mv.flagMode; statusTv.text = if (mv.flagMode) "Flag mode ON" else "Dig mode ON" }
        addChip("9x9") { mv.startNew(MinesweeperEngine(9, 9, 10, noGuessMode = noGuess, shieldAvailable = true)) }
        addChip("16x16") { mv.startNew(MinesweeperEngine(16, 16, 40, noGuessMode = noGuess)) }
        addChip("16x30") { mv.startNew(MinesweeperEngine(16, 30, 99, noGuessMode = noGuess)) }
        addChip("No-Guess") { noGuess = !noGuess; mv.startNew(MinesweeperEngine(9, 9, 10, noGuessMode = noGuess, shieldAvailable = true)) }
        addChip("Daily") { mv.startNew(MinesweeperEngine.daily()) }
        if (dailyMode) mv.startNew(MinesweeperEngine.daily())
        host.addView(mv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun mountSudoku(host: FrameLayout, footer: LinearLayout) {
        val sv = SudokuView(this, darkMode) { e ->
            val mm = if (e.maxMistakes > 0) "${e.mistakes}/${e.maxMistakes}" else "${e.mistakes}"
            statusTv.text = when {
                e.solved -> "SOLVED ${e.difficulty.label} in ${e.elapsedSec}s"
                e.isOutOfMistakes() -> "Limit reached · tap New"
                else -> "${e.difficulty.label} · ${e.elapsedSec}s · Err $mm"
            }
            if (e.solved) recordDailyIfNeeded("sudoku", e.elapsedSec.coerceAtLeast(1), e.difficulty.label, lowerIsBetter = true)
        }
        sudokuView = sv
        addChip("Easy") { sv.startNew(SudokuEngine(SudokuEngine.Difficulty.EASY)) }
        addChip("Med") { sv.startNew(SudokuEngine(SudokuEngine.Difficulty.MEDIUM)) }
        addChip("Hard") { sv.startNew(SudokuEngine(SudokuEngine.Difficulty.HARD)) }
        addChip("Expert") { sv.startNew(SudokuEngine(SudokuEngine.Difficulty.EXPERT)) }
        addChip("Notes", true) { sv.noteMode = !sv.noteMode; statusTv.text = if (sv.noteMode) "Pencil Notes ON" else "Fill Mode ON" }
        addChip("Hint") {
            val h = sv.engine.computeHint()
            if (h != null) { statusTv.text = "${h.technique}: ${h.explanation}"; sv.engine.selectedIdx = h.index; sv.invalidate() }
        }
        addChip("Undo") { if (sv.engine.undo()) sv.invalidate() }
        addChip("Pause") { sv.engine.paused = !sv.engine.paused; sv.invalidate() }
        if (dailyMode) sv.startNew(SudokuEngine.daily())
        host.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val padRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (d in 1..5) padRow1.addView(chip("$d") { sv.inputDigit(d) }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        val padRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0) }
        for (d in 6..9) padRow2.addView(chip("$d") { sv.inputDigit(d) }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        padRow2.addView(chip("Clr") { sv.inputDigit(0) }, LinearLayout.LayoutParams(0, dp(44), 1f))
        footer.addView(padRow1)
        footer.addView(padRow2)
    }

    private fun mountCheckers(host: FrameLayout) {
        val cv = CheckersView(this, darkMode) { e ->
            statusTv.text = when (e.winner) {
                1 -> "Cyan Wins! Moves: ${e.moveCount}"
                -1 -> "Amber Wins! Moves: ${e.moveCount}"
                else -> (if (e.turn > 0) "Cyan" else "Amber") + " to move · Cap ${e.capturedCount(1)}/${e.capturedCount(-1)}"
            }
            if (e.winner == 1) recordDailyIfNeeded("checkers", 1000 - e.moveCount.coerceAtMost(900), if (e.international) "10x10" else "8x8")
        }
        checkersView = cv
        addChip("8x8", true) { cv.startNew(CheckersEngine(false)) }
        addChip("10x10") { cv.startNew(CheckersEngine(true)) }
        addChip("vs AI/2P") { cv.vsAi = !cv.vsAi; statusTv.text = if (cv.vsAi) "Mode: vs AI Lv${cv.aiLevel}" else "Mode: 2P Pass & Play" }
        addChip("AI+") { cv.aiLevel = (cv.aiLevel % 4) + 1; statusTv.text = "AI Level ${cv.aiLevel}" }
        addChip("Undo") { cv.undoMove() }
        host.addView(cv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun mountConnectFour(host: FrameLayout) {
        val c4 = ConnectFourView(this, darkMode) { e ->
            statusTv.text = when (e.winner) {
                1 -> "Cyan Wins!"
                2 -> "Magenta Wins!"
                3 -> "Draw!"
                else -> if (e.turn == 1) "Cyan's Turn" else "Magenta's Turn"
            }
            if (e.winner == 1) {
                val depth = connectView?.aiDepth ?: 3
                recordDailyIfNeeded("connect4", depth * 100, "${e.cols}x${e.rows} AI $depth")
            }
        }
        connectView = c4
        addChip("7x6", true) { c4.startNew(ConnectFourEngine(7, 6)) }
        addChip("8x7") { c4.startNew(ConnectFourEngine(8, 7)) }
        addChip("vs AI/2P") { c4.vsAi = !c4.vsAi; statusTv.text = if (c4.vsAi) "vs AI (D${c4.aiDepth})" else "2P Pass & Play" }
        addChip("AI+") { c4.aiDepth = (c4.aiDepth % 5) + 1; statusTv.text = "AI Depth ${c4.aiDepth}" }
        addChip("Reset") { c4.startNew(ConnectFourEngine(c4.engine.cols, c4.engine.rows)) }
        host.addView(c4, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun mountSimon(host: FrameLayout) {
        val sm = SimonView(this, darkMode) { e ->
            statusTv.text = when (e.phase) {
                SimonEngine.Phase.SHOWING -> "Watch · Round ${e.round()}"
                SimonEngine.Phase.INPUT -> (if (e.reverseMode) "Reverse! " else "Repeat ") + "${e.inputIndex}/${e.round()}"
                SimonEngine.Phase.GAME_OVER -> "Missed! Score ${e.score()} · Best ${e.bestScore}"
                else -> "Tap Classic to Start"
            }
            if (e.phase == SimonEngine.Phase.GAME_OVER && e.score() > 0) {
                recordDailyIfNeeded("simon", e.score(), "${e.padCount} pads")
            }
        }
        simonView = sm
        addChip("4-Pad", true) { sm.startNew(SimonEngine(4)) }
        addChip("6-Pad") { sm.startNew(SimonEngine(6)) }
        addChip("Reverse") { sm.startNew(SimonEngine(4, reverseMode = true)) }
        addChip("Rush") { sm.startNew(SimonEngine(4, speedRush = true)) }
        addChip("Blind") { sm.blindfold = !sm.blindfold; statusTv.text = if (sm.blindfold) "Blindfold ON" else "Blindfold OFF" }
        addChip("Replay") { sm.replaySequence() }
        sm.startNew(SimonEngine(4))
        host.addView(sm, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun mountNonogram(host: FrameLayout) {
        val nv = NonogramView(this, darkMode) { e ->
            statusTv.text = if (e.solved) "SOLVED: ${e.title} · Err ${e.mistakes}" else "${e.title} · Err ${e.mistakes}"
            if (e.solved) recordDailyIfNeeded("nonogram", maxOf(10, e.size * 100 - e.mistakes * 20), e.title)
        }
        nonogramView = nv
        addChip("Fill/X", true) { nv.fillMode = !nv.fillMode; statusTv.text = if (nv.fillMode) "Fill Mode" else "Cross (X) Mode" }
        addChip("5x5") { nv.startNew(NonogramEngine.generate(5)) }
        addChip("10x10") { nv.startNew(NonogramEngine.generate(10)) }
        addChip("15x15") { nv.startNew(NonogramEngine.generate(15)) }
        addChip("Daily") { nv.startNew(NonogramEngine.daily()) }
        addChip("Reset") { nv.engine.reset(); nv.invalidate() }
        if (dailyMode) nv.startNew(NonogramEngine.daily())
        host.addView(nv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    override fun onPause() {
        super.onPause()
        simonView?.release()
        GameSynthAudio.releaseAll()
    }

    override fun onDestroy() {
        minesView?.release()
        sudokuView?.release()
        simonView?.release()
        GameSynthAudio.releaseAll()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_GAME_ID = "extra_game_id"
        const val EXTRA_DAILY = "extra_daily"
        const val GAME_MINESWEEPER = "minesweeper"
        const val GAME_SUDOKU = "sudoku"
        const val GAME_CHECKERS = "checkers"
        const val GAME_CONNECT4 = "connect4"
        const val GAME_SIMON = "simon"
        const val GAME_NONOGRAM = "nonogram"

        fun createIntent(context: Context, gameId: String, daily: Boolean = false): Intent =
            Intent(context, ArcadeGameHostActivity::class.java).apply {
                putExtra(EXTRA_GAME_ID, gameId)
                putExtra(EXTRA_DAILY, daily)
            }
    }
}
