package com.example.floatingvolume

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Dedicated modular Canvas renderer for the Living Floating Slime Orb (and legacy skins).
 *
 * Implements the 7-state SlimeMood physics & emotion engine:
 * - IDLE_PEEK: occasional blink every 5-8s, pauses animator completely when edge-tucked or screen off.
 * - DRAG_CURIOUS: velocity-tracked pupils + velocity-scaled squash-and-stretch edge spring bounce.
 * - THINKING: gentle breathing wobble, focused squinted eyes, soft #A78BFA trace-violet core pulse.
 * - EATING_MEMORY: round 'o' gulp inward squish -> auto-transitions into HAPPY.
 * - HAPPY: '^ ^' curved eyes + double-hop bounce.
 * - SLEEPY: half-lidded eyes + flattened jelly melt (Extra Dim / Sleep Timer / battery < 15%).
 * - DIZZY_ERROR: tilted/spiral eyes + amber wobble ring (model evicted / OOM -> tap to Reload).
 *
 * Zero-idle battery & thermal safeguards:
 * - Halts all ValueAnimator callbacks on edge tuck, ACTION_SCREEN_OFF, or !PowerManager.isInteractive.
 * - Hooks PowerManager.addThermalStatusListener (API 29+) to step down to Cool mode when warm.
 */
class SlimeOrbCanvasView(context: Context) : View(context) {

    enum class SlimeMood {
        IDLE_PEEK,
        DRAG_CURIOUS,
        THINKING,
        EATING_MEMORY,
        HAPPY,
        SLEEPY,
        DIZZY_ERROR
    }

    var skin: String = LocalAiAgentController.SKIN_SLIME
        set(value) {
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    var colorMode: String = LocalAiAgentController.COLOR_MODE_SINGLE
        set(value) {
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    var accentColor: Int = Color.parseColor("#38BDF8")
        set(value) {
            field = value
            invalidate()
        }

    var animateWhileAwake: Boolean = true
        set(value) {
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    var reactivity: String = LocalAiAgentController.REACTIVITY_BALANCED
        set(value) {
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    var evolutionForm: SlimeEvolutionManager.SlimeForm = SlimeEvolutionManager.SlimeForm.PLAYFUL_L1
        set(value) {
            field = value
            invalidate()
        }

    var currentMood: SlimeMood = SlimeMood.IDLE_PEEK
        private set

    var isSleepingTucked: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    @Volatile
    private var isScreenInteractive: Boolean = true

    @Volatile
    private var thermalCoolMode: Boolean = false

    private var dragVelX: Float = 0f
    private var dragVelY: Float = 0f
    private var dragTiltX: Float = 0f
    private var springVelocityMag: Float = 0f
    private var edgeBounceUntilMs: Long = 0L
    private var eatingUntilMs: Long = 0L
    private var happyUntilMs: Long = 0L
    private var pokeSquishUntilMs: Long = 0L
    private var animTickMs: Long = 0L
    private var nextBlinkAtMs: Long = 0L
    private var awakeAnimator: ValueAnimator? = null
    private var thermalListener: Any? = null
    private val moodHandler = Handler(Looper.getMainLooper())
    private var transientMoodResetRunnable: Runnable? = null
    private var pokeResetRunnable: Runnable? = null
    private var edgeBounceResetRunnable: Runnable? = null
    private var restingMoodBeforeTransient: SlimeMood = SlimeMood.IDLE_PEEK

    private val density = context.resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F172A")
    }
    private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#66FB7185")
    }
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val slimePath = Path()
    private val rectTmp = RectF()

    private fun dpF(v: Float): Float = v * density

    private fun isAnimatorScaleZero(): Boolean {
        val scaleZero = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) <= 0f
        }.getOrDefault(false)
        if (scaleZero) return true
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()
    }

    private fun cancelTransientFallbacks() {
        transientMoodResetRunnable?.let { moodHandler.removeCallbacks(it) }
        transientMoodResetRunnable = null
        pokeResetRunnable?.let { moodHandler.removeCallbacks(it) }
        pokeResetRunnable = null
        edgeBounceResetRunnable?.let { moodHandler.removeCallbacks(it) }
        edgeBounceResetRunnable = null
    }

