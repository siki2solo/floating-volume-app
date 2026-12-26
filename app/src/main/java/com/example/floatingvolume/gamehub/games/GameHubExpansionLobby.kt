package com.example.floatingvolume.gamehub.games

import com.example.floatingvolume.AppLockManager
import com.example.floatingvolume.gamehub.AchievementEngine
import com.example.floatingvolume.gamehub.CrosshairOverlayController
import com.example.floatingvolume.gamehub.chess.ChessStudioActivity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Pure-Kotlin scalable Games Lobby catalog & Daily Streak math (zero android.* imports).
 */
object GameLobbyCatalog {
    enum class Category(val label: String) {
        ALL("All"),
        BOARD("Board & Strategy"),
        PUZZLE("Puzzle & Logic"),
        ARCADE("Arcade & Reflex"),
        TWO_PLAYER("2-Player"),
        DAILY("Daily")
    }

    data class GameCardDef(
        val id: String,
        val title: String,
        val subtitle: String,
        val accentHex: String,
        val categories: Set<Category>,
        val hasDaily: Boolean = false
    )

    val ALL_GAMES: List<GameCardDef> = listOf(
        GameCardDef("chess", "Chess Studio", "Multi-PV · 20 Bots · PGN · 960", "#F59E0B", setOf(Category.BOARD, Category.TWO_PLAYER, Category.PUZZLE)),
        GameCardDef("minesweeper", "Minesweeper Pro", "No-Guess · 16x30 · 3BV/s", "#EF4444", setOf(Category.PUZZLE, Category.DAILY), hasDaily = true),
        GameCardDef("sudoku", "Sudoku Studio", "Unique · Hints · Notes", "#06B6D4", setOf(Category.PUZZLE, Category.DAILY), hasDaily = true),
        GameCardDef("checkers", "Checkers / Draughts", "8x8 & 10x10 Flying Kings", "#F97316", setOf(Category.BOARD, Category.TWO_PLAYER)),
        GameCardDef("connect4", "Connect 4 Neon", "Gravity · Alpha-Beta AI", "#EC4899", setOf(Category.BOARD, Category.TWO_PLAYER)),
        GameCardDef("simon", "Neon Simon", "Audio-Memory · Reverse", "#10B981", setOf(Category.ARCADE)),
        GameCardDef("nonogram", "Nonogram / Picross", "5x5 / 10x10 / 15x15 Art", "#818CF8", setOf(Category.PUZZLE, Category.DAILY), hasDaily = true),
        GameCardDef("2048", "2048", "Classic 4x4 / 5x5 · Daily", "#06B6D4", setOf(Category.PUZZLE, Category.DAILY), hasDaily = true)
    )

    fun filter(category: Category): List<GameCardDef> =
        if (category == Category.ALL) ALL_GAMES else ALL_GAMES.filter { category in it.categories }

    /** Computes consecutive day streak from a set of YYYYMMDD ints. */
    fun computeStreak(days: Set<Int>, todayYyyymmdd: Int): Int {
        if (days.isEmpty()) return 0
        var streak = 0
        var cur = todayYyyymmdd
        while (cur in days) {
            streak++
            cur = previousDay(cur)
        }
        return streak
    }

    private fun previousDay(yyyymmdd: Int): Int {
        var y = yyyymmdd / 10000
        var m = (yyyymmdd / 100) % 100
        var d = yyyymmdd % 100
        d--
        if (d < 1) {
            m--
            if (m < 1) { m = 12; y-- }
            val leap = (y % 4 == 0 && (y % 100 != 0 || y % 400 == 0))
            d = when (m) {
                2 -> if (leap) 29 else 28
                4, 6, 9, 11 -> 30
                else -> 31
            }
        }
        return y * 10000 + m * 100 + d
    }
}

/**
 * Builds the scalable v7.5 Chess Studio hero card, Daily Streak Strip, and
 * category-filtered 2-column Games Lobby grid inside GameHubActivity.
 */
object GameHubExpansionLobby {
    private const val KEY_DAILY_CLEARED_DAYS = "gamehub_v75_daily_days_csv"
    private const val KEY_DAILY_ITEMS_PREFIX = "gamehub_v75_daily_items_"

    fun markDailyCleared(context: Context, gameId: String) {
        if (AppLockManager.isDuressSessionActive()) return
        val prefs = context.applicationContext.getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
        val today = AchievementEngine.computeTodayYyyyMmDd()
        val itemKey = KEY_DAILY_ITEMS_PREFIX + today
        val items = (prefs.getString(itemKey, "") ?: "").split(',').filter { it.isNotBlank() }.toMutableSet()
        items.add(gameId)
        val days = (prefs.getString(KEY_DAILY_CLEARED_DAYS, "") ?: "").split(',').filter { it.isNotBlank() }.toMutableSet()
        days.add(today.toString())
        prefs.edit()
            .putString(itemKey, items.joinToString(","))
            .putString(KEY_DAILY_CLEARED_DAYS, days.joinToString(","))
            .apply()
    }

    fun getClearedDailyIds(context: Context): Set<String> {
        if (AppLockManager.isDuressSessionActive()) return emptySet()
        val prefs = context.applicationContext.getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
        val today = AchievementEngine.computeTodayYyyyMmDd()
        return (prefs.getString(KEY_DAILY_ITEMS_PREFIX + today, "") ?: "").split(',').filter { it.isNotBlank() }.toSet()
    }

