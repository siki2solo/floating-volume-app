package com.example.floatingvolume.gamehub.chess

import android.content.Context
import com.example.floatingvolume.AppLockManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Duress-safe local storage for Chess Studio:
 * - Bounded Games DB with exact FEN position search
 * - Multi-username list for PGN auto-flip
 * - Bot W/D/L records & My Mistakes puzzle queue
 * - Board/piece theme & engine preferences
 */
object ChessStorage {

    private const val PREFS = "ferrite_chess_prefs"
    private const val KEY_GAMES = "games_json"
    private const val KEY_USERNAMES = "usernames_json"
    private const val KEY_BOT_STATS = "bot_stats_json"
    private const val KEY_MISTAKES = "mistake_puzzles_json"
    private const val KEY_BOARD_THEME = "board_theme"
    private const val KEY_PIECE_STYLE = "piece_style"
    private const val KEY_ENGINE_DEPTH = "engine_depth"
    private const val KEY_COORDS_BEST = "coords_rush_best"
    private const val MAX_GAMES = 200

    data class SavedGame(
        val id: String,
        val white: String,
        val black: String,
        val result: String,
        val date: String,
        val pgn: String,
        val fensCsv: String = ""
    )

    data class BotRecord(val wins: Int = 0, val draws: Int = 0, val losses: Int = 0)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveGame(context: Context, game: SavedGame) {
        if (AppLockManager.isDuressSessionActive()) return
        val existing = loadGames(context).filter { it.id != game.id }.toMutableList()
        existing.add(0, game)
        val trimmed = existing.take(MAX_GAMES)
        val arr = JSONArray()
        trimmed.forEach { g ->
            arr.put(JSONObject().apply {
                put("id", g.id); put("w", g.white); put("b", g.black)
                put("r", g.result); put("d", g.date); put("pgn", g.pgn); put("fens", g.fensCsv)
            })
        }
        prefs(context).edit().putString(KEY_GAMES, arr.toString()).apply()
    }

    fun loadGames(context: Context): List<SavedGame> {
        if (AppLockManager.isDuressSessionActive()) return emptyList()
        val raw = prefs(context).getString(KEY_GAMES, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(SavedGame(
                    id = o.optString("id"),
                    white = o.optString("w", "White"),
                    black = o.optString("b", "Black"),
                    result = o.optString("r", "*"),
                    date = o.optString("d", ""),
                    pgn = o.optString("pgn", ""),
                    fensCsv = o.optString("fens", "")
                ))
            }
        }
    }

    fun searchGamesByFen(games: List<SavedGame>, fenPlacement: String): List<SavedGame> {
        val needle = fenPlacement.trim().substringBefore(" ")
        if (needle.isEmpty()) return games
        return games.filter { it.fensCsv.contains(needle) || it.pgn.contains(needle) }
    }

    fun loadUsernames(context: Context): List<String> {
        if (AppLockManager.isDuressSessionActive()) return emptyList()
        val raw = prefs(context).getString(KEY_USERNAMES, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val v = arr.optString(i).trim()
                if (v.isNotEmpty()) add(v)
            }
        }
    }

    fun saveUsernames(context: Context, names: List<String>) {
        if (AppLockManager.isDuressSessionActive()) return
        val arr = JSONArray()
        names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12).forEach { arr.put(it) }
        prefs(context).edit().putString(KEY_USERNAMES, arr.toString()).apply()
    }

    fun recordBotOutcome(context: Context, botId: String, outcome: String) {
        if (AppLockManager.isDuressSessionActive()) return
        val raw = prefs(context).getString(KEY_BOT_STATS, "{}") ?: "{}"
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
        val cur = obj.optJSONObject(botId) ?: JSONObject()
        when (outcome) {
            "W" -> cur.put("w", cur.optInt("w", 0) + 1)
            "D" -> cur.put("d", cur.optInt("d", 0) + 1)
            "L" -> cur.put("l", cur.optInt("l", 0) + 1)
        }
        obj.put(botId, cur)
        prefs(context).edit().putString(KEY_BOT_STATS, obj.toString()).apply()
    }

    fun getBotRecord(context: Context, botId: String): BotRecord {
        if (AppLockManager.isDuressSessionActive()) return BotRecord()
        val raw = prefs(context).getString(KEY_BOT_STATS, "{}") ?: "{}"
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return BotRecord()
        val cur = obj.optJSONObject(botId) ?: return BotRecord()
        return BotRecord(cur.optInt("w", 0), cur.optInt("d", 0), cur.optInt("l", 0))
    }

    fun saveMistakePuzzles(context: Context, puzzles: List<ChessPuzzleLibrary.Puzzle>) {
        if (AppLockManager.isDuressSessionActive()) return
        val existing = loadMistakePuzzles(context).associateBy { it.id }.toMutableMap()
        puzzles.forEach { existing[it.id] = it }
        val arr = JSONArray()
        existing.values.take(120).forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id); put("t", p.title); put("th", p.theme)
                put("r", p.rating); put("f", p.fen); put("s", p.solutionUci.joinToString(",")); put("h", p.hint)
            })
        }
        prefs(context).edit().putString(KEY_MISTAKES, arr.toString()).apply()
    }

    fun loadMistakePuzzles(context: Context): List<ChessPuzzleLibrary.Puzzle> {
        if (AppLockManager.isDuressSessionActive()) return emptyList()
        val raw = prefs(context).getString(KEY_MISTAKES, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(ChessPuzzleLibrary.Puzzle(
                    id = o.optString("id"),
                    title = o.optString("t", "Retry"),
                    theme = o.optString("th", "Blunder"),
                    rating = o.optInt("r", 1100),
                    fen = o.optString("f"),
                    solutionUci = o.optString("s").split(",").filter { it.isNotBlank() },
                    hint = o.optString("h"),
                    fromMistake = true
                ))
            }
        }
    }

    fun getBoardTheme(context: Context): String = prefs(context).getString(KEY_BOARD_THEME, "amoled_cyan") ?: "amoled_cyan"
    fun setBoardTheme(context: Context, themeId: String) = prefs(context).edit().putString(KEY_BOARD_THEME, themeId).apply()
    fun getPieceStyle(context: Context): String = prefs(context).getString(KEY_PIECE_STYLE, "staunton") ?: "staunton"
    fun setPieceStyle(context: Context, styleId: String) = prefs(context).edit().putString(KEY_PIECE_STYLE, styleId).apply()
    fun getEngineDepth(context: Context): Int = prefs(context).getInt(KEY_ENGINE_DEPTH, 3).coerceIn(1, 5)
    fun setEngineDepth(context: Context, d: Int) = prefs(context).edit().putInt(KEY_ENGINE_DEPTH, d.coerceIn(1, 5)).apply()
    fun getCoordsRushBest(context: Context): Int = if (AppLockManager.isDuressSessionActive()) 0 else prefs(context).getInt(KEY_COORDS_BEST, 0)
    fun setCoordsRushBest(context: Context, v: Int) {
        if (AppLockManager.isDuressSessionActive()) return
        if (v > getCoordsRushBest(context)) prefs(context).edit().putInt(KEY_COORDS_BEST, v).apply()
    }
}
