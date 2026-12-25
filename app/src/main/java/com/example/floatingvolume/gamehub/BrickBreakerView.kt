package com.example.floatingvolume.gamehub

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure-Kotlin Neon Brick Breaker engine (zero android.* and zero org.json.* dependencies).
 * Supports 8 distinct level layouts + endless scaling, 7 power-up capsules, chrome indestructible
 * bumpers, laser shots, bottom safety shield, circle-vs-AABB resolution, and dt clamping (<= 50ms).
 */
class BrickBreakerEngine(
    private val rng: (Int) -> Int = { bound -> Random.nextInt(bound) }
) {
    enum class PowerUpKind(val label: String, val hex: String) {
        WIDE("W", "#06B6D4"),
        MULTI("x3", "#EC4899"),
        LASER("LZ", "#EF4444"),
        SLOW("SL", "#3B82F6"),
        SHIELD("SH", "#10B981"),
        LIFE("+1", "#F43F5E"),
        FIREBALL("FB", "#F59E0B")
    }

    data class Ball(
        val id: Int,
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var radius: Float = 2.0f,
        var fireball: Boolean = false
    )

    data class Brick(
        val row: Int,
        val col: Int,
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
        var hp: Int,
        val maxHp: Int,
        val indestructible: Boolean = false,
        val colorTier: Int = 1,
        var hitFlash: Float = 0f
    )

    data class PowerUpCapsule(
        val id: Int,
        val kind: PowerUpKind,
        var x: Float,
        var y: Float,
        var vy: Float = 36f
    )

    data class LaserBolt(
        var x: Float,
        var y: Float,
        val vy: Float = -150f
    )

    data class BrickHitEvent(
        val x: Float,
        val y: Float,
        val colorTier: Int,
        val hpLeft: Int,
        val destroyed: Boolean,
        val pointsAwarded: Int,
        val indestructible: Boolean
    )

    data class StepEvents(
        val brickHits: List<BrickHitEvent> = emptyList(),
        val paddleBounce: Boolean = false,
        val wallBounce: Boolean = false,
        val shieldBounce: Boolean = false,
        val collectedPowerUps: List<PowerUpKind> = emptyList(),
        val laserFired: Boolean = false,
        val lifeLost: Boolean = false,
        val levelCleared: Boolean = false,
        val gameOver: Boolean = false
    )

    val fieldWidth: Float = 100f
    val fieldHeight: Float = 148f
    val paddleY: Float = 136f
    val paddleHeight: Float = 3.2f
    val basePaddleWidth: Float = 22f

    var level: Int = 1
        private set
    var maxUnlockedLevel: Int = 1
        private set
    var score: Int = 0
        private set
    var bestScore: Int = 0
        private set
    var lives: Int = 3
        private set
    var combo: Int = 0
        private set
    var gameOver: Boolean = false
        private set
    var awaitingLaunch: Boolean = true
        private set

    var paddleX: Float = 50f
        private set
    var paddleWidth: Float = basePaddleWidth
        private set

    var wideTimerSec: Float = 0f
        private set
    var laserTimerSec: Float = 0f
        private set
    var slowTimerSec: Float = 0f
        private set
    var fireballTimerSec: Float = 0f
        private set
    var shieldActive: Boolean = false
        private set

    private val ballsList = ArrayList<Ball>()
    private val bricksList = ArrayList<Brick>()
    private val powerUpsList = ArrayList<PowerUpCapsule>()
    private val lasersList = ArrayList<LaserBolt>()

    private var accumulatorSec = 0f
    private var nextId = 1
    private var laserCooldownSec = 0f

    init {
        reset(keepBest = true)
    }

    fun balls(): List<Ball> = ballsList.toList()
    fun bricks(): List<Brick> = bricksList.toList()
    fun powerUps(): List<PowerUpCapsule> = powerUpsList.toList()
    fun lasers(): List<LaserBolt> = lasersList.toList()
    fun breakableRemaining(): Int = bricksList.count { !it.indestructible && it.hp > 0 }

    fun setBestScore(value: Int) {
        bestScore = max(bestScore, value.coerceAtLeast(0))
    }

    fun setMaxUnlockedLevel(value: Int) {
        maxUnlockedLevel = max(maxUnlockedLevel, value.coerceIn(1, 99))
    }

    fun reset(keepBest: Boolean = true, startLevel: Int = 1) {
        level = startLevel.coerceAtLeast(1)
        maxUnlockedLevel = max(maxUnlockedLevel, level)
        score = 0
        lives = 3
        combo = 0
        gameOver = false
        if (!keepBest) bestScore = 0
        clearTimedEffects()
        paddleX = 50f
        paddleWidth = basePaddleWidth
        loadLevel(level)
        resetBallOnPaddle()
    }

    fun selectLevel(targetLevel: Int) {
        level = targetLevel.coerceIn(1, maxUnlockedLevel)
        lives = 3
        combo = 0
        gameOver = false
        clearTimedEffects()
        paddleX = 50f
        paddleWidth = basePaddleWidth
        loadLevel(level)
        resetBallOnPaddle()
    }

    fun setPaddleX(rawX: Float) {
        val hw = paddleWidth * 0.5f
        paddleX = rawX.coerceIn(hw + 1.5f, fieldWidth - hw - 1.5f)
        if (awaitingLaunch && ballsList.isNotEmpty()) {
            ballsList[0].x = paddleX
            ballsList[0].y = paddleY - paddleHeight * 0.5f - ballsList[0].radius - 0.4f
        }
    }

    fun launchBall(): Boolean {
        if (gameOver || !awaitingLaunch) return false
        awaitingLaunch = false
        val speed = targetBallSpeed()
        val angleRad = Math.toRadians((-18.0 + (rng(37) % 37)).coerceIn(-28.0, 28.0))
        if (ballsList.isEmpty()) {
            ballsList.add(Ball(nextId++, paddleX, paddleY - 4f, 0f, 0f))
        }
        val b = ballsList[0]
        b.vx = (sin(angleRad) * speed).toFloat()
        b.vy = (-cos(angleRad) * speed).toFloat()
        return true
    }

    fun applyPowerUpForTest(kind: PowerUpKind) {
        applyPowerUp(kind)
    }

    fun setStateForTest(
        customBricks: List<Brick>,
        customBalls: List<Ball>,
        currentPaddleX: Float = 50f,
        currentLives: Int = 3
    ) {
        bricksList.clear()
        bricksList.addAll(customBricks)
        ballsList.clear()
        ballsList.addAll(customBalls)
        paddleX = currentPaddleX
        lives = currentLives
        awaitingLaunch = false
        gameOver = false
    }

    fun step(rawDtSeconds: Float): StepEvents {
        val clampedDt = rawDtSeconds.coerceIn(0f, MAX_DT_SECONDS)
        if (clampedDt <= 0f || gameOver) return StepEvents()
        accumulatorSec += clampedDt

        val brickHits = ArrayList<BrickHitEvent>()
        val collected = ArrayList<PowerUpKind>()
        var paddleBounce = false
        var wallBounce = false
        var shieldBounce = false
        var laserFired = false
        var lifeLost = false
        var levelCleared = false
        var ended = false

        while (accumulatorSec >= FIXED_STEP_SECONDS) {
            accumulatorSec -= FIXED_STEP_SECONDS
            val ev = stepFixed(
                dt = FIXED_STEP_SECONDS,
                brickHitsOut = brickHits,
                collectedOut = collected
            )
            if (ev.paddleBounce) paddleBounce = true
            if (ev.wallBounce) wallBounce = true
            if (ev.shieldBounce) shieldBounce = true
            if (ev.laserFired) laserFired = true
            if (ev.lifeLost) lifeLost = true
            if (ev.levelCleared) levelCleared = true
            if (ev.gameOver) ended = true
            if (ended) break
        }
        return StepEvents(
            brickHits = brickHits,
            paddleBounce = paddleBounce,
            wallBounce = wallBounce,
            shieldBounce = shieldBounce,
            collectedPowerUps = collected,
            laserFired = laserFired,
            lifeLost = lifeLost,
            levelCleared = levelCleared,
            gameOver = ended
        )
    }

    private data class SubStepFlags(
        val paddleBounce: Boolean,
        val wallBounce: Boolean,
        val shieldBounce: Boolean,
        val laserFired: Boolean,
        val lifeLost: Boolean,
        val levelCleared: Boolean,
        val gameOver: Boolean
    )

    private fun stepFixed(
        dt: Float,
        brickHitsOut: MutableList<BrickHitEvent>,
        collectedOut: MutableList<PowerUpKind>
    ): SubStepFlags {
        var paddleBounce = false
        var wallBounce = false
        var shieldBounce = false
        var laserFired = false
        var lifeLost = false
        var levelCleared = false
        var ended = false

        // Decay brick flashes & timed powerups
        for (brick in bricksList) {
            if (brick.hitFlash > 0f) brick.hitFlash = (brick.hitFlash - dt * 5f).coerceAtLeast(0f)
        }
        if (wideTimerSec > 0f) {
            wideTimerSec = (wideTimerSec - dt).coerceAtLeast(0f)
            paddleWidth = if (wideTimerSec > 0f) basePaddleWidth * 1.48f else basePaddleWidth
            setPaddleX(paddleX)
        }
        if (slowTimerSec > 0f) slowTimerSec = (slowTimerSec - dt).coerceAtLeast(0f)
        if (fireballTimerSec > 0f) {
            fireballTimerSec = (fireballTimerSec - dt).coerceAtLeast(0f)
            val fb = fireballTimerSec > 0f
            for (b in ballsList) b.fireball = fb
        }
        if (laserTimerSec > 0f && !awaitingLaunch) {
            laserTimerSec = (laserTimerSec - dt).coerceAtLeast(0f)
            laserCooldownSec -= dt
            if (laserCooldownSec <= 0f) {
                laserCooldownSec = 0.34f
                val hw = paddleWidth * 0.42f
                lasersList.add(LaserBolt(paddleX - hw, paddleY - 2.5f))
                lasersList.add(LaserBolt(paddleX + hw, paddleY - 2.5f))
                laserFired = true
            }
        }

        // Advance laser bolts
        val lIt = lasersList.iterator()
        while (lIt.hasNext()) {
            val l = lIt.next()
            l.y += l.vy * dt
            if (l.y < 0f) {
                lIt.remove()
                continue
            }
            var hit = false
            val bIt = bricksList.iterator()
            while (bIt.hasNext()) {
                val br = bIt.next()
                if (l.x in br.x..(br.x + br.w) && l.y in br.y..(br.y + br.h)) {
                    damageBrick(br, bIt, brickHitsOut, forceDestroy = false)
                    hit = true
                    break
                }
            }
            if (hit) lIt.remove()
        }

        // Advance falling power-up capsules
        val pIt = powerUpsList.iterator()
        while (pIt.hasNext()) {
            val p = pIt.next()
            p.y += p.vy * dt
            val hw = paddleWidth * 0.5f + 2.2f
            if (p.y in (paddleY - 3.5f)..(paddleY + 3.5f) && abs(p.x - paddleX) <= hw) {
                applyPowerUp(p.kind)
                collectedOut.add(p.kind)
                score += 25
                if (score > bestScore) bestScore = score
                pIt.remove()
            } else if (p.y > fieldHeight + 4f) {
                pIt.remove()
            }
        }

        if (awaitingLaunch) {
            return SubStepFlags(false, false, false, false, false, false, false)
        }

        // Advance balls
        val speedScale = if (slowTimerSec > 0f) 0.72f else 1.0f
        val ballIt = ballsList.iterator()
        while (ballIt.hasNext()) {
            val ball = ballIt.next()
            ball.x += ball.vx * dt * speedScale
            ball.y += ball.vy * dt * speedScale

            // Walls
            if (ball.x - ball.radius < 1.2f) {
                ball.x = 1.2f + ball.radius
                ball.vx = abs(ball.vx)
                wallBounce = true
            } else if (ball.x + ball.radius > fieldWidth - 1.2f) {
                ball.x = fieldWidth - 1.2f - ball.radius
                ball.vx = -abs(ball.vx)
                wallBounce = true
            }
            if (ball.y - ball.radius < 1.2f) {
                ball.y = 1.2f + ball.radius
                ball.vy = abs(ball.vy)
                wallBounce = true
            }

            // Bottom shield
            val shieldY = fieldHeight - 2.6f
            if (shieldActive && ball.vy > 0f && ball.y + ball.radius >= shieldY) {
                ball.y = shieldY - ball.radius
                ball.vy = -abs(ball.vy)
                shieldActive = false
                shieldBounce = true
            }

            // Paddle collision
            val pTop = paddleY - paddleHeight * 0.5f
            val pBot = paddleY + paddleHeight * 0.5f
            val pLeft = paddleX - paddleWidth * 0.5f
            val pRight = paddleX + paddleWidth * 0.5f
            if (ball.vy > 0f &&
                ball.y + ball.radius >= pTop &&
                ball.y - ball.radius <= pBot &&
                ball.x + ball.radius >= pLeft &&
                ball.x - ball.radius <= pRight
            ) {
                val relHit = ((ball.x - paddleX) / (paddleWidth * 0.5f)).coerceIn(-1f, 1f)
                val maxAngle = Math.toRadians(62.0)
                val angle = relHit * maxAngle
                val spd = targetBallSpeed()
                ball.vx = (sin(angle) * spd).toFloat()
                ball.vy = (-cos(angle) * spd).toFloat()
                ball.y = pTop - ball.radius - 0.1f
                combo = 0
                paddleBounce = true
            }

            // Brick collisions (circle-vs-AABB)
            val brIt = bricksList.iterator()
            var bouncedThisStep = false
            while (brIt.hasNext()) {
                val br = brIt.next()
                val closestX = ball.x.coerceIn(br.x, br.x + br.w)
                val closestY = ball.y.coerceIn(br.y, br.y + br.h)
                val dx = ball.x - closestX
                val dy = ball.y - closestY
                if (dx * dx + dy * dy <= ball.radius * ball.radius) {
                    val wasIndestructible = br.indestructible
                    damageBrick(br, brIt, brickHitsOut, forceDestroy = ball.fireball && !wasIndestructible)
                    if (!ball.fireball || wasIndestructible) {
                        if (!bouncedThisStep) {
                            resolveBrickBounce(ball, br, dx, dy)
                            bouncedThisStep = true
                        }
                    }
                    if (!ball.fireball) break
                }
            }

            // Enforce minimum vertical speed to eliminate infinite horizontal loops
            val minVy = targetBallSpeed() * 0.24f
            if (abs(ball.vy) < minVy) {
                ball.vy = if (ball.vy >= 0f) minVy else -minVy
                normalizeBallSpeed(ball)
            }

            if (ball.y - ball.radius > fieldHeight + 3f) {
                ballIt.remove()
            }
        }

        // Check level clear
        if (breakableRemaining() == 0) {
            levelCleared = true
            level += 1
            maxUnlockedLevel = max(maxUnlockedLevel, level)
            score += 200
            if (score > bestScore) bestScore = score
            clearTimedEffects()
            loadLevel(level)
            resetBallOnPaddle()
        } else if (ballsList.isEmpty()) {
            lives -= 1
            lifeLost = true
            combo = 0
            clearTimedEffects()
            if (lives <= 0) {
                lives = 0
                gameOver = true
                ended = true
            } else {
                resetBallOnPaddle()
            }
        }

        return SubStepFlags(paddleBounce, wallBounce, shieldBounce, laserFired, lifeLost, levelCleared, ended)
    }

    private fun resolveBrickBounce(ball: Ball, br: Brick, dx: Float, dy: Float) {
        if (abs(dx) > 0.001f || abs(dy) > 0.001f) {
            if (abs(dx) > abs(dy)) {
                ball.vx = if (dx > 0f) abs(ball.vx) else -abs(ball.vx)
            } else {
                ball.vy = if (dy > 0f) abs(ball.vy) else -abs(ball.vy)
            }
        } else {
            val overlapLeft = abs(ball.x - br.x)
            val overlapRight = abs((br.x + br.w) - ball.x)
            val overlapTop = abs(ball.y - br.y)
            val overlapBottom = abs((br.y + br.h) - ball.y)
            val minH = min(overlapLeft, overlapRight)
            val minV = min(overlapTop, overlapBottom)
            if (minH < minV) {
                ball.vx = -ball.vx
            } else {
                ball.vy = -ball.vy
            }
        }
    }

    private fun damageBrick(
        br: Brick,
        iterator: MutableIterator<Brick>,
        eventsOut: MutableList<BrickHitEvent>,
        forceDestroy: Boolean
    ) {
        if (br.indestructible) {
            br.hitFlash = 1f
            eventsOut.add(BrickHitEvent(br.x + br.w * 0.5f, br.y + br.h * 0.5f, br.colorTier, br.hp, false, 0, true))
            return
        }
        br.hp = if (forceDestroy) 0 else (br.hp - 1).coerceAtLeast(0)
        br.hitFlash = 1f
        val destroyed = br.hp <= 0
        var pts = 0
        if (destroyed) {
            combo = (combo + 1).coerceAtMost(8)
            pts = (10 * br.maxHp) + (combo * 5)
            score += pts
            if (score > bestScore) bestScore = score
            maybeSpawnPowerUp(br.x + br.w * 0.5f, br.y + br.h * 0.5f)
            iterator.remove()
        }
        eventsOut.add(BrickHitEvent(br.x + br.w * 0.5f, br.y + br.h * 0.5f, br.colorTier, br.hp, destroyed, pts, false))
    }

    private fun maybeSpawnPowerUp(x: Float, y: Float) {
        if (powerUpsList.size >= 3) return
        if (rng(100) >= 20) return
        val all = PowerUpKind.values()
        val pick = all[rng(all.size).coerceIn(0, all.size - 1)]
        powerUpsList.add(PowerUpCapsule(nextId++, pick, x, y))
    }

    private fun applyPowerUp(kind: PowerUpKind) {
        when (kind) {
            PowerUpKind.WIDE -> {
                wideTimerSec = 12f
                paddleWidth = basePaddleWidth * 1.48f
                setPaddleX(paddleX)
            }
            PowerUpKind.MULTI -> {
                val base = ballsList.firstOrNull() ?: return
                val extra = min(2, 5 - ballsList.size)
                for (i in 0 until extra) {
                    val sign = if (i % 2 == 0) 1f else -1f
                    val spd = targetBallSpeed()
                    val b = Ball(
                        id = nextId++,
                        x = base.x,
                        y = base.y,
                        vx = (base.vx + sign * 24f).coerceIn(-spd * 0.85f, spd * 0.85f),
                        vy = if (abs(base.vy) < spd * 0.35f) -spd * 0.7f else base.vy,
                        radius = base.radius,
                        fireball = fireballTimerSec > 0f
                    )
                    normalizeBallSpeed(b)
                    ballsList.add(b)
                }
            }
            PowerUpKind.LASER -> {
                laserTimerSec = 9f
                laserCooldownSec = 0.05f
            }
            PowerUpKind.SLOW -> slowTimerSec = 8f
            PowerUpKind.SHIELD -> shieldActive = true
            PowerUpKind.LIFE -> lives = (lives + 1).coerceAtMost(5)
            PowerUpKind.FIREBALL -> {
                fireballTimerSec = 6f
                for (b in ballsList) b.fireball = true
            }
        }
    }

    private fun targetBallSpeed(): Float {
        return (84f + (level - 1) * 4.5f).coerceAtMost(122f)
    }

    private fun normalizeBallSpeed(ball: Ball) {
        val len = sqrt(ball.vx * ball.vx + ball.vy * ball.vy).coerceAtLeast(0.01f)
        val spd = targetBallSpeed()
        ball.vx = (ball.vx / len) * spd
        ball.vy = (ball.vy / len) * spd
    }

    private fun clearTimedEffects() {
        wideTimerSec = 0f
        laserTimerSec = 0f
        slowTimerSec = 0f
        fireballTimerSec = 0f
        shieldActive = false
        paddleWidth = basePaddleWidth
        powerUpsList.clear()
        lasersList.clear()
    }

    private fun resetBallOnPaddle() {
        ballsList.clear()
        awaitingLaunch = true
        ballsList.add(
            Ball(
                id = nextId++,
                x = paddleX,
                y = paddleY - paddleHeight * 0.5f - 2.4f,
                vx = 0f,
                vy = 0f,
                radius = 2.0f,
                fireball = false
            )
        )
    }

    private fun loadLevel(lvl: Int) {
        bricksList.clear()
        val patternIdx = (lvl - 1) % 8
        val extraHp = (lvl - 1) / 8
        val cols = 9
        val rows = 6
        val marginX = 4.0f
        val gapX = 1.4f
        val gapY = 1.6f
        val brickW = (fieldWidth - marginX * 2f - gapX * (cols - 1)) / cols
        val brickH = 4.8f
        val startY = 14f

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val cellCode = patternCellCode(patternIdx, r, c, cols, rows)
                if (cellCode == 0) continue
                val indestructible = cellCode == 9
                val hp = if (indestructible) 99 else (cellCode + extraHp).coerceIn(1, 4)
                val bx = marginX + c * (brickW + gapX)
                val by = startY + r * (brickH + gapY)
                bricksList.add(
                    Brick(
                        row = r,
                        col = c,
                        x = bx,
                        y = by,
                        w = brickW,
                        h = brickH,
                        hp = hp,
                        maxHp = hp,
                        indestructible = indestructible,
                        colorTier = if (indestructible) 0 else ((r + hp) % 5) + 1
                    )
                )
            }
        }
        // Guarantee at least one breakable brick
        if (bricksList.none { !it.indestructible }) {
            bricksList.add(Brick(0, 4, 42f, startY, 16f, brickH, 1, 1, false, 1))
        }
    }

    private fun patternCellCode(pattern: Int, r: Int, c: Int, cols: Int, rows: Int): Int {
        return when (pattern) {
            0 -> if (r <= 1) 2 else 1 // Classic Horizon
            1 -> { // Diamond Core
                val dr = abs(r - 2)
                val dc = abs(c - 4)
                when {
                    dr + dc <= 1 -> 3
                    dr + dc <= 3 -> 1
                    else -> 0
                }
            }
            2 -> { // Twin Chrome Towers
                if (r == 4 && (c == 2 || c == 6)) 9
                else if (c in 1..3 || c in 5..7) (if (r == 0) 2 else 1)
                else 0
            }
            3 -> if ((r + c) % 2 == 0) (if (r < 2) 2 else 1) else 0 // Checker Fortress
            4 -> { // Neon Invader
                val symC = min(c, cols - 1 - c)
                if ((r == 0 && symC == 2) || (r == 1 && symC >= 1) || (r == 2 && symC != 1) || (r == 3 && symC >= 2) || (r == 4 && symC == 0)) 2 else 0
            }
            5 -> { // Chevron Funnel with bumper
                if (r == 5 && c == 4) 9
                else if (abs(c - 4) == r || abs(c - 4) == r - 2) 2 else 1
            }
            6 -> { // Reactor Vault
                if ((r == 5) && (c == 1 || c == 4 || c == 7)) 9
                else if (r in 1..3 && c in 2..6) 3
                else if (r == 0) 2
                else 1
            }
            else -> { // Citadel
                if (r == 4 && (c == 0 || c == cols - 1 || c == 4)) 9
                else if (r == 0 || r == 2) 3
                else 2
            }
        }
    }

    companion object {
        const val MAX_DT_SECONDS = 0.050f
        const val FIXED_STEP_SECONDS = 1f / 120f
    }
}

