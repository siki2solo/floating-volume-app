package com.example.floatingvolume.gamehub

import com.example.floatingvolume.AppLockManager
import android.content.Context
import java.util.Calendar
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin Achievement definitions + Daily Seed deterministic PRNG (zero android.* dependencies).
 */
object AchievementEngine {
    data class AchievementDef(
        val id: String,
        val title: String,
        val description: String,
        val category: String
    )

    val ALL_ACHIEVEMENTS: List<AchievementDef> = listOf(
        AchievementDef("2048_1024", "Kilobit", "Reach a 1024 tile in 2048", "2048"),
        AchievementDef("2048_2048", "Binary Apex", "Merge the 2048 tile", "2048"),
        AchievementDef("2048_5X5", "Mega Tactician", "Score 4,000+ on 5x5 board", "2048"),
        AchievementDef("REACT_SUB_220", "Lightning Nerve", "Clock under 220 ms reaction time", "Reaction"),
        AchievementDef("REACT_STREAK_10", "Locked In", "Finish 10 clean reflex rounds", "Reaction"),
        AchievementDef("SNAKE_250", "Neon Serpent", "Score 250+ in Neon Snake", "Snake"),
        AchievementDef("MARBLE_FEVER", "3x Golden Rush", "Score 600+ in Marble Drop", "Drop"),
        AchievementDef("BRICK_LEVEL_5", "Wall Breaker", "Reach Level 5 in Brick Breaker", "Bricks"),
        AchievementDef("BRICK_SCORE_2000", "Arcade Ace", "Score 2,000+ in Brick Breaker", "Bricks"),
        AchievementDef("DUEL_WIN", "Split Champion", "Win a 2-Player Reaction Duel", "Duel"),
        AchievementDef("DAILY_2048", "Daily Strategist", "Complete a 2048 Daily Seed run", "Daily"),
        AchievementDef("DAILY_BRICK", "Daily Striker", "Score 500+ in Brick Daily Seed", "Daily"),
        // v7.5 Chess Studio + Expansion Games (18 trophies)
        AchievementDef("CHESS_FIRST_WIN", "First Checkmate", "Win a game in Ferrite Chess Studio", "Chess"),
        AchievementDef("CHESS_BOT_1500", "Club Slayer", "Defeat a 1500+ Elo Chess Bot", "Chess"),
        AchievementDef("CHESS_PUZZLE_10", "Tactical Eye", "Solve 10 Chess Studio puzzles", "Chess"),
        AchievementDef("CHESS_ACCURACY_90", "Grandmaster Precision", "Finish a game with 90%+ accuracy", "Chess"),
        AchievementDef("CHESS_960", "Fischer Fan", "Complete a Chess960 match", "Chess"),
        AchievementDef("MINE_CLEAR", "First Sweep", "Clear a Minesweeper Pro board", "Mines"),
        AchievementDef("MINE_NOGUESS", "Pure Logic", "Win a No-Guess Minesweeper board", "Mines"),
        AchievementDef("MINE_EXPERT", "Master Sweeper", "Clear Expert 16x30 Minesweeper", "Mines"),
        AchievementDef("SUDOKU_SOLVE", "Grid Whisperer", "Solve a Sudoku Studio puzzle", "Sudoku"),
        AchievementDef("SUDOKU_EXPERT", "Expert Sudoku", "Solve an Expert Sudoku puzzle", "Sudoku"),
        AchievementDef("SUDOKU_DAILY", "Daily Solver", "Clear today's Daily Sudoku", "Daily"),
        AchievementDef("CHECKERS_WIN", "Crown Hunter", "Win a Checkers match", "Checkers"),
        AchievementDef("CHECKERS_INTL", "International King", "Win on the 10x10 Draughts board", "Checkers"),
        AchievementDef("C4_WIN", "Four in a Row", "Win a Connect 4 Neon match", "Connect4"),
        AchievementDef("C4_MASTER", "Gravity Master", "Beat Connect 4 AI at Depth 4+", "Connect4"),
        AchievementDef("SIMON_10", "Echo Memory", "Reach Round 10 in Neon Simon", "Simon"),
        AchievementDef("NONO_SOLVE", "Pixel Artist", "Solve a Nonogram / Picross puzzle", "Nonogram"),
        AchievementDef("DAILY_STREAK_7", "Week Warrior", "Hit a 7-day Daily Challenge streak", "Daily")
    )

