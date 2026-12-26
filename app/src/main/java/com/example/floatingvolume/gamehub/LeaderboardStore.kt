package com.example.floatingvolume.gamehub

import com.example.floatingvolume.AppLockManager
import android.content.Context

/**
 * Pure-Kotlin Top-5 offline leaderboard ranking & serializer (zero android.* dependencies).
 */
object LeaderboardLogic {
    data class ScoreEntry(
        val score: Int,
        val detail: String,
        val timestampMs: Long,
        val isDaily: Boolean = false
    )

    fun insertAndRank(
        existing: List<ScoreEntry>,
        candidate: ScoreEntry,
        lowerIsBetter: Boolean,
        limit: Int = 5
    ): List<ScoreEntry> {
        if (candidate.score <= 0) return existing.take(limit)
        val merged = ArrayList<ScoreEntry>(existing.size + 1)
        merged.addAll(existing)
        // Avoid identical duplicate spam within same second
        val dupIdx = merged.indexOfFirst {
            it.score == candidate.score && it.detail == candidate.detail && it.isDaily == candidate.isDaily
        }
        if (dupIdx >= 0) {
            merged[dupIdx] = candidate
        } else {
            merged.add(candidate)
        }
        val sorted = if (lowerIsBetter) {
            merged.sortedWith(compareBy<ScoreEntry> { it.score }.thenByDescending { it.timestampMs })
        } else {
            merged.sortedWith(compareByDescending<ScoreEntry> { it.score }.thenByDescending { it.timestampMs })
        }
        return sorted.take(limit.coerceIn(1, 10))
    }

    fun serialize(entries: List<ScoreEntry>): String =
        entries.joinToString("\n") { e ->
            val safeDetail = e.detail.replace("|", "/").replace("\n", " ").take(48)
            "${e.score}|$safeDetail|${e.timestampMs}|${if (e.isDaily) 1 else 0}"
        }

    fun deserialize(raw: String?): List<ScoreEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<ScoreEntry>()
        raw.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.isEmpty()) return@forEach
            val parts = t.split('|')
            val score = parts.getOrNull(0)?.toIntOrNull() ?: return@forEach
            val detail = parts.getOrNull(1) ?: ""
            val ts = parts.getOrNull(2)?.toLongOrNull() ?: 0L
            val daily = parts.getOrNull(3) == "1"
            out.add(ScoreEntry(score, detail, ts, daily))
        }
        return out
    }
}

/**
 * Duress-isolated offline Top-5 leaderboard store for each Game Hub discipline.
 */
object LeaderboardStore {
    const val BOARD_2048 = "2048"
    const val BOARD_REACTION = "reaction_ms"
    const val BOARD_SNAKE = "snake"
    const val BOARD_MARBLE = "marble"
    const val BOARD_BRICK = "brick"
    const val BOARD_MINESWEEPER = "minesweeper"
    const val BOARD_SUDOKU = "sudoku"
    const val BOARD_CHECKERS = "checkers"
    const val BOARD_CONNECT4 = "connect4"
    const val BOARD_SIMON = "simon"
    const val BOARD_NONOGRAM = "nonogram"
    const val BOARD_CHESS = "chess"

    private fun prefKey(boardId: String): String = "gamehub_v72_top5_$boardId"

    fun loadTop5(context: Context, boardId: String): List<LeaderboardLogic.ScoreEntry> {
        if (AppLockManager.isDuressSessionActive()) return emptyList()
        val raw = context.applicationContext
            .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKey(boardId), null)
        return LeaderboardLogic.deserialize(raw)
    }

    fun submitScore(
        context: Context,
        boardId: String,
        score: Int,
        detail: String,
        isDaily: Boolean = false,
        lowerIsBetter: Boolean = (boardId == BOARD_REACTION)
    ): List<LeaderboardLogic.ScoreEntry> {
        if (AppLockManager.isDuressSessionActive() || score <= 0) return emptyList()
        val existing = loadTop5(context, boardId)
        val ranked = LeaderboardLogic.insertAndRank(
            existing = existing,
            candidate = LeaderboardLogic.ScoreEntry(
                score = score,
                detail = detail,
                timestampMs = System.currentTimeMillis(),
                isDaily = isDaily
            ),
            lowerIsBetter = lowerIsBetter,
            limit = 5
        )
        context.applicationContext
            .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(prefKey(boardId), LeaderboardLogic.serialize(ranked))
            .apply()
        return ranked
    }
}
