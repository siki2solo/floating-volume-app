package com.example.floatingvolume.gamehub

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.example.floatingvolume.AppLockManager
import android.media.AudioManager
import com.example.floatingvolume.DeviceAppLockOverlay
import com.example.floatingvolume.OverlayCoordinator
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Crosshair configuration & clamping model (zero Android dependencies for JVM tests).
 */
data class CrosshairConfig(
    val style: CrosshairStyle = CrosshairStyle.CROSS,
    val color: CrosshairColor = CrosshairColor.CYAN,
    val sizeDp: Int = 22,
    val opacityPct: Int = 90,
    val offsetXDp: Int = 0,
    val offsetYDp: Int = 0
) {
    enum class CrosshairStyle(val id: String, val label: String) {
        DOT("dot", "Dot"),
        CROSS("cross", "Cross"),
        CIRCLE_DOT("circle_dot", "Circle"),
        CHEVRON("chevron", "Chevron");

        companion object {
            fun fromId(raw: String?): CrosshairStyle =
                values().firstOrNull { it.id == raw } ?: CROSS
        }
    }

    enum class CrosshairColor(val id: String, val label: String, val hex: String) {
        CYAN("cyan", "Cyan", "#06B6D4"),
        GREEN("green", "Green", "#10B981"),
        RED("red", "Red", "#EF4444"),
        WHITE("white", "White", "#F8FAFC");

        companion object {
            fun fromId(raw: String?): CrosshairColor =
                values().firstOrNull { it.id == raw } ?: CYAN
        }
    }

    fun normalized(): CrosshairConfig = copy(
        sizeDp = sizeDp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP),
        opacityPct = opacityPct.coerceIn(MIN_OPACITY_PCT, MAX_OPACITY_PCT),
        offsetXDp = offsetXDp.coerceIn(-MAX_OFFSET_DP, MAX_OFFSET_DP),
        offsetYDp = offsetYDp.coerceIn(-MAX_OFFSET_DP, MAX_OFFSET_DP)
    )

    fun serialize(): String {
        val n = normalized()
        return "v1|${n.style.id}|${n.color.id}|${n.sizeDp}|${n.opacityPct}|${n.offsetXDp}|${n.offsetYDp}"
    }

    companion object {
        const val MIN_SIZE_DP = 10
        const val MAX_SIZE_DP = 56
        const val MIN_OPACITY_PCT = 20
        const val MAX_OPACITY_PCT = 100
        const val MAX_OFFSET_DP = 160

        fun clampOffsetPx(offsetPx: Int, windowSizePx: Int): Int {
            val maxBound = ((windowSizePx.coerceAtLeast(0)) / 2 - 8).coerceAtLeast(0)
            return offsetPx.coerceIn(-maxBound, maxBound)
        }

        fun deserialize(raw: String?): CrosshairConfig {
            if (raw.isNullOrBlank()) return CrosshairConfig()
            val parts = raw.split("|")
            if (parts.size != 7 || parts[0] != "v1") return CrosshairConfig()
            return CrosshairConfig(
                style = CrosshairStyle.fromId(parts[1]),
                color = CrosshairColor.fromId(parts[2]),
                sizeDp = parts[3].toIntOrNull() ?: 22,
                opacityPct = parts[4].toIntOrNull() ?: 90,
                offsetXDp = parts[5].toIntOrNull() ?: 0,
                offsetYDp = parts[6].toIntOrNull() ?: 0
            ).normalized()
        }
    }
}

/**
 * Process-wide leak-free singleton hosting:
 *  1) Floating Crosshair (non-touchable TYPE_APPLICATION_OVERLAY, Gravity.CENTER + rotation-safe offsets)
 *  2) Transparent Touch-Lock overlay (optional OLED-black dim, 2s hold corner unlock ring,
 *     Predictive Back API 33+ + dispatchKeyEvent Back fallback on all APIs, ACTION_SCREEN_OFF dismiss)
 *
 * Strictly stores applicationContext ONLY (never an Activity reference).
 */
object CrosshairOverlayController {

    const val PREFS_NAME = "ferrite_game_hub"
    const val KEY_CROSSHAIR_CONFIG = "crosshair_config"
    const val KEY_TOUCH_LOCK_OLED_DIM = "touch_lock_oled_dim"
    private const val UNLOCK_HOLD_MS = 2_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateListeners = LinkedHashSet<() -> Unit>()