    private fun scheduleTransientMoodFallback(delayMs: Long, nextAction: () -> Unit) {
        transientMoodResetRunnable?.let { moodHandler.removeCallbacks(it) }
        val r = Runnable {
            transientMoodResetRunnable = null
            nextAction()
        }
        transientMoodResetRunnable = r
        moodHandler.postDelayed(r, delayMs)
    }

    fun setScreenInteractive(interactive: Boolean) {
        if (isScreenInteractive == interactive) return
        isScreenInteractive = interactive
        if (!interactive) {
            cancelTransientFallbacks()
        }
        refreshAnimationLoop()
        if (interactive) invalidate()
    }

    fun setMood(mood: SlimeMood) {
        if (currentMood == mood && mood != SlimeMood.HAPPY && mood != SlimeMood.EATING_MEMORY) return
        if (mood != SlimeMood.EATING_MEMORY && mood != SlimeMood.HAPPY) {
            transientMoodResetRunnable?.let { moodHandler.removeCallbacks(it) }
            transientMoodResetRunnable = null
            if (mood == SlimeMood.SLEEPY || mood == SlimeMood.IDLE_PEEK) {
                restingMoodBeforeTransient = mood
            }
        } else if (currentMood == SlimeMood.SLEEPY || currentMood == SlimeMood.IDLE_PEEK) {
            restingMoodBeforeTransient = currentMood
        }
        currentMood = mood
        val now = SystemClock.uptimeMillis()
        when (mood) {
            SlimeMood.EATING_MEMORY -> {
                eatingUntilMs = now + 650L
                happyUntilMs = now + 1600L
                scheduleTransientMoodFallback(650L) {
                    if (currentMood == SlimeMood.EATING_MEMORY) {
                        currentMood = SlimeMood.HAPPY
                        invalidate()
                        scheduleTransientMoodFallback(950L) {
                            if (currentMood == SlimeMood.HAPPY) {
                                currentMood = restingMoodBeforeTransient
                                refreshAnimationLoop()
                                invalidate()
                            }
                        }
                    }
                }
            }
            SlimeMood.HAPPY -> {
                happyUntilMs = now + 950L
                scheduleTransientMoodFallback(950L) {
                    if (currentMood == SlimeMood.HAPPY) {
                        currentMood = restingMoodBeforeTransient
                        refreshAnimationLoop()
                        invalidate()
                    }
                }
            }
            else -> Unit
        }
        refreshAnimationLoop()
        invalidate()
    }

    fun triggerEatingMemory() = setMood(SlimeMood.EATING_MEMORY)

    fun triggerHappyBounce() = setMood(SlimeMood.HAPPY)

    fun triggerPokeSquish() {
        val now = SystemClock.uptimeMillis()
        pokeSquishUntilMs = now + 520L
        happyUntilMs = max(happyUntilMs, now + 900L)
        if (currentMood == SlimeMood.SLEEPY || currentMood == SlimeMood.IDLE_PEEK) {
            restingMoodBeforeTransient = currentMood
        }
        if (currentMood != SlimeMood.THINKING && currentMood != SlimeMood.DIZZY_ERROR) {
            currentMood = SlimeMood.HAPPY
            scheduleTransientMoodFallback(920L) {
                if (currentMood == SlimeMood.HAPPY) {
                    currentMood = restingMoodBeforeTransient
                    refreshAnimationLoop()
                    invalidate()
                }
            }
        }
        pokeResetRunnable?.let { moodHandler.removeCallbacks(it) }
        val pr = Runnable {
            pokeResetRunnable = null
            pokeSquishUntilMs = 0L
            refreshAnimationLoop()
            invalidate()
        }
        pokeResetRunnable = pr
        moodHandler.postDelayed(pr, 540L)
        refreshAnimationLoop()
        invalidate()
    }

    fun setDragVelocity(vxPxPerFrame: Float, vyPxPerFrame: Float) {
        dragVelX = vxPxPerFrame.coerceIn(-40f, 40f)
        dragVelY = vyPxPerFrame.coerceIn(-40f, 40f)
        dragTiltX = (vxPxPerFrame * 0.65f).coerceIn(-18f, 18f)
        if (currentMood != SlimeMood.THINKING && currentMood != SlimeMood.DIZZY_ERROR) {
            currentMood = SlimeMood.DRAG_CURIOUS
        }
        refreshAnimationLoop()
        invalidate()
    }

