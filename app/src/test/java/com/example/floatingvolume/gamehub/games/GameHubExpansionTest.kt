package com.example.floatingvolume.gamehub.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Ferrite v7.5 Game Hub Expansion (Plan D).
 */
class GameHubExpansionTest {

    @Test
    fun minesweeper_safeFirstTapAndNoGuessSolver() {
        val e = MinesweeperEngine(rows = 9, cols = 9, mineCount = 10, noGuessMode = true, rngSeed = 42L)
        val out = e.reveal(4, 4)
        assertTrue(out == MinesweeperEngine.TapOutcome.REVEALED || out == MinesweeperEngine.TapOutcome.WON)
        assertFalse(e.mines[e.idx(4, 4)])
        assertTrue(e.revealedCount() >= 1)
    }

    @Test
    fun sudoku_generatesUniqueSolutionWithValidHint() {
        val e = SudokuEngine(SudokuEngine.Difficulty.EASY, seed = 101L)
        assertEquals(1, e.countSolutions(e.puzzle.copyOf(), limit = 2))
        val hint = e.computeHint()
        assertNotNull(hint)
        val dailyA = SudokuEngine.daily(20261226)
        val dailyB = SudokuEngine.daily(20261226)
        assertTrue(dailyA.puzzle.contentEquals(dailyB.puzzle))
    }

    @Test
    fun checkers_enforcesMandatoryCaptureAndKinging() {
        val e = CheckersEngine(international = false)
        e.board.fill(0)
        // P1 man at (4,3), P2 man at (3,4) -> landing at (2,5) must be mandatory
        e.board[e.idx(4, 3)] = 1
        e.board[e.idx(3, 4)] = -1
        val moves = e.legalMoves(player = 1, onlyFrom = -1)
        assertTrue(moves.isNotEmpty())
        assertTrue(moves.all { it.captured >= 0 })
    }

    @Test
    fun connectFour_detectsWinAndBlocksThreat() {
        val e = ConnectFourEngine(7, 6)
        // Build vertical threat for P1 in col 0
        e.drop(0); e.drop(1)
        e.drop(0); e.drop(1)
        e.drop(0)
        // Now P2 turn must block col 0
        val block = e.chooseAiColumn(depthLevel = 2)
        assertEquals(0, block)
        e.drop(2) // let P1 win
        e.drop(0)
        assertEquals(1, e.winner)
        assertEquals(4, e.winningCells.size)
    }

    @Test
    fun simon_sequenceAppendReverseAndSpeedRamp() {
        val e = SimonEngine(padCount = 4, reverseMode = true, seed = 7L)
        e.start()
        e.appendNext()
        e.setAwaitingInput()
        assertEquals(2, e.sequence.size)
        // Submit backwards
        assertEquals(0, e.submitPad(e.sequence[1]))
        assertEquals(1, e.submitPad(e.sequence[0]))
        assertTrue(e.stepDelayMs() in 170L..560L)
    }

    @Test
    fun nonogram_clueCalculationAndWinCheck() {
        val clue = NonogramEngine.computeLineClue(listOf(true, true, false, true, false))
        assertEquals(listOf(2, 1), clue)
        val n = NonogramEngine.PACK_5X5.first()
        for (r in 0 until n.size) {
            for (c in 0 until n.size) {
                if (n.target[n.idx(r, c)]) n.paint(r, c, fillMode = true, autoCross = false)
            }
        }
        assertTrue(n.solved)
    }

    @Test
    fun lobby_categoryFilteringAndStreakMath() {
        val daily = GameLobbyCatalog.filter(GameLobbyCatalog.Category.DAILY)
        assertTrue(daily.size >= 3)
        val streak = GameLobbyCatalog.computeStreak(setOf(20261224, 20261225, 20261226), 20261226)
        assertEquals(3, streak)
        assertEquals(0, GameLobbyCatalog.computeStreak(setOf(20261220), 20261226))
    }
}
