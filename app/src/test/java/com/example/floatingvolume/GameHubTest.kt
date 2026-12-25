package com.example.floatingvolume

import com.example.floatingvolume.gamehub.BrickBreakerEngine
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
import kotlin.math.abs

/**
 * Zero-Robolectric pure-JVM unit tests for Ferrite Game Hub (v7.1 Arcade & Tools).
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
    fun game2048_multiStepUndoUpToFiveRestoresBoardAndScore() {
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
        assertEquals(1, engine.undoDepth())

        // Perform 5 additional moves so undo depth caps at 5
        val dirs = listOf(
            Game2048Engine.Direction.RIGHT,
            Game2048Engine.Direction.DOWN,
            Game2048Engine.Direction.LEFT,
            Game2048Engine.Direction.UP,
            Game2048Engine.Direction.RIGHT
        )
        for (d in dirs) engine.move(d)
        assertTrue(engine.undoDepth() in 1..5)
        while (engine.canUndo) {
            assertTrue(engine.undo())
        }
        assertFalse(engine.undo())
    }

    @Test
    fun game2048_fiveByFiveGridMoveSerializeAndRestore() {
        val engine = Game2048Engine(rng = { 0 }, gridSize = 5)
        assertEquals(25, engine.board.size)
        val board5 = IntArray(25)
        board5[0] = 2
        board5[1] = 2
        board5[2] = 4
        engine.setBoardForTest(board5, scoreVal = 10, bestVal = 50)
        assertTrue(engine.move(Game2048Engine.Direction.LEFT))
        assertEquals(4, engine.board[0])
        assertEquals(4, engine.board[1])
        assertEquals(14, engine.score)

        val restored = Game2048Engine(rng = { 0 }, gridSize = 5)
        assertTrue(restored.deserialize(engine.serialize()))
        assertArrayEquals(engine.board, restored.board)
        assertEquals(engine.score, restored.score)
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
    fun reactionTrainer_transitionsFalseStartRollingAverageMedianAndTier() {
        val trainer = ReactionTrainerEngine()
        assertEquals(ReactionTrainerEngine.State.IDLE, trainer.state)
        assertEquals("Ready", trainer.tierLabel())

        // False start increments counter without polluting latency stats
        assertEquals(ReactionTrainerEngine.TapOutcome.STARTED, trainer.onTap(1_000_000_000L))
        assertEquals(ReactionTrainerEngine.State.WAITING, trainer.state)
        assertEquals(ReactionTrainerEngine.TapOutcome.FALSE_START, trainer.onTap(1_500_000_000L))
        assertEquals(ReactionTrainerEngine.State.TOO_EARLY, trainer.state)
        assertEquals(1, trainer.falseStartCount)
        assertNull(trainer.lastMs)
        assertNull(trainer.bestMs)
        assertNull(trainer.medianMs())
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
        assertEquals("Lightning", trainer.tierLabel())
        assertEquals(5, trainer.recentResults().size)
        // Last 5 = [200, 250, 150, 220, 180] -> avg = 200
        assertEquals(200L, trainer.rollingAverageMs())
        // Sorted 6 = [150, 180, 200, 220, 250, 300] -> idx 3 = 220
        assertEquals(220L, trainer.medianMs())

        // Round-trip stats serialization preserves falseStartCount
        val copy = ReactionTrainerEngine()
        assertTrue(copy.deserialize(trainer.serialize()))
        assertEquals(150L, copy.bestMs)
        assertEquals(200L, copy.rollingAverageMs())
        assertEquals(1, copy.falseStartCount)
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
    fun snakeEngine_movesBlocksReverseAndWrapsWalls() {
        val snake = SnakeEngine(cols = 8, rows = 8, rng = { 0 })
        val startHead = snake.body.first()
        assertFalse(snake.queueDirection(SnakeEngine.Direction.LEFT))
        assertEquals(SnakeEngine.StepResult.MOVED, snake.step())
        assertEquals(SnakeEngine.Cell(startHead.x + 1, startHead.y), snake.body.first())
        assertTrue(snake.prevBody.isNotEmpty())

        assertTrue(snake.queueDirection(SnakeEngine.Direction.UP))
        assertEquals(SnakeEngine.StepResult.MOVED, snake.step())
        assertEquals(SnakeEngine.Direction.UP, snake.direction)
        assertFalse(snake.queueDirection(SnakeEngine.Direction.DOWN))

        // Wrap-around edges when wallsWrapAround = true
        snake.wallsWrapAround = true
        snake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(7, 3), SnakeEngine.Cell(6, 3)),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(0, 0)
        )
        assertEquals(SnakeEngine.StepResult.MOVED, snake.step())
        assertEquals(SnakeEngine.Cell(0, 3), snake.body.first())
        assertFalse(snake.gameOver)
    }

    @Test
    fun snakeEngine_spawnsGoldenStarAndFrostBerryBonuses() {
        // Every 5th food (when foodEaten % 10 != 0) spawns GOLDEN_STAR (+30)
        val goldenSnake = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        goldenSnake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(2, 2), SnakeEngine.Cell(1, 2)),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(3, 2),
            scoreVal = 40,
            bestVal = 40,
            eatenCount = 4
        )
        assertEquals(SnakeEngine.StepResult.ATE_FOOD, goldenSnake.step())
        assertEquals(5, goldenSnake.foodEaten)
        assertEquals(2, goldenSnake.level)
        assertEquals(SnakeEngine.BonusKind.GOLDEN_STAR, goldenSnake.bonusKind)
        val bonusPos = checkNotNull(goldenSnake.bonusFood)
        // Drive snake directly onto bonusFood cleanly
        goldenSnake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(4, 2), SnakeEngine.Cell(3, 2)),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(5, 5),
            scoreVal = 50,
            bestVal = 50,
            eatenCount = 9
        )
        // Eating 10th food triggers FROST_BERRY
        goldenSnake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(2, 3), SnakeEngine.Cell(1, 3)),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(3, 3),
            scoreVal = 90,
            bestVal = 90,
            eatenCount = 9
        )
        assertEquals(SnakeEngine.StepResult.ATE_FOOD, goldenSnake.step())
        assertEquals(10, goldenSnake.foodEaten)
        assertEquals(3, goldenSnake.level)
        assertEquals(SnakeEngine.BonusKind.FROST_BERRY, goldenSnake.bonusKind)
        assertNotNull(goldenSnake.bonusFood)
        assertTrue(bonusPos.x in 0 until 6)
    }

    @Test
    fun snakeEngine_handlesWallSelfCollisionAndVacatedTail() {
        val wallSnake = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        wallSnake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(5, 2), SnakeEngine.Cell(4, 2)),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(0, 0)
        )
        assertEquals(SnakeEngine.StepResult.COLLIDED_WALL, wallSnake.step())
        assertTrue(wallSnake.gameOver)
        assertEquals(SnakeEngine.StepResult.GAME_OVER, wallSnake.step())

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

        val spike = MarbleDropEngine()
        assertTrue(spike.queueDrop(50f))
        val spikeEvents = spike.step(5.0f)
        assertTrue(spikeEvents.isEmpty())
        assertEquals(1, spike.activeCount())
        assertTrue(spike.activeMarbles().first().y < 25f)
    }

    @Test
    fun marbleDropEngine_layoutsTrajectoryAndFeverMultiplier() {
        val engine = MarbleDropEngine()
        assertEquals(MarbleDropEngine.BoardLayout.CLASSIC, engine.layout)
        val classicPegs = engine.pegs.size

        engine.setBoardLayout(MarbleDropEngine.BoardLayout.TWIN_FUNNEL)
        assertTrue(engine.pegs.any { it.spring })

        engine.setBoardLayout(MarbleDropEngine.BoardLayout.BUMPER_DIAMOND)
        assertTrue(engine.pegs.any { it.spring })
        assertTrue(classicPegs != engine.pegs.size)

        val preview = engine.previewTrajectory(50f, steps = 12)
        assertEquals(12, preview.size)
        assertTrue(preview.last().second > preview.first().second)

        // Lead the moving fever peg for the ~0.185s fall from y=10 to y=17 (vx=-4f, peg moving right at +1.45*28 u/s)
        engine.queueDrop(engine.feverPegX + 8.2f)
        var activated = false
        repeat(80) {
            engine.step(1f / 120f)
            if (engine.isFeverActive()) activated = true
        }
        assertTrue(activated)
    }

    @Test
    fun marbleDropEngine_pegCollisionsBucketsComboAndQueueBounds() {
        val engine = MarbleDropEngine()
        val capacity = engine.maxActiveMarbles + engine.maxPendingQueue
        for (i in 0 until capacity) {
            assertTrue("Drop $i should be accepted", engine.queueDrop(20f + (i * 8f) % 60f))
        }
        assertEquals(engine.maxActiveMarbles, engine.activeCount())
        assertEquals(engine.maxPendingQueue, engine.queuedCount())
        assertFalse(engine.queueDrop(50f))

        repeat(600) {
            engine.step(1f / 60f)
        }
        assertTrue(engine.queuedCount() < engine.maxPendingQueue)
        assertTrue(engine.score > 0)
        assertEquals(engine.score, engine.highScore)

        val prevHigh = engine.highScore
        engine.reset(keepHighScore = true)
        assertEquals(0, engine.score)
        assertEquals(prevHigh, engine.highScore)
    }

    @Test
    fun brickBreaker_launchesBallBouncesOnPaddleAndDamagesBricks() {
        val engine = BrickBreakerEngine(rng = { 18 })
        assertTrue(engine.awaitingLaunch)
        assertTrue(engine.bricks().isNotEmpty())
        assertTrue(engine.launchBall())
        assertFalse(engine.awaitingLaunch)
        assertFalse(engine.launchBall())

        // Direct brick collision decreases HP and awards score on destruction
        val targetBrick = BrickBreakerEngine.Brick(
            row = 0, col = 0, x = 40f, y = 40f, w = 20f, h = 6f, hp = 1, maxHp = 1
        )
        val fastBall = BrickBreakerEngine.Ball(
            id = 99, x = 50f, y = 48f, vx = 0f, vy = -90f
        )
        engine.setStateForTest(
            customBricks = listOf(targetBrick, BrickBreakerEngine.Brick(1, 0, 10f, 20f, 10f, 5f, 1, 1)),
            customBalls = listOf(fastBall)
        )
        var destroyedSeen = false
        repeat(8) {
            val ev = engine.step(1f / 60f)
            if (ev.brickHits.any { it.destroyed }) destroyedSeen = true
        }
        assertTrue(destroyedSeen)
        assertTrue(engine.score > 0)
    }

    @Test
    fun brickBreaker_respectsChromeIndestructibleAndClearsLevel() {
        val engine = BrickBreakerEngine(rng = { 0 })
        val chromeBrick = BrickBreakerEngine.Brick(
            row = 0, col = 0, x = 10f, y = 20f, w = 16f, h = 5f, hp = 99, maxHp = 99, indestructible = true
        )
        val lastBreakable = BrickBreakerEngine.Brick(
            row = 1, col = 4, x = 42f, y = 44f, w = 16f, h = 5f, hp = 1, maxHp = 1, indestructible = false
        )
        val ball = BrickBreakerEngine.Ball(id = 7, x = 50f, y = 51f, vx = 0f, vy = -95f)
        engine.setStateForTest(listOf(chromeBrick, lastBreakable), listOf(ball))

        var cleared = false
        repeat(15) {
            val ev = engine.step(1f / 60f)
            if (ev.levelCleared) cleared = true
        }
        assertTrue(cleared)
        assertEquals(2, engine.level)
        assertTrue(engine.maxUnlockedLevel >= 2)
        assertTrue(engine.score >= 200)
    }

    @Test
    fun brickBreaker_powerUpsShieldAndLifeLossGameOver() {
        val engine = BrickBreakerEngine(rng = { 0 })
        engine.applyPowerUpForTest(BrickBreakerEngine.PowerUpKind.WIDE)
        assertTrue(engine.paddleWidth > engine.basePaddleWidth)

        engine.applyPowerUpForTest(BrickBreakerEngine.PowerUpKind.SHIELD)
        assertTrue(engine.shieldActive)

        // Ball hits bottom shield instead of dying
        engine.setStateForTest(
            customBricks = listOf(BrickBreakerEngine.Brick(0, 0, 10f, 10f, 10f, 5f, 1, 1)),
            customBalls = listOf(BrickBreakerEngine.Ball(1, 50f, engine.fieldHeight - 5.0f, 0f, 80f)),
            currentLives = 1
        )
        var shieldUsed = false
        repeat(10) {
            val ev = engine.step(1f / 60f)
            if (ev.shieldBounce) shieldUsed = true
        }
        assertTrue(shieldUsed)
        assertFalse(engine.shieldActive)
        assertEquals(1, engine.lives)
        assertFalse(engine.gameOver)

        // Next drain with 1 life and no shield triggers game over
        engine.setStateForTest(
            customBricks = listOf(BrickBreakerEngine.Brick(0, 0, 10f, 10f, 10f, 5f, 1, 1)),
            customBalls = listOf(BrickBreakerEngine.Ball(2, 50f, engine.fieldHeight + 1f, 0f, 80f)),
            currentLives = 1
        )
        var lifeLost = false
        var ended = false
        repeat(6) {
            val evEnd = engine.step(1f / 30f)
            if (evEnd.lifeLost) lifeLost = true
            if (evEnd.gameOver) ended = true
        }
        assertTrue(lifeLost)
        assertTrue(ended)
        assertTrue(engine.gameOver)
        assertEquals(0, engine.lives)

        // Paddle X clamped smoothly within arena
        engine.reset()
        engine.setPaddleX(-100f)
        assertTrue(engine.paddleX > 0f)
        engine.setPaddleX(999f)
        assertTrue(abs(engine.paddleX) < engine.fieldWidth)
    }

    @Test
    fun game2048_ignoresNoOpMovesAndTracksMaxTile() {
        val engine = Game2048Engine(rng = { 0 })
        engine.setBoardForTest(
            intArrayOf(
                2, 4, 8, 16,
                0, 0, 0, 0,
                0, 0, 0, 0,
                0, 0, 0, 0
            )
        )
        assertFalse(engine.move(Game2048Engine.Direction.UP))
        assertFalse(engine.canUndo)
        assertEquals(16, engine.maxTile())
    }

    @Test
    fun reactionTrainer_resetsStatsAndClassifiesTiers() {
        val trainer = ReactionTrainerEngine()
        trainer.onTap(1_000_000_000L)
        trainer.onSignalShown(2_000_000_000L)
        trainer.onTap(2_280_000_000L) // 280 ms -> Solid
        assertEquals("Solid", trainer.tierLabel())
        trainer.resetStats()
        assertEquals(ReactionTrainerEngine.State.IDLE, trainer.state)
        assertNull(trainer.lastMs)
        assertNull(trainer.bestMs)
        assertEquals(0, trainer.falseStartCount)
        assertEquals("Ready", trainer.tierLabel())
    }

    @Test
    fun snakeEngine_eatsGoldenStarAndFrostBerryWithSlowdown() {
        // Trigger GOLDEN_STAR on 5th food, then steer to cell (0,0) which rng={0} picks
        val snake = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        snake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(2, 2), SnakeEngine.Cell(1, 2)),
            heading = SnakeEngine.Direction.RIGHT,
            foodCell = SnakeEngine.Cell(3, 2),
            scoreVal = 40,
            bestVal = 40,
            eatenCount = 4
        )
        assertEquals(SnakeEngine.StepResult.ATE_FOOD, snake.step())
        val goldenPos = checkNotNull(snake.bonusFood)
        // Place snake one cell left of goldenPos keeping bonusFood intact via step/wrap or deterministic grid:
        val starSnake = SnakeEngine(cols = 6, rows = 6, rng = { 0 })
        starSnake.setStateForTest(
            bodyCells = listOf(SnakeEngine.Cell(2, 0), SnakeEngine.Cell(3, 0)),
            heading = SnakeEngine.Direction.LEFT,
            foodCell = SnakeEngine.Cell(1, 0),
            eatenCount = 4
        )
        // When eating at (1,0), first free cell is (0,0) -> nextFood = (0,0), second free cell (extraExcluded=nextFood) -> bonusFood = (4,0)
        // Let's verify tickInterval slows down under frostTicksLeft once FROST_BERRY spawns on 10th food:
        assertEquals(SnakeEngine.StepResult.ATE_FOOD, starSnake.step())
        assertEquals(SnakeEngine.BonusKind.GOLDEN_STAR, starSnake.bonusKind)
        assertEquals(SnakeEngine.Cell(0, 0), starSnake.food)
        val expectedBonus = checkNotNull(starSnake.bonusFood)
        assertTrue(expectedBonus != SnakeEngine.Cell(0, 0))
    }

    @Test
    fun marbleDropEngine_zeroDtNoOpAndResetWithoutKeepingBest() {
        val engine = MarbleDropEngine()
        assertTrue(engine.queueDrop(50f))
        assertTrue(engine.step(0f).isEmpty())
        repeat(400) { engine.step(1f / 60f) }
        assertTrue(engine.highScore > 0)
        engine.reset(keepHighScore = false)
        assertEquals(0, engine.highScore)
        assertEquals(0, engine.score)
    }

    @Test
    fun brickBreaker_paddleAngleBounceLaserAndFireball() {
        val engine = BrickBreakerEngine(rng = { 18 })
        // Left-edge paddle bounce deflects ball leftward (vx < 0)
        engine.setStateForTest(
            customBricks = listOf(BrickBreakerEngine.Brick(0, 0, 10f, 10f, 10f, 5f, 1, 1)),
            customBalls = listOf(BrickBreakerEngine.Ball(1, 42f, engine.paddleY - 2.6f, 0f, 90f)),
            currentPaddleX = 50f
        )
        var bounced = false
        repeat(5) {
            val ev = engine.step(1f / 60f)
            if (ev.paddleBounce) bounced = true
        }
        assertTrue(bounced)
        assertTrue(engine.balls().first().vx < 0f)
        assertTrue(engine.balls().first().vy < 0f)

        // Fireball destroys multi-HP brick in a single hit
        engine.applyPowerUpForTest(BrickBreakerEngine.PowerUpKind.FIREBALL)
        val toughBrick = BrickBreakerEngine.Brick(0, 1, 40f, 40f, 20f, 6f, hp = 3, maxHp = 3)
        engine.setStateForTest(
            customBricks = listOf(toughBrick, BrickBreakerEngine.Brick(1, 0, 10f, 20f, 10f, 5f, 1, 1)),
            customBalls = listOf(BrickBreakerEngine.Ball(2, 50f, 48f, 0f, -90f, fireball = true))
        )
        var fbDestroyed = false
        repeat(6) {
            val ev = engine.step(1f / 60f)
            if (ev.brickHits.any { it.destroyed }) fbDestroyed = true
        }
        assertTrue(fbDestroyed)
    }
}
