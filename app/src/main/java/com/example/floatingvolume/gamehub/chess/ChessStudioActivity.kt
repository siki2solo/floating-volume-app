package com.example.floatingvolume.gamehub.chess

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.floatingvolume.AppLockManager
import com.example.floatingvolume.FloatingVolumeService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Ferrite Chess Studio — 5-tab full-screen offline Chess suite (0 new permissions,
 * 0 new deps, 0 MB standby RAM after onDestroy()).
 * Tabs: Play · Analyze · Puzzles · Openings & Editor · Games DB
 */
class ChessStudioActivity : AppCompatActivity() {

    private enum class Tab(val label: String) {
        PLAY("Play"),
        ANALYZE("Analyze"),
        PUZZLES("Puzzles"),
        OPENINGS("Openings"),
        GAMES("Games DB")
    }

    private var activeTab: Tab = Tab.PLAY
    private var isDark: Boolean = true
    private val uiHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var boardView: ChessBoardView
    private lateinit var statusTv: TextView
    private lateinit var panelScroll: ScrollView
    private lateinit var panelBox: LinearLayout
    private val tabBtns = mutableMapOf<Tab, Button>()

    private var gamePos = ChessRules.parseFen(ChessRules.START_FEN)!!
    private val moveHistoryPos = mutableListOf<ChessRules.Position>()
    private val sanHistory = mutableListOf<String>()
    private var selectedBot: ChessEngineCore.BotPersona = ChessEngineCore.BOT_PERSONAS[5]
    private var playVsBot: Boolean = true
    private var chess960Mode: Boolean = false
    private var currentReport: ChessAnalyzer.GameReport? = null
    private var activePuzzleIdx: Int = 0
    private var coordTargetSq: Int = -1
    private var coordScore: Int = 0
    private var coordMode: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isDark = FloatingVolumeService.openCanonicalPrefs(this)
            .getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        buildUi()
        syncBoardVisuals()
        renderPanel()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
        ChessEngineCore.clearTranspositionTable()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val bg = if (isDark) Color.parseColor("#000000") else Color.parseColor("#F8FAFC")
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        // Compact header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(Button(this).apply {
            text = "←"
            minWidth = dp(48); minHeight = dp(48)
            setTextColor(fg); setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        })
        header.addView(TextView(this).apply {
            text = "Ferrite Chess Studio"
            setTextColor(fg); textSize = 17f; typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply {
            text = "Flip"
            isAllCaps = false; minHeight = dp(48)
            setTextColor(accent); setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { boardView.flipped = !boardView.flipped }
        })
        root.addView(header)

        // 5-tab bar
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        Tab.values().forEach { tab ->
            val btn = Button(this).apply {
                text = tab.label; isAllCaps = false; textSize = 12f; minHeight = dp(48)
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { switchTab(tab) }
            }
            tabBtns[tab] = btn
            tabRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(6) })
        }
        tabScroll.addView(tabRow)
        root.addView(tabScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(4); bottomMargin = dp(6) })

        // Board
        boardView = ChessBoardView(this).apply {
            position = gamePos
            paletteId = ChessStorage.getBoardTheme(this@ChessStudioActivity)
            pieceStyleId = ChessStorage.getPieceStyle(this@ChessStudioActivity)
            onMoveSelected = { move -> handlePlayerMove(move) }
        }
        val boardSize = (resources.displayMetrics.widthPixels - dp(24)).coerceAtMost(dp(380))
        root.addView(boardView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, boardSize))

        statusTv = TextView(this).apply {
            text = "White to move · vs ${selectedBot.name} (${selectedBot.elo})"
            setTextColor(fg); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        root.addView(statusTv)

        panelScroll = ScrollView(this)
        panelBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(card)
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        panelScroll.addView(panelBox)
        root.addView(panelScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        styleTabs()
    }

    private fun switchTab(tab: Tab) {
        activeTab = tab
        coordMode = false
        boardView.squareTapListener = null
        boardView.showPieces = true
        boardView.showEvalBar = (tab == Tab.ANALYZE)
        styleTabs()
        renderPanel()
    }

    private fun styleTabs() {
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")
        tabBtns.forEach { (k, b) ->
            val sel = k == activeTab
            b.setTextColor(if (sel) Color.WHITE else fg)
            b.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(if (sel) accent else card)
            }
        }
    }

    private fun syncBoardVisuals() {
        boardView.position = gamePos
        boardView.paletteId = ChessStorage.getBoardTheme(this)
        boardView.pieceStyleId = ChessStorage.getPieceStyle(this)
    }

    private fun handlePlayerMove(move: ChessRules.Move) {
        if (activeTab == Tab.PUZZLES && !coordMode) {
            val puzzles = activePuzzleList()
            val p = puzzles.getOrNull(activePuzzleIdx) ?: return
            if (p.solutionUci.firstOrNull()?.startsWith(move.toUci().take(4)) == true) {
                gamePos = ChessRules.applyMove(gamePos, move)
                boardView.lastMove = move
                syncBoardVisuals()
                statusTv.text = "Correct! Solved: ${p.title}"
            } else {
                statusTv.text = "Try again — Hint: ${p.hint}"
            }
            return
        }
        val san = ChessRules.moveToSan(gamePos, move)
        moveHistoryPos.add(gamePos.copy())
        gamePos = ChessRules.applyMove(gamePos, move)
        sanHistory.add(san)
        boardView.lastMove = move
        syncBoardVisuals()

        val outcome = ChessRules.outcome(gamePos)
        if (outcome != null) {
            finishGame(outcome)
            return
        }
        val op = ChessOpeningBook.lookup(sanHistory)
        statusTv.text = "$san · " + (op?.let { "${it.eco} ${it.name}" } ?: (if (gamePos.whiteToMove) "White to move" else "Black to move"))
        if (activeTab == Tab.PLAY && playVsBot && !gamePos.whiteToMove) {
            statusTv.text = "${selectedBot.name} thinking..."
            val snapshot = gamePos.copy()
            worker.execute {
                val reply = ChessEngineCore.chooseBotMove(snapshot, selectedBot)
                uiHandler.post {
                    if (reply != null && activeTab == Tab.PLAY) {
                        val bSan = ChessRules.moveToSan(gamePos, reply)
                        moveHistoryPos.add(gamePos.copy())
                        gamePos = ChessRules.applyMove(gamePos, reply)
                        sanHistory.add(bSan)
                        boardView.lastMove = reply
                        syncBoardVisuals()
                        val end = ChessRules.outcome(gamePos)
                        if (end != null) finishGame(end) else statusTv.text = "$bSan · Your turn"
                    }
                }
            }
        }
    }

    private fun finishGame(outcome: String) {
        statusTv.text = "Game Over: $outcome"
        val pgn = ChessPgn.exportAnnotatedPgn(
            ChessPgn.ParsedGame(
                headers = mapOf(
                    "White" to "You",
                    "Black" to if (playVsBot) "${selectedBot.name} (${selectedBot.elo})" else "Player 2",
                    "Date" to SimpleDateFormat("yyyy.MM.dd", Locale.US).format(Date()),
                    "Variant" to if (chess960Mode) "Chess960" else "Standard"
                ),
                moves = sanHistory.map { ChessPgn.MoveNode(san = it) },
                result = outcome
            )
        )
        ChessStorage.saveGame(this, ChessStorage.SavedGame(UUID.randomUUID().toString(), "You", selectedBot.name, outcome, "Today", pgn, gamePos.placementKey()))
        if (playVsBot) {
            val code = when (outcome) { "1-0" -> "W"; "0-1" -> "L"; else -> "D" }
            ChessStorage.recordBotOutcome(this, selectedBot.id, code)
        }
    }

    private fun activePuzzleList(): List<ChessPuzzleLibrary.Puzzle> =
        ChessStorage.loadMistakePuzzles(this) + ChessPuzzleLibrary.BUILT_IN

    private fun renderPanel() {
        panelBox.removeAllViews()
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        fun addBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
            text = label; isAllCaps = false; textSize = 12f; minHeight = dp(48)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(accent) }
            setOnClickListener { onClick() }
        }.also {
            panelBox.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(6) })
        }

        when (activeTab) {
            Tab.PLAY -> {
                val rec = ChessStorage.getBotRecord(this, selectedBot.id)
                panelBox.addView(TextView(this).apply {
                    text = "Active Bot: ${selectedBot.name} (${selectedBot.elo}) · ${selectedBot.style}\nRecord: ${rec.wins}W / ${rec.draws}D / ${rec.losses}L"
                    setTextColor(fg); textSize = 12f; setPadding(0, 0, 0, dp(8))
                })
                addBtn("New Standard Game (vs Bot)") {
                    chess960Mode = false; playVsBot = true
                    gamePos = ChessRules.parseFen(ChessRules.START_FEN)!!
                    moveHistoryPos.clear(); sanHistory.clear(); boardView.lastMove = null
                    syncBoardVisuals(); statusTv.text = "White to move · vs ${selectedBot.name}"
                }
                addBtn("New Chess960 (Fischer Random)") {
                    chess960Mode = true; playVsBot = true
                    val idx = Random.nextInt(960)
                    gamePos = ChessRules.parseFen(ChessRules.chess960Fen(idx), is960 = true)!!
                    moveHistoryPos.clear(); sanHistory.clear(); boardView.lastMove = null
                    syncBoardVisuals(); statusTv.text = "Chess960 #${idx} · White to move"
                }
                addBtn("2-Player Pass & Play") {
                    playVsBot = false
                    gamePos = ChessRules.parseFen(ChessRules.START_FEN)!!
                    moveHistoryPos.clear(); sanHistory.clear(); boardView.lastMove = null
                    syncBoardVisuals(); statusTv.text = "2P Pass & Play · White to move"
                }
                addBtn("Undo Last Move") {
                    if (moveHistoryPos.isNotEmpty()) {
                        gamePos = moveHistoryPos.removeAt(moveHistoryPos.lastIndex)
                        if (sanHistory.isNotEmpty()) sanHistory.removeAt(sanHistory.lastIndex)
                        boardView.lastMove = null
                        syncBoardVisuals()
                    }
                }
                addBtn("Next Bot Persona →") {
                    val idx = (ChessEngineCore.BOT_PERSONAS.indexOf(selectedBot) + 1) % ChessEngineCore.BOT_PERSONAS.size
                    selectedBot = ChessEngineCore.BOT_PERSONAS[idx]
                    renderPanel()
                }
            }
            Tab.ANALYZE -> {
                addBtn("Run Full Game Report & Extract Mistakes") {
                    val movesCopy = sanHistory.toList()
                    statusTv.text = "Analyzing ${movesCopy.size} moves..."
                    worker.execute {
                        val rep = ChessAnalyzer.analyzeGame(ChessRules.START_FEN, movesCopy, depth = 2)
                        currentReport = rep
                        val extracted = ChessPuzzleLibrary.extractFromReport(rep, "g_${System.currentTimeMillis()}")
                        if (extracted.isNotEmpty()) ChessStorage.saveMistakePuzzles(this, extracted)
                        uiHandler.post {
                            statusTv.text = "W: ${rep.whiteAccuracyPct}% · B: ${rep.blackAccuracyPct}%"
                            renderPanel()
                        }
                    }
                }
                addBtn("Analyze Current Position (Multi-PV)") {
                    val snap = gamePos.copy()
                    worker.execute {
                        val lines = ChessEngineCore.analyzeMultiPv(snap, depth = ChessStorage.getEngineDepth(this), multiPv = 3)
                        uiHandler.post {
                            val top = lines.firstOrNull()
                            if (top != null) {
                                boardView.evalCpWhite = top.scoreCp
                                boardView.bestArrowUci = top.move.toUci()
                                statusTv.text = "Eval: ${String.format(Locale.US, "%+.2f", top.scoreCp / 100.0)} · Best: ${top.move.toUci()}"
                            }
                            panelBox.addView(TextView(this).apply {
                                text = lines.joinToString("\n") { "PV: ${it.move.toUci()} (${String.format(Locale.US, "%+.2f", it.scoreCp / 100.0)})" }
                                setTextColor(muted); textSize = 12f
                            })
                        }
                    }
                }
                currentReport?.let { rep ->
                    panelBox.addView(TextView(this).apply {
                        text = "White: ${rep.whiteAccuracyPct}% (CPL ${rep.whiteAvgCpl}, ~Elo ${rep.estimatedWhiteRating})\nBlack: ${rep.blackAccuracyPct}% (CPL ${rep.blackAvgCpl}, ~Elo ${rep.estimatedBlackRating})\nMistakes saved to Puzzles: ${rep.mistakeIndices.size}"
                        setTextColor(fg); textSize = 12f; setPadding(0, dp(4), 0, dp(8))
                    })
                    rep.moves.forEach { m ->
                        panelBox.addView(TextView(this).apply {
                            text = "${(m.ply / 2) + 1}. ${m.san} [${m.classification.badge}] — ${m.whyText}"
                            setTextColor(Color.parseColor(m.classification.colorHex))
                            textSize = 11f
                        })
                    }
                }
            }
            Tab.PUZZLES -> {
                val list = activePuzzleList()
                val cur = list.getOrNull(activePuzzleIdx)
                addBtn("Load Tactical Puzzle (${activePuzzleIdx + 1}/${list.size})") {
                    coordMode = false; boardView.squareTapListener = null; boardView.showPieces = true
                    if (cur != null) {
                        gamePos = ChessRules.parseFen(cur.fen)!!
                        syncBoardVisuals()
                        statusTv.text = "${cur.title} · ${cur.theme}"
                    }
                }
                addBtn("Next Puzzle →") {
                    activePuzzleIdx = (activePuzzleIdx + 1) % list.size
                    val next = list[activePuzzleIdx]
                    gamePos = ChessRules.parseFen(next.fen)!!
                    syncBoardVisuals()
                    statusTv.text = "${next.title} · ${next.theme}"
                    renderPanel()
                }
                addBtn("Start Coordinate / Vision Trainer") {
                    coordMode = true; coordScore = 0
                    boardView.showPieces = false
                    boardView.showCoords = false
                    coordTargetSq = Random.nextInt(64)
                    statusTv.text = "Tap square: ${ChessRules.squareName(coordTargetSq)} · Score: 0"
                    boardView.squareTapListener = { tapped ->
                        if (tapped == coordTargetSq) {
                            coordScore++
                            ChessStorage.setCoordsRushBest(this, coordScore)
                            coordTargetSq = Random.nextInt(64)
                            statusTv.text = "Hit! Next: ${ChessRules.squareName(coordTargetSq)} · Score: $coordScore (Best ${ChessStorage.getCoordsRushBest(this)})"
                        } else {
                            statusTv.text = "Missed (${ChessRules.squareName(tapped)}). Find: ${ChessRules.squareName(coordTargetSq)}"
                        }
                    }
                }
            }
            Tab.OPENINGS -> {
                val etFen = EditText(this).apply {
                    setText(gamePos.toFen()); setTextColor(fg); textSize = 11f; minHeight = dp(48)
                }
                panelBox.addView(etFen)
                addBtn("Load FEN to Board") {
                    val parsed = ChessRules.parseFen(etFen.text.toString())
                    if (parsed != null) {
                        val err = ChessRules.validateEditorPosition(parsed)
                        if (err != null) statusTv.text = err else {
                            gamePos = parsed; syncBoardVisuals(); statusTv.text = "Loaded custom position"
                        }
                    } else Toast.makeText(this, "Invalid FEN", Toast.LENGTH_SHORT).show()
                }
                ChessOpeningBook.LINES.take(15).forEach { op ->
                    panelBox.addView(TextView(this).apply {
                        text = "${op.eco} · ${op.name} (${op.style}) — ${op.moves.joinToString(" ")}"
                        setTextColor(muted); textSize = 11f; setPadding(0, dp(3), 0, dp(3))
                    })
                }
            }
            Tab.GAMES -> {
                val duress = AppLockManager.isDuressSessionActive()
                val games = ChessStorage.loadGames(this)
                val oex = OexEngineBridge.listInstalledEngineLabels(this)
                panelBox.addView(TextView(this).apply {
                    text = if (duress) "0 saved games." else "Saved Games: ${games.size} · OEX Engines: ${if (oex.isEmpty()) "None (using built-in)" else oex.joinToString(", ")}"
                    setTextColor(fg); textSize = 12f; setPadding(0, 0, 0, dp(8))
                })
                addBtn("Cycle Board Theme (${ChessStorage.getBoardTheme(this)})") {
                    val ids = ChessPieceRenderer.PALETTES.map { it.id }
                    val next = ids[(ids.indexOf(ChessStorage.getBoardTheme(this)) + 1) % ids.size]
                    ChessStorage.setBoardTheme(this, next); syncBoardVisuals(); renderPanel()
                }
                games.take(10).forEach { g ->
                    panelBox.addView(TextView(this).apply {
                        text = "${g.white} vs ${g.black} · ${g.result} (${g.date})"
                        setTextColor(muted); textSize = 11f; setPadding(0, dp(3), 0, dp(3))
                    })
                }
            }
        }
    }
}
