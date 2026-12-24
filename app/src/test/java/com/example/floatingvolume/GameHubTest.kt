package com.example.floatingvolume

import com.example.floatingvolume.gamehub.CrosshairConfig
import com.example.floatingvolume.gamehub.Game2048Engine
import com.example.floatingvolume.gamehub.GameHubPreferencesLogic
import com.example.floatingvolume.gamehub.MarbleDropEngine
import com.example.floatingvolume.gamehub.ReactionTrainerEngine
import com.example.floatingvolume.gamehub.SnakeEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Zero-Robolectric pure-JVM unit tests for Ferrite Game Hub (Phase 1).
 */
class GameHubTest {

    @Test
    fun game2048_leftMergeNoDoubleMergeAndScore() {
        val engine = Game2048Engine(rng = { 0 })
        engine.setBoardForTest(
            intArrayOf(
                2, 2, 2, 2,
                4, 4, 8, 0,
                0, 0, 0, 0,
                0, 0, 0, 0
            )
        )
        assertTrue(engine.move(Game2048Engine.Direction.LEFT))
        // Row 0 merges strictly pairwise: [2,2,2,2] -> [4,4,0,0] (+8)
        assertEquals(4, engine.board[0])
        assertEquals(4, engine.board[1])
        // Row 1 merges [4,4,8,0] -> [8,8,0,0] (+8), NOT [16,0,0,0]
        assertEquals(8, engine.board[4])
        assertEquals(8, engine.board[5])
        assertEquals(16, engine.score)
        assertEquals(16, engine.bestScore)
        assertTrue(engine.canUndo)
    }

    @Test
    fun game2048_oneStepUndoRestoresBoardAndScore() {
        val engine = Game2048Engine(rng = { 0 })
        val initial = intArrayOf(
            2, 2, 0, 0,
            0, 0, 0, 0,
            0, 0, 0, 0,
            0, 0, 0, 0
        )
        engine.setBoardForTest(initial, scoreVal = 12, bestVal = 12)
        assertTrue(engine.move(Game2048Engine.Direction.LEFT))
        assertEquals(16, engine.score)
        assertTrue(engine.undo())
        assertArrayEquals(initial, engine.board)
        assertEquals(12, engine.score)
        assertFalse(engine.canUndo)
        assertFalse(engine.undo())
    }

    @Test
    fun game2048_detectsGameOverWhenNoMovesOrMergesExist() {
        val engine = Game2048Engine(rng = { 0 })
        engine.setBoardForTest(
            intArrayOf(
                2, 4, 2, 4,
                4, 2, 4, 2,
                2, 4, 2, 4,
                4, 2, 4, 2
            )
        )
        assertTrue(engine.gameOver)
        assertFalse(engine.move(Game2048Engine.Direction.LEFT))
        assertFalse(engine.move(Game2048Engine.Direction.UP))
    }

    @Test
    fun game2048_serializeRoundTripAndCorruptRecovery() {
        val engine = Game2048Engine(rng = { 0 })
        engine.setBoardForTest(
            intArrayOf(
                2, 2, 4, 0,
                0, 8, 16, 0,
                0, 0, 0, 0,
                0, 0, 0, 0
            ),
            scoreVal = 40,
            bestVal = 128
        )
        assertTrue(engine.move(Game2048Engine.Direction.RIGHT))
        val encoded = engine.serialize()

        val restored = Game2048Engine(rng = { 0 })
        assertTrue(restored.deserialize(encoded))
        assertArrayEquals(engine.board, restored.board)
        assertEquals(engine.score, restored.score)
        assertEquals(engine.bestScore, restored.bestScore)
        assertTrue(restored.canUndo)

        // Corrupt input resets safely without throwing
        assertFalse(restored.deserialize("garbage|999|bad"))
        assertEquals(0, restored.score)
        assertEquals(2, restored.board.count { it > 0 })
    }

