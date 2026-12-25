package com.example.floatingvolume

import com.example.floatingvolume.gamehub.AchievementEngine
import com.example.floatingvolume.gamehub.LeaderboardLogic
import com.example.floatingvolume.gamehub.ReactionDuelEngine
import com.example.floatingvolume.sketch.GifTimelapseEncoder
import com.example.floatingvolume.sketch.SketchBrushEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests (zero Robolectric) verifying v7.2 Sketch & Game Hub extras:
 * GIF89a LZW timelapse encoder, Perspective/Bezier/Comic helpers, Daily Seeds,
 * 12-trophy Achievements, Top-5 Leaderboards, and 2P Reaction Duel state machine.
 */
class SketchAndGameHubExtrasTest {

    @Test
    fun gifEncoder_emitsValidGif89aHeaderAndTrailer() {
        val pal = GifTimelapseEncoder.buildGlobalColorTable()
        assertEquals(256 * 3, pal.size)
        val idx = GifTimelapseEncoder.quantizeArgbToIndex(0xFF00FF00.toInt())
        assertTrue(idx in 0..255)
        val f1 = IntArray(8 * 8) { 0xFF06B6D4.toInt() }
        val f2 = IntArray(8 * 8) { 0xFF10B981.toInt() }
        val bytes = GifTimelapseEncoder.encodeRgbFrames(
            frames = listOf(f1 to (8 to 8), f2 to (8 to 8)),
            frameW = 8,
            frameH = 8,
            delayCs = 10
        )
        val hdr = String(bytes.copyOfRange(0, 6), Charsets.US_ASCII)
        assertEquals("GIF89a", hdr)
        assertEquals(0x3B.toByte(), bytes.last())
    }

    @Test
    fun sketchGeometry_perspectiveBezierComicAndTiltHelpers() {
        val rays = SketchBrushEngine.computePerspectiveRays(100f, 100f, 500, 500, 12)
        assertEquals(12, rays.size)
        val snapped = SketchBrushEngine.snapPointToPerspective(0f, 0f, 95f, 8f, 100f, 0f)
        assertTrue(kotlin.math.abs(snapped.second) < 1f)

        val curve = SketchBrushEngine.sampleCubicBezier(
            SketchBrushEngine.Point2D(0f, 0f),
            SketchBrushEngine.Point2D(30f, 100f),
            SketchBrushEngine.Point2D(70f, 100f),
            SketchBrushEngine.Point2D(100f, 0f),
            steps = 20
        )
        assertEquals(21, curve.size)
        assertEquals(0f, curve.first().x, 0.01f)
        assertEquals(100f, curve.last().x, 0.01f)

        assertEquals(2, SketchBrushEngine.computeComicPanels(800, 1000, 2).size)
        assertEquals(3, SketchBrushEngine.computeComicPanels(800, 1000, 3).size)
        assertEquals(4, SketchBrushEngine.computeComicPanels(800, 1000, 4).size)
        assertEquals(6, SketchBrushEngine.computeComicPanels(800, 1000, 6).size)
        assertEquals(45f, SketchBrushEngine.computeTiltBrushAngle(45f, 0f, 1.2f), 0.01f)
    }

    @Test
    fun achievementsDailySeedAndLeaderboards_areDeterministicAndRanked() {
        assertEquals(12, AchievementEngine.ALL_ACHIEVEMENTS.size)
        val s1 = AchievementEngine.computeDailySeed(20261224)
        val s2 = AchievementEngine.computeDailySeed(20261224)
        val s3 = AchievementEngine.computeDailySeed(20261225)
        assertEquals(s1, s2)
        assertTrue(s1 != s3)

        val rA = AchievementEngine.dailySeedRng(s1)
        val rB = AchievementEngine.dailySeedRng(s1)
        assertEquals(List(6) { rA(1000) }, List(6) { rB(1000) })

        val unlocked = AchievementEngine.evaluateNewUnlocks(emptySet(), "brick", 2500, 6, isDailySeed = true)
        assertTrue("BRICK_LEVEL_5" in unlocked)
        assertTrue("BRICK_SCORE_2000" in unlocked)
        assertTrue("DAILY_BRICK" in unlocked)

        var board = emptyList<LeaderboardLogic.ScoreEntry>()
        for (sc in listOf(120, 500, 300, 900, 400, 50)) {
            board = LeaderboardLogic.insertAndRank(board, LeaderboardLogic.ScoreEntry(sc, "run", sc.toLong()), lowerIsBetter = false, limit = 5)
        }
        assertEquals(5, board.size)
        assertEquals(900, board.first().score)
        assertEquals(board.map { it.score }, LeaderboardLogic.deserialize(LeaderboardLogic.serialize(board)).map { it.score })
    }

    @Test
    fun reactionDuelEngine_handlesFalseStartAndMatchWin() {
        val duel = ReactionDuelEngine(targetWins = 2)
        assertTrue(duel.startRound())
        // P1 false-starts -> P2 awarded point
        val foul = duel.onTap(ReactionDuelEngine.Player.P1, nowMs = 500L)
        assertEquals(ReactionDuelEngine.Player.P1, foul.foulBy)
        assertEquals(ReactionDuelEngine.Player.P2, foul.winner)
        assertEquals(1, duel.p2Score)

        assertTrue(duel.startRound())
        assertTrue(duel.triggerGo(1000L))
        val win = duel.onTap(ReactionDuelEngine.Player.P2, nowMs = 1185L)
        assertEquals(ReactionDuelEngine.Phase.MATCH_OVER, win.phase)
        assertEquals(ReactionDuelEngine.Player.P2, win.winner)
        assertEquals(185, win.reactionMs)
        assertFalse(duel.startRound())

        duel.resetMatch()
        assertEquals(0, duel.p1Score)
        assertEquals(0, duel.p2Score)
        assertEquals(ReactionDuelEngine.Phase.IDLE, duel.phase)
    }
}