    fun triggerEdgeSpringBounce(releaseSpeedPx: Float) {
        val now = SystemClock.uptimeMillis()
        springVelocityMag = (abs(releaseSpeedPx) / 22f).coerceIn(0.45f, 1.85f)
        edgeBounceUntilMs = now + 620L
        dragVelX = 0f
        dragVelY = 0f
        dragTiltX = 0f
        if (currentMood == SlimeMood.DRAG_CURIOUS) {
            currentMood = SlimeMood.IDLE_PEEK
        }
        refreshAnimationLoop()
        invalidate()
    }

    fun clearDragState(fallbackSleepy: Boolean) {
        dragVelX = 0f
        dragVelY = 0f
        dragTiltX = 0f
        if (currentMood == SlimeMood.DRAG_CURIOUS) {
            currentMood = if (fallbackSleepy) SlimeMood.SLEEPY else SlimeMood.IDLE_PEEK
        }
        refreshAnimationLoop()
        invalidate()
    }

    fun isThinkingMood(): Boolean = currentMood == SlimeMood.THINKING

    fun isDizzyMood(): Boolean = currentMood == SlimeMood.DIZZY_ERROR

    private fun speedMultiplier(): Float {
        if (thermalCoolMode) return 0.55f
        return when (reactivity) {
            LocalAiAgentController.REACTIVITY_CALM -> 0.65f
            LocalAiAgentController.REACTIVITY_LIVELY -> 1.45f
            else -> 1.0f
        }
    }

    private fun amplitudeMultiplier(): Float {
        if (thermalCoolMode) return 0.55f
        return when (reactivity) {
            LocalAiAgentController.REACTIVITY_CALM -> 0.60f
            LocalAiAgentController.REACTIVITY_LIVELY -> 1.35f
            else -> 1.0f
        }
    }

    private fun shouldRunAnimator(): Boolean {
        if (!isAttachedToWindow || !isScreenInteractive || isSleepingTucked) return false
        if (isAnimatorScaleZero()) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return false
        val now = SystemClock.uptimeMillis()
        val hasTransient = now < edgeBounceUntilMs || now < eatingUntilMs || now < happyUntilMs || now < pokeSquishUntilMs
        if (hasTransient) return true
        if (currentMood == SlimeMood.THINKING || currentMood == SlimeMood.DRAG_CURIOUS || currentMood == SlimeMood.DIZZY_ERROR) {
            return true
        }
        if (!animateWhileAwake) return false
        return skin != LocalAiAgentController.SKIN_CLASSIC || colorMode == LocalAiAgentController.COLOR_MODE_RGB
    }