    @Test
    fun reactionTrainer_transitionsFalseStartAndRollingAverageOfFive() {
        val trainer = ReactionTrainerEngine()
        assertEquals(ReactionTrainerEngine.State.IDLE, trainer.state)

        // False start during WAITING must not pollute stats
        assertEquals(ReactionTrainerEngine.TapOutcome.STARTED, trainer.onTap(1_000_000_000L))
        assertEquals(ReactionTrainerEngine.State.WAITING, trainer.state)
        assertEquals(ReactionTrainerEngine.TapOutcome.FALSE_START, trainer.onTap(1_500_000_000L))
        assertEquals(ReactionTrainerEngine.State.TOO_EARLY, trainer.state)
        assertNull(trainer.lastMs)
        assertNull(trainer.bestMs)
        assertTrue(trainer.recentResults().isEmpty())

        // Record 6 valid rounds; rolling average uses only the last 5
        val deltasMs = listOf(300L, 200L, 250L, 150L, 220L, 180L)
        var baseNs = 10_000_000_000L
        for (d in deltasMs) {
            assertEquals(ReactionTrainerEngine.TapOutcome.STARTED, trainer.onTap(baseNs))
            trainer.onSignalShown(baseNs + 1_000_000_000L)
            assertEquals(ReactionTrainerEngine.State.READY, trainer.state)
            assertEquals(
                ReactionTrainerEngine.TapOutcome.MEASURED,
                trainer.onTap(baseNs + 1_000_000_000L + d * 1_000_000L)
            )
            baseNs += 5_000_000_000L
        }
        assertEquals(180L, trainer.lastMs)
        assertEquals(150L, trainer.bestMs)
        assertEquals(5, trainer.recentResults().size)
        // Last 5 = [200, 250, 150, 220, 180] -> avg = 200
        assertEquals(200L, trainer.rollingAverageMs())

        // Round-trip stats serialization
        val copy = ReactionTrainerEngine()
        assertTrue(copy.deserialize(trainer.serialize()))
        assertEquals(150L, copy.bestMs)
        assertEquals(200L, copy.rollingAverageMs())
    }

    @Test
    fun crosshairConfig_clampsAndRoundTrips() {
        val raw = CrosshairConfig(
            style = CrosshairConfig.CrosshairStyle.CIRCLE_DOT,
            color = CrosshairConfig.CrosshairColor.GREEN,
            sizeDp = 999,
            opacityPct = 1,
            offsetXDp = -500,
            offsetYDp = 420
        )
        val norm = raw.normalized()
        assertEquals(CrosshairConfig.MAX_SIZE_DP, norm.sizeDp)
        assertEquals(CrosshairConfig.MIN_OPACITY_PCT, norm.opacityPct)
        assertEquals(-CrosshairConfig.MAX_OFFSET_DP, norm.offsetXDp)
        assertEquals(CrosshairConfig.MAX_OFFSET_DP, norm.offsetYDp)

        val decoded = CrosshairConfig.deserialize(raw.serialize())
        assertEquals(norm, decoded)

        assertEquals(532, CrosshairConfig.clampOffsetPx(900, 1080))
        assertEquals(-532, CrosshairConfig.clampOffsetPx(-900, 1080))
        assertEquals(40, CrosshairConfig.clampOffsetPx(40, 1080))
        assertNotNull(CrosshairConfig.deserialize("invalid"))
    }

    @Test
    fun gamingPresetLogic_savesRestoresAndIsIdempotent() {
        val on = GameHubPreferencesLogic.activateGaming(
            currentActiveId = "bedtime",
            savedPrevId = "custom",
            alreadyActive = false
        )
        assertTrue(on.gamingActive)
        assertEquals("gaming", on.activePresetId)
        assertEquals("bedtime", on.savedPreviousPresetId)

        // Repeat activation while already active must preserve "bedtime" instead of overwriting with "gaming"
        val repeat = GameHubPreferencesLogic.activateGaming(
            currentActiveId = "gaming",
            savedPrevId = on.savedPreviousPresetId,
            alreadyActive = true
        )
        assertTrue(repeat.gamingActive)
        assertEquals("bedtime", repeat.savedPreviousPresetId)

        val off = GameHubPreferencesLogic.deactivateGaming(repeat.savedPreviousPresetId)
        assertFalse(off.gamingActive)
        assertEquals("bedtime", off.activePresetId)

        // Guard against corrupt savedPreviousPresetId == "gaming"
        val safeFallback = GameHubPreferencesLogic.deactivateGaming("gaming")
        assertEquals("custom", safeFallback.activePresetId)
    }

    @Test
    fun snakeEngine_movesAndBlocks180ReverseInput() {
        val snake = SnakeEngine(cols = 8, rows = 8, rng = { 0 })
        val startHead = snake.body.first()
        // Current heading is RIGHT; LEFT must be rejected
        assertFalse(snake.queueDirection(SnakeEngine.Direction.LEFT))
        assertEquals(SnakeEngine.StepResult.MOVED, snake.step())
        assertEquals(SnakeEngine.Cell(startHead.x + 1, startHead.y), snake.body.first())

        // Valid perpendicular turn UP then DOWN (opposite of UP after next step)
        assertTrue(snake.queueDirection(SnakeEngine.Direction.UP))
        assertEquals(SnakeEngine.StepResult.MOVED, snake.step())
        assertEquals(SnakeEngine.Direction.UP, snake.direction)
        assertFalse(snake.queueDirection(SnakeEngine.Direction.DOWN))
    }

    @Test
    fun snakeEngine_growsScoresRampsSpeedAndSpawnsFoodOutsideBody() {
        val snake = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        snake.setStateForTest(
            bodyCells = listOf(
                SnakeEngine.Cell(2, 2),
                SnakeEngine.Cell(1, 2),
                SnakeEngine.Cell(0, 2)
            ),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(3, 2),
            scoreVal = 0,
            bestVal = 0
        )
        val initialInterval = snake.tickIntervalMs()
        assertEquals(SnakeEngine.StepResult.ATE_FOOD, snake.step())
        assertEquals(4, snake.body.size)
        assertEquals(10, snake.score)
        assertEquals(10, snake.bestScore)
        assertTrue(snake.tickIntervalMs() < initialInterval)
        assertNotNull(snake.food)
        assertFalse(snake.body.contains(snake.food))
    }

