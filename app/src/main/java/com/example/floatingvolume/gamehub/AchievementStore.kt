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
        AchievementDef("DAILY_BRICK", "Daily Striker", "Score 500+ in Brick Daily Seed", "Daily")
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