    fun refreshAnimationLoop() {
        val wantAnim = shouldRunAnimator()
        if (wantAnim && awakeAnimator == null) {
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val now = SystemClock.uptimeMillis()
                    // In thermal cool mode, throttle canvas invalidation to ~20 fps
                    if (thermalCoolMode && now - animTickMs < 48L) return@addUpdateListener
                    animTickMs = now
                    // Handle automatic mood transitions (EATING_MEMORY -> HAPPY -> resting mood)
                    if (currentMood == SlimeMood.EATING_MEMORY && now >= eatingUntilMs) {
                        currentMood = SlimeMood.HAPPY
                    } else if (currentMood == SlimeMood.HAPPY && now >= happyUntilMs) {
                        currentMood = restingMoodBeforeTransient
                    }
                    if (!shouldRunAnimator()) {
                        awakeAnimator?.cancel()
                        awakeAnimator = null
                        invalidate()
                        return@addUpdateListener
                    }
                    invalidate()
                }
            }
            awakeAnimator = animator
            animator.start()
        } else if (!wantAnim && awakeAnimator != null) {
            awakeAnimator?.cancel()
            awakeAnimator = null
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        nextBlinkAtMs = SystemClock.uptimeMillis() + 5400L
        registerThermalListener()
        refreshAnimationLoop()
    }

    override fun onDetachedFromWindow() {
        cancelTransientFallbacks()
        unregisterThermalListener()
        awakeAnimator?.cancel()
        awakeAnimator = null
        super.onDetachedFromWindow()
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || thermalListener != null) return
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            thermalCoolMode = pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                val warm = status >= PowerManager.THERMAL_STATUS_MODERATE
                if (thermalCoolMode != warm) {
                    thermalCoolMode = warm
                    post { refreshAnimationLoop() }
                }
            }
            pm.addThermalStatusListener(listener)
            thermalListener = listener
        }
    }

    private fun unregisterThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener ?: return
        thermalListener = null
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.removeThermalStatusListener(listener)
        }
    }

    private fun resolveColors(nowMs: Long): Pair<Int, Int> {
        val animating = shouldRunAnimator()
        if (colorMode == LocalAiAgentController.COLOR_MODE_RGB) {
            val hue = if (animating) ((nowMs * 0.06f * speedMultiplier()) % 360f) else 200f
            val c1 = Color.HSVToColor(floatArrayOf(hue, 0.80f, 0.98f))
            val c2 = Color.HSVToColor(floatArrayOf((hue + 50f) % 360f, 0.85f, 0.82f))
            return c1 to c2
        }
        val hsv = FloatArray(3)
        Color.colorToHSV(accentColor, hsv)
        val secondary = Color.HSVToColor(
            floatArrayOf((hsv[0] + 18f) % 360f, min(1f, hsv[1] * 1.15f), max(0.32f, hsv[2] * 0.65f))
        )
        return accentColor to secondary
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val nowMs = if (shouldRunAnimator()) SystemClock.uptimeMillis() else 0L
        val (c1, c2) = resolveColors(nowMs)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f - dpF(3f)
        if (radius <= 2f) return

        when (skin) {
            LocalAiAgentController.SKIN_SLIME -> drawLivingSlime(canvas, cx, cy, radius, c1, c2, nowMs)
            LocalAiAgentController.SKIN_CYBER_RING -> drawCyberRing(canvas, cx, cy, radius, c1, c2, nowMs)
            LocalAiAgentController.SKIN_PLASMA -> drawPlasmaBlob(canvas, cx, cy, radius, c1, c2, nowMs)
            else -> drawClassicOrb(canvas, cx, cy, radius, c1, c2, nowMs)
        }
    }

    private fun drawLivingSlime(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        c1: Int,
        c2: Int,
        nowMs: Long
    ) {
        val animating = shouldRunAnimator()
        val spd = speedMultiplier()
        val amp = amplitudeMultiplier()
        val periodMs = (1650f / spd).roundToInt().coerceAtLeast(650)
        val phase = if (animating) (nowMs % periodMs) / periodMs.toFloat() * (2f * PI.toFloat()) else 0f

        val edgeRem = if (animating) (edgeBounceUntilMs - nowMs).coerceAtLeast(0L) else 0L
        val edgeProg = if (edgeRem > 0L) 1f - (edgeRem / 620f) else 0f
        val edgeSpring = if (edgeRem > 0L) {
            (sin(edgeProg * PI * 3.5) * (1f - edgeProg) * springVelocityMag).toFloat()
        } else 0f

        val pokeRem = if (animating) (pokeSquishUntilMs - nowMs).coerceAtLeast(0L) else 0L
        val pokeProg = if (pokeRem > 0L) 1f - (pokeRem / 520f) else 0f
        val pokeWave = if (pokeRem > 0L) (sin(pokeProg * PI * 3.0) * (1f - pokeProg)).toFloat() else 0f

        val eatRem = if (animating && currentMood == SlimeMood.EATING_MEMORY) (eatingUntilMs - nowMs).coerceAtLeast(0L) else 0L
        val eatSquish = if (eatRem > 0L) sin((1f - eatRem / 650f) * PI).toFloat() * 0.14f else 0f

        val happyRem = if (animating && currentMood == SlimeMood.HAPPY) (happyUntilMs - nowMs).coerceAtLeast(0L) else 0L
        val happyProg = if (happyRem > 0L) 1f - (happyRem / 950f) else 0f
        val happyHop = if (happyRem > 0L) {
            -abs(sin(happyProg * PI * 2.0)).toFloat() * radius * 0.16f * amp
        } else 0f

        val isSleepy = currentMood == SlimeMood.SLEEPY || isSleepingTucked
        val sleepyMeltX = if (isSleepy) 0.11f else 0f
        val sleepyMeltY = if (isSleepy) -0.14f else 0f

        val idleBreath = when {
            !animating -> 0f
            currentMood == SlimeMood.THINKING -> sin(phase * 1.4f) * 0.06f * amp
            isSleepy -> sin(phase * 0.5f) * 0.025f * amp
            else -> sin(phase) * 0.04f * amp
        }

        val pressSquish = if (isPressed) 0.14f else 0f
        val sx = (1f + idleBreath + sleepyMeltX + pressSquish - edgeSpring * 0.14f * amp + pokeWave * 0.16f - eatSquish)
            .coerceIn(0.76f, 1.28f)
        val sy = (1f - idleBreath + sleepyMeltY - pressSquish + edgeSpring * 0.16f * amp - pokeWave * 0.14f + eatSquish * 0.8f)
            .coerceIn(0.72f, 1.26f)

        val hopOffsetY = happyHop + if (animating && currentMood == SlimeMood.IDLE_PEEK) {
            -abs(sin(phase)) * radius * 0.04f * amp
        } else 0f

        val baseY = cy + radius * 0.88f + hopOffsetY
        val dizzyTilt = if (currentMood == SlimeMood.DIZZY_ERROR && animating) sin(phase * 2.2f) * 0.11f else 0f
        val tiltSkew = ((dragTiltX / 16f) * 0.14f * amp) + dizzyTilt

        // Outer mood aura (#A78BFA violet core pulse while THINKING, #F59E0B amber on DIZZY_ERROR)
        val auraColor = when (currentMood) {
            SlimeMood.THINKING -> Color.parseColor("#A78BFA")
            SlimeMood.DIZZY_ERROR -> Color.parseColor("#F59E0B")
            else -> c1
        }
        val auraPulse = if (currentMood == SlimeMood.THINKING && animating) {
            1.02f + (0.09f * (0.5f + 0.5f * sin(phase * 2f)))
        } else 1.04f

        fillPaint.shader = RadialGradient(
            cx, cy + hopOffsetY, radius * auraPulse,
            intArrayOf((auraColor and 0x00FFFFFF) or 0x66000000, Color.TRANSPARENT),
            floatArrayOf(0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy + hopOffsetY, radius * auraPulse, fillPaint)
        fillPaint.shader = null

        canvas.save()
        canvas.translate(cx, baseY)
        canvas.scale(sx, sy)
        canvas.skew(tiltSkew, 0f)
        canvas.translate(-cx, -baseY)

        // Plump jelly slime silhouette
        val topY = cy - radius * 0.80f
        val bottomY = cy + radius * 0.82f
        val wHalf = radius * 0.94f
        slimePath.reset()
        slimePath.moveTo(cx, topY)
        slimePath.cubicTo(cx + wHalf * 0.62f, topY, cx + wHalf, cy - radius * 0.05f, cx + wHalf * 0.96f, cy + radius * 0.44f)
        slimePath.cubicTo(cx + wHalf * 0.92f, bottomY + radius * 0.06f, cx + wHalf * 0.44f, bottomY, cx, bottomY)
        slimePath.cubicTo(cx - wHalf * 0.44f, bottomY, cx - wHalf * 0.92f, bottomY + radius * 0.06f, cx - wHalf * 0.96f, cy + radius * 0.44f)
        slimePath.cubicTo(cx - wHalf, cy - radius * 0.05f, cx - wHalf * 0.62f, topY, cx, topY)
        slimePath.close()

        fillPaint.shader = RadialGradient(
            cx - radius * 0.24f, cy - radius * 0.30f, radius * 1.25f,
            intArrayOf(
                (c1 and 0x00FFFFFF) or 0xEC000000.toInt(),
                (c1 and 0x00FFFFFF) or 0xD8000000.toInt(),
                (c2 and 0x00FFFFFF) or 0xEF000000.toInt()
            ),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(slimePath, fillPaint)
        fillPaint.shader = null

        // THINKING soft #A78BFA violet inner core pulse
        if (currentMood == SlimeMood.THINKING) {
            val coreAlpha = if (animating) (85 + (60 * (0.5f + 0.5f * sin(phase * 2.2f))).roundToInt()) else 110
            fillPaint.shader = RadialGradient(
                cx, cy + radius * 0.05f, radius * 0.68f,
                intArrayOf(Color.argb(coreAlpha, 167, 139, 250), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy + radius * 0.05f, radius * 0.68f, fillPaint)
            fillPaint.shader = null
        }

        // Rim highlight (Lv.2 Utility gets crisp #00E5FF tactical rim accent)
        strokePaint.shader = null
        strokePaint.color = when {
            currentMood == SlimeMood.THINKING -> Color.parseColor("#D8A78BFA")
            currentMood == SlimeMood.DIZZY_ERROR -> Color.parseColor("#E6F59E0B")
            evolutionForm == SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> Color.parseColor("#D800E5FF")
            else -> Color.parseColor("#B8FFFFFF")
        }
        strokePaint.strokeWidth = dpF(if (evolutionForm == SlimeEvolutionManager.SlimeForm.UTILITY_L2) 1.7f else 1.4f)
        canvas.drawPath(slimePath, strokePaint)

        // Glossy crescent specular highlight
        strokePaint.color = Color.parseColor("#CCFFFFFF")
        strokePaint.strokeWidth = max(dpF(2.0f), radius * 0.10f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        rectTmp.set(cx - wHalf * 0.60f, topY + radius * 0.16f, cx + wHalf * 0.45f, cy + radius * 0.35f)
        canvas.drawArc(rectTmp, 206f, 58f, false, strokePaint)
        strokePaint.strokeCap = Paint.Cap.BUTT

        whitePaint.alpha = 215
        canvas.drawCircle(cx - wHalf * 0.48f, cy - radius * 0.04f, max(dpF(1.3f), radius * 0.062f), whitePaint)
        whitePaint.alpha = 255

        // Cheek blush (softened in Utility mode, warm in Playful/Anime)
        if (evolutionForm != SlimeEvolutionManager.SlimeForm.UTILITY_L2) {
            canvas.drawCircle(cx - radius * 0.40f, cy + radius * 0.24f, radius * 0.11f, blushPaint)
            canvas.drawCircle(cx + radius * 0.40f, cy + radius * 0.24f, radius * 0.11f, blushPaint)
        }

        // Occasional blink every 5-8s during IDLE_PEEK
        var isBlinking = false
        if (animating && currentMood == SlimeMood.IDLE_PEEK) {
            if (nowMs >= nextBlinkAtMs + 150L) {
                nextBlinkAtMs = nowMs + 5200L + (nowMs % 2800L)
            }
            isBlinking = nowMs in nextBlinkAtMs..(nextBlinkAtMs + 145L)
        }

        val eyeY = cy + radius * 0.05f
        val eyeSep = radius * 0.28f
        val eyeW = radius * 0.11f
        val eyeH = radius * 0.185f

        when {
            currentMood == SlimeMood.HAPPY -> {
                // ^ ^ curved happy eyes + happy smile
                strokePaint.color = Color.parseColor("#0F172A")
                strokePaint.strokeWidth = max(dpF(1.7f), radius * 0.085f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                rectTmp.set(cx - eyeSep - eyeW, eyeY - eyeW * 0.5f, cx - eyeSep + eyeW, eyeY + eyeW * 1.1f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                rectTmp.set(cx + eyeSep - eyeW, eyeY - eyeW * 0.5f, cx + eyeSep + eyeW, eyeY + eyeW * 1.1f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                rectTmp.set(cx - radius * 0.11f, cy + radius * 0.21f, cx + radius * 0.11f, cy + radius * 0.35f)
                canvas.drawArc(rectTmp, 20f, 140f, false, strokePaint)
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            currentMood == SlimeMood.EATING_MEMORY -> {
                // Wide curious eyes + round 'o' gulp mouth
                rectTmp.set(cx - eyeSep - eyeW, eyeY - eyeH * 0.9f, cx - eyeSep + eyeW, eyeY + eyeH * 0.9f)
                canvas.drawOval(rectTmp, eyePaint)
                rectTmp.set(cx + eyeSep - eyeW, eyeY - eyeH * 0.9f, cx + eyeSep + eyeW, eyeY + eyeH * 0.9f)
                canvas.drawOval(rectTmp, eyePaint)
                val mouthR = radius * (0.12f + eatSquish * 0.25f)
                canvas.drawCircle(cx, cy + radius * 0.30f, mouthR, eyePaint)
                canvas.drawCircle(cx - eyeSep - eyeW * 0.2f, eyeY - eyeH * 0.3f, max(dpF(1.3f), radius * 0.045f), whitePaint)
                canvas.drawCircle(cx + eyeSep - eyeW * 0.2f, eyeY - eyeH * 0.3f, max(dpF(1.3f), radius * 0.045f), whitePaint)
            }
            currentMood == SlimeMood.DIZZY_ERROR -> {
                // Tilted X / spiral dizzy eyes + wavy mouth
                strokePaint.color = Color.parseColor("#0F172A")
                strokePaint.strokeWidth = max(dpF(1.7f), radius * 0.08f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                val d = eyeW * 0.95f
                canvas.drawLine(cx - eyeSep - d, eyeY - d, cx - eyeSep + d, eyeY + d, strokePaint)
                canvas.drawLine(cx - eyeSep + d, eyeY - d, cx - eyeSep - d, eyeY + d, strokePaint)
                canvas.drawLine(cx + eyeSep - d, eyeY - d, cx + eyeSep + d, eyeY + d, strokePaint)
                canvas.drawLine(cx + eyeSep + d, eyeY - d, cx + eyeSep - d, eyeY + d, strokePaint)
                rectTmp.set(cx - radius * 0.12f, cy + radius * 0.28f, cx + radius * 0.12f, cy + radius * 0.40f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            currentMood == SlimeMood.THINKING -> {
                // Focused squinted eyes looking gently side-to-side
                val glanceX = if (animating) cos(phase * 1.6f) * radius * 0.055f else 0f
                val squintH = eyeH * 0.56f
                rectTmp.set(cx - eyeSep - eyeW + glanceX, eyeY - squintH, cx - eyeSep + eyeW + glanceX, eyeY + squintH)
                canvas.drawRoundRect(rectTmp, dpF(3f), dpF(3f), eyePaint)
                rectTmp.set(cx + eyeSep - eyeW + glanceX, eyeY - squintH, cx + eyeSep + eyeW + glanceX, eyeY + squintH)
                canvas.drawRoundRect(rectTmp, dpF(3f), dpF(3f), eyePaint)
                // Focused flat mouth dot
                canvas.drawCircle(cx + radius * 0.03f, cy + radius * 0.28f, max(dpF(1.4f), radius * 0.045f), eyePaint)
            }
            isSleepy || isBlinking -> {
                // Half-lidded / calm closed eyes
                strokePaint.color = Color.parseColor("#0F172A")
                strokePaint.strokeWidth = max(dpF(1.6f), radius * 0.075f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                if (currentMood == SlimeMood.SLEEPY && !isSleepingTucked) {
                    // Half-lidded drowsy arcs
                    rectTmp.set(cx - eyeSep - eyeW, eyeY - eyeW * 0.4f, cx - eyeSep + eyeW, eyeY + eyeW * 0.8f)
                    canvas.drawArc(rectTmp, 15f, 150f, false, strokePaint)
                    rectTmp.set(cx + eyeSep - eyeW, eyeY - eyeW * 0.4f, cx + eyeSep + eyeW, eyeY + eyeW * 0.8f)
                    canvas.drawArc(rectTmp, 15f, 150f, false, strokePaint)
                } else {
                    canvas.drawLine(cx - eyeSep - eyeW, eyeY, cx - eyeSep + eyeW, eyeY, strokePaint)
                    canvas.drawLine(cx + eyeSep - eyeW, eyeY, cx + eyeSep + eyeW, eyeY, strokePaint)
                }
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            else -> {
                // IDLE_PEEK or DRAG_CURIOUS: velocity-tracked pupils!
                val trackX = if (currentMood == SlimeMood.DRAG_CURIOUS) {
                    (dragVelX / 30f).coerceIn(-1f, 1f) * radius * 0.11f
                } else 0f
                val trackY = if (currentMood == SlimeMood.DRAG_CURIOUS) {
                    (dragVelY / 30f).coerceIn(-1f, 1f) * radius * 0.09f
                } else 0f

                rectTmp.set(cx - eyeSep - eyeW + trackX, eyeY - eyeH + trackY, cx - eyeSep + eyeW + trackX, eyeY + eyeH + trackY)
                canvas.drawOval(rectTmp, eyePaint)
                rectTmp.set(cx + eyeSep - eyeW + trackX, eyeY - eyeH + trackY, cx + eyeSep + eyeW + trackX, eyeY + eyeH + trackY)
                canvas.drawOval(rectTmp, eyePaint)

                val sparkleR = max(dpF(1.3f), radius * 0.048f)
                canvas.drawCircle(cx - eyeSep - eyeW * 0.25f + trackX, eyeY - eyeH * 0.36f + trackY, sparkleR, whitePaint)
                canvas.drawCircle(cx + eyeSep - eyeW * 0.25f + trackX, eyeY - eyeH * 0.36f + trackY, sparkleR, whitePaint)

                // Lv.3 Anime Slime secondary lower star-spark eye highlights
                if (evolutionForm == SlimeEvolutionManager.SlimeForm.ANIME_L3) {
                    val miniR = max(dpF(0.9f), radius * 0.028f)
                    canvas.drawCircle(cx - eyeSep + eyeW * 0.24f + trackX, eyeY + eyeH * 0.34f + trackY, miniR, whitePaint)
                    canvas.drawCircle(cx + eyeSep + eyeW * 0.24f + trackX, eyeY + eyeH * 0.34f + trackY, miniR, whitePaint)
                }
            }
        }

        canvas.restore()

        // Lv.3 Anime Slime floating awake sparkle motes (disabled when tucked/cool mode)
        if (evolutionForm == SlimeEvolutionManager.SlimeForm.ANIME_L3 && animating && !thermalCoolMode && !isSleepy) {
            val spAlpha = (140 + (95 * abs(sin(phase * 1.5f))).roundToInt()).coerceIn(90, 235)
            whitePaint.alpha = spAlpha
            val sx1 = cx + radius * 0.72f * cos(phase)
            val sy1 = cy - radius * 0.72f + sin(phase * 2f) * dpF(2.5f)
            canvas.drawCircle(sx1, sy1, dpF(1.8f), whitePaint)
            whitePaint.alpha = 255
        }
    }

    private fun drawCyberRing(canvas: Canvas, cx: Float, cy: Float, radius: Float, c1: Int, c2: Int, nowMs: Long) {
        val animating = shouldRunAnimator()
        val angle = if (animating) (nowMs * 0.14f * speedMultiplier()) % 360f else 0f
        fillPaint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(Color.parseColor("#111827"), Color.parseColor("#05080F")),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * 0.90f, fillPaint)
        fillPaint.shader = null
        canvas.save()
        canvas.rotate(angle, cx, cy)
        strokePaint.shader = SweepGradient(cx, cy, intArrayOf(c1, c2, Color.WHITE, c1), null)
        strokePaint.strokeWidth = max(dpF(2.4f), radius * 0.12f)
        canvas.drawCircle(cx, cy, radius * 0.84f, strokePaint)
        strokePaint.shader = null
        canvas.restore()
        fillPaint.color = if (currentMood == SlimeMood.THINKING) Color.parseColor("#A78BFA") else c1
        canvas.drawCircle(cx, cy, radius * 0.28f, fillPaint)
    }

    private fun drawPlasmaBlob(canvas: Canvas, cx: Float, cy: Float, radius: Float, c1: Int, c2: Int, nowMs: Long) {
        val animating = shouldRunAnimator()
        val phase = if (animating) (nowMs % 2000L) / 2000f * 2f * PI.toFloat() else 0f
        val r = radius * (0.90f + if (animating) sin(phase) * 0.05f else 0f)
        fillPaint.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(Color.WHITE, if (currentMood == SlimeMood.THINKING) Color.parseColor("#A78BFA") else c1, c2),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, fillPaint)
        fillPaint.shader = null
    }

    private fun drawClassicOrb(canvas: Canvas, cx: Float, cy: Float, radius: Float, c1: Int, c2: Int, nowMs: Long) {
        fillPaint.shader = RadialGradient(
            cx - radius * 0.25f, cy - radius * 0.25f, radius * 1.15f,
            intArrayOf(if (currentMood == SlimeMood.THINKING) Color.parseColor("#A78BFA") else c1, c2),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * 0.92f, fillPaint)
        fillPaint.shader = null
        strokePaint.shader = null
        strokePaint.color = Color.parseColor("#AAFFFFFF")
        strokePaint.strokeWidth = dpF(1.3f)
        canvas.drawCircle(cx, cy, radius * 0.90f, strokePaint)
    }
}