    @Test
    fun snakeEngine_handlesWallSelfCollisionAndVacatedTail() {
        // Wall collision
        val wallSnake = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        wallSnake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(5, 2), SnakeEngine.Cell(4, 2)),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(0, 0)
        )
        assertEquals(SnakeEngine.StepResult.COLLIDED_WALL, wallSnake.step())
        assertTrue(wallSnake.gameOver)
        assertEquals(SnakeEngine.StepResult.GAME_OVER, wallSnake.step())

        // Self collision on 5-segment loop
        val selfSnake = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        selfSnake.setStateForTest(
            bodyCells = listOf(
                SnakeEngine.Cell(2, 2),
                SnakeEngine.Cell(2, 1),
                SnakeEngine.Cell(3, 1),
                SnakeEngine.Cell(3, 2),
                SnakeEngine.Cell(3, 3),
                SnakeEngine.Cell(2, 3)
            ),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(0, 0)
        )
        assertEquals(SnakeEngine.StepResult.COLLIDED_SELF, selfSnake.step())
        assertTrue(selfSnake.gameOver)

        // Stepping into tail cell that vacates on non-eating move is legal
        val tailSafe = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        tailSafe.setStateForTest(
            bodyCells = listOf(
                SnakeEngine.Cell(2, 2),
                SnakeEngine.Cell(2, 1),
                SnakeEngine.Cell(3, 1),
                SnakeEngine.Cell(3, 2)
            ),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(0, 0)
        )
        assertEquals(SnakeEngine.StepResult.MOVED, tailSafe.step())
        assertFalse(tailSafe.gameOver)
    }

    @Test
    fun marbleDropEngine_clampsDtAndMatches60Vs120HzPhysics() {
        val engine60 = MarbleDropEngine()
        val engine120 = MarbleDropEngine()
        assertTrue(engine60.queueDrop(50f))
        assertTrue(engine120.queueDrop(50f))

        // Simulate 1.0 second at 60Hz vs 120Hz (identical fixed-timestep accumulator)
        repeat(60) { engine60.step(1f / 60f) }
        repeat(120) { engine120.step(1f / 120f) }
        val m60 = engine60.activeMarbles().firstOrNull()
        val m120 = engine120.activeMarbles().firstOrNull()
        if (m60 != null && m120 != null) {
            assertEquals(m60.x, m120.x, 0.05f)
            assertEquals(m60.y, m120.y, 0.05f)
        } else {
            assertEquals(engine60.score, engine120.score)
        }

        // Giant 5-second frame spike must be clamped to <= 50ms (MAX_DT_SECONDS)
        val spike = MarbleDropEngine()
        assertTrue(spike.queueDrop(50f))
        val spikeEvents = spike.step(5.0f)
        assertTrue(spikeEvents.isEmpty())
        assertEquals(1, spike.activeCount())
        assertTrue(spike.activeMarbles().first().y < 25f)
    }

    @Test
    fun marbleDropEngine_pegCollisionsBucketsComboAndHighScore() {
        val engine = MarbleDropEngine()
        assertTrue(engine.queueDrop(50f))
        var bucketHits = 0
        repeat(300) {
            val ev = engine.step(1f / 60f)
            bucketHits += ev.size
            if (bucketHits >= 1) return@repeat
        }
        assertEquals(1, bucketHits)
        assertTrue(engine.score > 0)
        assertEquals(engine.score, engine.highScore)
        assertTrue(engine.pegHitCount > 0)

        // Reset preserving high score
        val prevHigh = engine.highScore
        engine.reset(keepHighScore = true)
        assertEquals(0, engine.score)
        assertEquals(0, engine.combo)
        assertEquals(prevHigh, engine.highScore)
    }

    @Test
    fun marbleDropEngine_enforcesDropQueueBounds() {
        val engine = MarbleDropEngine()
        val capacity = engine.maxActiveMarbles + engine.maxPendingQueue
        for (i in 0 until capacity) {
            assertTrue("Drop $i should be accepted", engine.queueDrop(20f + (i * 8f) % 60f))
        }
        assertEquals(engine.maxActiveMarbles, engine.activeCount())
        assertEquals(engine.maxPendingQueue, engine.queuedCount())
        assertFalse(engine.queueDrop(50f))

        // Stepping eventually drains active & queued marbles
        repeat(600) {
            engine.step(1f / 60f)
        }
        assertTrue(engine.queuedCount() < engine.maxPendingQueue)
        assertTrue(engine.score > 0)
    }
}