/**
 * Choreographer-driven 60/120Hz Neon Brick Breaker Canvas view.
 */
@SuppressLint("ViewConstructor")
class BrickBreakerView(
    context: Context,
    private var darkMode: Boolean,
    private val readOnlyDecoy: Boolean,
    private val onStateChanged: (score: Int, best: Int, level: Int, lives: Int, gameOver: Boolean) -> Unit
) : View(context), Choreographer.FrameCallback {

    private var engine = BrickBreakerEngine()
    private var dailySeedActive = false
    private val juice = GameJuice()
    private val prefs = context.applicationContext.getSharedPreferences(
        CrosshairOverlayController.PREFS_NAME,
        Context.MODE_PRIVATE
    )

    private data class TrailPt(val x: Float, val y: Float)
    private val ballTrails = HashMap<Int, ArrayDeque<TrailPt>>()

    private var running = false
    private var paused = false
    private var frameScheduled = false
    private var lastFrameNanos = 0L
    private var countdownSec = 0f
    private var lastCountdownTick = 0

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val brickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    init {
        if (!readOnlyDecoy) {
            engine.setBestScore(prefs.getInt(KEY_BRICK_HIGH_SCORE, 0))
            engine.setMaxUnlockedLevel(prefs.getInt(KEY_BRICK_MAX_LEVEL, 1))
        }
        emitState()
    }

    fun setDarkMode(dark: Boolean) {
        darkMode = dark
        invalidate()
    }

    fun maxUnlockedLevel(): Int = engine.maxUnlockedLevel
    fun currentLevel(): Int = engine.level
    fun isPaused(): Boolean = paused

    fun togglePause(): Boolean {
        paused = !paused
        if (!paused) resume() else invalidate()
        return paused
    }

    fun selectLevel(lvl: Int) {
        engine.selectLevel(lvl)
        ballTrails.clear()
        juice.clear()
        paused = false
        emitState()
        invalidate()
    }

    fun isDailyMode(): Boolean = dailySeedActive

    fun startDailyChallenge(yyyymmdd: Int) {
        dailySeedActive = true
        val seed = AchievementEngine.computeDailySeed(yyyymmdd)
        val best = engine.bestScore
        val maxLvl = engine.maxUnlockedLevel
        engine = BrickBreakerEngine(rng = AchievementEngine.dailySeedRng(seed))
        engine.setBestScore(if (readOnlyDecoy) 0 else best)
        engine.setMaxUnlockedLevel(if (readOnlyDecoy) 1 else maxLvl)
        ballTrails.clear()
        juice.clear()
        paused = false
        countdownSec = 0f
        emitState()
        resume()
        invalidate()
    }

    fun restartGame() {
        if (dailySeedActive) {
            dailySeedActive = false
            val best = engine.bestScore
            val maxLvl = engine.maxUnlockedLevel
            engine = BrickBreakerEngine()
            engine.setBestScore(if (readOnlyDecoy) 0 else best)
            engine.setMaxUnlockedLevel(if (readOnlyDecoy) 1 else maxLvl)
        } else {
            engine.reset(keepBest = !readOnlyDecoy, startLevel = 1)
        }
        ballTrails.clear()
        juice.clear()
        paused = false
        countdownSec = 0f
        emitState()
        resume()
        invalidate()
    }

    fun resume() {
        if (paused || engine.gameOver) return
        running = true
        scheduleNextFrame()
    }

    fun pause() {
        running = false
        cancelNextFrame()
        lastFrameNanos = 0L
    }

    fun release() {
        pause()
        juice.clear()
        ballTrails.clear()
    }

    private fun scheduleNextFrame() {
        if (frameScheduled || !isAttachedToWindow) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun cancelNextFrame() {
        if (!frameScheduled) return
        Choreographer.getInstance().removeFrameCallback(this)
        frameScheduled = false
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (!running || paused || !isAttachedToWindow) return
        if (lastFrameNanos == 0L) lastFrameNanos = frameTimeNanos
        val rawDt = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.050f)
        lastFrameNanos = frameTimeNanos

        if (countdownSec > 0f) {
            countdownSec = (countdownSec - rawDt).coerceAtLeast(0f)
            val ceiled = kotlin.math.ceil(countdownSec.toDouble()).toInt()
            if (ceiled in 1..3 && ceiled != lastCountdownTick) {
                lastCountdownTick = ceiled
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.CountdownTick)
            }
            if (countdownSec <= 0f) {
                lastCountdownTick = 0
                GameSynthAudio.play(context, GameSynthAudio.SoundEvent.CountdownGo)
                engine.launchBall()
            }
        } else {
            val simDt = juice.step(rawDt)
            if (simDt > 0f) {
                val (ox, oy, scale) = computeTransform()
                val ev = engine.step(simDt)
                val density = resources.displayMetrics.density

                for (bh in ev.brickHits) {
                    val px = ox + bh.x * scale
                    val py = oy + bh.y * scale
                    val col = brickColor(bh.colorTier, bh.indestructible)
                    if (bh.destroyed) {
                        juice.spawnBurst(px, py, col, count = 12, speedMin = 70f, speedMax = 210f, sizePx = 3.8f * density)
                        juice.spawnPopup(px, py, "+${bh.pointsAwarded}", col, scale = 0.92f, lifeSec = 0.72f)
                    } else if (!bh.indestructible) {
                        juice.spawnBurst(px, py, col, count = 5, speedMin = 40f, speedMax = 120f, sizePx = 2.6f * density)
                    }
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.BrickHit(bh.hpLeft))
                }
                if (ev.paddleBounce) {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.PaddleHit)
                    GameSynthAudio.vibrateIfEnabled(context, 10L)
                }
                if (ev.shieldBounce) {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.ShieldBounce)
                    juice.spawnRing(ox + engine.paddleX * scale, oy + (engine.fieldHeight - 2.6f) * scale, GameJuice.EMERALD)
                }
                if (ev.laserFired) {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.LaserShot)
                }
                for (pk in ev.collectedPowerUps) {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.PowerUpGet)
                    GameSynthAudio.vibrateIfEnabled(context, 18L)
                    juice.spawnPopup(ox + engine.paddleX * scale, oy + (engine.paddleY - 6f) * scale, pk.name, Color.parseColor(pk.hex), scale = 1.05f)
                }
                if (ev.lifeLost) {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.LifeLost)
                    GameSynthAudio.vibrateIfEnabled(context, 38L)
                    juice.triggerShake(7f * density, 0.22f)
                    juice.triggerHitStop(0.055f)
                    ballTrails.clear()
                }
                if (ev.levelCleared) {
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.LevelClear)
                    GameSynthAudio.vibrateIfEnabled(context, 30L)
                    juice.spawnConfetti(ox + engine.fieldWidth * 0.5f * scale, oy + 40f * scale, count = 28)
                    saveProgressIfAllowed()
                    if (!readOnlyDecoy) {
                        AchievementStore.recordMetric(context, "brick", engine.score, engine.level, isDailySeed = dailySeedActive)
                    }
                }
                if (ev.gameOver && !readOnlyDecoy && engine.score > 0) {
                    AchievementStore.recordMetric(context, "brick", engine.score, engine.level, isDailySeed = dailySeedActive)
                    LeaderboardStore.submitScore(
                        context = context,
                        boardId = LeaderboardStore.BOARD_BRICK,
                        score = engine.score,
                        detail = if (dailySeedActive) "Daily Lv${engine.level}" else "Lv${engine.level}",
                        isDaily = dailySeedActive
                    )
                }
                if (ev.brickHits.isNotEmpty() || ev.collectedPowerUps.isNotEmpty() || ev.lifeLost || ev.levelCleared || ev.gameOver) {
                    saveProgressIfAllowed()
                    emitState()
                }

                // Update ring-buffer ball trails
                val activeIds = HashSet<Int>()
                for (b in engine.balls()) {
                    activeIds.add(b.id)
                    val q = ballTrails.getOrPut(b.id) { ArrayDeque(8) }
                    if (q.size >= 8) q.removeFirst()
                    q.addLast(TrailPt(b.x, b.y))
                }
                ballTrails.keys.retainAll(activeIds)
            }
        }

        invalidate()
        if (running && !paused && (!engine.gameOver || juice.hasActiveEffects())) {
            scheduleNextFrame()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running && !paused) scheduleNextFrame()
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) pause() else if (!paused && !engine.gameOver) resume()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && width > 0 && height > 0) {
            val density = resources.displayMetrics.density
            val stripW = (32f * density).roundToInt().coerceAtMost(width / 4)
            val rectH = min(height, (200f * density).roundToInt())
            val topPx = (height - rectH) / 2
            systemGestureExclusionRects = listOf(
                Rect(0, topPx, stripW, topPx + rectH),
                Rect((width - stripW).coerceAtLeast(0), topPx, width, topPx + rectH)
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val (ox, _, scale) = computeTransform()
        val normX = (event.x - ox) / scale
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (engine.gameOver) {
                    restartGame()
                    return true
                }
                if (paused) {
                    paused = false
                    resume()
                }
                engine.setPaddleX(normX)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                engine.setPaddleX(normX)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                engine.setPaddleX(normX)
                if (engine.awaitingLaunch && countdownSec <= 0f) {
                    engine.launchBall()
                    GameSynthAudio.play(context, GameSynthAudio.SoundEvent.PaddleHit)
                    running = true
                    scheduleNextFrame()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun saveProgressIfAllowed() {
        if (readOnlyDecoy) return
        val ed = prefs.edit()
        var dirty = false
        if (engine.bestScore > prefs.getInt(KEY_BRICK_HIGH_SCORE, 0)) {
            ed.putInt(KEY_BRICK_HIGH_SCORE, engine.bestScore)
            dirty = true
        }
        if (engine.maxUnlockedLevel > prefs.getInt(KEY_BRICK_MAX_LEVEL, 1)) {
            ed.putInt(KEY_BRICK_MAX_LEVEL, engine.maxUnlockedLevel)
            dirty = true
        }
        if (dirty) ed.apply()
    }

    private fun emitState() {
        onStateChanged(engine.score, engine.bestScore, engine.level, engine.lives, engine.gameOver)
    }

    private data class FieldTransform(val ox: Float, val oy: Float, val scale: Float)

    private fun computeTransform(): FieldTransform {
        val density = resources.displayMetrics.density
        val pad = 6f * density
        val availW = (width - pad * 2f).coerceAtLeast(10f)
        val availH = (height - pad * 2f).coerceAtLeast(10f)
        val scale = min(availW / engine.fieldWidth, availH / engine.fieldHeight)
        val fw = engine.fieldWidth * scale
        val fh = engine.fieldHeight * scale
        return FieldTransform((width - fw) * 0.5f, (height - fh) * 0.5f, scale)
    }

    private fun brickColor(tier: Int, indestructible: Boolean): Int {
        if (indestructible) return Color.parseColor("#64748B")
        return when (tier) {
            1 -> Color.parseColor("#06B6D4")
            2 -> Color.parseColor("#10B981")
            3 -> Color.parseColor("#F59E0B")
            4 -> Color.parseColor("#EC4899")
            else -> Color.parseColor("#A855F7")
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val (ox, oy, scale) = computeTransform()
        val fw = engine.fieldWidth * scale
        val fh = engine.fieldHeight * scale

        canvas.save()
        canvas.translate(juice.shakeOffsetX, juice.shakeOffsetY)

        bgPaint.color = Color.parseColor(if (darkMode) "#05070B" else "#FFFFFF")
        rect.set(ox, oy, ox + fw, oy + fh)
        canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)

        strokePaint.strokeWidth = 1.6f * density
        strokePaint.color = Color.parseColor(if (darkMode) "#262D40" else "#CBD5E1")
        canvas.drawRoundRect(rect, 14f * density, 14f * density, strokePaint)

        // Bricks
        for (br in engine.bricks()) {
            val left = ox + br.x * scale
            val top = oy + br.y * scale
            val right = left + br.w * scale
            val bottom = top + br.h * scale
            rect.set(left, top, right, bottom)
            val baseCol = brickColor(br.colorTier, br.indestructible)
            brickPaint.color = if (br.hitFlash > 0.1f) {
                Color.WHITE
            } else {
                baseCol
            }
            canvas.drawRoundRect(rect, 4f * density, 4f * density, brickPaint)
            if (br.maxHp > 1 && !br.indestructible && br.hp > 0) {
                val frac = br.hp.toFloat() / br.maxHp.toFloat()
                if (frac < 1f) {
                    strokePaint.strokeWidth = 1.4f * density
                    strokePaint.color = Color.argb(180, 15, 23, 42)
                    canvas.drawLine(left + 2f * density, top + 2f * density, right - 2f * density, bottom - 2f * density, strokePaint)
                }
            }
        }

        // Lasers
        brickPaint.color = Color.parseColor("#EF4444")
        for (l in engine.lasers()) {
            val lx = ox + l.x * scale
            val ly = oy + l.y * scale
            canvas.drawRoundRect(lx - 1.5f * density, ly - 6f * density, lx + 1.5f * density, ly + 2f * density, 2f, 2f, brickPaint)
        }

        // Power-up capsules
        textPaint.textSize = (8.5f * density).coerceAtLeast(8f)
        for (p in engine.powerUps()) {
            val px = ox + p.x * scale
            val py = oy + p.y * scale
            val cw = 11f * density
            val ch = 6.5f * density
            rect.set(px - cw, py - ch, px + cw, py + ch)
            brickPaint.color = Color.parseColor(p.kind.hex)
            canvas.drawRoundRect(rect, ch, ch, brickPaint)
            textPaint.color = Color.BLACK
            val baseline = rect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(p.kind.label, rect.centerX(), baseline, textPaint)
        }

        // Bottom shield
        if (engine.shieldActive) {
            val sy = oy + (engine.fieldHeight - 2.6f) * scale
            strokePaint.strokeWidth = 3f * density
            strokePaint.color = Color.parseColor("#10B981")
            canvas.drawLine(ox + 6f * density, sy, ox + fw - 6f * density, sy, strokePaint)
        }

        // Paddle
        val pLeft = ox + (engine.paddleX - engine.paddleWidth * 0.5f) * scale
        val pRight = ox + (engine.paddleX + engine.paddleWidth * 0.5f) * scale
        val pTop = oy + (engine.paddleY - engine.paddleHeight * 0.5f) * scale
        val pBot = oy + (engine.paddleY + engine.paddleHeight * 0.5f) * scale
        rect.set(pLeft, pTop, pRight, pBot)
        brickPaint.color = when {
            engine.laserTimerSec > 0f -> Color.parseColor("#EF4444")
            engine.wideTimerSec > 0f -> Color.parseColor("#06B6D4")
            else -> Color.parseColor(if (darkMode) "#38BDF8" else "#0284C7")
        }
        canvas.drawRoundRect(rect, 6f * density, 6f * density, brickPaint)

        // Ball trails & balls
        for (b in engine.balls()) {
            val q = ballTrails[b.id]
            val ballCol = if (b.fireball) Color.parseColor("#F59E0B") else Color.parseColor("#06B6D4")
            if (q != null && q.size > 1) {
                var idx = 0
                val n = q.size
                for (pt in q) {
                    val f = (idx + 1).toFloat() / n.toFloat()
                    ballPaint.color = Color.argb((70 * f).roundToInt(), Color.red(ballCol), Color.green(ballCol), Color.blue(ballCol))
                    canvas.drawCircle(ox + pt.x * scale, oy + pt.y * scale, b.radius * scale * (0.45f + 0.5f * f), ballPaint)
                    idx++
                }
            }
            val bx = ox + b.x * scale
            val by = oy + b.y * scale
            val br = b.radius * scale
            ballPaint.color = Color.argb(80, Color.red(ballCol), Color.green(ballCol), Color.blue(ballCol))
            canvas.drawCircle(bx, by, br * 1.6f, ballPaint)
            ballPaint.color = if (b.fireball) Color.parseColor("#F59E0B") else Color.WHITE
            canvas.drawCircle(bx, by, br, ballPaint)
        }

        // Particles & popups
        juice.draw(canvas, density)

        // Active powerup timers bar inside top-right corner
        var pillX = ox + fw - 8f * density
        val pillY = oy + 8f * density
        textPaint.textSize = 9f * density
        val activeTimers = listOf(
            "WIDE" to engine.wideTimerSec,
            "LASER" to engine.laserTimerSec,
            "SLOW" to engine.slowTimerSec,
            "FIRE" to engine.fireballTimerSec
        ).filter { it.second > 0f }
        for ((lbl, sec) in activeTimers) {
            val txt = "$lbl ${sec.roundToInt()}s"
            val w = textPaint.measureText(txt) + 10f * density
            rect.set(pillX - w, pillY, pillX, pillY + 14f * density)
            bgPaint.color = Color.argb(175, 14, 14, 18)
            canvas.drawRoundRect(rect, 5f * density, 5f * density, bgPaint)
            textPaint.color = Color.parseColor("#06B6D4")
            canvas.drawText(txt, rect.centerX(), rect.centerY() + 3f * density, textPaint)
            pillX -= (w + 4f * density)
        }

        if (engine.awaitingLaunch && !engine.gameOver && !paused) {
            textPaint.color = Color.parseColor(if (darkMode) "#94A3B8" else "#475569")
            textPaint.textSize = 12f * density
            canvas.drawText("Drag paddle · Release to launch", ox + fw * 0.5f, oy + fh * 0.68f, textPaint)
        }

        if (paused && !engine.gameOver) {
            bgPaint.color = Color.argb(170, 0, 0, 0)
            rect.set(ox, oy, ox + fw, oy + fh)
            canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)
            textPaint.color = Color.parseColor("#F8FAFC")
            textPaint.textSize = 20f * density
            canvas.drawText("PAUSED", rect.centerX(), rect.centerY() - 6f * density, textPaint)
            textPaint.color = Color.parseColor("#06B6D4")
            textPaint.textSize = 12f * density
            canvas.drawText("Tap to resume", rect.centerX(), rect.centerY() + 18f * density, textPaint)
        }

        if (engine.gameOver) {
            bgPaint.color = Color.argb(190, 0, 0, 0)
            rect.set(ox, oy, ox + fw, oy + fh)
            canvas.drawRoundRect(rect, 14f * density, 14f * density, bgPaint)
            textPaint.color = Color.parseColor("#F8FAFC")
            textPaint.textSize = 22f * density
            canvas.drawText("Game Over", rect.centerX(), rect.centerY() - 8f * density, textPaint)
            textPaint.color = Color.parseColor("#06B6D4")
            textPaint.textSize = 12f * density
            canvas.drawText("Tap to play again", rect.centerX(), rect.centerY() + 18f * density, textPaint)
        }

        canvas.restore()
    }

    companion object {
        const val KEY_BRICK_HIGH_SCORE = "brick_high_score"
        const val KEY_BRICK_MAX_LEVEL = "brick_max_level"
    }
}
