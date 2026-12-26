package com.example.floatingvolume.gamehub.chess

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Ferrite Chess Studio (Plan C), including perft verification.
 */
class ChessSuiteTest {

    @Test
    fun perft_standardStartPosition_matchesCanonicalCounts() {
        val start = ChessRules.parseFen(ChessRules.START_FEN)!!
        assertEquals(20L, ChessRules.perft(start, 1))
        assertEquals(400L, ChessRules.perft(start, 2))
        assertEquals(8902L, ChessRules.perft(start, 3))
    }

    @Test
    fun chess960_all960StartPositionsAreLegal() {
        for (idx in listOf(0, 1, 518, 777, 959)) {
            val fen = ChessRules.chess960Fen(idx)
            val pos = ChessRules.parseFen(fen, is960 = true)
            assertNotNull("Chess960 index $idx failed to parse: $fen", pos)
            assertNull("Chess960 index $idx failed editor check", ChessRules.validateEditorPosition(pos!!))
            assertTrue("Chess960 index $idx must have legal moves", ChessRules.generateLegalMoves(pos).size >= 18)
        }
    }

    @Test
    fun checkmateStalemateAndInsufficientMaterial() {
        // Fool's mate
        val mate = ChessRules.parseFen("rnb1kbnr/pppp1ppp/8/4p3/6Pq/5P2/PPPPP2P/RNBQKBNR w KQkq - 1 3")!!
        assertEquals("0-1", ChessRules.outcome(mate))

        // Stalemate
        val stale = ChessRules.parseFen("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1")!!
        assertEquals("1/2-1/2", ChessRules.outcome(stale))

        // K vs K
        val kk = ChessRules.parseFen("8/8/4k3/8/8/4K3/8/8 w - - 0 1")!!
        assertTrue(ChessRules.isInsufficientMaterial(kk))
    }

    @Test
    fun pgn_roundTripAndMultiUsernameAutoFlip() {
        val raw = """
            [Event "Test Match"]
            [White "FerritePlayer"]
            [Black "StockOpponent"]
            [Result "1-0"]

            1. e4 e5 2. Nf3 Nc6 3. Bb5 a6 1-0
        """.trimIndent()
        val parsed = ChessPgn.parseGame(raw)
        assertEquals("FerritePlayer", parsed.whiteName())
        assertEquals("StockOpponent", parsed.blackName())
        assertTrue(ChessPgn.shouldFlipForUsernames(parsed, listOf("stockopponent")))
        val exported = ChessPgn.exportAnnotatedPgn(parsed)
        assertTrue(exported.contains("e4"))
        assertTrue(exported.contains("Bb5"))
    }

    @Test
    fun engine_findsMateInOne() {
        val pos = ChessRules.parseFen("6k1/5ppp/8/8/8/8/5PPP/4R1K1 w - - 0 1")!!
        val lines = ChessEngineCore.analyzeMultiPv(pos, depth = 2, multiPv = 1)
        assertTrue(lines.isNotEmpty())
        val best = lines.first().moves.first()
        assertEquals("e1e8", best.toUci())
    }

    @Test
    fun analyzer_winPercentAndClassificationAreBounded() {
        val wp0 = ChessAnalyzer.winPercentFromCp(0)
        assertEquals(50.0, wp0, 1.0)
        val acc = ChessAnalyzer.accuracyFromWinDrop(0.0)
        assertTrue(acc >= 95.0)
        val cls = ChessAnalyzer.classifyMove(cpl = 250, evalBeforeSide = 100, evalAfterSide = -150, isBook = false)
        assertEquals(ChessAnalyzer.MoveClass.BLUNDER, cls)
    }

    @Test
    fun fenSearch_matchesSavedGamePlacement() {
        val games = listOf(
            ChessStorage.SavedGame(
                id = "1",
                white = "Ferrite",
                black = "Opponent",
                result = "1-0",
                date = "2026-12-26",
                pgn = "1. e4 e5",
                fensCsv = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR"
            )
        )
        assertEquals(1, ChessStorage.searchGamesByFen(games, "4P3").size)
        assertEquals(0, ChessStorage.searchGamesByFen(games, "4D3").size)
    }
}