    private var appContextRef: Context? = null
    private var crosshairView: CrosshairCanvasView? = null
    private var crosshairParams: WindowManager.LayoutParams? = null
    private var touchLockView: TouchLockOverlayView? = null
    private var touchLockParams: WindowManager.LayoutParams? = null

    private var componentCallbacksRegistered = false
    private var shieldListenerRegistered = false
    private var screenOffReceiverRegistered = false
    private var hiddenForShield = false
    private var hiddenForCapture = false
    private var captureListenerRegistered = false
    private var oledDimEnabled = false

    private val shieldVisibilityListener: (Boolean) -> Unit = { active ->
        mainHandler.post {
            hiddenForShield = active
            applyOverlayVisibilityForShield()
        }
    }

    private val captureHideListener: (Boolean) -> Unit = { hiding ->
        mainHandler.post {
            hiddenForCapture = hiding
            applyOverlayVisibilityForShield()
        }
    }

    private val componentCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            mainHandler.post {
                reapplyCrosshairBoundsAndOffset()
                reapplyTouchLockLayout()
            }
        }

        override fun onLowMemory() = Unit
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                mainHandler.post {
                    hideTouchLockInternal()
                }
            }
        }
    }

    fun addStateListener(listener: () -> Unit) {
        synchronized(stateListeners) { stateListeners.add(listener) }
    }

    fun removeStateListener(listener: () -> Unit) {
        synchronized(stateListeners) { stateListeners.remove(listener) }
    }

    private fun notifyStateChanged() {
        val copy = synchronized(stateListeners) { stateListeners.toList() }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            copy.forEach { runCatching { it() } }
        } else {
            mainHandler.post { copy.forEach { runCatching { it() } } }
        }
    }

    fun isCrosshairActive(): Boolean = crosshairView != null
    fun isTouchLockActive(): Boolean = touchLockView != null

    fun loadConfig(context: Context): CrosshairConfig {
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return CrosshairConfig.deserialize(sp.getString(KEY_CROSSHAIR_CONFIG, null))
    }

    fun saveConfig(context: Context, config: CrosshairConfig) {
        val norm = config.normalized()
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CROSSHAIR_CONFIG, norm.serialize())
            .apply()
        mainHandler.post {
            crosshairView?.updateConfig(norm)
            reapplyCrosshairBoundsAndOffset()
        }
    }

    fun isOledDimEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TOUCH_LOCK_OLED_DIM, false)
    }

    fun setOledDimEnabled(context: Context, enabled: Boolean) {
        oledDimEnabled = enabled
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TOUCH_LOCK_OLED_DIM, enabled)
            .apply()
        mainHandler.post {
            touchLockView?.setOledDim(enabled)
        }
    }

    fun canDrawOverlays(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context.applicationContext)
    }

    fun toggleCrosshair(context: Context): Boolean {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        return if (crosshairView != null) {
            hideCrosshair(appCtx)
            false
        } else {
            showCrosshair(appCtx)
        }
    }

    fun showCrosshair(context: Context): Boolean {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        if (AppLockManager.isDuressSessionActive()) return false
        if (!canDrawOverlays(appCtx)) return false

        val cfg = loadConfig(appCtx)
        ensureMain {
            if (crosshairView != null) {
                crosshairView?.updateConfig(cfg)
                reapplyCrosshairBoundsAndOffset()
                notifyStateChanged()
                return@ensureMain
            }
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@ensureMain
            val sizePx = computeCrosshairWindowSizePx(appCtx, cfg)
            val lp = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val view = CrosshairCanvasView(appCtx, cfg) {
                reapplyCrosshairBoundsAndOffset()
            }
            val bounds = queryWindowSizePx(wm)
            lp.x = CrosshairConfig.clampOffsetPx(dpToPx(appCtx, cfg.offsetXDp), bounds.x)
            lp.y = CrosshairConfig.clampOffsetPx(dpToPx(appCtx, cfg.offsetYDp), bounds.y)

            hiddenForShield = DeviceAppLockOverlay.isShieldOrAudioGuardActive()
            view.visibility = if (hiddenForShield) View.GONE else View.VISIBLE

            val added = try {
                wm.addView(view, lp)
                true
            } catch (_: Exception) {
                false
            }
            if (added) {
                crosshairView = view
                crosshairParams = lp
                ensureSystemObservers(appCtx)
                notifyStateChanged()
            }
        }
        return true
    }

    fun hideCrosshair(@Suppress("UNUSED_PARAMETER") context: Context? = null) {
        ensureMain {
            val view = crosshairView
            crosshairView = null
            crosshairParams = null
            if (view != null) {
                safeRemoveOverlayView(appContextRef, view)
            }
            releaseObserversIfIdle()
            notifyStateChanged()
        }
    }

    fun toggleTouchLock(context: Context): Boolean {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        return if (touchLockView != null) {
            hideTouchLock()
            false
        } else {
            showTouchLock(appCtx)
        }
    }

    fun showTouchLock(context: Context, dimOverride: Boolean? = null): Boolean {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        if (AppLockManager.isDuressSessionActive()) return false
        val audioMgr = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val pauseReason = OverlayCoordinator.shouldAutoPauseTouchLock(
            isAuthOrShieldActive = DeviceAppLockOverlay.isShieldOrAudioGuardActive(),
            isScreenOff = false,
            audioMode = audioMgr?.mode ?: AudioManager.MODE_NORMAL,
            canDrawOverlays = canDrawOverlays(appCtx)
        )
        if (pauseReason != null) return false

        oledDimEnabled = dimOverride ?: isOledDimEnabled(appCtx)
        ensureMain {
            if (touchLockView != null) {
                touchLockView?.setOledDim(oledDimEnabled)
                notifyStateChanged()
                return@ensureMain
            }
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@ensureMain
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val view = TouchLockOverlayView(
                context = appCtx,
                oledDim = oledDimEnabled,
                onRequestUnlock = { hideTouchLockInternal() }
            )
            hiddenForShield = DeviceAppLockOverlay.isShieldOrAudioGuardActive()
            view.visibility = if (hiddenForShield) View.GONE else View.VISIBLE

            val added = try {
                wm.addView(view, lp)
                true
            } catch (_: Exception) {
                false
            }
            if (added) {
                touchLockView = view
                touchLockParams = lp
                registerScreenOffReceiver(appCtx)
                ensureSystemObservers(appCtx)
                notifyStateChanged()
            }
        }
        return true
    }

    fun hideTouchLock() {
        ensureMain { hideTouchLockInternal() }
    }

    /**
     * Dismisses an already-running Touch-Lock immediately when an auth gate,
     * lock overlay, screen-off, or active voice call mode is detected.
     */
    fun autoPauseIfBlocked(context: Context): Boolean {
        val appCtx = context.applicationContext
        val audioMgr = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val pauseReason = OverlayCoordinator.shouldAutoPauseTouchLock(
            isAuthOrShieldActive = DeviceAppLockOverlay.isShieldOrAudioGuardActive(),
            isScreenOff = false,
            audioMode = audioMgr?.mode ?: AudioManager.MODE_NORMAL,
            canDrawOverlays = canDrawOverlays(appCtx)
        )
        if (pauseReason != null || AppLockManager.isDuressSessionActive()) {
            hideTouchLock()
            return true
        }
        return false
    }

    fun hideAllForDuressOrShutdown() {
        ensureMain {
            hideTouchLockInternal()
            val view = crosshairView
            crosshairView = null
            crosshairParams = null
            if (view != null) {
                safeRemoveOverlayView(appContextRef, view)
            }
            releaseObserversIfIdle()
            notifyStateChanged()
        }
    }

    private fun hideTouchLockInternal() {
        val view = touchLockView
        touchLockView = null
        touchLockParams = null
        if (view != null) {
            view.release()
            safeRemoveOverlayView(appContextRef, view)
        }
        unregisterScreenOffReceiver()
        releaseObserversIfIdle()
        notifyStateChanged()
    }

    private fun applyOverlayVisibilityForShield() {
        val vis = if (hiddenForShield || hiddenForCapture) View.GONE else View.VISIBLE
        crosshairView?.visibility = vis
        touchLockView?.visibility = vis
    }

    private fun reapplyCrosshairBoundsAndOffset() {
        val appCtx = appContextRef ?: return
        val view = crosshairView ?: return
        val lp = crosshairParams ?: return
        if (!view.isAttachedToWindow) return
        val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val cfg = view.currentConfig()
        val sizePx = computeCrosshairWindowSizePx(appCtx, cfg)
        val bounds = queryWindowSizePx(wm)
        lp.width = sizePx
        lp.height = sizePx
        lp.gravity = Gravity.CENTER
        lp.x = CrosshairConfig.clampOffsetPx(dpToPx(appCtx, cfg.offsetXDp), bounds.x)
        lp.y = CrosshairConfig.clampOffsetPx(dpToPx(appCtx, cfg.offsetYDp), bounds.y)
        try {
            wm.updateViewLayout(view, lp)
        } catch (_: Exception) {}
    }

    private fun reapplyTouchLockLayout() {
        val appCtx = appContextRef ?: return
        val view = touchLockView ?: return
        val lp = touchLockParams ?: return
        if (!view.isAttachedToWindow) return
        val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        try {
            wm.updateViewLayout(view, lp)
        } catch (_: Exception) {}
        view.requestLayout()
    }

    private fun ensureSystemObservers(appCtx: Context) {
        if (!componentCallbacksRegistered) {
            runCatching {
                appCtx.registerComponentCallbacks(componentCallbacks)
                componentCallbacksRegistered = true
            }
        }
        if (!shieldListenerRegistered) {
            DeviceAppLockOverlay.addShieldVisibilityListener(shieldVisibilityListener)
            shieldListenerRegistered = true
        }
        if (!captureListenerRegistered) {
            OverlayCoordinator.addCaptureHideListener(captureHideListener)
            captureListenerRegistered = true
        }
    }

    private fun releaseObserversIfIdle() {
        if (crosshairView != null || touchLockView != null) return
        val appCtx = appContextRef
        if (componentCallbacksRegistered && appCtx != null) {
            runCatching { appCtx.unregisterComponentCallbacks(componentCallbacks) }
            componentCallbacksRegistered = false
        }
        if (shieldListenerRegistered) {
            DeviceAppLockOverlay.removeShieldVisibilityListener(shieldVisibilityListener)
            shieldListenerRegistered = false
        }
        if (captureListenerRegistered) {
            OverlayCoordinator.removeCaptureHideListener(captureHideListener)
            captureListenerRegistered = false
        }
    }

    private fun registerScreenOffReceiver(appCtx: Context) {
        if (screenOffReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appCtx.registerReceiver(screenOffReceiver, filter)
            }
            screenOffReceiverRegistered = true
        }
    }

    private fun unregisterScreenOffReceiver() {
        if (!screenOffReceiverRegistered) return
        val appCtx = appContextRef ?: return
        runCatching { appCtx.unregisterReceiver(screenOffReceiver) }
        screenOffReceiverRegistered = false
    }

    private fun safeRemoveOverlayView(appCtx: Context?, view: View) {
        val wm = appCtx?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        try {
            if (view.isAttachedToWindow) {
                wm.removeViewImmediate(view)
            }
        } catch (_: Exception) {
            runCatching { wm.removeView(view) }
        }
    }

    private fun computeCrosshairWindowSizePx(context: Context, cfg: CrosshairConfig): Int {
        val paddedDp = cfg.normalized().sizeDp + 16
        return dpToPx(context, paddedDp).coerceAtLeast(dpToPx(context, 28))
    }

    private fun queryWindowSizePx(wm: WindowManager): Point {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Point(b.width(), b.height())
        } else {
            val out = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay?.getRealSize(out)
            if (out.x <= 0 || out.y <= 0) Point(1080, 1920) else out
        }
    }

    private fun dpToPx(context: Context, dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()
    }

    internal fun vibrateTick(context: Context, durationMs: Long = 22L) {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == false) return@runCatching
            vibrator?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private inline fun ensureMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    private class CrosshairCanvasView(
        context: Context,
        private var config: CrosshairConfig,
        private val onLayoutChanged: () -> Unit
    ) : View(context) {

        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(135, 0, 0, 0)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        fun currentConfig(): CrosshairConfig = config

        fun updateConfig(next: CrosshairConfig) {
            config = next.normalized()
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (oldw > 0 && oldh > 0 && (w != oldw || h != oldh)) {
                onLayoutChanged()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val norm = config.normalized()
            val cx = width * 0.5f
            val cy = height * 0.5f
            val radiusPx = dpToPx(context, norm.sizeDp) * 0.5f
            val density = resources.displayMetrics.density
            val alpha = ((norm.opacityPct / 100f) * 255f).roundToInt().coerceIn(40, 255)
            val baseColor = Color.parseColor(norm.color.hex)
            fgPaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            haloPaint.color = Color.argb(((alpha * 0.58f).roundToInt()).coerceIn(30, 175), 0, 0, 0)

            val stroke = (2.0f * density).coerceAtLeast(2.2f)
            fgPaint.strokeWidth = stroke
            haloPaint.strokeWidth = stroke + (1.8f * density)

            when (norm.style) {
                CrosshairConfig.CrosshairStyle.DOT -> {
                    val dotR = (radiusPx * 0.28f).coerceAtLeast(3f * density)
                    haloPaint.style = Paint.Style.FILL
                    fgPaint.style = Paint.Style.FILL
                    canvas.drawCircle(cx, cy, dotR + density, haloPaint)
                    canvas.drawCircle(cx, cy, dotR, fgPaint)
                }
                CrosshairConfig.CrosshairStyle.CROSS -> {
                    val gap = (radiusPx * 0.28f).coerceAtLeast(2.5f * density)
                    haloPaint.style = Paint.Style.STROKE
                    fgPaint.style = Paint.Style.STROKE
                    drawCrossLines(canvas, cx, cy, gap, radiusPx, haloPaint)
                    drawCrossLines(canvas, cx, cy, gap, radiusPx, fgPaint)
                }
                CrosshairConfig.CrosshairStyle.CIRCLE_DOT -> {
                    val ringR = radiusPx * 0.82f
                    val dotR = (2.2f * density).coerceAtLeast(2.2f)
                    haloPaint.style = Paint.Style.STROKE
                    fgPaint.style = Paint.Style.STROKE
                    canvas.drawCircle(cx, cy, ringR, haloPaint)
                    canvas.drawCircle(cx, cy, ringR, fgPaint)
                    haloPaint.style = Paint.Style.FILL
                    fgPaint.style = Paint.Style.FILL
                    canvas.drawCircle(cx, cy, dotR + density * 0.8f, haloPaint)
                    canvas.drawCircle(cx, cy, dotR, fgPaint)
                }
                CrosshairConfig.CrosshairStyle.CHEVRON -> {
                    val span = radiusPx * 0.75f
                    path.reset()
                    path.moveTo(cx - span, cy + span * 0.55f)
                    path.lineTo(cx, cy - span * 0.35f)
                    path.lineTo(cx + span, cy + span * 0.55f)
                    haloPaint.style = Paint.Style.STROKE
                    fgPaint.style = Paint.Style.STROKE
                    canvas.drawPath(path, haloPaint)
                    canvas.drawPath(path, fgPaint)
                    fgPaint.style = Paint.Style.FILL
                    canvas.drawCircle(cx, cy - span * 0.62f, (1.8f * density), fgPaint)
                }
            }
        }

        private fun drawCrossLines(
            canvas: Canvas,
            cx: Float,
            cy: Float,
            gap: Float,
            len: Float,
            paint: Paint
        ) {
            canvas.drawLine(cx - len, cy, cx - gap, cy, paint)
            canvas.drawLine(cx + gap, cy, cx + len, cy, paint)
            canvas.drawLine(cx, cy - len, cx, cy - gap, paint)
            canvas.drawLine(cx, cy + gap, cx, cy + len, paint)
        }
    }

    @SuppressLint("ViewConstructor")
    private class TouchLockOverlayView(
        context: Context,
        oledDim: Boolean,
        private val onRequestUnlock: () -> Unit
    ) : FrameLayout(context) {

        private val hintText: TextView
        private val unlockButton: HoldRingUnlockView
        private var backInvokedCallback: Any? = null
        private val fadeHintRunnable = Runnable {
            hintText.animate().alpha(0f).setDuration(350L).start()
        }

        init {
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOledDim(oledDim)

            hintText = TextView(context).apply {
                text = "Hold corner 2s to unlock · Back to exit"
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("monospace", Typeface.BOLD)
                fontFeatureSettings = "tnum"
                setPadding(dpToPx(context, 14), dpToPx(context, 8), dpToPx(context, 14), dpToPx(context, 8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.argb(205, 14, 14, 18))
                    setStroke(dpToPx(context, 1), Color.parseColor("#262D40"))
                    cornerRadius = dpToPx(context, 16).toFloat()
                }
            }
            addView(
                hintText,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    topMargin = dpToPx(context, 42)
                }
            )

            unlockButton = HoldRingUnlockView(context) {
                vibrateTick(context, 38L)
                onRequestUnlock()
            }
            val btnSize = dpToPx(context, 64)
            addView(
                unlockButton,
                LayoutParams(btnSize, btnSize).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    marginEnd = dpToPx(context, 20)
                    bottomMargin = dpToPx(context, 28)
                }
            )

            // Swallow all touches outside the corner unlock ring so games/videos stay untouched
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    hintText.removeCallbacks(fadeHintRunnable)
                    hintText.alpha = 1f
                    hintText.postDelayed(fadeHintRunnable, 2_800L)
                }
                true
            }
            hintText.postDelayed(fadeHintRunnable, 3_000L)
        }

        fun setOledDim(enabled: Boolean) {
            setBackgroundColor(if (enabled) Color.argb(225, 0, 0, 0) else Color.argb(18, 0, 0, 0))
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestFocus()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    val cb = OnBackInvokedCallback { onRequestUnlock() }
                    backInvokedCallback = cb
                    findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        cb
                    )
                }
            }
        }

        override fun onDetachedFromWindow() {
            release()
            super.onDetachedFromWindow()
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onRequestUnlock()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        fun release() {
            hintText.removeCallbacks(fadeHintRunnable)
            unlockButton.cancelHold()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val cb = backInvokedCallback as? OnBackInvokedCallback
                if (cb != null) {
                    runCatching { findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb) }
                }
                backInvokedCallback = null
            }
        }

        private class HoldRingUnlockView(
            context: Context,
            private val onUnlocked: () -> Unit
        ) : View(context) {

            private var progress = 0f
            private var animator: ValueAnimator? = null
            private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(190, 14, 14, 18)
                style = Paint.Style.FILL
            }
            private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#334155")
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
            }
            private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#06B6D4")
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
            }
            private val lockIcon = GameHubIcons.create(GameHubIcons.Kind.TOUCH_LOCK, Color.parseColor("#F8FAFC"))
            private val arcRect = RectF()

            init {
                contentDescription = "Hold for 2 seconds to unlock touch lock"
                isClickable = true
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val cx = width * 0.5f
                val cy = height * 0.5f
                val density = resources.displayMetrics.density
                val stroke = 3.5f * density
                trackPaint.strokeWidth = stroke
                arcPaint.strokeWidth = stroke
                val r = max(8f, min(width, height) * 0.5f - stroke * 1.2f)
                canvas.drawCircle(cx, cy, r - stroke * 0.5f, bgPaint)
                arcRect.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
                if (progress > 0f) {
                    canvas.drawArc(arcRect, -90f, progress * 360f, false, arcPaint)
                }
                val iconHalf = (r * 0.48f).roundToInt()
                lockIcon.setBounds(
                    (cx - iconHalf).roundToInt(),
                    (cy - iconHalf).roundToInt(),
                    (cx + iconHalf).roundToInt(),
                    (cy + iconHalf).roundToInt()
                )
                lockIcon.draw(canvas)
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        vibrateTick(context, 16L)
                        startHold()
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        cancelHold()
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }

            private fun startHold() {
                cancelHold()
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = UNLOCK_HOLD_MS
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        progress = it.animatedValue as Float
                        invalidate()
                        if (progress >= 1f) {
                            cancelHold()
                            onUnlocked()
                        }
                    }
                    start()
                }
            }

            fun cancelHold() {
                animator?.cancel()
                animator = null
                if (progress != 0f) {
                    progress = 0f
                    invalidate()
                }
            }
        }
    }
}