    fun computeTodayYyyyMmDd(nowMs: Long = System.currentTimeMillis()): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
    }

    /** SplitMix64 hash turning YYYYMMDD into a stable 64-bit game seed. */
    fun computeDailySeed(yyyymmdd: Int): Long {
        var z = yyyymmdd.toLong() + 0x9E3779B97F4A7C15UL.toLong()
        z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9UL.toLong()
        z = (z xor (z ushr 27)) * 0x94D049BB133111EBUL.toLong()
        return z xor (z ushr 31)
    }

    /** Deterministic non-Android RNG lambda matching Game2048Engine & BrickBreakerEngine signatures. */
    fun dailySeedRng(seed: Long): (Int) -> Int {
        val state = AtomicLong(if (seed == 0L) 0x5DEECE66DL else seed)
        return { bound ->
            val safeBound = if (bound <= 0) 1 else bound
            var next = state.get()
            next = next * 6364136223846793005L + 1442695040888963407L
            state.set(next)
            val unsigned = (next ushr 16) and 0x7FFFFFFFL
            (unsigned % safeBound.toLong()).toInt()
        }
    }

    fun evaluateNewUnlocks(
        alreadyUnlocked: Set<String>,
        gameKey: String,
        primaryValue: Int,
        secondaryValue: Int = 0,
        isDailySeed: Boolean = false
    ): Set<String> {
        val next = LinkedHashSet(alreadyUnlocked)
        when (gameKey) {
            "2048" -> {
                if (secondaryValue >= 1024) next.add("2048_1024")
                if (secondaryValue >= 2048) next.add("2048_2048")
                if (primaryValue >= 4000) next.add("2048_5X5")
                if (isDailySeed && primaryValue >= 500) next.add("DAILY_2048")
            }
            "reaction" -> {
                if (primaryValue in 1..220) next.add("REACT_SUB_220")
                if (secondaryValue >= 10) next.add("REACT_STREAK_10")
            }
            "snake" -> {
                if (primaryValue >= 250) next.add("SNAKE_250")
            }
            "marble" -> {
                if (primaryValue >= 600) next.add("MARBLE_FEVER")
            }
            "brick" -> {
                if (secondaryValue >= 5) next.add("BRICK_LEVEL_5")
                if (primaryValue >= 2000) next.add("BRICK_SCORE_2000")
                if (isDailySeed && primaryValue >= 500) next.add("DAILY_BRICK")
            }
            "duel" -> {
                if (primaryValue > 0) next.add("DUEL_WIN")
            }
            "chess" -> {
                if (primaryValue > 0) next.add("CHESS_FIRST_WIN")
                if (secondaryValue >= 1500) next.add("CHESS_BOT_1500")
                if (primaryValue >= 90) next.add("CHESS_ACCURACY_90")
                if (secondaryValue == 960) next.add("CHESS_960")
            }
            "chess_puzzle" -> {
                if (primaryValue >= 10) next.add("CHESS_PUZZLE_10")
            }
            "minesweeper" -> {
                if (primaryValue > 0) next.add("MINE_CLEAR")
                if (secondaryValue >= 1) next.add("MINE_NOGUESS")
                if (primaryValue >= 1 && secondaryValue >= 30) next.add("MINE_EXPERT")
            }
            "sudoku" -> {
                if (primaryValue > 0) next.add("SUDOKU_SOLVE")
                if (secondaryValue >= 4) next.add("SUDOKU_EXPERT")
                if (isDailySeed && primaryValue > 0) next.add("SUDOKU_DAILY")
            }
            "checkers" -> {
                if (primaryValue > 0) next.add("CHECKERS_WIN")
                if (secondaryValue >= 10) next.add("CHECKERS_INTL")
            }
            "connect4" -> {
                if (primaryValue > 0) next.add("C4_WIN")
                if (primaryValue >= 400) next.add("C4_MASTER")
            }
            "simon" -> {
                if (primaryValue >= 10) next.add("SIMON_10")
            }
            "nonogram" -> {
                if (primaryValue > 0) next.add("NONO_SOLVE")
            }
            "streak" -> {
                if (primaryValue >= 7) next.add("DAILY_STREAK_7")
            }
        }
        return next
    }
}

/**
 * Persistent Duress-isolated achievement trophy store backed by Game Hub SharedPreferences.
 */
object AchievementStore {
    private const val KEY_UNLOCKED_IDS = "gamehub_v72_achievements_csv"

    fun loadUnlocked(context: Context): Set<String> {
        if (AppLockManager.isDuressSessionActive()) return emptySet()
        val raw = context.applicationContext
            .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_UNLOCKED_IDS, "") ?: ""
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun recordMetric(
        context: Context,
        gameKey: String,
        primaryValue: Int,
        secondaryValue: Int = 0,
        isDailySeed: Boolean = false
    ): List<AchievementEngine.AchievementDef> {
        if (AppLockManager.isDuressSessionActive()) return emptyList()
        val current = loadUnlocked(context)
        val updated = AchievementEngine.evaluateNewUnlocks(current, gameKey, primaryValue, secondaryValue, isDailySeed)
        val newlyUnlocked = updated - current
        if (newlyUnlocked.isNotEmpty()) {
            context.applicationContext
                .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_UNLOCKED_IDS, updated.joinToString(","))
                .apply()
        }
        return AchievementEngine.ALL_ACHIEVEMENTS.filter { it.id in newlyUnlocked }
    }
}
