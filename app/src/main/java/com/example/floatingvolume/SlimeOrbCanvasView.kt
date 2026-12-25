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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Ferrite v6.0.1 Living Slime Orb Canvas Renderer (6-Layer Translucent Jelly Anatomy):
 * - Layer 1: Volume-preserving organic contour Path + clipPath(bodyPath)
 * - Layer 2: Cached Fresnel Jelly Body (~35% center -> ~85% edge) + unclipped 1.5dp rim stroke (Guard #1)
 * - Layer 3: Spring-lagged internal "Brain Core" (~28% r) with deterministic telemetry priority (Guard #4)
 * - Layer 4: 4-7 form- & RAG-scaled suspended motes + emerald feeding pellet -> core drop -> 3 sparkles
 * - Layer 5: Top-left wet specular crescent + pinpoint glare dot + bottom inner bounce caustic
 * - Layer 6: 3D parallax face (opposite lagging core), blush ovals, compact micro-mouths (w, o, ‿)
 *
 * Strict Zero-Allocation onDraw() & Zero-Idle-Drain Guarantees:
 * - All Paint, Path, RectF, FloatArray scratch buffers pre-allocated; RadialGradients cached & guarded by radius > 1f.
 * - ValueAnimator auto-stops immediately once springs settle in IDLE_PEEK; wakes only on 5-8s blink, touch/pet, token pulse, or feed.
 * - Zero-motion scale fallback (Guard #5) and AtomicLong >=60ms main-thread-safe onTokenPulse (Guard #2).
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
            if (field == value) return
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    var colorMode: String = LocalAiAgentController.COLOR_MODE_SINGLE
        set(value) {
            if (field == value) return
            field = value
            invalidateCachedShaders()
            refreshAnimationLoop()
            invalidate()
        }

    var accentColor: Int = Color.parseColor("#38BDF8")
        set(value) {
            if (field == value) return
            field = value
            invalidateCachedShaders()
            invalidate()
        }

    var animateWhileAwake: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    var reactivity: String = LocalAiAgentController.REACTIVITY_BALANCED
        set(value) {
            if (field == value) return
            field = value
            refreshAnimationLoop()
            invalidate()
        }

    var evolutionForm: SlimeEvolutionManager.SlimeForm = SlimeEvolutionManager.SlimeForm.PLAYFUL_L1
        set(value) {
            if (field == value) return
            field = value
            updateAccessibilityDescription()
            invalidate()
        }

    var xpProgressFrac: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    var currentMood: SlimeMood = SlimeMood.IDLE_PEEK
        private set

    var isSleepingTucked: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                cancelIdleBlinkSchedule()
            } else {
                scheduleNextIdleBlink()
            }
            updateAccessibilityDescription()
            refreshAnimationLoop()
            invalidate()
        }

    @Volatile
    private var isScreenInteractive: Boolean = true

    @Volatile
    private var thermalCoolMode: Boolean = false

    // Ambient Brain Core telemetry state (Guard #4)
    private var brainLoaded: Boolean = false
    private var brainThinking: Boolean = false
    private var brainWarm: Boolean = false
    private var brainCozyDim: Boolean = false
    private var memoryCount: Int = 0
    private var activeMoteCount: Int = 4
    private var memoryGlowScale: Float = 0f

    // v6.0 Proactive Hardware Salience Sensor visuals (Guard #3: zero alloc, auto-paused in sleep/screen-off)
    private var sensorAudioAuraActive: Boolean = false
    private var sensorThermalSweat: Boolean = false
    private var sensorLowBatteryDrowsy: Boolean = false
    private var audioAuraUntilMs: Long = 0L
    private var audioAuraResetRunnable: Runnable? = null

    // Guard #2: Main-thread-safe token pulse throttle (>= 60ms)
    private val lastTokenPulseAtMs = AtomicLong(0L)
    private var tokenPulseEnergy: Float = 0f

    // Tactile Pet / Rub state
    private var petActive: Boolean = false
    private var petNormX: Float = 0f
    private var petNormY: Float = 0f
    private var petGlowUntilMs: Long = 0L

    // Damped spring physics (core lag + volume-preserving squash)
    private var coreOffsetX: Float = 0f
    private var coreOffsetY: Float = 0f
    private var coreVelX: Float = 0f
    private var coreVelY: Float = 0f
    private var squishSpring: Float = 0f
    private var squishVel: Float = 0f
    private var lastPhysicsStepMs: Long = 0L

    private var dragVelX: Float = 0f
    private var dragVelY: Float = 0f
    private var dragTiltX: Float = 0f
    private var springVelocityMag: Float = 0f
    private var edgeBounceUntilMs: Long = 0L
    private var eatingStartedMs: Long = 0L
    private var eatingUntilMs: Long = 0L
    private var happyUntilMs: Long = 0L
    private var pokeSquishUntilMs: Long = 0L
    private var evolutionCelebUntilMs: Long = 0L
    private var animTickMs: Long = 0L

    // Event-driven blink impulse & evolution celebration
    private var blinkEndMs: Long = 0L
    private var idleBlinkRunnable: Runnable? = null
    private var blinkEndRunnable: Runnable? = null

    private var awakeAnimator: ValueAnimator? = null
    private var thermalListener: Any? = null
    private val moodHandler = Handler(Looper.getMainLooper())
    private var transientMoodResetRunnable: Runnable? = null
    private var pokeResetRunnable: Runnable? = null
    private var petResetRunnable: Runnable? = null
    private var celebResetRunnable: Runnable? = null
    private var restingMoodBeforeTransient: SlimeMood = SlimeMood.IDLE_PEEK

    init {
        updateAccessibilityDescription()
    }

    private val density = context.resources.displayMetrics.density

    // Zero-allocation pre-allocated Paints, Paths, RectF, and particle buffers
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val coreRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val causticPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val motePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pelletPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F172A")
    }
    private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#78FB7185")
    }
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val slimePath = Path()
    private val accentPath = Path()
    private val motePath = Path()
    private val mouthPath = Path()
    private val sweatPath = Path()
    private val rectTmp = RectF()
    private val orbArcRect = RectF()
    private val sensorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hsvScratch = FloatArray(3)
    private val colorPairScratch = IntArray(2)

    // Pre-allocated suspended internal motes (up to 7), feeding sparkles (3), & evolution stars (5)
    private val moteBaseAngle = floatArrayOf(0.45f, 1.52f, 2.68f, 3.85f, 4.92f, 5.75f, 2.10f)
    private val moteRadialFrac = floatArrayOf(0.48f, 0.56f, 0.42f, 0.60f, 0.50f, 0.36f, 0.64f)
    private val moteSpeed = floatArrayOf(0.55f, -0.42f, 0.68f, -0.50f, 0.38f, -0.62f, 0.48f)
    private val moteSizeFrac = floatArrayOf(0.055f, 0.044f, 0.060f, 0.040f, 0.052f, 0.038f, 0.046f)
    private val motePhaseOffset = floatArrayOf(0.0f, 1.3f, 2.7f, 4.1f, 0.9f, 3.4f, 5.1f)
    private val sparkleAngles = floatArrayOf(-2.25f, -0.90f, 0.45f)
    private val celebStarAngles = floatArrayOf(-2.55f, -1.95f, -1.35f, -0.75f, -0.25f)

    // Cached shaders (Guard #1 & #3: rebuilt ONLY when radius > 1f and key changes; zero onDraw allocations)
    private var cachedFresnelShader: RadialGradient? = null
    private var fresnelRadiusKey: Float = -1f
    private var fresnelCxKey: Float = -1f
    private var fresnelCyKey: Float = -1f
    private var fresnelC1Key: Int = 0
    private var fresnelC2Key: Int = 0

    private var cachedCoreShader: RadialGradient? = null
    private var coreRadiusKey: Float = -1f
    private var coreColorKey: Int = 0

    private var cachedCausticShader: RadialGradient? = null
    private var causticRadiusKey: Float = -1f
    private var causticColorKey: Int = 0

    private var cachedAuraShader: RadialGradient? = null
    private var auraRadiusKey: Float = -1f
    private var auraColorKey: Int = 0

    private var cachedClassicShader: RadialGradient? = null
    private var classicKeyRadius: Float = -1f
    private var classicKeyCx: Float = -1f
    private var classicKeyCy: Float = -1f
    private var classicKeyC1: Int = 0
    private var classicKeyC2: Int = 0

    private var cachedCyberBgShader: RadialGradient? = null
    private var cyberBgKeyRadius: Float = -1f
    private var cyberBgKeyCx: Float = -1f
    private var cyberBgKeyCy: Float = -1f

    private var cachedCyberSweepShader: SweepGradient? = null
    private var cyberSweepKeyCx: Float = -1f
    private var cyberSweepKeyCy: Float = -1f
    private var cyberSweepKeyC1: Int = 0
    private var cyberSweepKeyC2: Int = 0

    private var cachedPlasmaShader: RadialGradient? = null
    private var plasmaKeyRadius: Float = -1f
    private var plasmaKeyCx: Float = -1f
    private var plasmaKeyCy: Float = -1f
    private var plasmaKeyMid: Int = 0
    private var plasmaKeyC2: Int = 0

    private fun dpF(v: Float): Float = v * density

    private fun invalidateCachedShaders() {
        cachedFresnelShader = null
        cachedCoreShader = null
        cachedCausticShader = null
        cachedAuraShader = null
        cachedClassicShader = null
        cachedCyberBgShader = null
        cachedCyberSweepShader = null
        cachedPlasmaShader = null
    }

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

    private fun cancelIdleBlinkSchedule() {
        idleBlinkRunnable?.let { moodHandler.removeCallbacks(it) }
        idleBlinkRunnable = null
        blinkEndRunnable?.let { moodHandler.removeCallbacks(it) }
        blinkEndRunnable = null
        blinkEndMs = 0L
    }

    private fun scheduleNextIdleBlink() {
        cancelIdleBlinkSchedule()
        if (!isAttachedToWindow || !isScreenInteractive || isSleepingTucked) return
        if (skin != LocalAiAgentController.SKIN_SLIME || !animateWhileAwake) return
        val delayMs = 5200L + (SystemClock.uptimeMillis() % 2600L)
        val r = Runnable {
            idleBlinkRunnable = null
            if (!isAttachedToWindow || !isScreenInteractive || isSleepingTucked) return@Runnable
            if (currentMood == SlimeMood.IDLE_PEEK && !petActive) {
                val now = SystemClock.uptimeMillis()
                blinkEndMs = now + 155L
                invalidate()
                // Guard #5: deterministic blink end even when Animator scale == 0
                val endR = Runnable {
                    blinkEndRunnable = null
                    blinkEndMs = 0L
                    invalidate()
                    scheduleNextIdleBlink()
                }
                blinkEndRunnable = endR
                moodHandler.postDelayed(endR, 160L)
            } else {
                scheduleNextIdleBlink()
            }
        }
        idleBlinkRunnable = r
        moodHandler.postDelayed(r, delayMs)
    }

    private fun updateAccessibilityDescription() {
        val moodDesc = when {
            isSleepingTucked || currentMood == SlimeMood.SLEEPY -> "Sleepy"
            currentMood == SlimeMood.THINKING -> "Thinking"
            currentMood == SlimeMood.EATING_MEMORY -> "Feeding memory"
            currentMood == SlimeMood.HAPPY -> "Happy"
            currentMood == SlimeMood.DIZZY_ERROR -> "Warning or evicted"
            currentMood == SlimeMood.DRAG_CURIOUS -> "Curious"
            else -> "Awake"
        }
        val skinDesc = when (skin) {
            LocalAiAgentController.SKIN_CYBER_RING -> "Cyber Ring orb"
            LocalAiAgentController.SKIN_PLASMA -> "Plasma orb"
            LocalAiAgentController.SKIN_CLASSIC -> "Classic orb"
            else -> "${evolutionForm.shortLabel} Slime companion"
        }
        contentDescription = "$skinDesc, $moodDesc"
    }

    private fun cancelTransientFallbacks() {
        transientMoodResetRunnable?.let { moodHandler.removeCallbacks(it) }
        transientMoodResetRunnable = null
        pokeResetRunnable?.let { moodHandler.removeCallbacks(it) }
        pokeResetRunnable = null
        petResetRunnable?.let { moodHandler.removeCallbacks(it) }
        petResetRunnable = null
        celebResetRunnable?.let { moodHandler.removeCallbacks(it) }
        celebResetRunnable = null
        audioAuraResetRunnable?.let { moodHandler.removeCallbacks(it) }
        audioAuraResetRunnable = null
        audioAuraUntilMs = 0L
        evolutionCelebUntilMs = 0L
        cancelIdleBlinkSchedule()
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

    /**
     * Scales internal suspended motes (4..7) and subtle glow luminosity from RAG memory count.
     */
    fun setMemoryCount(count: Int) {
        val safe = count.coerceAtLeast(0)
        val apply = {
            if (memoryCount != safe) {
                memoryCount = safe
                activeMoteCount = when {
                    safe >= 15 -> 7
                    safe >= 5 -> 6
                    safe >= 1 -> 5
                    else -> 4
                }
                memoryGlowScale = (safe.coerceAtMost(24) / 24f)
                invalidate()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else post { apply() }
    }

    /**
     * Guard #4: Deterministic ambient Brain Core telemetry state.
     * Priority: DIZZY_ERROR > thinking > warm > !loaded (hollow ring) > cozyDim > loaded (cyan).
     */
    fun setBrainState(loaded: Boolean, thinking: Boolean, warm: Boolean, cozyDim: Boolean) {
        val apply = {
            val changed = brainLoaded != loaded ||
                brainThinking != thinking ||
                brainWarm != warm ||
                brainCozyDim != cozyDim
            if (changed) {
                brainLoaded = loaded
                brainThinking = thinking
                brainWarm = warm
                brainCozyDim = cozyDim
                cachedCoreShader = null
                cachedCausticShader = null
                refreshAnimationLoop()
                invalidate()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else post { apply() }
    }

    /**
     * v6.0 Guard #3: Proactive Hardware Salience cues (Audio Gear Aura, Thermal Sweat, Low-Battery Drowsy).
     * Automatically pauses all animations when sleeping/screen-off/zero-motion.
     */
    fun setHardwareSalience(audioGearConnected: Boolean, isWarm: Boolean, isLowBattery: Boolean) {
        val apply = {
            val audioJustConnected = !sensorAudioAuraActive && audioGearConnected
            val changed = sensorAudioAuraActive != audioGearConnected ||
                sensorThermalSweat != isWarm ||
                sensorLowBatteryDrowsy != isLowBattery
            sensorAudioAuraActive = audioGearConnected
            sensorThermalSweat = isWarm
            sensorLowBatteryDrowsy = isLowBattery
            if (audioJustConnected && isAttachedToWindow && isScreenInteractive && !isSleepingTucked) {
                audioAuraUntilMs = SystemClock.uptimeMillis() + 5200L
                audioAuraResetRunnable?.let { moodHandler.removeCallbacks(it) }
                val rr = Runnable {
                    audioAuraResetRunnable = null
                    audioAuraUntilMs = 0L
                    refreshAnimationLoop()
                    invalidate()
                }
                audioAuraResetRunnable = rr
                moodHandler.postDelayed(rr, 5250L)
                refreshAnimationLoop()
                invalidate()
            } else if (changed) {
                if (!audioGearConnected) {
                    audioAuraResetRunnable?.let { moodHandler.removeCallbacks(it) }
                    audioAuraResetRunnable = null
                    audioAuraUntilMs = 0L
                }
                refreshAnimationLoop()
                invalidate()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else post { apply() }
    }

    /**
     * Guard #2: Main-thread-safe, AtomicLong-throttled (>= 60ms) token pulse for THINKING mode.
     */
    fun onTokenPulse() {
        val now = SystemClock.uptimeMillis()
        val prev = lastTokenPulseAtMs.get()
        if (now - prev < 60L) return
        if (!lastTokenPulseAtMs.compareAndSet(prev, now)) return

        val apply = {
            if (isAttachedToWindow && isScreenInteractive && !isSleepingTucked) {
                tokenPulseEnergy = 1.0f
                squishVel += 0.35f * amplitudeMultiplier()
                if (isAnimatorScaleZero()) {
                    // Guard #5: zero-motion immediate feedback
                    invalidate()
                } else {
                    refreshAnimationLoop()
                    invalidate()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else post { apply() }
    }

    /**
     * Gentle tactile Pet / Rub physics reaction (soft directional squish, blush cheeks, ^ ^ eyes).
     * Calling with active = false (on ACTION_UP and ACTION_CANCEL) cleanly releases springs back to zero-idle rest.
     */
    fun onPetTouch(normX: Float, normY: Float, active: Boolean) {
        val clampedX = normX.coerceIn(-1f, 1f)
        val clampedY = normY.coerceIn(-1f, 1f)
        if (active) {
            petActive = true
            petNormX = clampedX
            petNormY = clampedY
            petGlowUntilMs = SystemClock.uptimeMillis() + 520L
            petResetRunnable?.let { moodHandler.removeCallbacks(it) }
            petResetRunnable = null
            squishSpring = (squishSpring * 0.65f) + 0.055f
            if (isAnimatorScaleZero()) {
                invalidate()
            } else {
                refreshAnimationLoop()
                invalidate()
            }
        } else {
            val wasActive = petActive
            petActive = false
            petNormX = 0f
            petNormY = 0f
            if (wasActive) {
                val now = SystemClock.uptimeMillis()
                petGlowUntilMs = now + 420L
                squishVel -= 0.45f
                petResetRunnable?.let { moodHandler.removeCallbacks(it) }
                val pr = Runnable {
                    petResetRunnable = null
                    petGlowUntilMs = 0L
                    refreshAnimationLoop()
                    invalidate()
                }
                petResetRunnable = pr
                moodHandler.postDelayed(pr, 440L)
                refreshAnimationLoop()
                invalidate()
            }
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        if (isScreenInteractive == interactive) return
        isScreenInteractive = interactive
        if (!interactive) {
            petActive = false
            petNormX = 0f
            petNormY = 0f
            cancelTransientFallbacks()
        } else {
            scheduleNextIdleBlink()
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
        updateAccessibilityDescription()
        val now = SystemClock.uptimeMillis()
        when (mood) {
            SlimeMood.EATING_MEMORY -> {
                eatingStartedMs = now
                eatingUntilMs = now + 760L
                happyUntilMs = now + 1680L
                squishVel -= 0.7f
                // Guard #5: deterministic Handler fallback ensures EATING_MEMORY -> HAPPY -> resting even at 0x animator scale
                scheduleTransientMoodFallback(760L) {
                    if (currentMood == SlimeMood.EATING_MEMORY) {
                        currentMood = SlimeMood.HAPPY
                        squishVel += 0.65f
                        updateAccessibilityDescription()
                        invalidate()
                        scheduleTransientMoodFallback(920L) {
                            if (currentMood == SlimeMood.HAPPY) {
                                currentMood = restingMoodBeforeTransient
                                updateAccessibilityDescription()
                                refreshAnimationLoop()
                                invalidate()
                            }
                        }
                    }
                }
            }
            SlimeMood.HAPPY -> {
                happyUntilMs = now + 920L
                squishVel += 0.55f
                scheduleTransientMoodFallback(920L) {
                    if (currentMood == SlimeMood.HAPPY) {
                        currentMood = restingMoodBeforeTransient
                        updateAccessibilityDescription()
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

    fun triggerEvolutionCelebration() {
        val now = SystemClock.uptimeMillis()
        evolutionCelebUntilMs = now + 1150L
        happyUntilMs = max(happyUntilMs, now + 1150L)
        squishVel += 1.25f
        if (currentMood == SlimeMood.SLEEPY || currentMood == SlimeMood.IDLE_PEEK) {
            restingMoodBeforeTransient = currentMood
        }
        if (currentMood != SlimeMood.THINKING && currentMood != SlimeMood.DIZZY_ERROR) {
            currentMood = SlimeMood.HAPPY
            updateAccessibilityDescription()
            scheduleTransientMoodFallback(1160L) {
                if (currentMood == SlimeMood.HAPPY) {
                    currentMood = restingMoodBeforeTransient
                    updateAccessibilityDescription()
                    refreshAnimationLoop()
                    invalidate()
                }
            }
        }
        celebResetRunnable?.let { moodHandler.removeCallbacks(it) }
        val cr = Runnable {
            celebResetRunnable = null
            evolutionCelebUntilMs = 0L
            refreshAnimationLoop()
            invalidate()
        }
        celebResetRunnable = cr
        moodHandler.postDelayed(cr, 1170L)
        refreshAnimationLoop()
        invalidate()
    }

    fun triggerPokeSquish() {
        val now = SystemClock.uptimeMillis()
        pokeSquishUntilMs = now + 520L
        happyUntilMs = max(happyUntilMs, now + 900L)
        squishVel += 1.05f
        if (currentMood == SlimeMood.SLEEPY || currentMood == SlimeMood.IDLE_PEEK) {
            restingMoodBeforeTransient = currentMood
        }
        if (currentMood != SlimeMood.THINKING && currentMood != SlimeMood.DIZZY_ERROR) {
            currentMood = SlimeMood.HAPPY
            updateAccessibilityDescription()
            scheduleTransientMoodFallback(920L) {
                if (currentMood == SlimeMood.HAPPY) {
                    currentMood = restingMoodBeforeTransient
                    updateAccessibilityDescription()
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
        squishVel -= springVelocityMag * 0.95f
        coreVelX += (dragVelX * 0.45f).coerceIn(-20f, 20f)
        coreVelY += (dragVelY * 0.45f).coerceIn(-20f, 20f)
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

    private fun areSpringsSettled(): Boolean {
        return abs(coreOffsetX) < 0.08f &&
            abs(coreOffsetY) < 0.08f &&
            abs(coreVelX) < 0.08f &&
            abs(coreVelY) < 0.08f &&
            abs(squishSpring) < 0.004f &&
            abs(squishVel) < 0.004f &&
            tokenPulseEnergy < 0.01f
    }

    private fun shouldRunAnimator(): Boolean {
        if (!isAttachedToWindow || !isScreenInteractive || isSleepingTucked) return false
        if (isAnimatorScaleZero()) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return false
        val now = SystemClock.uptimeMillis()
        val hasTransient = now < edgeBounceUntilMs ||
            now < eatingUntilMs ||
            now < happyUntilMs ||
            now < pokeSquishUntilMs ||
            now < petGlowUntilMs ||
            now < evolutionCelebUntilMs ||
            (skin == LocalAiAgentController.SKIN_SLIME && now < audioAuraUntilMs) ||
            petActive
        if (hasTransient) return true
        if (currentMood == SlimeMood.THINKING || currentMood == SlimeMood.DRAG_CURIOUS || currentMood == SlimeMood.DIZZY_ERROR) {
            return true
        }
        if (!areSpringsSettled()) return true
        if (skin == LocalAiAgentController.SKIN_SLIME) {
            if (currentMood == SlimeMood.IDLE_PEEK) return animateWhileAwake
            return false
        }
        // Guard #3 & #4: Orbs (Classic halo, Cyber Ring dual-arcs, Plasma breathing) animate cleanly while awake
        // and immediately halt when animateWhileAwake == false, sleeping, screen-off, or zero-motion.
        return animateWhileAwake
    }

    private fun stepSprings(nowMs: Long, radius: Float) {
        val dtSec = if (lastPhysicsStepMs == 0L) {
            0.016f
        } else {
            ((nowMs - lastPhysicsStepMs).coerceIn(4L, 48L) / 1000f)
        }
        lastPhysicsStepMs = nowMs

        val maxLag = radius * 0.22f
        val targetCoreX = when {
            petActive -> (-petNormX * maxLag * 0.65f)
            currentMood == SlimeMood.DRAG_CURIOUS -> ((-dragVelX / 24f).coerceIn(-1f, 1f) * maxLag)
            else -> 0f
        }
        val targetCoreY = when {
            petActive -> (-petNormY * maxLag * 0.55f)
            currentMood == SlimeMood.DRAG_CURIOUS -> ((-dragVelY / 24f).coerceIn(-1f, 1f) * maxLag)
            else -> 0f
        }

        // Critically/slightly underdamped spring for fluid core lag
        val stiffness = 135f
        val damping = 14.5f
        val ax = (targetCoreX - coreOffsetX) * stiffness - coreVelX * damping
        val ay = (targetCoreY - coreOffsetY) * stiffness - coreVelY * damping
        coreVelX += ax * dtSec
        coreVelY += ay * dtSec
        coreOffsetX = (coreOffsetX + coreVelX * dtSec).coerceIn(-maxLag, maxLag)
        coreOffsetY = (coreOffsetY + coreVelY * dtSec).coerceIn(-maxLag, maxLag)

        // Volume-preserving squash spring
        val targetSquish = if (petActive) 0.11f else 0f
        val sAcc = (targetSquish - squishSpring) * 180f - squishVel * 13.5f
        squishVel += sAcc * dtSec
        squishSpring = (squishSpring + squishVel * dtSec).coerceIn(-0.22f, 0.24f)

        // Token pulse exponential decay
        if (tokenPulseEnergy > 0f) {
            tokenPulseEnergy = (tokenPulseEnergy - dtSec * 3.2f).coerceAtLeast(0f)
        }

        if (!petActive && currentMood != SlimeMood.DRAG_CURIOUS && areSpringsSettled()) {
            coreOffsetX = 0f
            coreOffsetY = 0f
            coreVelX = 0f
            coreVelY = 0f
            squishSpring = 0f
            squishVel = 0f
            tokenPulseEnergy = 0f
        }
    }

    fun refreshAnimationLoop() {
        val wantAnim = shouldRunAnimator()
        if (wantAnim && awakeAnimator == null) {
            lastPhysicsStepMs = SystemClock.uptimeMillis()
            val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val now = SystemClock.uptimeMillis()
                    val minInterval = when {
                        thermalCoolMode -> 48L
                        skin == LocalAiAgentController.SKIN_SLIME &&
                            currentMood == SlimeMood.IDLE_PEEK &&
                            !petActive &&
                            now >= evolutionCelebUntilMs &&
                            areSpringsSettled() -> 42L
                        else -> 0L
                    }
                    if (minInterval > 0L && now - animTickMs < minInterval) return@addUpdateListener
                    animTickMs = now
                    val r = max(12f, min(width, height) / 2f - dpF(3f))
                    stepSprings(now, r)
                    if (currentMood == SlimeMood.EATING_MEMORY && now >= eatingUntilMs) {
                        currentMood = SlimeMood.HAPPY
                        updateAccessibilityDescription()
                    } else if (currentMood == SlimeMood.HAPPY && now >= happyUntilMs) {
                        currentMood = restingMoodBeforeTransient
                        updateAccessibilityDescription()
                    }
                    if (!shouldRunAnimator()) {
                        awakeAnimator?.cancel()
                        awakeAnimator = null
                        lastPhysicsStepMs = 0L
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
            lastPhysicsStepMs = 0L
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        registerThermalListener()
        scheduleNextIdleBlink()
        refreshAnimationLoop()
    }

    override fun onDetachedFromWindow() {
        petActive = false
        petNormX = 0f
        petNormY = 0f
        cancelTransientFallbacks()
        unregisterThermalListener()
        awakeAnimator?.cancel()
        awakeAnimator = null
        lastPhysicsStepMs = 0L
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
                    post {
                        cachedCoreShader = null
                        refreshAnimationLoop()
                        invalidate()
                    }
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

    // Zero-allocation color resolution using scratch IntArray + FloatArray
    private fun resolveColorsIntoScratch(nowMs: Long) {
        val animating = shouldRunAnimator()
        if (colorMode == LocalAiAgentController.COLOR_MODE_RGB) {
            val hue = if (animating) ((nowMs * 0.06f * speedMultiplier()) % 360f) else 200f
            hsvScratch[0] = hue
            hsvScratch[1] = 0.80f
            hsvScratch[2] = 0.98f
            val c1 = Color.HSVToColor(hsvScratch)
            hsvScratch[0] = (hue + 50f) % 360f
            hsvScratch[1] = 0.85f
            hsvScratch[2] = 0.82f
            val c2 = Color.HSVToColor(hsvScratch)
            colorPairScratch[0] = c1
            colorPairScratch[1] = c2
            return
        }
        Color.colorToHSV(accentColor, hsvScratch)
        hsvScratch[0] = (hsvScratch[0] + 18f) % 360f
        hsvScratch[1] = min(1f, hsvScratch[1] * 1.15f)
        hsvScratch[2] = max(0.32f, hsvScratch[2] * 0.65f)
        colorPairScratch[0] = accentColor
        colorPairScratch[1] = Color.HSVToColor(hsvScratch)
    }

    /**
     * Guard #4: Strict deterministic Brain Core telemetry priority:
     * DIZZY_ERROR > thinking (violet) > warm (orange-amber) > !loaded (hollow ring) > cozyDim (warm amber) > loaded (cyan)
     */
    private fun resolveCoreTelemetryColor(): Int {
        val isThinkingNow = currentMood == SlimeMood.THINKING || brainThinking
        val isWarmNow = brainWarm || thermalCoolMode
        val isCozyNow = brainCozyDim || currentMood == SlimeMood.SLEEPY || isSleepingTucked
        return when {
            currentMood == SlimeMood.DIZZY_ERROR -> COLOR_AMBER_ALERT
            isThinkingNow -> COLOR_TRACE_VIOLET
            isWarmNow -> COLOR_THERMAL_ORANGE
            !brainLoaded -> COLOR_HOLLOW_SLATE
            isCozyNow -> COLOR_COZY_AMBER
            else -> COLOR_READY_CYAN
        }
    }

    private fun isCoreHollowRing(): Boolean {
        val isThinkingNow = currentMood == SlimeMood.THINKING || brainThinking
        val isWarmNow = brainWarm || thermalCoolMode
        if (currentMood == SlimeMood.DIZZY_ERROR) return true
        if (isThinkingNow || isWarmNow) return false
        return !brainLoaded
    }

    // Guard #1: All cached RadialGradients strictly guarded by radius > 1f
    private fun ensureFresnelShader(cx: Float, cy: Float, radius: Float, c1: Int, c2: Int): RadialGradient? {
        if (radius <= 1f) return null
        if (cachedFresnelShader != null &&
            fresnelRadiusKey == radius &&
            fresnelCxKey == cx &&
            fresnelCyKey == cy &&
            fresnelC1Key == c1 &&
            fresnelC2Key == c2
        ) {
            return cachedFresnelShader
        }
        val centerAlpha = (c1 and 0x00FFFFFF) or 0x59000000 // ~35% alpha center
        val midAlpha = (c1 and 0x00FFFFFF) or 0x9E000000.toInt() // ~62% mid
        val edgeAlpha = (c2 and 0x00FFFFFF) or 0xD9000000.toInt() // ~85% outer edge
        val shader = RadialGradient(
            cx - radius * 0.14f,
            cy - radius * 0.14f,
            max(1.5f, radius * 1.06f),
            intArrayOf(centerAlpha, midAlpha, edgeAlpha),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP
        )
        cachedFresnelShader = shader
        fresnelRadiusKey = radius
        fresnelCxKey = cx
        fresnelCyKey = cy
        fresnelC1Key = c1
        fresnelC2Key = c2
        return shader
    }

    private fun ensureCoreShader(coreR: Float, coreColor: Int): RadialGradient? {
        if (coreR <= 1f) return null
        if (cachedCoreShader != null && coreRadiusKey == coreR && coreColorKey == coreColor) {
            return cachedCoreShader
        }
        val brightCenter = Color.argb(
            235,
            min(255, Color.red(coreColor) + 60),
            min(255, Color.green(coreColor) + 60),
            min(255, Color.blue(coreColor) + 60)
        )
        val mid = (coreColor and 0x00FFFFFF) or 0xB8000000.toInt()
        val edge = (coreColor and 0x00FFFFFF) or 0x00000000
        val shader = RadialGradient(
            0f,
            0f,
            max(1.5f, coreR * 1.45f),
            intArrayOf(brightCenter, mid, edge),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        cachedCoreShader = shader
        coreRadiusKey = coreR
        coreColorKey = coreColor
        return shader
    }

    private fun ensureCausticShader(radius: Float, causticColor: Int): RadialGradient? {
        if (radius <= 1f) return null
        if (cachedCausticShader != null && causticRadiusKey == radius && causticColorKey == causticColor) {
            return cachedCausticShader
        }
        val bright = (causticColor and 0x00FFFFFF) or 0x6E000000
        val shader = RadialGradient(
            0f,
            0f,
            max(1.5f, radius * 0.62f),
            intArrayOf(bright, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        cachedCausticShader = shader
        causticRadiusKey = radius
        causticColorKey = causticColor
        return shader
    }

    private fun ensureAuraShader(radius: Float, auraColor: Int): RadialGradient? {
        if (radius <= 1f) return null
        if (cachedAuraShader != null && auraRadiusKey == radius && auraColorKey == auraColor) {
            return cachedAuraShader
        }
        val shader = RadialGradient(
            0f,
            0f,
            max(1.5f, radius),
            intArrayOf((auraColor and 0x00FFFFFF) or 0x58000000, Color.TRANSPARENT),
            floatArrayOf(0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        cachedAuraShader = shader
        auraRadiusKey = radius
        auraColorKey = auraColor
        return shader
    }

    private fun ensureClassicShader(cx: Float, cy: Float, radius: Float, topColor: Int, c2: Int): RadialGradient? {
        if (radius <= 1f) return null
        if (cachedClassicShader != null &&
            classicKeyRadius == radius &&
            classicKeyCx == cx &&
            classicKeyCy == cy &&
            classicKeyC1 == topColor &&
            classicKeyC2 == c2
        ) {
            return cachedClassicShader
        }
        val shader = RadialGradient(
            cx - radius * 0.25f,
            cy - radius * 0.25f,
            max(1.5f, radius * 1.15f),
            intArrayOf(topColor, c2),
            null,
            Shader.TileMode.CLAMP
        )
        cachedClassicShader = shader
        classicKeyRadius = radius
        classicKeyCx = cx
        classicKeyCy = cy
        classicKeyC1 = topColor
        classicKeyC2 = c2
        return shader
    }

    private fun ensureCyberBgShader(cx: Float, cy: Float, radius: Float): RadialGradient? {
        if (radius <= 1f) return null
        if (cachedCyberBgShader != null &&
            cyberBgKeyRadius == radius &&
            cyberBgKeyCx == cx &&
            cyberBgKeyCy == cy
        ) {
            return cachedCyberBgShader
        }
        val shader = RadialGradient(
            cx,
            cy,
            max(1.5f, radius),
            intArrayOf(COLOR_CYBER_INNER, COLOR_CYBER_OUTER),
            null,
            Shader.TileMode.CLAMP
        )
        cachedCyberBgShader = shader
        cyberBgKeyRadius = radius
        cyberBgKeyCx = cx
        cyberBgKeyCy = cy
        return shader
    }

    private fun ensureCyberSweepShader(cx: Float, cy: Float, c1: Int, c2: Int): SweepGradient {
        val existing = cachedCyberSweepShader
        if (existing != null &&
            cyberSweepKeyCx == cx &&
            cyberSweepKeyCy == cy &&
            cyberSweepKeyC1 == c1 &&
            cyberSweepKeyC2 == c2
        ) {
            return existing
        }
        val shader = SweepGradient(cx, cy, intArrayOf(c1, c2, Color.WHITE, c1), null)
        cachedCyberSweepShader = shader
        cyberSweepKeyCx = cx
        cyberSweepKeyCy = cy
        cyberSweepKeyC1 = c1
        cyberSweepKeyC2 = c2
        return shader
    }

    private fun ensurePlasmaShader(cx: Float, cy: Float, radius: Float, midColor: Int, c2: Int): RadialGradient? {
        if (radius <= 1f) return null
        // Bucket radius to 0.5px increments to prevent per-frame shader churn during breathing
        val rBucket = (radius * 2f).roundToInt() / 2f
        if (cachedPlasmaShader != null &&
            plasmaKeyRadius == rBucket &&
            plasmaKeyCx == cx &&
            plasmaKeyCy == cy &&
            plasmaKeyMid == midColor &&
            plasmaKeyC2 == c2
        ) {
            return cachedPlasmaShader
        }
        val shader = RadialGradient(
            cx,
            cy,
            max(1.5f, rBucket),
            intArrayOf(Color.WHITE, midColor, c2),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        cachedPlasmaShader = shader
        plasmaKeyRadius = rBucket
        plasmaKeyCx = cx
        plasmaKeyCy = cy
        plasmaKeyMid = midColor
        plasmaKeyC2 = c2
        return shader
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val nowMs = SystemClock.uptimeMillis()
        resolveColorsIntoScratch(nowMs)
        val c1 = colorPairScratch[0]
        val c2 = colorPairScratch[1]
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

        val eatRem = if (currentMood == SlimeMood.EATING_MEMORY) (eatingUntilMs - nowMs).coerceAtLeast(0L) else 0L
        val eatProg = if (currentMood == SlimeMood.EATING_MEMORY) {
            if (animating) (1f - eatRem / 760f).coerceIn(0f, 1f) else 0.42f
        } else 0f
        val eatSquish = if (eatRem > 0L && animating) sin(eatProg * PI).toFloat() * 0.13f else 0f

        val celebRem = if (animating) (evolutionCelebUntilMs - nowMs).coerceAtLeast(0L) else 0L
        val celebProg = if (celebRem > 0L) (1f - (celebRem / 1150f)).coerceIn(0f, 1f) else 0f
        val celebHop = if (celebRem > 0L) {
            -abs(sin(celebProg * PI * 3.0)).toFloat() * radius * 0.16f * amp
        } else 0f

        val happyRem = if (animating && currentMood == SlimeMood.HAPPY) (happyUntilMs - nowMs).coerceAtLeast(0L) else 0L
        val happyProg = if (happyRem > 0L) 1f - (happyRem / 920f) else 0f
        val happyHop = if (celebRem > 0L) {
            celebHop
        } else if (happyRem > 0L) {
            -abs(sin(happyProg * PI * 2.0)).toFloat() * radius * 0.15f * amp
        } else 0f

        val isSleepy = currentMood == SlimeMood.SLEEPY || isSleepingTucked
        val isPetted = petActive || (nowMs < petGlowUntilMs)
        val sleepyMeltX = if (isSleepy) 0.10f else 0f
        val sleepyMeltY = if (isSleepy) -0.12f else 0f

        val activeBreath = when {
            !animating -> 0f
            currentMood == SlimeMood.THINKING -> sin(phase * 1.4f) * 0.055f * amp
            currentMood == SlimeMood.IDLE_PEEK && animateWhileAwake -> sin(phase) * 0.028f * amp
            else -> 0f
        }

        val pressSquish = if (isPressed) 0.12f else 0f
        val rawSx = (1f + activeBreath + sleepyMeltX + pressSquish + squishSpring - edgeSpring * 0.13f * amp + pokeWave * 0.15f - eatSquish)
            .coerceIn(0.76f, 1.28f)
        // Volume-preserving inverse Y squash-and-stretch
        val sx = rawSx
        val sy = ((1f / rawSx) + sleepyMeltY).coerceIn(0.74f, 1.28f)

        val baseY = cy + radius * 0.86f + happyHop
        val dizzyTilt = if (currentMood == SlimeMood.DIZZY_ERROR && animating) sin(phase * 2.2f) * 0.11f else 0f
        val petSkew = if (petActive) petNormX * 0.12f else 0f
        val tiltSkew = ((dragTiltX / 16f) * 0.14f * amp) + dizzyTilt + petSkew

        val coreColor = resolveCoreTelemetryColor()
        val auraColor = when {
            celebRem > 0L -> COLOR_READY_CYAN
            currentMood == SlimeMood.THINKING || brainThinking -> COLOR_TRACE_VIOLET
            currentMood == SlimeMood.DIZZY_ERROR -> COLOR_AMBER_ALERT
            else -> c1
        }
        val auraPulse = if ((currentMood == SlimeMood.THINKING || brainThinking || celebRem > 0L) && animating) {
            1.02f + (0.07f * (0.5f + 0.5f * sin(phase * 2f))) + tokenPulseEnergy * 0.06f
        } else 1.03f

        // Soft ambient outer aura (cached shader translated to center)
        val auraShader = ensureAuraShader(radius, auraColor)
        if (auraShader != null) {
            auraPaint.shader = auraShader
            canvas.save()
            canvas.translate(cx, cy + happyHop)
            canvas.scale(auraPulse, auraPulse)
            canvas.drawCircle(0f, 0f, radius, auraPaint)
            canvas.restore()
            auraPaint.shader = null
        }

        // Vector XP Evolution Aura Ring (zero allocations, reflects progress to next Lv form)
        if (xpProgressFrac > 0.01f && !isSleepingTucked) {
            val ringR = radius * 0.99f
            orbArcRect.set(cx - ringR, cy + happyHop - ringR, cx + ringR, cy + happyHop + ringR)
            rimPaint.strokeWidth = dpF(1.6f)
            rimPaint.color = (auraColor and 0x00FFFFFF) or 0x38000000
            canvas.drawArc(orbArcRect, 0f, 360f, false, rimPaint)
            rimPaint.color = (auraColor and 0x00FFFFFF) or 0xCC000000.toInt()
            canvas.drawArc(orbArcRect, -90f, 360f * xpProgressFrac, false, rimPaint)
        }

        val outerSave = canvas.save()
        canvas.translate(cx, baseY)
        canvas.scale(sx, sy)
        canvas.skew(tiltSkew, 0f)
        canvas.translate(-cx, -baseY)

        // LAYER 1: Distinct procedural silhouette per evolution form (top headroom reserves 24% radius for sprout/antennae/ears)
        val topY = when (evolutionForm) {
            SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> cy - radius * 0.72f
            SlimeEvolutionManager.SlimeForm.ANIME_L3 -> cy - radius * 0.70f
            else -> cy - radius * 0.72f
        }
        val bottomY = cy + radius * 0.80f
        val wHalf = when (evolutionForm) {
            SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> radius * 0.86f
            SlimeEvolutionManager.SlimeForm.ANIME_L3 -> radius * 0.90f
            else -> radius * 0.94f
        }
        val wobbleTop = if (animating && !isSleepy) sin(phase * 1.5f) * radius * 0.025f * amp else 0f
        slimePath.reset()
        when (evolutionForm) {
            SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> {
                // Crisp beveled tactical dome
                slimePath.moveTo(cx + wobbleTop * 0.6f, topY)
                slimePath.cubicTo(cx + wHalf * 0.58f, topY, cx + wHalf * 0.95f, topY + radius * 0.34f, cx + wHalf, cy + radius * 0.10f)
                slimePath.cubicTo(cx + wHalf * 0.96f, bottomY - radius * 0.04f, cx + wHalf * 0.50f, bottomY, cx, bottomY)
                slimePath.cubicTo(cx - wHalf * 0.50f, bottomY, cx - wHalf * 0.96f, bottomY - radius * 0.04f, cx - wHalf, cy + radius * 0.10f)
                slimePath.cubicTo(cx - wHalf * 0.95f, topY + radius * 0.34f, cx - wHalf * 0.58f, topY, cx + wobbleTop * 0.6f, topY)
            }
            SlimeEvolutionManager.SlimeForm.ANIME_L3 -> {
                // Sleek dome + twin translucent cat-ear/winglet tufts integrated into contour
                slimePath.moveTo(cx + wobbleTop, topY + radius * 0.06f)
                slimePath.cubicTo(cx + wHalf * 0.25f, topY + radius * 0.05f, cx + wHalf * 0.42f, topY - radius * 0.16f, cx + wHalf * 0.58f, topY - radius * 0.15f)
                slimePath.cubicTo(cx + wHalf * 0.72f, topY - radius * 0.14f, cx + wHalf * 0.84f, cy - radius * 0.20f, cx + wHalf, cy + radius * 0.18f)
                slimePath.cubicTo(cx + wHalf * 0.94f, bottomY + radius * 0.04f, cx + wHalf * 0.44f, bottomY, cx, bottomY)
                slimePath.cubicTo(cx - wHalf * 0.44f, bottomY, cx - wHalf * 0.94f, bottomY + radius * 0.04f, cx - wHalf, cy + radius * 0.18f)
                slimePath.cubicTo(cx - wHalf * 0.84f, cy - radius * 0.20f, cx - wHalf * 0.72f, topY - radius * 0.14f, cx - wHalf * 0.58f, topY - radius * 0.15f)
                slimePath.cubicTo(cx - wHalf * 0.42f, topY - radius * 0.16f, cx - wHalf * 0.25f, topY + radius * 0.05f, cx + wobbleTop, topY + radius * 0.06f)
            }
            else -> {
                // Lv.1 Playful soft pillowy dome with chubby cheeks
                slimePath.moveTo(cx + wobbleTop, topY)
                slimePath.cubicTo(cx + wHalf * 0.62f, topY, cx + wHalf, cy - radius * 0.02f, cx + wHalf * 0.97f, cy + radius * 0.44f)
                slimePath.cubicTo(cx + wHalf * 0.92f, bottomY + radius * 0.06f, cx + wHalf * 0.44f, bottomY, cx, bottomY)
                slimePath.cubicTo(cx - wHalf * 0.44f, bottomY, cx - wHalf * 0.92f, bottomY + radius * 0.06f, cx - wHalf * 0.97f, cy + radius * 0.44f)
                slimePath.cubicTo(cx - wHalf, cy - radius * 0.02f, cx - wHalf * 0.62f, topY, cx + wobbleTop, topY)
            }
        }
        slimePath.close()

        // Clip all internal jelly layers strictly inside bodyPath
        val clipSave = canvas.save()
        canvas.clipPath(slimePath)

        // LAYER 2: Cached Fresnel Jelly Body (~35% alpha center -> ~85% alpha edge)
        val fresnelShader = ensureFresnelShader(cx, cy, radius, c1, c2)
        if (fresnelShader != null) {
            fillPaint.shader = fresnelShader
            canvas.drawPath(slimePath, fillPaint)
            fillPaint.shader = null
        }

        // LAYER 3: Lagged Internal "Brain Core" (~28% radius)
        val coreBaseR = radius * 0.28f
        val tokenScale = 1f + tokenPulseEnergy * 0.22f +
            if ((currentMood == SlimeMood.THINKING || brainThinking) && animating) {
                0.08f * (0.5f + 0.5f * sin(phase * 2.2f))
            } else 0f
        val coreX = cx + coreOffsetX
        val coreY = cy + radius * 0.12f + coreOffsetY

        if (isCoreHollowRing()) {
            coreRingPaint.color = (coreColor and 0x00FFFFFF) or 0xA6000000.toInt()
            coreRingPaint.strokeWidth = max(dpF(1.4f), radius * 0.06f)
            canvas.drawCircle(coreX, coreY, coreBaseR * 0.92f, coreRingPaint)
            coreRingPaint.color = (coreColor and 0x00FFFFFF) or 0x38000000
            coreRingPaint.strokeWidth = max(dpF(3.0f), radius * 0.12f)
            canvas.drawCircle(coreX, coreY, coreBaseR * 0.92f, coreRingPaint)
        } else {
            val coreShader = ensureCoreShader(coreBaseR, coreColor)
            if (coreShader != null) {
                corePaint.shader = coreShader
                canvas.save()
                canvas.translate(coreX, coreY)
                canvas.scale(tokenScale, tokenScale)
                canvas.drawCircle(0f, 0f, coreBaseR * 1.45f, corePaint)
                canvas.restore()
                corePaint.shader = null
            }
        }

        // LAYER 4: 4-7 Suspended Internal Motes (Form + RAG Memory Scaled)
        drawSuspendedMotes(canvas, cx, cy, radius, coreColor, phase, animating)

        // LAYER 4b: Upgraded EATING_MEMORY Emerald Pellet -> Mouth -> Core Drop -> 3 Sparkles
        if (currentMood == SlimeMood.EATING_MEMORY) {
            drawFeedingPelletSequence(canvas, cx, cy, radius, coreX, coreY, eatProg)
        }

        // LAYER 5: Bottom Inner Bounce Caustic + Wet Top-Left Specular Crescent + Pinpoint Glare
        val causticColor = if (isCoreHollowRing()) c1 else coreColor
        val causticShader = ensureCausticShader(radius, causticColor)
        if (causticShader != null) {
            causticPaint.shader = causticShader
            canvas.save()
            canvas.translate(cx - coreOffsetX * 0.35f, bottomY - radius * 0.16f)
            canvas.scale(1.25f, 0.52f)
            canvas.drawCircle(0f, 0f, radius * 0.62f, causticPaint)
            canvas.restore()
            causticPaint.shader = null
        }

        glossPaint.color = Color.parseColor("#D6FFFFFF")
        glossPaint.strokeWidth = max(dpF(2.0f), radius * 0.095f)
        rectTmp.set(cx - wHalf * 0.62f, topY + radius * 0.16f, cx + wHalf * 0.42f, cy + radius * 0.34f)
        canvas.drawArc(rectTmp, 206f, 56f, false, glossPaint)

        whitePaint.alpha = 225
        canvas.drawCircle(cx - wHalf * 0.49f, cy - radius * 0.02f, max(dpF(1.3f), radius * 0.058f), whitePaint)
        whitePaint.alpha = 255

        // LAYER 6: 3D Parallax Face (offset forward opposite the lagging Brain Core)
        val faceParallaxX = when {
            petActive -> petNormX * radius * 0.08f
            currentMood == SlimeMood.DRAG_CURIOUS -> (dragVelX / 30f).coerceIn(-1f, 1f) * radius * 0.11f
            else -> (-coreOffsetX * 0.45f).coerceIn(-radius * 0.09f, radius * 0.09f)
        }
        val faceParallaxY = when {
            petActive -> petNormY * radius * 0.06f
            currentMood == SlimeMood.DRAG_CURIOUS -> (dragVelY / 30f).coerceIn(-1f, 1f) * radius * 0.08f
            else -> (-coreOffsetY * 0.45f).coerceIn(-radius * 0.07f, radius * 0.07f)
        }
        val faceCx = cx + faceParallaxX
        val faceCy = cy + faceParallaxY

        // Subtle blush ovals (stronger in HAPPY / EATING_MEMORY / petted states)
        val showStrongBlush = currentMood == SlimeMood.HAPPY || currentMood == SlimeMood.EATING_MEMORY || isPetted
        if (showStrongBlush || evolutionForm != SlimeEvolutionManager.SlimeForm.UTILITY_L2) {
            blushPaint.alpha = if (showStrongBlush) 145 else 78
            val blushRx = radius * 0.135f
            val blushRy = radius * 0.078f
            val blushY = faceCy + radius * 0.22f
            rectTmp.set(faceCx - radius * 0.41f - blushRx, blushY - blushRy, faceCx - radius * 0.41f + blushRx, blushY + blushRy)
            canvas.drawOval(rectTmp, blushPaint)
            rectTmp.set(faceCx + radius * 0.41f - blushRx, blushY - blushRy, faceCx + radius * 0.41f + blushRx, blushY + blushRy)
            canvas.drawOval(rectTmp, blushPaint)
        }

        val isBlinking = nowMs < blinkEndMs
        val eyeY = faceCy + radius * 0.04f
        val eyeSep = radius * 0.27f
        val eyeW = radius * 0.105f
        val eyeH = radius * 0.175f

        when {
            currentMood == SlimeMood.HAPPY || isPetted -> {
                // ^ ^ curved happy/petted eyes + compact ‿ micro-mouth
                strokePaint.color = COLOR_FACE_INK
                strokePaint.strokeWidth = max(dpF(1.65f), radius * 0.082f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                rectTmp.set(faceCx - eyeSep - eyeW, eyeY - eyeW * 0.5f, faceCx - eyeSep + eyeW, eyeY + eyeW * 1.1f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                rectTmp.set(faceCx + eyeSep - eyeW, eyeY - eyeW * 0.5f, faceCx + eyeSep + eyeW, eyeY + eyeW * 1.1f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                rectTmp.set(faceCx - radius * 0.11f, faceCy + radius * 0.21f, faceCx + radius * 0.11f, faceCy + radius * 0.34f)
                canvas.drawArc(rectTmp, 20f, 140f, false, strokePaint)
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            currentMood == SlimeMood.EATING_MEMORY -> {
                // Wide curious eyes + round 'o' gulp mouth
                rectTmp.set(faceCx - eyeSep - eyeW, eyeY - eyeH * 0.9f, faceCx - eyeSep + eyeW, eyeY + eyeH * 0.9f)
                canvas.drawOval(rectTmp, eyePaint)
                rectTmp.set(faceCx + eyeSep - eyeW, eyeY - eyeH * 0.9f, faceCx + eyeSep + eyeW, eyeY + eyeH * 0.9f)
                canvas.drawOval(rectTmp, eyePaint)
                val mouthR = radius * (0.115f + eatSquish * 0.25f)
                canvas.drawCircle(faceCx, faceCy + radius * 0.29f, mouthR, eyePaint)
                canvas.drawCircle(faceCx - eyeSep - eyeW * 0.2f, eyeY - eyeH * 0.3f, max(dpF(1.25f), radius * 0.044f), whitePaint)
                canvas.drawCircle(faceCx + eyeSep - eyeW * 0.2f, eyeY - eyeH * 0.3f, max(dpF(1.25f), radius * 0.044f), whitePaint)
            }
            currentMood == SlimeMood.DIZZY_ERROR -> {
                // Tilted X dizzy eyes + wavy frown
                strokePaint.color = COLOR_FACE_INK
                strokePaint.strokeWidth = max(dpF(1.65f), radius * 0.078f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                val d = eyeW * 0.92f
                canvas.drawLine(faceCx - eyeSep - d, eyeY - d, faceCx - eyeSep + d, eyeY + d, strokePaint)
                canvas.drawLine(faceCx - eyeSep + d, eyeY - d, faceCx - eyeSep - d, eyeY + d, strokePaint)
                canvas.drawLine(faceCx + eyeSep - d, eyeY - d, faceCx + eyeSep + d, eyeY + d, strokePaint)
                canvas.drawLine(faceCx + eyeSep + d, eyeY - d, faceCx + eyeSep - d, eyeY + d, strokePaint)
                rectTmp.set(faceCx - radius * 0.12f, faceCy + radius * 0.27f, faceCx + radius * 0.12f, faceCy + radius * 0.39f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            currentMood == SlimeMood.THINKING -> {
                val glanceX = if (animating) cos(phase * 1.6f) * radius * 0.055f else 0f
                val squintH = eyeH * 0.54f
                rectTmp.set(faceCx - eyeSep - eyeW + glanceX, eyeY - squintH, faceCx - eyeSep + eyeW + glanceX, eyeY + squintH)
                canvas.drawRoundRect(rectTmp, dpF(3f), dpF(3f), eyePaint)
                rectTmp.set(faceCx + eyeSep - eyeW + glanceX, eyeY - squintH, faceCx + eyeSep + eyeW + glanceX, eyeY + squintH)
                canvas.drawRoundRect(rectTmp, dpF(3f), dpF(3f), eyePaint)
                canvas.drawCircle(faceCx + radius * 0.03f, faceCy + radius * 0.27f, max(dpF(1.35f), radius * 0.044f), eyePaint)
            }
            isSleepy || isBlinking -> {
                val winkRightOnly = !isSleepy && evolutionForm == SlimeEvolutionManager.SlimeForm.ANIME_L3 && ((nowMs / 350L) % 3L == 0L)
                strokePaint.color = COLOR_FACE_INK
                strokePaint.strokeWidth = max(dpF(1.55f), radius * 0.074f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                if (winkRightOnly) {
                    // ANIME_L3 occasional cute left-eye open + right-eye wink
                    rectTmp.set(faceCx - eyeSep - eyeW, eyeY - eyeH, faceCx - eyeSep + eyeW, eyeY + eyeH)
                    canvas.drawOval(rectTmp, eyePaint)
                    canvas.drawCircle(faceCx - eyeSep - eyeW * 0.25f, eyeY - eyeH * 0.36f, max(dpF(1.25f), radius * 0.046f), whitePaint)
                    canvas.drawCircle(faceCx - eyeSep + eyeW * 0.22f, eyeY + eyeH * 0.34f, max(dpF(0.9f), radius * 0.028f), whitePaint)
                    rectTmp.set(faceCx + eyeSep - eyeW, eyeY - eyeW * 0.4f, faceCx + eyeSep + eyeW, eyeY + eyeW * 0.8f)
                    canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                } else if (currentMood == SlimeMood.SLEEPY && !isSleepingTucked) {
                    rectTmp.set(faceCx - eyeSep - eyeW, eyeY - eyeW * 0.4f, faceCx - eyeSep + eyeW, eyeY + eyeW * 0.8f)
                    canvas.drawArc(rectTmp, 15f, 150f, false, strokePaint)
                    rectTmp.set(faceCx + eyeSep - eyeW, eyeY - eyeW * 0.4f, faceCx + eyeSep + eyeW, eyeY + eyeW * 0.8f)
                    canvas.drawArc(rectTmp, 15f, 150f, false, strokePaint)
                } else {
                    canvas.drawLine(faceCx - eyeSep - eyeW, eyeY, faceCx - eyeSep + eyeW, eyeY, strokePaint)
                    canvas.drawLine(faceCx + eyeSep - eyeW, eyeY, faceCx + eyeSep + eyeW, eyeY, strokePaint)
                }
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            else -> {
                // IDLE_PEEK or DRAG_CURIOUS: 3D parallax eyes + compact micro-mouth ('w' or '‿')
                rectTmp.set(faceCx - eyeSep - eyeW, eyeY - eyeH, faceCx - eyeSep + eyeW, eyeY + eyeH)
                canvas.drawOval(rectTmp, eyePaint)
                rectTmp.set(faceCx + eyeSep - eyeW, eyeY - eyeH, faceCx + eyeSep + eyeW, eyeY + eyeH)
                canvas.drawOval(rectTmp, eyePaint)

                val sparkleR = max(dpF(1.25f), radius * 0.046f)
                canvas.drawCircle(faceCx - eyeSep - eyeW * 0.25f, eyeY - eyeH * 0.36f, sparkleR, whitePaint)
                canvas.drawCircle(faceCx + eyeSep - eyeW * 0.25f, eyeY - eyeH * 0.36f, sparkleR, whitePaint)

                if (evolutionForm == SlimeEvolutionManager.SlimeForm.ANIME_L3) {
                    val miniR = max(dpF(0.95f), radius * 0.032f)
                    canvas.drawCircle(faceCx - eyeSep + eyeW * 0.24f, eyeY + eyeH * 0.34f, miniR, whitePaint)
                    canvas.drawCircle(faceCx + eyeSep + eyeW * 0.24f, eyeY + eyeH * 0.34f, miniR, whitePaint)
                }

                // Compact micro-mouth: playful 'w' for Lv.1/Lv.3, clean '‿' for Lv.2 Utility
                strokePaint.color = COLOR_FACE_INK
                strokePaint.strokeWidth = max(dpF(1.25f), radius * 0.056f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                if (evolutionForm == SlimeEvolutionManager.SlimeForm.UTILITY_L2) {
                    rectTmp.set(faceCx - radius * 0.085f, faceCy + radius * 0.22f, faceCx + radius * 0.085f, faceCy + radius * 0.31f)
                    canvas.drawArc(rectTmp, 22f, 136f, false, strokePaint)
                } else {
                    val my = faceCy + radius * 0.255f
                    val mw = radius * 0.085f
                    val mh = radius * 0.045f
                    mouthPath.reset()
                    mouthPath.moveTo(faceCx - mw, my)
                    mouthPath.quadTo(faceCx - mw * 0.5f, my + mh * 1.45f, faceCx, my + mh * 0.25f)
                    mouthPath.quadTo(faceCx + mw * 0.5f, my + mh * 1.45f, faceCx + mw, my)
                    canvas.drawPath(mouthPath, strokePaint)
                }
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
        }

        // Lv.2 Utility translucent cyber brow visor strip + sweeping scan glint
        if (evolutionForm == SlimeEvolutionManager.SlimeForm.UTILITY_L2 && !isSleepingTucked) {
            val visorL = faceCx - eyeSep - eyeW * 1.65f
            val visorR = faceCx + eyeSep + eyeW * 1.65f
            val visorT = eyeY - eyeH * 1.25f
            val visorB = eyeY + eyeH * 0.92f
            rectTmp.set(visorL, visorT, visorR, visorB)
            pelletPaint.color = Color.argb(66, 0, 229, 255)
            canvas.drawRoundRect(rectTmp, dpF(5f), dpF(5f), pelletPaint)
            strokePaint.color = Color.argb(180, 0, 229, 255)
            strokePaint.strokeWidth = max(dpF(1.1f), radius * 0.040f)
            canvas.drawRoundRect(rectTmp, dpF(5f), dpF(5f), strokePaint)
            if (animating) {
                val scanT = (0.5f + 0.5f * sin(phase * 1.5f)).coerceIn(0.08f, 0.92f)
                val scanX = visorL + (visorR - visorL) * scanT
                strokePaint.color = Color.argb(190, 255, 255, 255)
                strokePaint.strokeWidth = max(dpF(1.1f), radius * 0.036f)
                canvas.drawLine(scanX, visorT + dpF(1f), scanX, visorB - dpF(1f), strokePaint)
            }
        }

        // Exit clipPath(bodyPath) BEFORE drawing the rim stroke & form crown accessories
        canvas.restoreToCount(clipSave)

        // Guard #1: Unclipped 1.5dp translucent inner rim stroke drawn AFTER canvas.restore() to mask clipPath edge aliasing
        rimPaint.color = when {
            currentMood == SlimeMood.THINKING || brainThinking -> Color.parseColor("#D8A78BFA")
            currentMood == SlimeMood.DIZZY_ERROR -> Color.parseColor("#E6F59E0B")
            evolutionForm == SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> Color.parseColor("#D800E5FF")
            evolutionForm == SlimeEvolutionManager.SlimeForm.ANIME_L3 -> Color.parseColor("#D8C4B5FD")
            else -> Color.parseColor("#BDFFFFFF")
        }
        rimPaint.strokeWidth = dpF(1.5f)
        canvas.drawPath(slimePath, rimPaint)

        // LAYER 7: Form-distinct crown accessories & sleepy Zz micro-glyphs (zero-allocation)
        drawEvolutionFormAccessories(canvas, cx, cy, radius, topY, wHalf, c1, wobbleTop, phase, animating, isSleepy)

        // v6.0 Proactive Hardware Salience visual cues (zero allocations, respects sleep/zero-motion)
        drawSlimeHardwareSensorCues(canvas, cx, cy, radius, topY, wHalf, phase, animating, nowMs)

        canvas.restoreToCount(outerSave)

        // Unsquashed Celebration expanding ring & 5 rising 4-point stars on evolution/level-up test
        if (celebRem > 0L) {
            drawEvolutionCelebrationOverlay(canvas, cx, cy, radius, celebProg)
        }
    }

    private fun drawEvolutionFormAccessories(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        topY: Float,
        wHalf: Float,
        c1: Int,
        wobbleTop: Float,
        phase: Float,
        animating: Boolean,
        isSleepy: Boolean
    ) {
        when (evolutionForm) {
            SlimeEvolutionManager.SlimeForm.PLAYFUL_L1 -> {
                // Spring-coupled bouncing jelly sprout (ahoge) + droplet leaf
                val rootX = cx + wobbleTop
                val rootY = topY + radius * 0.02f
                val swayX = (wobbleTop * 1.45f) + (coreOffsetX * 0.50f) + if (animating && !isSleepy) sin(phase * 1.5f) * radius * 0.05f else 0f
                val tipX = rootX + swayX
                val tipY = topY - radius * 0.21f + (squishSpring * radius * 0.14f)
                strokePaint.color = (c1 and 0x00FFFFFF) or 0xE6000000.toInt()
                strokePaint.strokeWidth = max(dpF(1.8f), radius * 0.072f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                accentPath.reset()
                accentPath.moveTo(rootX, rootY)
                accentPath.quadTo(rootX + swayX * 0.25f, topY - radius * 0.12f, tipX, tipY)
                canvas.drawPath(accentPath, strokePaint)
                // Tiny jelly droplet leaf on tip
                pelletPaint.color = COLOR_READY_CYAN
                canvas.save()
                canvas.translate(tipX, tipY)
                canvas.rotate(18f + (swayX * 1.4f).coerceIn(-25f, 25f))
                rectTmp.set(0f, -radius * 0.055f, radius * 0.135f, radius * 0.055f)
                canvas.drawOval(rectTmp, pelletPaint)
                canvas.restore()
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> {
                // Twin glowing cyan HUD antennae above crown temples
                val antSpan = wHalf * 0.42f
                val antH = radius * 0.19f
                val nodeR = max(dpF(2.0f), radius * 0.070f)
                strokePaint.color = COLOR_READY_CYAN
                strokePaint.strokeWidth = max(dpF(1.5f), radius * 0.054f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                val lx0 = cx - antSpan
                val ly0 = topY + radius * 0.10f
                val lx1 = cx - antSpan * 1.24f
                val ly1 = topY - antH
                val rx0 = cx + antSpan
                val ry0 = topY + radius * 0.10f
                val rx1 = cx + antSpan * 1.24f
                val ry1 = topY - antH
                canvas.drawLine(lx0, ly0, lx1, ly1, strokePaint)
                canvas.drawLine(rx0, ry0, rx1, ry1, strokePaint)
                pelletPaint.color = COLOR_READY_CYAN
                canvas.drawCircle(lx1, ly1, nodeR, pelletPaint)
                canvas.drawCircle(rx1, ry1, nodeR, pelletPaint)
                whitePaint.alpha = 215
                canvas.drawCircle(lx1, ly1, nodeR * 0.45f, whitePaint)
                canvas.drawCircle(rx1, ry1, nodeR * 0.45f, whitePaint)
                whitePaint.alpha = 255
                strokePaint.strokeCap = Paint.Cap.BUTT
            }
            SlimeEvolutionManager.SlimeForm.ANIME_L3 -> {
                // Floating 4-point star halo above crown
                val haloBob = if (animating && !isSleepy) sin(phase * 1.3f) * radius * 0.032f else 0f
                val hx = cx + wobbleTop * 0.5f
                val hy = topY - radius * 0.16f + haloBob
                val outer = max(dpF(4.0f), radius * 0.155f)
                val inner = outer * 0.34f
                pelletPaint.color = COLOR_TRACE_VIOLET
                canvas.drawCircle(hx, hy, outer * 0.85f, pelletPaint.apply { alpha = 70 })
                pelletPaint.alpha = 255
                accentPath.reset()
                accentPath.moveTo(hx, hy - outer)
                accentPath.lineTo(hx + inner, hy - inner)
                accentPath.lineTo(hx + outer, hy)
                accentPath.lineTo(hx + inner, hy + inner)
                accentPath.lineTo(hx, hy + outer)
                accentPath.lineTo(hx - inner, hy + inner)
                accentPath.lineTo(hx - outer, hy)
                accentPath.lineTo(hx - inner, hy - inner)
                accentPath.close()
                canvas.drawPath(accentPath, whitePaint)
            }
        }

        // Floating 'Z z' stroke micro-glyphs when Sleepy (zero DrawText alloc)
        if (isSleepy) {
            strokePaint.color = Color.argb(215, 226, 232, 240)
            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.strokeJoin = Paint.Join.ROUND
            val z1x = cx + wHalf * 0.48f
            val z1y = topY - radius * 0.06f
            val z1s = max(dpF(3.5f), radius * 0.11f)
            strokePaint.strokeWidth = max(dpF(1.3f), radius * 0.045f)
            accentPath.reset()
            accentPath.moveTo(z1x - z1s * 0.5f, z1y - z1s * 0.5f)
            accentPath.lineTo(z1x + z1s * 0.5f, z1y - z1s * 0.5f)
            accentPath.lineTo(z1x - z1s * 0.5f, z1y + z1s * 0.5f)
            accentPath.lineTo(z1x + z1s * 0.5f, z1y + z1s * 0.5f)
            canvas.drawPath(accentPath, strokePaint)

            val z2x = cx + wHalf * 0.72f
            val z2y = topY - radius * 0.19f
            val z2s = z1s * 0.72f
            strokePaint.strokeWidth = max(dpF(1.1f), radius * 0.036f)
            accentPath.reset()
            accentPath.moveTo(z2x - z2s * 0.5f, z2y - z2s * 0.5f)
            accentPath.lineTo(z2x + z2s * 0.5f, z2y - z2s * 0.5f)
            accentPath.lineTo(z2x - z2s * 0.5f, z2y + z2s * 0.5f)
            accentPath.lineTo(z2x + z2s * 0.5f, z2y + z2s * 0.5f)
            canvas.drawPath(accentPath, strokePaint)
            strokePaint.strokeCap = Paint.Cap.BUTT
        }
    }

    private fun drawEvolutionCelebrationOverlay(canvas: Canvas, cx: Float, cy: Float, radius: Float, prog: Float) {
        val alpha = ((1f - prog) * 235f).roundToInt().coerceIn(0, 235)
        strokePaint.color = Color.argb(alpha, 0, 229, 255)
        strokePaint.strokeWidth = max(dpF(1.8f), radius * 0.065f * (1f - prog * 0.5f))
        canvas.drawCircle(cx, cy, radius * (0.72f + prog * 0.34f), strokePaint)
        for (i in celebStarAngles.indices) {
            val angle = celebStarAngles[i]
            val dist = radius * (0.38f + prog * 0.60f)
            val sx = cx + cos(angle) * dist
            val sy = cy + sin(angle) * dist - (prog * radius * 0.16f)
            val starR = max(dpF(2.2f), radius * 0.088f * (1f - prog * 0.35f))
            val inner = starR * 0.36f
            pelletPaint.color = Color.argb(alpha, if (i % 2 == 0) 0 else 167, if (i % 2 == 0) 229 else 139, 255)
            accentPath.reset()
            accentPath.moveTo(sx, sy - starR)
            accentPath.lineTo(sx + inner, sy - inner)
            accentPath.lineTo(sx + starR, sy)
            accentPath.lineTo(sx + inner, sy + inner)
            accentPath.lineTo(sx, sy + starR)
            accentPath.lineTo(sx - inner, sy + inner)
            accentPath.lineTo(sx - starR, sy)
            accentPath.lineTo(sx - inner, sy - inner)
            accentPath.close()
            canvas.drawPath(accentPath, pelletPaint)
        }
    }

    private fun drawSlimeHardwareSensorCues(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        topY: Float,
        wHalf: Float,
        phase: Float,
        animating: Boolean,
        nowMs: Long
    ) {
        // 1. Hardware Audio Gear Aura (Bluetooth/wired headphones headband + tiny pulsing wave)
        if (sensorAudioAuraActive && !isSleepingTucked) {
            sensorPaint.style = Paint.Style.STROKE
            sensorPaint.strokeCap = Paint.Cap.ROUND
            sensorPaint.strokeWidth = max(dpF(1.6f), radius * 0.068f)
            sensorPaint.color = COLOR_AUDIO_AURA
            val bandR = radius * 0.98f
            orbArcRect.set(cx - bandR, cy - bandR * 0.92f, cx + bandR, cy + bandR * 0.92f)
            canvas.drawArc(orbArcRect, 206f, 128f, false, sensorPaint)

            // Subtle ear-cup capsules at left & right temples
            sensorPaint.style = Paint.Style.FILL
            sensorPaint.color = COLOR_READY_CYAN
            val cupR = max(dpF(2.0f), radius * 0.105f)
            canvas.drawCircle(cx - wHalf * 0.96f, cy - radius * 0.14f, cupR, sensorPaint)
            canvas.drawCircle(cx + wHalf * 0.96f, cy - radius * 0.14f, cupR, sensorPaint)

            if (nowMs < audioAuraUntilMs && animating) {
                val pulse = 0.5f + 0.5f * sin(phase * 2.5f)
                sensorPaint.style = Paint.Style.STROKE
                sensorPaint.strokeWidth = max(dpF(1.1f), radius * 0.042f)
                sensorPaint.color = Color.argb((75 + (pulse * 125f).roundToInt()).coerceIn(60, 210), 0, 229, 255)
                val waveR = radius * (1.07f + pulse * 0.05f)
                orbArcRect.set(cx - waveR, cy - waveR * 0.92f, cx + waveR, cy + waveR * 0.92f)
                canvas.drawArc(orbArcRect, 224f, 92f, false, sensorPaint)
            }
        }

        // 2. Thermal Sweat Droplet (subtle cyan-white teardrop near top-right cheek)
        if ((sensorThermalSweat || thermalCoolMode) && !isSleepingTucked) {
            val dropX = cx + wHalf * 0.64f
            val dropY = topY + radius * 0.42f
            val dropR = max(dpF(2.0f), radius * 0.092f)
            sweatPath.reset()
            sweatPath.moveTo(dropX, dropY - dropR * 1.45f)
            sweatPath.quadTo(dropX + dropR * 1.15f, dropY + dropR * 0.25f, dropX, dropY + dropR * 1.05f)
            sweatPath.quadTo(dropX - dropR * 1.15f, dropY + dropR * 0.25f, dropX, dropY - dropR * 1.45f)
            sweatPath.close()
            sensorPaint.style = Paint.Style.FILL
            sensorPaint.color = COLOR_SWEAT_DROP
            canvas.drawPath(sweatPath, sensorPaint)
        }

        // 3. Low-Battery Drowsy Warm Amber Crest Dot
        if (sensorLowBatteryDrowsy && !isSleepingTucked) {
            sensorPaint.style = Paint.Style.FILL
            sensorPaint.color = COLOR_COZY_AMBER
            canvas.drawCircle(cx, topY + radius * 0.14f, max(dpF(1.8f), radius * 0.068f), sensorPaint)
        }
    }

    private fun drawSuspendedMotes(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        coreColor: Int,
        phase: Float,
        animating: Boolean
    ) {
        val count = activeMoteCount.coerceIn(4, 7)
        val baseAlpha = (95 + (memoryGlowScale * 85f).roundToInt()).coerceIn(90, 200)
        for (i in 0 until count) {
            val drift = if (animating) phase * moteSpeed[i] else 0f
            val angle = moteBaseAngle[i] + drift
            val rDist = radius * moteRadialFrac[i]
            val bobY = if (animating) sin(phase * 0.85f + motePhaseOffset[i]) * radius * 0.055f else 0f
            val mx = cx + cos(angle) * rDist + coreOffsetX * 0.55f
            val my = cy + sin(angle) * rDist * 0.78f + bobY + coreOffsetY * 0.55f
            val mSize = max(dpF(1.4f), radius * moteSizeFrac[i] * (1f + memoryGlowScale * 0.18f))

            when (evolutionForm) {
                SlimeEvolutionManager.SlimeForm.PLAYFUL_L1 -> {
                    // Lv.1 soft translucent bubbles
                    motePaint.color = Color.argb(baseAlpha, 255, 255, 255)
                    canvas.drawCircle(mx, my, mSize, motePaint)
                    motePaint.color = Color.argb((baseAlpha * 0.55f).roundToInt(), Color.red(coreColor), Color.green(coreColor), Color.blue(coreColor))
                    canvas.drawCircle(mx - mSize * 0.25f, my - mSize * 0.25f, mSize * 0.45f, motePaint)
                }
                SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> {
                    // Lv.2 crisp diamond/hex data sparks
                    motePaint.color = Color.argb(
                        (baseAlpha + 25).coerceAtMost(230),
                        if (i % 2 == 0) 0 else 235,
                        if (i % 2 == 0) 229 else 248,
                        255
                    )
                    motePath.reset()
                    motePath.moveTo(mx, my - mSize * 1.25f)
                    motePath.lineTo(mx + mSize * 0.95f, my)
                    motePath.lineTo(mx, my + mSize * 1.25f)
                    motePath.lineTo(mx - mSize * 0.95f, my)
                    motePath.close()
                    canvas.drawPath(motePath, motePaint)
                }
                SlimeEvolutionManager.SlimeForm.ANIME_L3 -> {
                    // Lv.3 shimmering 4-point star-motes
                    val shimmer = if (animating) (0.70f + 0.30f * abs(sin(phase * 1.6f + motePhaseOffset[i]))) else 0.90f
                    motePaint.color = Color.argb((baseAlpha * shimmer + 35f).roundToInt().coerceIn(85, 240), 255, 255, 255)
                    val outer = mSize * 1.45f
                    val inner = mSize * 0.42f
                    motePath.reset()
                    motePath.moveTo(mx, my - outer)
                    motePath.lineTo(mx + inner, my - inner)
                    motePath.lineTo(mx + outer, my)
                    motePath.lineTo(mx + inner, my + inner)
                    motePath.lineTo(mx, my + outer)
                    motePath.lineTo(mx - inner, my + inner)
                    motePath.lineTo(mx - outer, my)
                    motePath.lineTo(mx - inner, my - inner)
                    motePath.close()
                    canvas.drawPath(motePath, motePaint)
                }
            }
        }
    }

    private fun drawFeedingPelletSequence(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        coreX: Float,
        coreY: Float,
        prog: Float
    ) {
        val mouthX = cx
        val mouthY = cy + radius * 0.29f
        when {
            prog < 0.46f -> {
                // Phase 1: Glowing emerald data pellet travels into the 'o' mouth
                val t = (prog / 0.46f).coerceIn(0f, 1f)
                val px = (cx + radius * 0.72f) + (mouthX - (cx + radius * 0.72f)) * t
                val py = (cy - radius * 0.28f) + (mouthY - (cy - radius * 0.28f)) * t - sin(t * PI).toFloat() * radius * 0.18f
                val pr = max(dpF(2.4f), radius * 0.11f * (1f - t * 0.2f))
                pelletPaint.color = COLOR_EMERALD_GLOW
                canvas.drawCircle(px, py, pr * 1.7f, pelletPaint)
                pelletPaint.color = COLOR_EMERALD_CORE
                canvas.drawCircle(px, py, pr, pelletPaint)
            }
            prog < 0.74f -> {
                // Phase 2: Pellet drops from mouth into inner Brain Core
                val t = ((prog - 0.46f) / 0.28f).coerceIn(0f, 1f)
                val px = mouthX + (coreX - mouthX) * t
                val py = mouthY + (coreY - mouthY) * t
                val pr = max(dpF(2.0f), radius * 0.09f * (1f - t * 0.35f))
                pelletPaint.color = COLOR_EMERALD_GLOW
                canvas.drawCircle(px, py, pr * 1.9f, pelletPaint)
                pelletPaint.color = COLOR_EMERALD_CORE
                canvas.drawCircle(px, py, pr, pelletPaint)
            }
            else -> {
                // Phase 3: Bursts into 3 short-lived internal sparkles inside the jelly
                val t = ((prog - 0.74f) / 0.26f).coerceIn(0f, 1f)
                val alpha = ((1f - t) * 235f).roundToInt().coerceIn(0, 235)
                val dist = radius * (0.14f + t * 0.36f)
                val sr = max(dpF(1.6f), radius * 0.068f * (1f - t * 0.4f))
                pelletPaint.color = Color.argb(alpha, 52, 211, 153)
                for (i in 0 until 3) {
                    val sx = coreX + cos(sparkleAngles[i]) * dist
                    val sy = coreY + sin(sparkleAngles[i]) * dist
                    canvas.drawCircle(sx, sy, sr, pelletPaint)
                }
            }
        }
    }

    // Guard #3 & #4: Restored Orbs skins with Calm | Balanced | Lively reactivity & zero onDraw allocations
    private fun drawCyberRing(canvas: Canvas, cx: Float, cy: Float, radius: Float, c1: Int, c2: Int, nowMs: Long) {
        val animating = shouldRunAnimator()
        val spd = speedMultiplier()
        val outerAngle = if (animating) (nowMs * 0.14f * spd) % 360f else 0f
        val innerAngle = if (animating) (360f - ((nowMs * 0.19f * spd) % 360f)) else 45f

        val bgShader = ensureCyberBgShader(cx, cy, radius)
        if (bgShader != null) {
            fillPaint.shader = bgShader
            canvas.drawCircle(cx, cy, radius * 0.90f, fillPaint)
            fillPaint.shader = null
        }

        // Outer clockwise sweep ring
        canvas.save()
        canvas.rotate(outerAngle, cx, cy)
        strokePaint.shader = ensureCyberSweepShader(cx, cy, c1, c2)
        strokePaint.strokeWidth = max(dpF(2.4f), radius * 0.115f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        canvas.drawCircle(cx, cy, radius * 0.85f, strokePaint)
        strokePaint.shader = null
        canvas.restore()

        // Inner counter-rotating dual arcs (Guard #4)
        canvas.save()
        canvas.rotate(innerAngle, cx, cy)
        strokePaint.color = if (currentMood == SlimeMood.THINKING || brainThinking) COLOR_TRACE_VIOLET else c1
        strokePaint.strokeWidth = max(dpF(1.5f), radius * 0.062f)
        strokePaint.strokeCap = Paint.Cap.ROUND
        val innerR = radius * 0.62f
        orbArcRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
        canvas.drawArc(orbArcRect, 18f, 124f, false, strokePaint)
        canvas.drawArc(orbArcRect, 198f, 124f, false, strokePaint)
        strokePaint.strokeCap = Paint.Cap.BUTT
        canvas.restore()

        fillPaint.color = if (currentMood == SlimeMood.THINKING || brainThinking) COLOR_TRACE_VIOLET else c1
        canvas.drawCircle(cx, cy, radius * 0.27f, fillPaint)
    }

    private fun drawPlasmaBlob(canvas: Canvas, cx: Float, cy: Float, radius: Float, c1: Int, c2: Int, nowMs: Long) {
        val animating = shouldRunAnimator()
        val spd = speedMultiplier()
        val amp = amplitudeMultiplier()
        val periodMs = (2050f / spd).roundToInt().coerceAtLeast(680)
        val phase = if (animating) (nowMs % periodMs) / periodMs.toFloat() * (2f * PI.toFloat()) else 0f
        val pulseDelta = if (animating) sin(phase) * 0.055f * amp else 0f
        val r = max(1.5f, radius * (0.89f + pulseDelta))
        val midColor = if (currentMood == SlimeMood.THINKING || brainThinking) COLOR_TRACE_VIOLET else c1

        // Subtle outer plasma aura scaled by reactivity
        val auraShader = ensureAuraShader(radius, midColor)
        if (auraShader != null) {
            auraPaint.shader = auraShader
            canvas.save()
            canvas.translate(cx, cy)
            val auraScale = 1.0f + (if (animating) cos(phase) * 0.04f * amp else 0f)
            canvas.scale(auraScale, auraScale)
            canvas.drawCircle(0f, 0f, radius, auraPaint)
            canvas.restore()
            auraPaint.shader = null
        }

        val plasmaShader = ensurePlasmaShader(cx, cy, r, midColor, c2)
        if (plasmaShader != null) {
            fillPaint.shader = plasmaShader
            canvas.drawCircle(cx, cy, r, fillPaint)
            fillPaint.shader = null
        }
    }

    private fun drawClassicOrb(canvas: Canvas, cx: Float, cy: Float, radius: Float, c1: Int, c2: Int, nowMs: Long) {
        val animating = shouldRunAnimator()
        val spd = speedMultiplier()
        val amp = amplitudeMultiplier()
        val periodMs = (2400f / spd).roundToInt().coerceAtLeast(800)
        val phase = if (animating) (nowMs % periodMs) / periodMs.toFloat() * (2f * PI.toFloat()) else 0f
        val haloScale = if (animating) 0.96f + 0.05f * amp * (0.5f + 0.5f * sin(phase)) else 0.96f
        val topColor = if (currentMood == SlimeMood.THINKING || brainThinking) COLOR_TRACE_VIOLET else c1

        // Guard #4: Reactivity-scaled outer ambient halo pulse
        val auraShader = ensureAuraShader(radius, topColor)
        if (auraShader != null) {
            auraPaint.shader = auraShader
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(haloScale, haloScale)
            canvas.drawCircle(0f, 0f, radius, auraPaint)
            canvas.restore()
            auraPaint.shader = null
        }

        val classicShader = ensureClassicShader(cx, cy, radius, topColor, c2)
        if (classicShader != null) {
            fillPaint.shader = classicShader
            canvas.drawCircle(cx, cy, radius * 0.88f, fillPaint)
            fillPaint.shader = null
        }

        strokePaint.shader = null
        strokePaint.color = Color.parseColor("#B8FFFFFF")
        strokePaint.strokeWidth = dpF(1.35f)
        canvas.drawCircle(cx, cy, radius * 0.86f, strokePaint)
    }

    companion object {
        private val COLOR_READY_CYAN = Color.parseColor("#00E5FF")
        private val COLOR_TRACE_VIOLET = Color.parseColor("#A78BFA")
        private val COLOR_THERMAL_ORANGE = Color.parseColor("#FB923C")
        private val COLOR_COZY_AMBER = Color.parseColor("#D97706")
        private val COLOR_AMBER_ALERT = Color.parseColor("#F59E0B")
        private val COLOR_HOLLOW_SLATE = Color.parseColor("#94A3B8")
        private val COLOR_EMERALD_CORE = Color.parseColor("#10B981")
        private val COLOR_EMERALD_GLOW = Color.parseColor("#6610B981")
        private val COLOR_FACE_INK = Color.parseColor("#0F172A")
        private val COLOR_AUDIO_AURA = Color.parseColor("#D400E5FF")
        private val COLOR_SWEAT_DROP = Color.parseColor("#D8BAE6FD")
        private val COLOR_CYBER_INNER = Color.parseColor("#111827")
        private val COLOR_CYBER_OUTER = Color.parseColor("#05080F")
    }
}