    fun getCurrentStreak(context: Context): Int {
        if (AppLockManager.isDuressSessionActive()) return 0
        val prefs = context.applicationContext.getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
        val days = (prefs.getString(KEY_DAILY_CLEARED_DAYS, "") ?: "")
            .split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
        return GameLobbyCatalog.computeStreak(days, AchievementEngine.computeTodayYyyyMmDd())
    }

    fun buildExpansionSection(
        context: Context,
        darkMode: Boolean,
        onLaunch2048: () -> Unit
    ): View {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun pill(fill: String, stroke: String, r: Float = 14f) = GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            setStroke(dp(1), Color.parseColor(stroke))
            cornerRadius = r * d
        }
        val primary = if (darkMode) "#F1F5F9" else "#0F172A"
        val secondary = if (darkMode) "#94A3B8" else "#475569"
        val cardBg = if (darkMode) "#0E0E12" else "#FFFFFF"
        val stroke = if (darkMode) "#1E293B" else "#CBD5E1"

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(cardBg, stroke, 16f)
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }

        // Daily Streak Strip
        val streak = getCurrentStreak(context)
        val clearedToday = getClearedDailyIds(context)
        val streakRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        streakRow.addView(TextView(context).apply {
            text = "Chess Studio & Expansion"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor(primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        streakRow.addView(TextView(context).apply {
            text = "Streak ${streak}d · ${clearedToday.size}/4 Daily"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setTextColor(Color.parseColor("#06B6D4"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = pill(if (darkMode) "#071B24" else "#ECFEFF", "#06B6D4", 99f)
        })
        root.addView(streakRow)

        // Featured Chess Studio Hero Card
        val chessHero = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = pill(if (darkMode) "#1C1405" else "#FFFBEB", "#F59E0B", 14f)
            isClickable = true; isFocusable = true
            setOnClickListener { context.startActivity(Intent(context, ChessStudioActivity::class.java)) }
        }
        val chText = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        chText.addView(TextView(context).apply {
            text = "Ferrite Chess Studio"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor(primary))
        })
        chText.addView(TextView(context).apply {
            text = "Play 20 Bots · Multi-PV Analyzer · Puzzles · ECO Openings · Games DB"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor(secondary))
        })
        chessHero.addView(chText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        chessHero.addView(TextView(context).apply {
            text = "PLAY"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pill("#F59E0B", "#F59E0B", 8f)
        })
        root.addView(chessHero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        // Category Filter Pills
        var activeCat = GameLobbyCatalog.Category.ALL
        val filterScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; setPadding(0, 0, 0, dp(8)) }
        val filterRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        filterScroll.addView(filterRow)
        root.addView(filterScroll)

        val gridHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        root.addView(gridHost)

        fun launchCard(def: GameLobbyCatalog.GameCardDef, daily: Boolean) {
            when (def.id) {
                "chess" -> context.startActivity(Intent(context, ChessStudioActivity::class.java))
                "2048" -> onLaunch2048()
                else -> context.startActivity(ArcadeGameHostActivity.createIntent(context, def.id, daily))
            }
        }

        fun renderGrid() {
            gridHost.removeAllViews()
            val items = GameLobbyCatalog.filter(activeCat)
            var idx = 0
            while (idx < items.size) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(6))
                }
                for (col in 0..1) {
                    val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (col == 0) marginEnd = dp(3) else marginStart = dp(3)
                    }
                    if (idx + col < items.size) {
                        val def = items[idx + col]
                        val showDailyBadge = def.hasDaily && def.id !in clearedToday
                        val card = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(10), dp(10), dp(10), dp(10))
                            background = pill(if (darkMode) "#111520" else "#F8FAFC", def.accentHex, 12f)
                            minimumHeight = dp(76)
                            isClickable = true; isFocusable = true
                            setOnClickListener { launchCard(def, daily = (activeCat == GameLobbyCatalog.Category.DAILY)) }
                        }
                        val top = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                        top.addView(TextView(context).apply {
                            text = def.title
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                            setTextColor(Color.parseColor(primary))
                            maxLines = 1
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        if (showDailyBadge) {
                            top.addView(TextView(context).apply {
                                text = "DAILY"
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
                                typeface = Typeface.create("monospace", Typeface.BOLD)
                                setTextColor(Color.parseColor("#06B6D4"))
                            })
                        }
                        card.addView(top)
                        card.addView(TextView(context).apply {
                            text = def.subtitle
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                            setTextColor(Color.parseColor(secondary))
                            setPadding(0, dp(4), 0, 0)
                            maxLines = 2
                        })
                        row.addView(card, lp)
                    } else {
                        row.addView(View(context), lp)
                    }
                }
                gridHost.addView(row)
                idx += 2
            }
        }

        val chips = ArrayList<Pair<GameLobbyCatalog.Category, TextView>>()
        fun paintChips() {
            chips.forEach { (cat, tv) ->
                val sel = cat == activeCat
                tv.setTextColor(Color.parseColor(if (sel) "#06B6D4" else secondary))
                tv.background = pill(if (sel) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#111520" else "#F8FAFC"), if (sel) "#06B6D4" else stroke, 99f)
            }
        }
        GameLobbyCatalog.Category.values().forEach { cat ->
            val tv = TextView(context).apply {
                text = cat.label
                gravity = Gravity.CENTER
                setPadding(dp(11), dp(6), dp(11), dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                isClickable = true; isFocusable = true
                setOnClickListener { activeCat = cat; paintChips(); renderGrid() }
            }
            chips.add(cat to tv)
            filterRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) })
        }
        paintChips()
        renderGrid()
        return root
    }
}
