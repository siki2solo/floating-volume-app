package com.example.floatingvolume

import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class SmartScreenshotController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val prefs: SharedPreferences,
    private val onHideServiceOverlays: (Boolean) -> Unit,
    private val onEnsureMediaProjectionForeground: (Boolean) -> Boolean,
    private val onProjectionSessionStateChanged: (Boolean) -> Unit = {}
) {
    private val handler = Handler(Looper.getMainLooper())

    private var orbView: ConcentricOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var toolbarView: LinearLayout? = null
    private var toolbarParams: WindowManager.LayoutParams? = null
    private var selectionRoot: FrameLayout? = null
    private var previewRoot: FrameLayout? = null
    private var selectionBackCbRef: Any? = null
    private var previewBackCbRef: Any? = null
    private val pinnedWindows = mutableListOf<PinnedWindowEntry>()

    private var frozenBitmap: Bitmap? = null
    private var currentMode: String = MODE_RECT
    private var multiSubMode: String = MODE_RECT
    private val queuedShapes = mutableListOf<CutoutShape>()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var projectionWidth: Int = 0
    private var projectionHeight: Int = 0
    private var projectionDensityDpi: Int = 0
    private var pendingProjectionCaptureMode: String? = null
    private var projectionFirstShotNoticePending: Boolean = false

    private var isCapturing: Boolean = false
    private var lastForceHidden: Boolean = false
    private var isDarkTheme: Boolean = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
    private var isOrbSleeping: Boolean = false
    private var toolbarCloseBtn: TextView? = null
    private val toolbarIconButtons = mutableListOf<ToolIconButton>()
    private var selectionTopStrip: LinearLayout? = null
    private var selectionHintView: TextView? = null
    private var selectionCancelBtn: TextView? = null
    private var selectionPolyBar: LinearLayout? = null
    private var selectionPromptCard: LinearLayout? = null
    private var selectionPromptTitle: TextView? = null
    private var selectionRecropBtn: TextView? = null
    private var selectionPromptInputRow: LinearLayout? = null
    private var selectionPromptEdit: EditText? = null
    private val selectionQuickChips = mutableListOf<TextView>()
    private var previewHeaderView: TextView? = null
    private var previewImageView: ImageView? = null
    private var previewControlCard: LinearLayout? = null
    private val previewSliderValueViews = mutableListOf<TextView>()
    private var consentWatchdogRunnable: Runnable? = null
    private var frameTimeoutRunnable: Runnable? = null
    private var frameNudgeRunnable: Runnable? = null
    private var frameNudgeView: View? = null
    private var projectionIdleStopRunnable: Runnable? = null
    private val orbAutoFadeRunnable = Runnable { applyOrbAutoFadeTuck(fromSync = false) }

    // Wave 3 (#17): Ping-pong-free orb sleep-tuck sync callbacks bridged via FloatingVolumeService
    var onOrbUserInteraction: (() -> Unit)? = null
    var onOrbSleepStateChanged: ((sleeping: Boolean) -> Unit)? = null

    // v3.0 / v3.1 AI Agent Bridge Callbacks (reuses Accessibility + 10m Keep-Alive pipeline)
    private var pendingAgentFullScreenCallback: ((Bitmap?) -> Unit)? = null
    private var pendingAgentRegionCropCallback: ((Bitmap?) -> Unit)? = null
    private var pendingAgentVisualSearchCallback: ((Bitmap?, String) -> Unit)? = null
    private var pendingAgentCropHint: String? = null

    private data class PinnedWindowEntry(
        val root: View,
        val imageView: ImageView,
        val bitmap: Bitmap,
        val params: WindowManager.LayoutParams
    )

    private data class CutoutShape(
        val kind: String,
        val rect: RectF? = null,
        val points: List<PointF> = emptyList()
    )

    init {
        FerriteExecutors.executeIo { pruneOldCutoutCacheFiles() }
    }

    private fun pruneOldCutoutCacheFiles(maxAgeMs: Long = 24L * 60L * 60L * 1000L) {
        val dir = File(context.cacheDir, "cutouts")
        if (!dir.exists() || !dir.isDirectory) return
        val cutoff = computePruneCutoutCutoffMs(System.currentTimeMillis(), maxAgeMs)
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() in 1L until cutoff) {
                runCatching { f.delete() }
            }
        }
    }

    private fun safeRecycleDeferred(bitmap: Bitmap?) {
        if (bitmap == null) return
        handler.post {
            try {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            } catch (_: Exception) {}
        }
    }

    private fun dp(value: Float): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private fun dpF(value: Float): Float =
        value * context.resources.displayMetrics.density

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun screenMetricsCompat(): Triple<Int, Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            val dpi = context.resources.configuration.densityDpi
                .takeIf { it > 0 } ?: context.resources.displayMetrics.densityDpi
            Triple(max(1, bounds.width()), max(1, bounds.height()), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Triple(max(1, dm.widthPixels), max(1, dm.heightPixels), dm.densityDpi)
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        val (w, h, _) = screenMetricsCompat()
        return w to h
    }

    private fun isLandscape(): Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun updatePinnedWindowsVisibility(hide: Boolean) {
        val targetVis = if (hide) View.GONE else View.VISIBLE
        pinnedWindows.forEach { entry ->
            if (entry.root.visibility != targetVis) {
                entry.root.visibility = targetVis
            }
        }
    }

    fun syncOrbVisibility(forceHidden: Boolean = false) {
        lastForceHidden = forceHidden
        val lockHidden = DeviceAppLockOverlay.isShieldOrAudioGuardActive() || AppLockManager.isDuressSessionActive()
        val hidePinned = forceHidden || lockHidden || isCapturing || selectionRoot != null || previewRoot != null
        updatePinnedWindowsVisibility(hidePinned)
        if (lockHidden) {
            removeToolbarOnly()
            removeOrbOnly()
        }

        // v3.0: The floating Orb is now owned exclusively by LocalAiAgentController.
        // Smart Shape Screenshot opens its 5-tool cutout pill directly via Edge Tab "Snap".
        if (hidePinned) {
            removeToolbarOnly()
        }
        removeOrbOnly()
    }

    fun applyThemePalette(isDark: Boolean) {
        isDarkTheme = isDark
        val cardBg = Color.parseColor(if (isDark) "#F20F172A" else "#FAF8F9FB")
        val cardSolidBg = Color.parseColor(if (isDark) "#EE0F172A" else "#FFFFFFFF")
        val pillBg = Color.parseColor(if (isDark) "#1E293B" else "#F1F5F9")
        val inputBg = Color.parseColor(if (isDark) "#111827" else "#F1F5F9")
        val borderColor = Color.parseColor(if (isDark) "#4038BDF8" else "#CBD5E1")
        val subtleBorder = Color.parseColor(if (isDark) "#33FFFFFF" else "#CBD5E1")
        val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#121318")
        val textSecondary = Color.parseColor(if (isDark) "#94A3B8" else "#475569")
        val accentViolet = Color.parseColor(if (isDark) "#668B5CF6" else "#7C3AED")

        toolbarView?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(16f)
            setColor(cardBg)
            setStroke(dp(1f), borderColor)
        }
        toolbarIconButtons.forEach { it.invalidate() }
        toolbarCloseBtn?.apply {
            setTextColor(textSecondary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(pillBg)
                if (!isDark) setStroke(dp(1f), subtleBorder)
            }
        }

        selectionTopStrip?.background = GradientDrawable().apply {
            cornerRadius = dpF(12f)
            setColor(if (isDark) Color.parseColor("#E60F172A") else Color.parseColor("#F5FFFFFF"))
            setStroke(dp(1f), subtleBorder)
        }
        selectionHintView?.setTextColor(textPrimary)
        selectionCancelBtn?.apply {
            setTextColor(textPrimary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(if (isDark) Color.parseColor("#33FFFFFF") else Color.parseColor("#F1F5F9"))
                if (!isDark) setStroke(dp(1f), subtleBorder)
            }
        }
        selectionPolyBar?.background = GradientDrawable().apply {
            cornerRadius = dpF(16f)
            setColor(cardSolidBg)
            setStroke(dp(1f), subtleBorder)
        }
        selectionPromptCard?.background = GradientDrawable().apply {
            cornerRadius = dpF(16f)
            setColor(cardSolidBg)
            setStroke(dp(1.2f), accentViolet)
        }
        selectionPromptTitle?.setTextColor(textPrimary)
        selectionRecropBtn?.apply {
            setTextColor(textSecondary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(pillBg)
                if (!isDark) setStroke(dp(1f), subtleBorder)
            }
        }
        selectionPromptInputRow?.background = GradientDrawable().apply {
            cornerRadius = dpF(11f)
            setColor(inputBg)
            setStroke(dp(1f), subtleBorder)
        }
        selectionPromptEdit?.apply {
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
        }
        selectionQuickChips.forEach { chip ->
            chip.setTextColor(textPrimary)
            chip.background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(pillBg)
                setStroke(dp(1f), if (isDark) Color.parseColor("#338B5CF6") else Color.parseColor("#CBD5E1"))
            }
        }

        previewRoot?.setBackgroundColor(Color.parseColor(if (isDark) "#EB020617" else "#F2F8F9FB"))
        previewHeaderView?.setTextColor(textPrimary)
        previewImageView?.background = GradientDrawable().apply {
            cornerRadius = dpF(16f)
            setColor(if (isDark) Color.parseColor("#1E293B") else Color.parseColor("#FFFFFF"))
            setStroke(dp(1f), subtleBorder)
        }
        previewControlCard?.background = GradientDrawable().apply {
            cornerRadius = dpF(16f)
            setColor(cardBg)
            setStroke(dp(1f), subtleBorder)
        }
        previewSliderValueViews.forEach { tv -> tv.setTextColor(textPrimary) }
    }

    fun notifyUserInteraction(fromSync: Boolean = false) {
        wakeOrbAndScheduleFade(scheduleFade = toolbarView == null, fromSync = fromSync)
    }

    fun setSharedSleepState(sleeping: Boolean, fromSync: Boolean = false) {
        if (isOrbSleeping == sleeping) return
        if (sleeping) {
            applyOrbAutoFadeTuck(fromSync = fromSync)
        } else {
            wakeOrbAndScheduleFade(scheduleFade = toolbarView == null, fromSync = fromSync)
        }
    }

    fun repositionForOrientation() {
        removeToolbarOnly()
        val (sw, sh) = screenSize()

        val v = orbView
        val p = orbParams
        if (v != null && p != null) {
            val sizePx = dp(prefs.getInt(KEY_ORB_SIZE_DP, DEFAULT_ORB_SIZE_DP).coerceIn(40, 60).toFloat())
            val posXKey = if (isLandscape()) KEY_ORB_LAND_X else KEY_ORB_PORT_X
            val posYKey = if (isLandscape()) KEY_ORB_LAND_Y else KEY_ORB_PORT_Y
            val defaultX = sw - sizePx - dp(18f)
            val defaultY = (sh * 0.62f).roundToInt()
            p.width = sizePx
            p.height = sizePx
            p.x = prefs.getInt(posXKey, defaultX).coerceIn(dp(6f), max(dp(6f), sw - sizePx - dp(6f)))
            p.y = prefs.getInt(posYKey, defaultY).coerceIn(dp(28f), max(dp(28f), sh - sizePx - dp(24f)))
            try {
                windowManager.updateViewLayout(v, p)
            } catch (_: Exception) {}
            wakeOrbAndScheduleFade(scheduleFade = toolbarView == null)
        }

        pinnedWindows.forEach { entry ->
            val maxX = max(dp(8f), sw - dp(72f))
            val maxY = max(dp(28f), sh - dp(72f))
            entry.params.x = entry.params.x.coerceIn(dp(8f), maxX)
            entry.params.y = entry.params.y.coerceIn(dp(28f), maxY)
            try {
                windowManager.updateViewLayout(entry.root, entry.params)
            } catch (_: Exception) {}
        }

        if (isProjectionSessionActive()) {
            resizeLiveProjectionIfNeeded()
        }
    }

    fun isProjectionSessionActive(): Boolean =
        mediaProjection != null && virtualDisplay != null && imageReader != null

    private fun isKeepProjectionAliveEnabled(): Boolean =
        prefs.getBoolean(KEY_KEEP_PROJECTION_ALIVE, DEFAULT_KEEP_PROJECTION_ALIVE)

    private fun projectionTimeoutMinutes(): Int =
        prefs.getInt(KEY_PROJECTION_TIMEOUT_MIN, DEFAULT_PROJECTION_TIMEOUT_MIN).coerceIn(5, 30)

    fun stopKeepAliveProjectionSession(showToast: Boolean = false, reason: String? = null) {
        cancelProjectionIdleTimeout()
        cancelFrameNudge()
        cancelFrameTimeout()
        pendingProjectionCaptureMode = null
        val wasActive = isProjectionSessionActive() || prefs.getLong(KEY_PROJECTION_ACTIVE_UNTIL_MS, 0L) > 0L
        cleanupMediaProjection()
        prefs.edit().putLong(KEY_PROJECTION_ACTIVE_UNTIL_MS, 0L).apply()
        onEnsureMediaProjectionForeground(false)
        if (wasActive) {
            onProjectionSessionStateChanged(false)
        }
        if (showToast && wasActive) {
            Toast.makeText(context, reason ?: "Capture session stopped", Toast.LENGTH_SHORT).show()
        }
    }

    private fun cancelProjectionIdleTimeout() {
        projectionIdleStopRunnable?.let { handler.removeCallbacks(it) }
        projectionIdleStopRunnable = null
    }

    private fun scheduleProjectionIdleTimeout() {
        cancelProjectionIdleTimeout()
        if (!isKeepProjectionAliveEnabled() || !isProjectionSessionActive()) {
            prefs.edit().putLong(KEY_PROJECTION_ACTIVE_UNTIL_MS, 0L).apply()
            onProjectionSessionStateChanged(false)
            return
        }
        val mins = projectionTimeoutMinutes()
        val timeoutMs = mins * 60_000L
        val expiresAt = System.currentTimeMillis() + timeoutMs
        prefs.edit().putLong(KEY_PROJECTION_ACTIVE_UNTIL_MS, expiresAt).apply()
        onProjectionSessionStateChanged(true)
        val idleStop = Runnable {
            stopKeepAliveProjectionSession(
                showToast = true,
                reason = "Capture session auto-stopped after ${mins}m idle"
            )
        }
        projectionIdleStopRunnable = idleStop
        handler.postDelayed(idleStop, timeoutMs)
    }

    fun openFiveToolPill() {
        if (isCapturing || selectionRoot != null || previewRoot != null) return
        if (toolbarView == null) {
            showFiveToolPill()
        } else {
            removeToolbarOnly()
        }
    }

    fun captureScreenForAgent(onResult: (Bitmap?) -> Unit) {
        if (isCapturing || selectionRoot != null || previewRoot != null) {
            onResult(null)
            return
        }
        pendingAgentRegionCropCallback = null
        pendingAgentVisualSearchCallback = null
        pendingAgentCropHint = null
        pendingAgentFullScreenCallback = onResult
        startCaptureFlow(MODE_AGENT_FULL)
    }

    fun startRegionCropForAgent(
        mode: String = MODE_LASSO,
        hintText: String = "Circle or drag any area for Offline AI",
        onCropped: (Bitmap?) -> Unit
    ) {
        if (isCapturing || selectionRoot != null || previewRoot != null) {
            onCropped(null)
            return
        }
        pendingAgentFullScreenCallback = null
        pendingAgentVisualSearchCallback = null
        pendingAgentRegionCropCallback = onCropped
        pendingAgentCropHint = hintText
        val resolvedMode = when (mode) {
            MODE_RECT, MODE_OVAL, MODE_LASSO, MODE_POLYGON -> mode
            else -> MODE_LASSO
        }
        startCaptureFlow(resolvedMode)
    }

    fun startVisualSearchCropForAgent(
        mode: String = MODE_LASSO,
        hintText: String = "Circle or box anything to AI Search",
        onVisualReady: (Bitmap?, String) -> Unit
    ) {
        if (isCapturing || selectionRoot != null || previewRoot != null) {
            onVisualReady(null, "")
            return
        }
        pendingAgentFullScreenCallback = null
        pendingAgentRegionCropCallback = null
        pendingAgentVisualSearchCallback = onVisualReady
        pendingAgentCropHint = hintText
        val resolvedMode = if (mode == MODE_RECT) MODE_RECT else MODE_LASSO
        startCaptureFlow(resolvedMode)
    }

    fun triggerToolbarOrCapture(directMode: String? = null) {
        if (isCapturing || selectionRoot != null || previewRoot != null) return
        if (directMode != null) {
            startCaptureFlow(directMode)
            return
        }
        openFiveToolPill()
    }

    fun handleMediaProjectionResult(resultCode: Int, data: Intent?, mode: String) {
        cancelConsentWatchdog()
        cancelCaptureFallbackNotification()
        if (data == null) {
            abortCaptureAndRestore("Screen capture cancelled", releaseProjection = false)
            return
        }
        isCapturing = true
        removeToolbarOnly()
        removeOrbOnly()
        updatePinnedWindowsVisibility(true)
        OverlayCoordinator.beginCaptureHide()
        onHideServiceOverlays(true)
        if (!onEnsureMediaProjectionForeground(true)) {
            abortCaptureAndRestore("Screen capture blocked by Android foreground policy", releaseProjection = false)
            return
        }
        // Wait 420ms so the system MediaProjection consent popup finishes fading out over the outside app
        handler.postDelayed({
            captureSingleFrameWithMediaProjection(resultCode, data, mode)
        }, 420L)
    }

    fun destroy() {
        isCapturing = false
        clearPendingAgentCallbacksWithNull()
        cancelConsentWatchdog()
        cancelFrameTimeout()
        cancelFrameNudge()
        cancelProjectionIdleTimeout()
        handler.removeCallbacks(orbAutoFadeRunnable)
        cancelCaptureFallbackNotification()
        pendingProjectionCaptureMode = null
        cleanupMediaProjection()
        prefs.edit().putLong(KEY_PROJECTION_ACTIVE_UNTIL_MS, 0L).apply()
        onEnsureMediaProjectionForeground(false)
        onProjectionSessionStateChanged(false)
        removeSelectionOverlay()
        removePreviewOverlay()
        removeToolbarOnly()
        removeOrbOnly()
        val copy = pinnedWindows.toList()
        pinnedWindows.clear()
        copy.forEach { entry ->
            entry.imageView.setImageDrawable(null)
            try {
                windowManager.removeView(entry.root)
            } catch (_: Exception) {}
            safeRecycleDeferred(entry.bitmap)
        }
        val oldFrozen = frozenBitmap
        frozenBitmap = null
        safeRecycleDeferred(oldFrozen)
    }

    private fun createOrbWindow() {
        val (sw, sh) = screenSize()
        val sizePx = dp(prefs.getInt(KEY_ORB_SIZE_DP, DEFAULT_ORB_SIZE_DP).coerceIn(40, 60).toFloat())
        val posXKey = if (isLandscape()) KEY_ORB_LAND_X else KEY_ORB_PORT_X
        val posYKey = if (isLandscape()) KEY_ORB_LAND_Y else KEY_ORB_PORT_Y
        val defaultX = sw - sizePx - dp(18f)
        val defaultY = (sh * 0.56f).roundToInt()
        val initX = prefs.getInt(posXKey, defaultX).coerceIn(dp(6f), max(dp(6f), sw - sizePx - dp(6f)))
        val initY = prefs.getInt(posYKey, defaultY).coerceIn(dp(28f), max(dp(28f), sh - sizePx - dp(24f)))

        val view = ConcentricOrbView(context).apply {
            accentColor = parseColorSafe(prefs.getString(KEY_ORB_COLOR, DEFAULT_ORB_COLOR), Color.parseColor("#2563EB"))
            alpha = prefs.getInt(KEY_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        val slop = dpF(8f)

        view.setOnTouchListener { _, ev ->
            val locked = prefs.getBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, false)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeOrbAndScheduleFade(scheduleFade = false)
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > slop) {
                        moved = true
                        removeToolbarOnly()
                    }
                    if (moved && !locked) {
                        val (cw, ch) = screenSize()
                        params.x = (startX + dx).roundToInt().coerceIn(dp(6f), max(dp(6f), cw - params.width - dp(6f)))
                        params.y = (startY + dy).roundToInt().coerceIn(dp(28f), max(dp(28f), ch - params.height - dp(24f)))
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (toolbarView == null) {
                            showFiveToolPill()
                        } else {
                            removeToolbarOnly()
                        }
                    } else if (!locked) {
                        val xKey = if (isLandscape()) KEY_ORB_LAND_X else KEY_ORB_PORT_X
                        val yKey = if (isLandscape()) KEY_ORB_LAND_Y else KEY_ORB_PORT_Y
                        prefs.edit().putInt(xKey, params.x).putInt(yKey, params.y).apply()
                    }
                    wakeOrbAndScheduleFade(scheduleFade = toolbarView == null)
                    true
                }
                else -> false
            }
        }

        try {
            windowManager.addView(view, params)
            orbView = view
            orbParams = params
            wakeOrbAndScheduleFade(scheduleFade = true)
        } catch (_: Exception) {}
    }

    private fun wakeOrbAndScheduleFade(scheduleFade: Boolean = true, fromSync: Boolean = false) {
        handler.removeCallbacks(orbAutoFadeRunnable)
        val wasSleeping = isOrbSleeping
        isOrbSleeping = false
        val v = orbView
        if (v != null) {
            val fullAlpha = prefs.getInt(KEY_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f
            v.animate().cancel()
            v.animate()
                .alpha(fullAlpha)
                .translationX(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(140L)
                .start()
            if (scheduleFade && toolbarView == null && prefs.getBoolean(KEY_ORB_AUTO_FADE, DEFAULT_ORB_AUTO_FADE)) {
                val delayMin = prefs.getInt(
                    LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN,
                    LocalAiAgentController.DEFAULT_ORB_FADE_DELAY_MIN
                ).let { if (it in listOf(2, 5, 10)) it else LocalAiAgentController.DEFAULT_ORB_FADE_DELAY_MIN }
                handler.postDelayed(orbAutoFadeRunnable, delayMin * 60_000L)
            }
        }
        if (!fromSync) {
            onOrbUserInteraction?.invoke()
            if (wasSleeping) {
                onOrbSleepStateChanged?.invoke(false)
            }
        }
    }

    private fun applyOrbAutoFadeTuck(fromSync: Boolean = false) {
        val v = orbView ?: return
        if (toolbarView != null || !prefs.getBoolean(KEY_ORB_AUTO_FADE, DEFAULT_ORB_AUTO_FADE)) return
        val changed = !isOrbSleeping
        isOrbSleeping = true
        val shrinkPct = prefs.getInt(
            LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT,
            LocalAiAgentController.DEFAULT_ORB_SHRINK_PCT
        ).let { if (it in listOf(5, 10, 15)) it else 10 }
        val targetScale = (100f - shrinkPct) / 100f
        v.animate().cancel()
        v.animate()
            .alpha(0.32f)
            .scaleX(targetScale)
            .scaleY(targetScale)
            .translationX(0f)
            .setDuration(750L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        if (!fromSync && changed) {
            onOrbSleepStateChanged?.invoke(true)
        }
    }

    private fun updateOrbAppearance() {
        val v = orbView ?: return
        val p = orbParams ?: return
        val sizePx = dp(prefs.getInt(KEY_ORB_SIZE_DP, DEFAULT_ORB_SIZE_DP).coerceIn(40, 60).toFloat())
        v.accentColor = parseColorSafe(prefs.getString(KEY_ORB_COLOR, DEFAULT_ORB_COLOR), Color.parseColor("#2563EB"))
        v.alpha = prefs.getInt(KEY_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f
        v.invalidate()
        p.width = sizePx
        p.height = sizePx
        try {
            windowManager.updateViewLayout(v, p)
        } catch (_: Exception) {}
        wakeOrbAndScheduleFade(scheduleFade = toolbarView == null)
    }

    private fun removeOrbOnly() {
        handler.removeCallbacks(orbAutoFadeRunnable)
        orbView?.let {
            try {
                it.animate().cancel()
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        orbView = null
        orbParams = null
    }

    private fun removeToolbarOnly() {
        toolbarView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        toolbarView = null
        toolbarParams = null
        toolbarCloseBtn = null
        toolbarIconButtons.clear()
        if (orbView != null) {
            wakeOrbAndScheduleFade(scheduleFade = true)
        }
    }

    private fun showFiveToolPill() {
        removeToolbarOnly()
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        val (sw, sh) = screenSize()
        val oParams = orbParams
        val pillW = dp(286f)
        val pillH = dp(52f)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(16f)
                setColor(Color.parseColor(if (isDarkTheme) "#F20F172A" else "#FAF8F9FB"))
                setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#4038BDF8" else "#CBD5E1"))
            }
            elevation = dpF(12f)
        }

        val tools = listOf(
            MODE_RECT to "Rect",
            MODE_OVAL to "Oval",
            MODE_LASSO to "Lasso",
            MODE_POLYGON to "Pin",
            MODE_MULTI to "Multi"
        )
        val defaultMode = prefs.getString(KEY_DEFAULT_MODE, DEFAULT_MODE) ?: DEFAULT_MODE

        toolbarIconButtons.clear()
        tools.forEach { (modeId, desc) ->
            val btn = ToolIconButton(context, modeId, modeId == defaultMode).apply {
                contentDescription = desc
                layoutParams = LinearLayout.LayoutParams(dp(44f), dp(40f)).apply {
                    marginStart = dp(1f)
                    marginEnd = dp(1f)
                }
                setOnClickListener {
                    removeToolbarOnly()
                    startCaptureFlow(modeId)
                }
            }
            toolbarIconButtons.add(btn)
            container.addView(btn)
        }

        val btnClosePill = TextView(context).apply {
            text = "✕"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569"))
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(36f)).apply {
                marginStart = dp(4f)
            }
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(Color.parseColor(if (isDarkTheme) "#1E293B" else "#F1F5F9"))
                if (!isDarkTheme) setStroke(dp(1f), Color.parseColor("#CBD5E1"))
            }
            setOnClickListener {
                removeToolbarOnly()
            }
        }
        toolbarCloseBtn = btnClosePill
        container.addView(btnClosePill)

        val pillX = if (oParams != null) {
            if (oParams.x > sw / 2) {
                (oParams.x - pillW - dp(8f)).coerceAtLeast(dp(8f))
            } else {
                (oParams.x + oParams.width + dp(8f)).coerceAtMost(max(dp(8f), sw - pillW - dp(8f)))
            }
        } else {
            ((sw - pillW) / 2).coerceIn(dp(8f), max(dp(8f), sw - pillW - dp(8f)))
        }
        val pillY = if (oParams != null) {
            (oParams.y + (oParams.height - pillH) / 2).coerceIn(dp(28f), max(dp(28f), sh - pillH - dp(24f)))
        } else {
            (sh * 0.22f).roundToInt().coerceIn(dp(48f), max(dp(48f), sh - pillH - dp(48f)))
        }

        val params = WindowManager.LayoutParams(
            pillW,
            pillH,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = pillX
            y = pillY
        }

        container.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                removeToolbarOnly()
                true
            } else {
                false
            }
        }

        try {
            windowManager.addView(container, params)
            toolbarView = container
            toolbarParams = params
        } catch (_: Exception) {}
    }

    private fun startCaptureFlow(mode: String) {
        if (isCapturing || selectionRoot != null || previewRoot != null) return
        if (DeviceAppLockOverlay.isShieldOrAudioGuardActive() || AppLockManager.isDuressSessionActive()) {
            Toast.makeText(context, "Screen capture paused while App Lock is active", Toast.LENGTH_SHORT).show()
            return
        }
        val ownAppForeground = context.packageName.equals(FloatingAccessibilityService.lastForegroundPackage, ignoreCase = true)
        if (isSelfCaptureBlockedByFlagSecure(flagSecureActive = isFerriteFlagSecureActive(), targetIsOwnApp = ownAppForeground)) {
            Toast.makeText(context, MSG_BLOCKED_BY_SHIELD, Toast.LENGTH_SHORT).show()
            return
        }
        isCapturing = true
        currentMode = mode
        multiSubMode = MODE_RECT
        queuedShapes.clear()
        removeToolbarOnly()
        removeOrbOnly()
        updatePinnedWindowsVisibility(true)
        OverlayCoordinator.beginCaptureHide()
        onHideServiceOverlays(true)

        handler.postDelayed({
            attemptAccessibilityCapture(mode, allowCooldownRetry = true)
        }, 140L)
    }

    private fun attemptAccessibilityCapture(mode: String, allowCooldownRetry: Boolean) {
        var settled = false
        val watchdog = Runnable {
            if (!settled && isCapturing && selectionRoot == null && previewRoot == null) {
                settled = true
                if (isProjectionSessionActive() && isKeepProjectionAliveEnabled()) {
                    captureFromLiveProjectionSession(mode)
                } else {
                    launchMediaProjectionFallback(mode)
                }
            }
        }
        handler.postDelayed(watchdog, 2200L)
        val usedAccessibility = FloatingAccessibilityService.captureScreenBitmapWithStatus { bmp, errorCode ->
            handler.post {
                if (settled) {
                    safeRecycleDeferred(bmp)
                    return@post
                }
                settled = true
                handler.removeCallbacks(watchdog)
                when {
                    bmp != null -> {
                        if (isProjectionSessionActive()) {
                            stopKeepAliveProjectionSession(showToast = false)
                        }
                        openSelectionWithBitmap(bmp, mode)
                    }
                    errorCode == 3 && allowCooldownRetry -> {
                        // Android 11+ ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT: wait 1.15s and retry once
                        handler.postDelayed({
                            attemptAccessibilityCapture(mode, allowCooldownRetry = false)
                        }, 1150L)
                    }
                    else -> {
                        if (isProjectionSessionActive() && isKeepProjectionAliveEnabled()) {
                            captureFromLiveProjectionSession(mode)
                            return@post
                        }
                        if (errorCode == 2) {
                            Toast.makeText(
                                context,
                                "Accessibility disconnected — re-toggle once in Settings; using fallback",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else if (errorCode == 5) {
                            Toast.makeText(
                                context,
                                "Protected/DRM screen detected; trying fallback capture",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        launchMediaProjectionFallback(mode)
                    }
                }
            }
        }
        if (!usedAccessibility && !settled) {
            settled = true
            handler.removeCallbacks(watchdog)
            if (isProjectionSessionActive() && isKeepProjectionAliveEnabled()) {
                captureFromLiveProjectionSession(mode)
            } else {
                launchMediaProjectionFallback(mode)
            }
        }
    }

    private fun cancelConsentWatchdog() {
        consentWatchdogRunnable?.let { handler.removeCallbacks(it) }
        consentWatchdogRunnable = null
    }

    private fun cancelFrameTimeout() {
        frameTimeoutRunnable?.let { handler.removeCallbacks(it) }
        frameTimeoutRunnable = null
    }

    private fun cancelFrameNudge() {
        frameNudgeRunnable?.let { handler.removeCallbacks(it) }
        frameNudgeRunnable = null
        frameNudgeView?.let { v ->
            try { windowManager.removeView(v) } catch (_: Exception) {}
        }
        frameNudgeView = null
    }

    private fun scheduleFrameNudge(delayMs: Long = 160L) {
        cancelFrameNudge()
        val nudge = Runnable {
            if (pendingProjectionCaptureMode == null) return@Runnable
            try {
                val dot = View(context).apply {
                    setBackgroundColor(Color.argb(1, 0, 0, 0))
                }
                val lp = WindowManager.LayoutParams(
                    1,
                    1,
                    overlayWindowType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                }
                try {
                    windowManager.addView(dot, lp)
                    frameNudgeView = dot
                    handler.postDelayed({
                        if (frameNudgeView === dot) {
                            try { windowManager.removeView(dot) } catch (_: Exception) {}
                            frameNudgeView = null
                        }
                    }, 60L)
                } catch (_: IllegalArgumentException) {
                    frameNudgeView = null
                } catch (_: WindowManager.BadTokenException) {
                    frameNudgeView = null
                }
            } catch (_: Exception) {}
        }
        frameNudgeRunnable = nudge
        handler.postDelayed(nudge, delayMs)
    }

    private fun clearPendingAgentCallbacksWithNull() {
        val fullCb = pendingAgentFullScreenCallback
        val cropCb = pendingAgentRegionCropCallback
        val visualCb = pendingAgentVisualSearchCallback
        pendingAgentFullScreenCallback = null
        pendingAgentRegionCropCallback = null
        pendingAgentVisualSearchCallback = null
        pendingAgentCropHint = null
        fullCb?.invoke(null)
        cropCb?.invoke(null)
        visualCb?.invoke(null, "")
    }

    private fun abortCaptureAndRestore(toastMsg: String? = null, releaseProjection: Boolean = true) {
        isCapturing = false
        pendingProjectionCaptureMode = null
        cancelConsentWatchdog()
        cancelFrameTimeout()
        cancelFrameNudge()
        if (releaseProjection || !isKeepProjectionAliveEnabled()) {
            stopKeepAliveProjectionSession(showToast = false)
        } else if (isProjectionSessionActive()) {
            scheduleProjectionIdleTimeout()
        } else {
            onEnsureMediaProjectionForeground(false)
        }
        OverlayCoordinator.endCaptureRestore()
        onHideServiceOverlays(false)
        clearPendingAgentCallbacksWithNull()
        if (toastMsg != null) {
            Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun cancelCaptureFallbackNotification() {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(CAPTURE_NOTIFICATION_ID)
        } catch (_: Exception) {}
    }

    private fun launchMediaProjectionFallback(mode: String) {
        cancelConsentWatchdog()
        consentActivityOpened = false

        val intent = Intent(context, ScreenCaptureConsentActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
            putExtra(ScreenCaptureConsentActivity.EXTRA_CAPTURE_MODE, mode)
        }

        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(context, CAPTURE_NOTIFICATION_ID, intent, piFlags)

        var startedDirectly = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val opts = ActivityOptions.makeBasic()
                if (Build.VERSION.SDK_INT >= 36) {
                    // API 36: MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE == 4 (compileSdk=35 safe)
                    runCatching {
                        opts.setPendingIntentCreatorBackgroundActivityStartMode(4)
                    }.onFailure {
                        @Suppress("DEPRECATION")
                        opts.setPendingIntentCreatorBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        )
                    }
                } else {
                    @Suppress("DEPRECATION")
                    opts.setPendingIntentCreatorBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
                pendingIntent.send(context, 0, null, null, null, null, opts.toBundle())
            } else {
                context.startActivity(intent)
            }
            startedDirectly = true
        } catch (_: Exception) {
            startedDirectly = false
        }

        if (!startedDirectly) {
            isCapturing = false
            postCaptureFallbackNotification(pendingIntent)
            OverlayCoordinator.endCaptureRestore()
            onHideServiceOverlays(false)
            return
        }

        // Watchdog for Android 14+ / OEM ROMs that silently drop background activity launches
        val watchdog = Runnable {
            if (!consentActivityOpened && selectionRoot == null && previewRoot == null) {
                isCapturing = false
                postCaptureFallbackNotification(pendingIntent)
                OverlayCoordinator.endCaptureRestore()
                onHideServiceOverlays(false)
            }
        }
        consentWatchdogRunnable = watchdog
        handler.postDelayed(watchdog, 900L)
    }

    private fun postCaptureFallbackNotification(pendingIntent: PendingIntent) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CAPTURE_CHANNEL_ID,
                    "Smart Screenshot Prompt",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "One-tap capture prompt when background launch is restricted"
                    setSound(null, null)
                }
                nm.createNotificationChannel(ch)
            }
            val notif = NotificationCompat.Builder(context, CAPTURE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Smart Shape Screenshot Ready")
                .setContentText("Tap to capture current screen without leaving this app")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            nm.notify(CAPTURE_NOTIFICATION_ID, notif)
            Toast.makeText(context, "Tap notification to capture screen", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(
                context,
                "Enable Accessibility Service in Permissions tab for instant outside-app capture",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun attachImageReaderListener(reader: ImageReader, width: Int, height: Int) {
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            val captureMode = pendingProjectionCaptureMode
            if (captureMode == null) {
                // Idle drain while Keep-Alive session waits between screenshots
                try { img.close() } catch (_: Exception) {}
                return@setOnImageAvailableListener
            }
            pendingProjectionCaptureMode = null
            cancelFrameTimeout()
            cancelFrameNudge()
            try {
                val imgW = if (img.width > 0) img.width else width
                val imgH = if (img.height > 0) img.height else height
                val plane = img.planes[0]
                val buffer = plane.buffer
                buffer.rewind()
                val pixelStride = plane.pixelStride.coerceAtLeast(4)
                val rowStride = plane.rowStride.coerceAtLeast(pixelStride * imgW)
                val rowPadding = (rowStride - pixelStride * imgW).coerceAtLeast(0)
                val paddedW = imgW + rowPadding / pixelStride
                val cropped = if (buffer.remaining() >= paddedW * imgH * 4) {
                    val fullBmp = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888)
                    fullBmp.copyPixelsFromBuffer(buffer)
                    val slice = if (paddedW == imgW) fullBmp else Bitmap.createBitmap(fullBmp, 0, 0, imgW, imgH)
                    if (slice !== fullBmp) fullBmp.recycle()
                    slice
                } else {
                    val rowBytes = imgW * 4
                    val dstBytes = ByteArray(rowBytes * imgH)
                    val srcRow = ByteArray(min(rowStride, buffer.remaining().coerceAtLeast(0)))
                    var dstOffset = 0
                    for (row in 0 until imgH) {
                        val rowPos = row * rowStride
                        if (rowPos >= buffer.limit()) break
                        buffer.position(rowPos)
                        val toRead = min(rowBytes, buffer.remaining())
                        if (pixelStride == 4) {
                            buffer.get(dstBytes, dstOffset, toRead)
                        } else {
                            val strideRead = min(srcRow.size, buffer.remaining())
                            buffer.get(srcRow, 0, strideRead)
                            var sx = 0
                            var dx = dstOffset
                            var col = 0
                            while (col < imgW && sx + 3 < strideRead) {
                                dstBytes[dx] = srcRow[sx]
                                dstBytes[dx + 1] = srcRow[sx + 1]
                                dstBytes[dx + 2] = srcRow[sx + 2]
                                dstBytes[dx + 3] = srcRow[sx + 3]
                                sx += pixelStride
                                dx += 4
                                col++
                            }
                        }
                        dstOffset += rowBytes
                    }
                    Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888).apply {
                        copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(dstBytes))
                    }
                }

                if (isKeepProjectionAliveEnabled()) {
                    scheduleProjectionIdleTimeout()
                    if (projectionFirstShotNoticePending) {
                        projectionFirstShotNoticePending = false
                        val mins = projectionTimeoutMinutes()
                        Toast.makeText(
                            context,
                            "Capture session active (${mins}m idle) — no repeat prompts",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    stopKeepAliveProjectionSession(showToast = false)
                }
                openSelectionWithBitmap(cropped, captureMode)
            } catch (_: OutOfMemoryError) {
                abortCaptureAndRestore("Low memory while capturing frame", releaseProjection = true)
            } catch (_: Exception) {
                abortCaptureAndRestore("Unable to capture screen frame", releaseProjection = true)
            } finally {
                runCatching { img.close() }
            }
        }, handler)
    }

    private fun resizeLiveProjectionTo(targetWidth: Int, targetHeight: Int, targetDensityDpi: Int) {
        val vd = virtualDisplay ?: return
        if (mediaProjection == null) return
        val width = max(1, targetWidth)
        val height = max(1, targetHeight)
        val densityDpi = if (targetDensityDpi > 0) targetDensityDpi else max(160, projectionDensityDpi)
        if (width == projectionWidth && height == projectionHeight && densityDpi == projectionDensityDpi) {
            return
        }
        var newReader: ImageReader? = null
        try {
            // Android 14/15 safe resize: keep existing VirtualDisplay alive (never call createVirtualDisplay twice)
            val created = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            newReader = created
            attachImageReaderListener(created, width, height)
            vd.resize(width, height, densityDpi)
            vd.setSurface(created.surface)
            val oldReader = imageReader
            imageReader = created
            newReader = null
            projectionWidth = width
            projectionHeight = height
            projectionDensityDpi = densityDpi
            try { oldReader?.close() } catch (_: Exception) {}
        } catch (_: Exception) {
            try { newReader?.close() } catch (_: Exception) {}
            stopKeepAliveProjectionSession(showToast = false)
        }
    }

    private fun resizeLiveProjectionIfNeeded() {
        if (virtualDisplay == null || mediaProjection == null) return
        val (w, h, dpi) = screenMetricsCompat()
        resizeLiveProjectionTo(w, h, dpi)
    }

    private fun captureFromLiveProjectionSession(mode: String) {
        if (!isProjectionSessionActive()) {
            launchMediaProjectionFallback(mode)
            return
        }
        resizeLiveProjectionIfNeeded()
        val reader = imageReader
        if (reader == null || !isProjectionSessionActive()) {
            launchMediaProjectionFallback(mode)
            return
        }
        cancelFrameTimeout()
        cancelFrameNudge()
        // Drain any stale pre-hide buffered frames before waiting for the clean frame
        while (true) {
            val stale = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: break
            try { stale.close() } catch (_: Exception) {}
        }
        pendingProjectionCaptureMode = mode
        val timeoutRunnable = Runnable {
            if (pendingProjectionCaptureMode != null) {
                pendingProjectionCaptureMode = null
                abortCaptureAndRestore("Capture timed out; tap Snap again", releaseProjection = true)
            }
        }
        frameTimeoutRunnable = timeoutRunnable
        handler.postDelayed(timeoutRunnable, 2500L)
        scheduleFrameNudge(150L)
    }

    private fun captureSingleFrameWithMediaProjection(resultCode: Int, data: Intent, mode: String) {
        cancelFrameTimeout()
        cancelFrameNudge()
        cancelProjectionIdleTimeout()
        cleanupMediaProjection()
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = try {
            mpm?.getMediaProjection(resultCode, data)
        } catch (_: Exception) {
            null
        }
        if (projection == null) {
            abortCaptureAndRestore("Unable to start screen capture", releaseProjection = true)
            return
        }
        mediaProjection = projection
        val (width, height, densityDpi) = screenMetricsCompat()
        projectionWidth = width
        projectionHeight = height
        projectionDensityDpi = densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        attachImageReaderListener(reader, width, height)

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onCapturedContentResize(width: Int, height: Int) {
                handler.post {
                    if (mediaProjection === projection && virtualDisplay != null) {
                        val (_, _, currentDpi) = screenMetricsCompat()
                        resizeLiveProjectionTo(max(1, width), max(1, height), currentDpi)
                    }
                }
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                handler.post {
                    if (mediaProjection === projection && !isVisible && pendingProjectionCaptureMode != null) {
                        pendingProjectionCaptureMode = null
                        abortCaptureAndRestore("Captured content is hidden or locked", releaseProjection = false)
                    }
                }
            }

            override fun onStop() {
                handler.post {
                    if (mediaProjection === projection) {
                        stopKeepAliveProjectionSession(showToast = false)
                    }
                }
            }
        }, handler)

        pendingProjectionCaptureMode = mode
        projectionFirstShotNoticePending = isKeepProjectionAliveEnabled()
        val timeoutRunnable = Runnable {
            if (pendingProjectionCaptureMode != null) {
                pendingProjectionCaptureMode = null
                abortCaptureAndRestore("Capture timed out; tap Snap again", releaseProjection = true)
            }
        }
        frameTimeoutRunnable = timeoutRunnable
        handler.postDelayed(timeoutRunnable, 2500L)

        virtualDisplay = try {
            projection.createVirtualDisplay(
                "FloatingVolumeSmartShot",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
        } catch (_: Exception) {
            pendingProjectionCaptureMode = null
            abortCaptureAndRestore("Unable to capture screen", releaseProjection = true)
            null
        }
        if (virtualDisplay != null) {
            scheduleFrameNudge(180L)
        }
    }

    private fun cleanupMediaProjection() {
        cancelFrameTimeout()
        cancelFrameNudge()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        projectionWidth = 0
        projectionHeight = 0
        projectionDensityDpi = 0
    }

    private inner class BackInterceptFrameLayout(
        ctx: Context,
        private val onBackPressed: () -> Unit
    ) : FrameLayout(ctx) {
        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            if (event?.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    onBackPressed()
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private fun openSelectionWithBitmap(bitmap: Bitmap, mode: String) {
        isCapturing = false
        if (bitmap.isRecycled) {
            exitAllCaptureOverlays()
            return
        }

        // Fast-path for Offline AI Agent full-screen capture (no cutout UI needed)
        val fullScreenCb = pendingAgentFullScreenCallback
        if (mode == MODE_AGENT_FULL || fullScreenCb != null) {
            pendingAgentFullScreenCallback = null
            if (isProjectionSessionActive() && isKeepProjectionAliveEnabled()) {
                scheduleProjectionIdleTimeout()
            } else {
                onEnsureMediaProjectionForeground(false)
            }
            OverlayCoordinator.endCaptureRestore()
            onHideServiceOverlays(false)
            fullScreenCb?.invoke(bitmap) ?: safeRecycleDeferred(bitmap)
            return
        }

        removeSelectionOverlay()
        removePreviewOverlay()
        val previousFrozen = frozenBitmap
        frozenBitmap = bitmap
        if (previousFrozen != null && previousFrozen !== bitmap) {
            safeRecycleDeferred(previousFrozen)
        }
        currentMode = mode
        if (mode != MODE_MULTI) {
            queuedShapes.clear()
        }

        var handleSelectionBack: () -> Unit = { exitAllCaptureOverlays() }
        val root = BackInterceptFrameLayout(context) {
            handleSelectionBack()
        }.apply {
            setBackgroundColor(Color.BLACK)
        }

        val canvasView = CutoutSelectionView(
            ctx = context,
            sourceBitmap = bitmap,
            initialMode = mode,
            initialSubMode = multiSubMode,
            existingBatch = queuedShapes
        )

        root.addView(
            canvasView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        // Top hint & cancel strip
        val topStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(Color.parseColor(if (isDarkTheme) "#E60F172A" else "#F5FFFFFF"))
                setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#33FFFFFF" else "#CBD5E1"))
            }
        }
        selectionTopStrip = topStrip
        val tvHint = TextView(context).apply {
            setTextColor(Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#121318"))
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        selectionHintView = tvHint
        val isVisualSearchSession = pendingAgentVisualSearchCallback != null
        if (isVisualSearchSession) {
            var activeVisualMode = if (mode == MODE_RECT) MODE_RECT else MODE_LASSO
            val btnCircleMode = TextView(context).apply {
                text = "Circle"
                textSize = 11f
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4f) }
            }
            val btnBoxMode = TextView(context).apply {
                text = "Box"
                textSize = 11f
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6f) }
            }
            fun refreshVisualModeBtns() {
                val inactiveText = Color.parseColor(if (isDarkTheme) "#CBD5E1" else "#475569")
                val inactiveBg = Color.parseColor(if (isDarkTheme) "#1E293B" else "#F1F5F9")
                btnCircleMode.setTextColor(if (activeVisualMode == MODE_LASSO) Color.WHITE else inactiveText)
                btnCircleMode.background = GradientDrawable().apply {
                    cornerRadius = dpF(8f)
                    setColor(if (activeVisualMode == MODE_LASSO) Color.parseColor("#7C3AED") else inactiveBg)
                }
                btnBoxMode.setTextColor(if (activeVisualMode == MODE_RECT) Color.WHITE else inactiveText)
                btnBoxMode.background = GradientDrawable().apply {
                    cornerRadius = dpF(8f)
                    setColor(if (activeVisualMode == MODE_RECT) Color.parseColor("#7C3AED") else inactiveBg)
                }
            }
            var onResetVisualPromptPill: (() -> Unit)? = null
            btnCircleMode.setOnClickListener {
                onResetVisualPromptPill?.invoke()
                activeVisualMode = MODE_LASSO
                currentMode = MODE_LASSO
                canvasView.setSelectionKind(MODE_LASSO)
                refreshVisualModeBtns()
            }
            btnBoxMode.setOnClickListener {
                onResetVisualPromptPill?.invoke()
                activeVisualMode = MODE_RECT
                currentMode = MODE_RECT
                canvasView.setSelectionKind(MODE_RECT)
                refreshVisualModeBtns()
            }
            refreshVisualModeBtns()
            topStrip.addView(tvHint)
            topStrip.addView(btnCircleMode)
            topStrip.addView(btnBoxMode)
            topStrip.tag = { reset: () -> Unit -> onResetVisualPromptPill = reset }
        } else {
            topStrip.addView(tvHint)
        }
        val btnCancelTop = TextView(context).apply {
            text = "Cancel"
            setTextColor(Color.parseColor(if (isDarkTheme) "#E2E8F0" else "#121318"))
            textSize = 12f
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(if (isDarkTheme) "#33FFFFFF" else "#F1F5F9"))
                if (!isDarkTheme) setStroke(dp(1f), Color.parseColor("#CBD5E1"))
            }
            setOnClickListener {
                exitAllCaptureOverlays()
            }
        }
        selectionCancelBtn = btnCancelTop
        topStrip.addView(btnCancelTop)
        root.addView(
            topStrip,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                setMargins(dp(12f), dp(36f), dp(12f), 0)
            }
        )

        // Polygon 3-button mini bar (Trash / Minus / Green Check)
        val polyBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor(if (isDarkTheme) "#EE0F172A" else "#FFFFFFFF"))
                setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#33FFFFFF" else "#CBD5E1"))
            }
        }
        selectionPolyBar = polyBar
        val btnPolyClear = makeMiniSymbolButton("🗑", Color.parseColor("#EF4444")) {
            canvasView.clearPolygonPins()
        }
        val btnPolyUndo = makeMiniSymbolButton("—", Color.parseColor(if (isDarkTheme) "#FFFFFF" else "#121318")) {
            canvasView.undoLastPolygonPin()
        }
        val btnPolyOk = makeMiniSymbolButton("✓", Color.parseColor(if (isDarkTheme) "#22C55E" else "#059669")) {
            canvasView.confirmPolygonSelection()
        }
        polyBar.addView(btnPolyClear)
        polyBar.addView(btnPolyUndo)
        polyBar.addView(btnPolyOk)
        root.addView(
            polyBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = if (mode == MODE_MULTI) dp(72f) else dp(28f)
            }
        )

        // Multi-Cutout Batch sub-tool switcher & bottom review bar
        var tvBatchCount: TextView? = null
        if (mode == MODE_MULTI) {
            val subStrip = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(12f)
                    setColor(Color.parseColor("#E60F172A"))
                    setStroke(dp(1f), Color.parseColor("#33FFFFFF"))
                }
            }
            val subModes = listOf(
                MODE_RECT to "Rect",
                MODE_OVAL to "Oval",
                MODE_LASSO to "Lasso",
                MODE_POLYGON to "Pin"
            )
            val subButtons = mutableMapOf<String, TextView>()
            fun refreshSubButtons() {
                subButtons.forEach { (id, tv) ->
                    val active = id == multiSubMode
                    tv.background = GradientDrawable().apply {
                        cornerRadius = dpF(8f)
                        setColor(if (active) Color.parseColor("#2563EB") else Color.TRANSPARENT)
                    }
                    tv.setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
                }
                polyBar.visibility = if (multiSubMode == MODE_POLYGON) View.VISIBLE else View.GONE
            }
            subModes.forEach { (id, label) ->
                val tv = TextView(context).apply {
                    text = label
                    textSize = 11f
                    setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                    setOnClickListener {
                        multiSubMode = id
                        canvasView.setActiveSubMode(id)
                        refreshSubButtons()
                    }
                }
                subButtons[id] = tv
                subStrip.addView(tv)
            }
            refreshSubButtons()
            root.addView(
                subStrip,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply {
                    topMargin = dp(86f)
                }
            )

            val batchBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(14f)
                    setColor(Color.parseColor("#EE0F172A"))
                    setStroke(dp(1f), Color.parseColor("#33FFFFFF"))
                }
            }
            val btnUndoBatch = TextView(context).apply {
                text = "Undo"
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(8f)
                    setColor(Color.parseColor("#26FFFFFF"))
                }
                setOnClickListener {
                    if (queuedShapes.isNotEmpty()) {
                        queuedShapes.removeAt(queuedShapes.lastIndex)
                        canvasView.invalidate()
                        tvBatchCount?.text = "${queuedShapes.size} selected"
                    }
                }
            }
            tvBatchCount = TextView(context).apply {
                text = "${queuedShapes.size} selected"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 12f
                setPadding(dp(12f), 0, dp(12f), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnReviewBatch = TextView(context).apply {
                text = "Review Batch"
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(8f)
                    setColor(Color.parseColor("#16A34A"))
                }
                setOnClickListener {
                    if (queuedShapes.isEmpty()) {
                        Toast.makeText(context, "Draw at least 1 cutout first", Toast.LENGTH_SHORT).show()
                    } else {
                        openPreviewPanel(queuedShapes.toList())
                    }
                }
            }
            batchBar.addView(btnUndoBatch)
            batchBar.addView(tvBatchCount)
            batchBar.addView(btnReviewBatch)
            root.addView(
                batchBar,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                ).apply {
                    setMargins(dp(12f), 0, dp(12f), dp(16f))
                }
            )
        } else {
            polyBar.visibility = if (mode == MODE_POLYGON) View.VISIBLE else View.GONE
        }

        fun updateHintText(pinCount: Int) {
            val customAgentHint = pendingAgentCropHint
            val active = if (mode == MODE_MULTI) multiSubMode else mode
            tvHint.text = when {
                customAgentHint != null -> customAgentHint
                active == MODE_POLYGON -> "Cursor Polygon · Slide to move, tap to pin ($pinCount)"
                mode == MODE_MULTI -> "Multi-Cutout Batch · ${queuedShapes.size} queued"
                active == MODE_RECT -> "Drag to slice Rectangle / Square"
                active == MODE_OVAL -> "Drag to slice Circle / Oval"
                else -> "Draw loop to slice Freehand Lasso"
            }
        }
        updateHintText(0)

        // Floating Optional Prompt Pill over the highlighted crop (v3.1 Circle-to-Search)
        var pendingVisualShape: CutoutShape? = null
        val promptPillCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor("#F50B1120"))
                setStroke(dp(1.2f), Color.parseColor("#808B5CF6"))
            }
            elevation = dpF(14f)
        }
        val promptHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val tvPromptTitle = TextView(context).apply {
            text = "✦ AI Visual Search"
            setTextColor(Color.WHITE)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRecrop = TextView(context).apply {
            text = "Re-crop"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#1E293B"))
            }
        }
        promptHeaderRow.addView(tvPromptTitle)
        promptHeaderRow.addView(btnRecrop)
        promptPillCard.addView(promptHeaderRow)

        val promptInputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(3f), dp(4f), dp(3f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(11f)
                setColor(Color.parseColor("#111827"))
                setStroke(dp(1f), Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7f) }
        }
        val etVisualPrompt = EditText(context).apply {
            hint = "Optional prompt (Identify, Explain, Price…)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 12f
            background = null
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnVisualSearchGo = TextView(context).apply {
            text = "Search ✦"
            setTextColor(Color.WHITE)
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#7C3AED"))
            }
        }
        promptInputRow.addView(etVisualPrompt)
        promptInputRow.addView(btnVisualSearchGo)
        promptPillCard.addView(promptInputRow)

        val quickChipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val quickChipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun submitVisualCropWithPrompt(rawPrompt: String) {
            val shape = pendingVisualShape ?: return
            val visualCb = pendingAgentVisualSearchCallback ?: return
            pendingAgentVisualSearchCallback = null
            pendingAgentCropHint = null
            try {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(etVisualPrompt.windowToken, 0)
            } catch (_: Exception) {}
            val src = frozenBitmap
            val croppedForAgent = if (src != null && !src.isRecycled) {
                renderCutoutBitmap(
                    source = src,
                    shape = shape,
                    opacity255 = 255,
                    borderPx = 0f,
                    borderColor = Color.TRANSPARENT,
                    solidBg = true,
                    cornerRadiusPx = 0f
                )
            } else {
                null
            }
            exitAllCaptureOverlays()
            visualCb.invoke(croppedForAgent, rawPrompt.trim())
        }
        selectionPromptCard = promptPillCard
        selectionPromptTitle = tvPromptTitle
        selectionRecropBtn = btnRecrop
        selectionPromptInputRow = promptInputRow
        selectionPromptEdit = etVisualPrompt
        selectionQuickChips.clear()
        listOf(
            "Identify" to "Identify what is in this image",
            "Explain" to "Explain this concisely",
            "Translate" to "Translate the text to English",
            "Price" to "Find product name and typical price",
            "Summary" to "Summarize key facts"
        ).forEach { (label, fullPrompt) ->
            val chip = TextView(context).apply {
                text = label
                textSize = 10.5f
                setTextColor(Color.parseColor(if (isDarkTheme) "#E2E8F0" else "#121318"))
                setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(9f)
                    setColor(Color.parseColor(if (isDarkTheme) "#1E293B" else "#F1F5F9"))
                    setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#338B5CF6" else "#CBD5E1"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(5f) }
                setOnClickListener { submitVisualCropWithPrompt(fullPrompt) }
            }
            selectionQuickChips.add(chip)
            quickChipRow.addView(chip)
        }
        quickChipScroll.addView(quickChipRow)
        promptPillCard.addView(quickChipScroll)
        applyThemePalette(isDarkTheme)

        fun hidePromptKeyboard() {
            try {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(etVisualPrompt.windowToken, 0)
            } catch (_: Exception) {}
        }

        fun dismissPromptPillForRecrop() {
            pendingVisualShape = null
            etVisualPrompt.setText("")
            promptPillCard.visibility = View.GONE
            canvasView.inputLocked = false
            canvasView.setCommittedHighlightShape(null)
            hidePromptKeyboard()
        }

        handleSelectionBack = {
            if (promptPillCard.visibility == View.VISIBLE) {
                dismissPromptPillForRecrop()
            } else {
                exitAllCaptureOverlays()
            }
        }
        canvasView.onLockedOutsideTap = {
            hidePromptKeyboard()
        }
        @Suppress("UNCHECKED_CAST")
        (topStrip.tag as? ((() -> Unit) -> Unit))?.invoke {
            if (promptPillCard.visibility == View.VISIBLE) {
                dismissPromptPillForRecrop()
            }
        }

        btnRecrop.setOnClickListener {
            dismissPromptPillForRecrop()
        }
        btnVisualSearchGo.setOnClickListener {
            submitVisualCropWithPrompt(etVisualPrompt.text?.toString().orEmpty())
        }
        etVisualPrompt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                submitVisualCropWithPrompt(etVisualPrompt.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }
        val promptPillParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            setMargins(dp(14f), dp(12f), dp(14f), dp(22f))
        }
        root.addView(promptPillCard, promptPillParams)

        canvasView.onPinCountChanged = { count -> updateHintText(count) }
        canvasView.onShapeCompleted = { shape ->
            val visualCb = pendingAgentVisualSearchCallback
            val agentCropCb = pendingAgentRegionCropCallback
            if (visualCb != null) {
                pendingVisualShape = shape
                canvasView.inputLocked = true
                canvasView.setCommittedHighlightShape(shape)
                val b = computeShapeBounds(shape)
                val (_, sh) = screenSize()
                val viewScaleY = if (canvasView.height > 0 && bitmap.height > 0) {
                    canvasView.height.toFloat() / bitmap.height.toFloat()
                } else {
                    1f
                }
                val viewBottom = b.bottom * viewScaleY
                val viewTop = b.top * viewScaleY
                val placeAbove = viewBottom > sh * 0.62f && viewTop > dpF(210f)
                promptPillParams.gravity = if (placeAbove) Gravity.TOP else Gravity.BOTTOM
                promptPillParams.topMargin = if (placeAbove) max(dp(92f), (viewTop - dpF(164f)).roundToInt()) else dp(12f)
                promptPillParams.bottomMargin = if (placeAbove) dp(12f) else max(dp(22f), (sh - viewBottom - dpF(156f)).roundToInt().coerceAtMost(dp(140f)))
                promptPillCard.layoutParams = promptPillParams
                tvPromptTitle.text = "✦ AI Visual Search · ${b.width().roundToInt()}×${b.height().roundToInt()}"
                promptPillCard.animate().cancel()
                promptPillCard.alpha = 0f
                promptPillCard.translationY = dpF(if (placeAbove) -14f else 18f)
                promptPillCard.visibility = View.VISIBLE
                promptPillCard.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(190L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else if (agentCropCb != null) {
                pendingAgentRegionCropCallback = null
                pendingAgentCropHint = null
                val src = frozenBitmap
                val croppedForAgent = if (src != null && !src.isRecycled) {
                    renderCutoutBitmap(
                        source = src,
                        shape = shape,
                        opacity255 = 255,
                        borderPx = 0f,
                        borderColor = Color.TRANSPARENT,
                        solidBg = true,
                        cornerRadiusPx = 0f
                    )
                } else {
                    null
                }
                exitAllCaptureOverlays()
                agentCropCb.invoke(croppedForAgent)
            } else if (mode == MODE_MULTI) {
                queuedShapes.add(shape)
                tvBatchCount?.text = "${queuedShapes.size} selected"
                updateHintText(0)
                canvasView.invalidate()
            } else {
                openPreviewPanel(listOf(shape))
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            softInputMode = FerritePlatformCompat.overlaySoftInputModeCompat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            root.alpha = 0f
            windowManager.addView(root, params)
            selectionRoot = root
            registerOverlayBackApi33(root, isPreview = false) {
                handleSelectionBack()
            }
            root.requestFocus()
            root.animate()
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } catch (_: Exception) {
            exitAllCaptureOverlays()
        }
    }

    private fun openPreviewPanel(shapes: List<CutoutShape>) {
        val src = frozenBitmap
        if (src == null || src.isRecycled) {
            exitAllCaptureOverlays()
            return
        }
        removeSelectionOverlay()
        removePreviewOverlay()

        val initialBorderDp = prefs.getInt(KEY_DEFAULT_BORDER_DP, DEFAULT_BORDER_WIDTH_DP).coerceIn(0, 16)
        val initialCornerDp = prefs.getInt(KEY_DEFAULT_CORNER_RADIUS_DP, DEFAULT_CORNER_RADIUS_DP).coerceIn(0, 48)
        val initialSolidBg = prefs.getString(KEY_SAVE_FORMAT, DEFAULT_SAVE_FORMAT) == FORMAT_PNG_SOLID
        val defaultBorderColor = parseColorSafe(
            prefs.getString(KEY_DEFAULT_BORDER_COLOR, DEFAULT_BORDER_COLOR),
            Color.WHITE
        )

        var opacityPct = 100
        var borderColor = defaultBorderColor
        var borderWidthDp = initialBorderDp
        var cornerRadiusDp = initialCornerDp
        var stylePreset = CutoutEditorCore.PRESET_CLEAN
        var solidBg = initialSolidBg
        var savedNonPolaroidState = CutoutPresetState(CutoutEditorCore.PRESET_CLEAN, initialSolidBg, initialCornerDp)

        var activeDrawer = "none" // "none", "frame", "brush"
        var activeBrushTool = CutoutBrushTool.NONE
        var brushColor = Color.parseColor("#38BDF8")
        var brushSizeLevel = 1 // 0=S, 1=M, 2=L
        var autoRedactApplied = false
        val undoRedo = CutoutEditorCore.UndoRedoStack()

        var zoomScale = 1f
        var panX = 0f
        var panY = 0f
        var selectedIndex = 0
        var renderedBitmaps: List<Bitmap> = emptyList()
        var contentRectInBmp: RectF = RectF(0f, 0f, 1f, 1f)
        var confirmDiscardVisible = false

        val swatchPalette = listOf(
            Color.WHITE,
            Color.parseColor("#38BDF8"),
            Color.parseColor("#A855F7"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#22C55E"),
            Color.parseColor("#0F172A")
        )

        isDarkTheme = true
        previewSliderValueViews.clear()
        var stepBackAction: () -> Unit = { exitAllCaptureOverlays() }
        val root = BackInterceptFrameLayout(context) {
            stepBackAction()
        }.apply {
            setBackgroundColor(Color.parseColor("#F005060B"))
        }

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(36f), dp(10f), dp(14f))
        }

        // ---- Floating Slim Top Bar ----
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(2f), dp(6f), dp(2f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor("#CC111625"))
                setStroke(dp(1f), Color.parseColor("#2638BDF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(50f)
            )
        }

        val btnClose = makeVectorDockButton(
            kind = "close",
            label = "",
            tint = Color.parseColor("#E2E8F0"),
            compact = true
        ) {
            stepBackAction()
        }

        val tvHeader = TextView(context).apply {
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = if (shapes.size > 1) "1/${shapes.size} · 1.0×" else "PNG · 1.0×"
            layoutParams = LinearLayout.LayoutParams(0, dp(48f), 1f)
        }
        previewHeaderView = tvHeader

        val btnUndo = makeVectorDockButton(
            kind = "undo",
            label = "",
            tint = Color.parseColor("#CBD5E1"),
            compact = true
        ) { }
        val btnRedo = makeVectorDockButton(
            kind = "redo",
            label = "",
            tint = Color.parseColor("#CBD5E1"),
            compact = true
        ) { }

        val btnSaveTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(40f)
            setPadding(dp(10f), dp(0f), dp(12f), dp(0f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(Color.parseColor("#2E22C55E"))
                setStroke(dp(1f), Color.parseColor("#AA22C55E"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40f)
            ).apply { marginStart = dp(4f) }
            addView(CutoutVectorIconView(context, "save", Color.parseColor("#4ADE80")).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18f), dp(18f)).apply { marginEnd = dp(5f) }
            })
            addView(TextView(context).apply {
                text = "Save"
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#86EFAC"))
            })
            contentDescription = "Save PNG to Pictures/Ferrite"
        }

        topBar.addView(btnClose, LinearLayout.LayoutParams(dp(44f), dp(48f)))
        topBar.addView(tvHeader)
        topBar.addView(btnUndo, LinearLayout.LayoutParams(dp(38f), dp(48f)))
        topBar.addView(btnRedo, LinearLayout.LayoutParams(dp(38f), dp(48f)))
        topBar.addView(btnSaveTop)
        contentCol.addView(topBar)

        // Inline discard confirmation strip (zero AlertDialog.Builder)
        val discardBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12f), dp(6f), dp(8f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(Color.parseColor("#E61E1420"))
                setStroke(dp(1f), Color.parseColor("#88EF4444"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
        }
        val tvDiscardMsg = TextView(context).apply {
            text = "Discard marks & exit?"
            textSize = 11.5f
            setTextColor(Color.parseColor("#FECACA"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnDiscardKeep = TextView(context).apply {
            text = "Keep"
            textSize = 11.5f
            gravity = Gravity.CENTER
            minHeight = dp(40f)
            setPadding(dp(12f), 0, dp(12f), 0)
            setTextColor(Color.parseColor("#E2E8F0"))
            setOnClickListener {
                confirmDiscardVisible = false
                discardBar.visibility = View.GONE
            }
        }
        val btnDiscardExit = TextView(context).apply {
            text = "Discard"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = dp(40f)
            setPadding(dp(12f), 0, dp(12f), 0)
            setTextColor(Color.parseColor("#FCA5A5"))
            setOnClickListener {
                confirmDiscardVisible = false
                discardBar.visibility = View.GONE
                val keepBmp = frozenBitmap
                renderedBitmaps.forEach { safeRecycleDeferred(it) }
                renderedBitmaps = emptyList()
                if (keepBmp != null && !keepBmp.isRecycled) {
                    openSelectionWithBitmap(keepBmp, currentMode)
                } else {
                    exitAllCaptureOverlays()
                }
            }
        }
        discardBar.addView(tvDiscardMsg)
        discardBar.addView(btnDiscardKeep)
        discardBar.addView(btnDiscardExit)
        contentCol.addView(discardBar)

        // ---- Canvas-First Checkerboard Zoom/Pan Stage (~78% viewport) ----
        val stageFrame = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
            background = GradientDrawable().apply {
                cornerRadius = dpF(18f)
                setColor(Color.parseColor("#0B101D"))
                setStroke(dp(1f), Color.parseColor("#2438BDF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(8f)
                bottomMargin = dp(8f)
            }
        }

        val checkerView = object : View(context) {
            private val cellPaint = Paint().apply { color = Color.parseColor("#131C2E") }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (solidBg || stylePreset == CutoutEditorCore.PRESET_POLAROID) return
                val tile = dpF(11f)
                var y = 0f
                var row = 0
                while (y < height) {
                    var x = if (row % 2 == 0) 0f else tile
                    while (x < width) {
                        canvas.drawRect(x, y, x + tile, y + tile, cellPaint)
                        x += tile * 2f
                    }
                    y += tile
                    row++
                }
            }
        }

        val previewImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        previewImageView = previewImage

        // Live vector overlay for in-progress stroke / arrow / redact drag
        var liveStrokePoints: MutableList<CutoutNormPoint> = mutableListOf()
        var liveDragStart: CutoutNormPoint? = null
        var liveDragEnd: CutoutNormPoint? = null
        val liveOverlay = object : View(context) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val bmp = renderedBitmaps.getOrNull(selectedIndex) ?: return
                val dr = computeDisplayedBitmapRect(previewImage, bmp.width, bmp.height) ?: return
                val cLeft = dr.left + contentRectInBmp.left * dr.width()
                val cTop = dr.top + contentRectInBmp.top * dr.height()
                val cW = (contentRectInBmp.right - contentRectInBmp.left) * dr.width()
                val cH = (contentRectInBmp.bottom - contentRectInBmp.top) * dr.height()

                val dragStart = liveDragStart
                val dragEnd = liveDragEnd
                if (activeBrushTool == CutoutBrushTool.REDACT && dragStart != null && dragEnd != null) {
                    val nr = CutoutEditorCore.mapDragToRedactRect(dragStart, dragEnd)
                    val rx = RectF(
                        cLeft + nr.left * cW,
                        cTop + nr.top * cH,
                        cLeft + nr.right * cW,
                        cTop + nr.bottom * cH
                    )
                    p.style = Paint.Style.FILL
                    p.color = Color.parseColor("#E6090D16")
                    canvas.drawRoundRect(rx, dpF(4f), dpF(4f), p)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = dpF(1.5f)
                    p.color = Color.parseColor("#AA38BDF8")
                    canvas.drawRoundRect(rx, dpF(4f), dpF(4f), p)
                } else if (activeBrushTool == CutoutBrushTool.ARROW && dragStart != null && dragEnd != null) {
                    val sx = cLeft + dragStart.x * cW
                    val sy = cTop + dragStart.y * cH
                    val ex = cLeft + dragEnd.x * cW
                    val ey = cTop + dragEnd.y * cH
                    val sw = max(2f, brushWidthNormForLevel(brushSizeLevel) * max(cW, cH))
                    drawArrowOnCanvas(canvas, sx, sy, ex, ey, brushColor, sw, p)
                } else if ((activeBrushTool == CutoutBrushTool.PEN || activeBrushTool == CutoutBrushTool.HIGHLIGHTER) && liveStrokePoints.size >= 2) {
                    val isHi = activeBrushTool == CutoutBrushTool.HIGHLIGHTER
                    val sw = max(2f, brushWidthNormForLevel(brushSizeLevel) * (if (isHi) 3.4f else 1f) * max(cW, cH))
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = sw
                    p.color = brushColor
                    p.alpha = if (isHi) 96 else 255
                    val path = Path()
                    path.moveTo(cLeft + liveStrokePoints[0].x * cW, cTop + liveStrokePoints[0].y * cH)
                    for (i in 1 until liveStrokePoints.size) {
                        path.lineTo(cLeft + liveStrokePoints[i].x * cW, cTop + liveStrokePoints[i].y * cH)
                    }
                    canvas.drawPath(path, p)
                    p.alpha = 255
                }
            }
        }

        val zoomContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(previewImage)
            addView(liveOverlay)
        }
        stageFrame.addView(checkerView)
        stageFrame.addView(zoomContainer)
        contentCol.addView(stageFrame)

        // Optional thumbnail row for Multi-Cutout batch
        val thumbRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        if (shapes.size > 1) {
            val hScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(thumbRow)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6f) }
            }
            contentCol.addView(hScroll)
        }

        // ---- Expandable Drawer Host (ONLY ONE open at a time; closed by default) ----
        val drawerHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor("#E6111625"))
                setStroke(dp(1f), Color.parseColor("#2E38BDF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }
        contentCol.addView(drawerHost)

        // ---- Single 5-Icon Minimal Bottom Dock ----
        val bottomDock = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4f), dp(2f), dp(4f), dp(2f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(18f)
                setColor(Color.parseColor("#CC111625"))
                setStroke(dp(1f), Color.parseColor("#2A38BDF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(58f)
            )
        }
        previewControlCard = bottomDock
        contentCol.addView(bottomDock)

        fun updateHeaderText() {
            val active = renderedBitmaps.getOrNull(selectedIndex)
            val zoomLabel = String.format(java.util.Locale.US, "%.1f×", zoomScale)
            tvHeader.text = if (active == null) {
                "PNG · $zoomLabel"
            } else if (renderedBitmaps.size > 1) {
                "${selectedIndex + 1}/${renderedBitmaps.size} · ${active.width}×${active.height} · $zoomLabel"
            } else {
                "${active.width}×${active.height} · $zoomLabel"
            }
            btnUndo.alpha = if (undoRedo.canUndo()) 1f else 0.35f
            btnUndo.isEnabled = undoRedo.canUndo()
            btnRedo.alpha = if (undoRedo.canRedo()) 1f else 0.35f
            btnRedo.isEnabled = undoRedo.canRedo()
        }

        fun applyZoomTransform() {
            val clamped = CutoutEditorCore.clampZoomPan(
                zoomScale,
                panX,
                panY,
                stageFrame.width.toFloat(),
                stageFrame.height.toFloat()
            )
            zoomScale = clamped.scale
            panX = clamped.panX
            panY = clamped.panY
            zoomContainer.scaleX = zoomScale
            zoomContainer.scaleY = zoomScale
            zoomContainer.translationX = panX
            zoomContainer.translationY = panY
            updateHeaderText()
        }

        tvHeader.setOnClickListener {
            if (zoomScale > 1.01f) {
                zoomScale = 1f
                panX = 0f
                panY = 0f
                applyZoomTransform()
            }
        }

        fun releasePreviewBitmaps() {
            previewImage.setImageDrawable(null)
            thumbRow.removeAllViews()
            val old = renderedBitmaps
            renderedBitmaps = emptyList()
            old.forEach { safeRecycleDeferred(it) }
        }

        stepBackAction = {
            if (activeDrawer != "none") {
                activeDrawer = "none"
                drawerHost.visibility = View.GONE
            } else if (undoRedo.hasEdits() && !confirmDiscardVisible) {
                confirmDiscardVisible = true
                discardBar.visibility = View.VISIBLE
            } else {
                releasePreviewBitmaps()
                val keepBmp = frozenBitmap
                if (keepBmp != null && !keepBmp.isRecycled) {
                    openSelectionWithBitmap(keepBmp, currentMode)
                } else {
                    exitAllCaptureOverlays()
                }
            }
        }

        fun rebuildPreviews() {
            releasePreviewBitmaps()
            val opacity255 = ((opacityPct / 100f) * 255f).roundToInt().coerceIn(25, 255)
            val cornerPx = dpF(cornerRadiusDp.toFloat())
            val strokeColor = if (stylePreset == CutoutEditorCore.PRESET_GLOW && borderColor == Color.WHITE) {
                Color.parseColor("#38BDF8")
            } else {
                borderColor
            }
            val effectiveBorderPx = dpF(borderWidthDp.toFloat())
            val strokesSnapshot = undoRedo.strokes()
            val redactsSnapshot = undoRedo.redactRects()
            val renderedPairs = shapes.mapNotNull { shape ->
                renderCutoutBitmapEnhanced(
                    source = src,
                    shape = shape,
                    preset = stylePreset,
                    opacity255 = opacity255,
                    borderPx = effectiveBorderPx,
                    borderColor = strokeColor,
                    solidBg = solidBg,
                    cornerRadiusPx = cornerPx,
                    redacts = redactsSnapshot,
                    strokes = strokesSnapshot
                )
            }
            renderedBitmaps = renderedPairs.map { it.first }
            if (renderedBitmaps.isNotEmpty()) {
                val safeIdx = selectedIndex.coerceIn(0, renderedBitmaps.lastIndex)
                selectedIndex = safeIdx
                contentRectInBmp = renderedPairs[safeIdx].second
                previewImage.setImageBitmap(renderedBitmaps[safeIdx])
                checkerView.invalidate()
                if (shapes.size > 1) {
                    renderedBitmaps.forEachIndexed { idx, bmp ->
                        val iv = ImageView(context).apply {
                            setImageBitmap(bmp)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
                            background = GradientDrawable().apply {
                                cornerRadius = dpF(8f)
                                setColor(Color.parseColor("#0F172A"))
                                setStroke(
                                    dp(if (idx == safeIdx) 2f else 1f),
                                    if (idx == safeIdx) Color.parseColor("#38BDF8") else Color.parseColor("#33FFFFFF")
                                )
                            }
                            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f)).apply {
                                marginEnd = dp(6f)
                            }
                            setOnClickListener {
                                selectedIndex = idx
                                rebuildPreviews()
                            }
                        }
                        thumbRow.addView(iv)
                    }
                }
            }
            liveOverlay.invalidate()
            updateHeaderText()
        }

        btnUndo.setOnClickListener {
            if (undoRedo.undo() != null) rebuildPreviews()
        }
        btnRedo.setOnClickListener {
            if (undoRedo.redo() != null) rebuildPreviews()
        }

        btnSaveTop.setOnClickListener {
            val savedCount = saveCutoutBitmapsToGallery(renderedBitmaps)
            Toast.makeText(
                context,
                if (savedCount > 1) "Saved $savedCount PNGs to Pictures/Ferrite"
                else if (savedCount == 1) "Saved PNG to Pictures/Ferrite"
                else "Unable to save cutout",
                Toast.LENGTH_SHORT
            ).show()
            releasePreviewBitmaps()
            exitAllCaptureOverlays()
        }

        // ---- Gesture Handling: Pinch Zoom + Double-Tap + Pan + Matrix-Mapped Brush/Redact ----
        val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomScale = CutoutEditorCore.clampZoom(zoomScale * detector.scaleFactor)
                applyZoomTransform()
                return true
            }
        })
        val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (zoomScale > 1.05f) {
                    zoomScale = 1f
                    panX = 0f
                    panY = 0f
                } else {
                    zoomScale = 2f
                }
                applyZoomTransform()
                return true
            }
        })

        var lastPanX = 0f
        var lastPanY = 0f
        var isDrawing = false
        var multiTouchActive = false

        fun mapEventToContentNorm(ev: MotionEvent): CutoutNormPoint? {
            val bmp = renderedBitmaps.getOrNull(selectedIndex) ?: return null
            val dr = computeDisplayedBitmapRect(previewImage, bmp.width, bmp.height) ?: return null
            val cLeft = dr.left + contentRectInBmp.left * dr.width()
            val cTop = dr.top + contentRectInBmp.top * dr.height()
            val cW = (contentRectInBmp.right - contentRectInBmp.left) * dr.width()
            val cH = (contentRectInBmp.bottom - contentRectInBmp.top) * dr.height()
            // Convert stage coordinates back into unscaled zoomContainer coordinates
            val cx = stageFrame.width * 0.5f
            val cy = stageFrame.height * 0.5f
            val localX = (ev.x - cx - panX) / zoomScale + cx
            val localY = (ev.y - cy - panY) / zoomScale + cy
            return CutoutEditorCore.mapViewToNorm(localX, localY, cLeft, cTop, cW, cH)
        }

        stageFrame.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            tapDetector.onTouchEvent(ev)
            if (ev.pointerCount >= 2) {
                multiTouchActive = true
                if (isDrawing) {
                    isDrawing = false
                    liveStrokePoints.clear()
                    liveDragStart = null
                    liveDragEnd = null
                    liveOverlay.invalidate()
                }
                val fx = (ev.getX(0) + ev.getX(1)) * 0.5f
                val fy = (ev.getY(0) + ev.getY(1)) * 0.5f
                if (ev.actionMasked == MotionEvent.ACTION_MOVE && lastPanX != 0f) {
                    panX += fx - lastPanX
                    panY += fy - lastPanY
                    applyZoomTransform()
                }
                lastPanX = fx
                lastPanY = fy
                return@setOnTouchListener true
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    multiTouchActive = false
                    lastPanX = ev.x
                    lastPanY = ev.y
                    if (activeBrushTool != CutoutBrushTool.NONE) {
                        val pt = mapEventToContentNorm(ev)
                        if (pt != null) {
                            isDrawing = true
                            if (activeBrushTool == CutoutBrushTool.PEN || activeBrushTool == CutoutBrushTool.HIGHLIGHTER) {
                                liveStrokePoints = mutableListOf(pt)
                            } else {
                                liveDragStart = pt
                                liveDragEnd = pt
                            }
                            liveOverlay.invalidate()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (multiTouchActive) return@setOnTouchListener true
                    if (isDrawing && activeBrushTool != CutoutBrushTool.NONE) {
                        val pt = mapEventToContentNorm(ev)
                        if (pt != null) {
                            if (activeBrushTool == CutoutBrushTool.PEN || activeBrushTool == CutoutBrushTool.HIGHLIGHTER) {
                                liveStrokePoints.add(pt)
                            } else {
                                liveDragEnd = pt
                            }
                            liveOverlay.invalidate()
                        }
                    } else if (zoomScale > 1.02f) {
                        panX += ev.x - lastPanX
                        panY += ev.y - lastPanY
                        lastPanX = ev.x
                        lastPanY = ev.y
                        applyZoomTransform()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lastPanX = 0f
                    lastPanY = 0f
                    if (isDrawing) {
                        isDrawing = false
                        when (activeBrushTool) {
                            CutoutBrushTool.REDACT -> {
                                val s = liveDragStart
                                val e = liveDragEnd
                                if (s != null && e != null) {
                                    undoRedo.push(CutoutEditorAction.AddRedact(CutoutEditorCore.mapDragToRedactRect(s, e)))
                                    rebuildPreviews()
                                }
                            }
                            CutoutBrushTool.ARROW -> {
                                val s = liveDragStart
                                val e = liveDragEnd
                                if (s != null && e != null && hypot((e.x - s.x).toDouble(), (e.y - s.y).toDouble()) > 0.02) {
                                    undoRedo.push(
                                        CutoutEditorAction.AddStroke(
                                            CutoutStrokeMark(
                                                kind = CutoutStrokeKind.ARROW,
                                                colorArgb = brushColor,
                                                widthNorm = brushWidthNormForLevel(brushSizeLevel),
                                                points = listOf(s, e)
                                            )
                                        )
                                    )
                                    rebuildPreviews()
                                }
                            }
                            CutoutBrushTool.PEN, CutoutBrushTool.HIGHLIGHTER -> {
                                if (liveStrokePoints.size >= 2) {
                                    val isHi = activeBrushTool == CutoutBrushTool.HIGHLIGHTER
                                    undoRedo.push(
                                        CutoutEditorAction.AddStroke(
                                            CutoutStrokeMark(
                                                kind = if (isHi) CutoutStrokeKind.HIGHLIGHTER else CutoutStrokeKind.PEN,
                                                colorArgb = brushColor,
                                                widthNorm = brushWidthNormForLevel(brushSizeLevel) * (if (isHi) 3.4f else 1f),
                                                points = liveStrokePoints.toList()
                                            )
                                        )
                                    )
                                    rebuildPreviews()
                                }
                            }
                            else -> Unit
                        }
                        liveStrokePoints.clear()
                        liveDragStart = null
                        liveDragEnd = null
                        liveOverlay.invalidate()
                    }
                    multiTouchActive = false
                    true
                }
                else -> false
            }
        }

        // ---- Drawer Builders ----
        var rebuildDrawerAndDock: () -> Unit = {}

        fun makeDrawerPill(label: String, active: Boolean, accentHex: String = "#38BDF8", onTap: () -> Unit): TextView {
            val ink = Color.parseColor(accentHex)
            return TextView(context).apply {
                text = label
                textSize = 11f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                minHeight = dp(38f)
                setPadding(dp(11f), dp(0f), dp(11f), dp(0f))
                setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(10f)
                    setColor(if (active) Color.argb(70, Color.red(ink), Color.green(ink), Color.blue(ink)) else Color.parseColor("#18FFFFFF"))
                    setStroke(dp(1f), if (active) ink else Color.parseColor("#2AFFFFFF"))
                }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38f)).apply {
                    marginEnd = dp(6f)
                }
                setOnClickListener { onTap() }
            }
        }

        fun makeSwatchRow(label: String, activeColor: Int, onPick: (Int) -> Unit): LinearLayout {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42f)).apply {
                    topMargin = dp(6f)
                }
            }
            row.addView(TextView(context).apply {
                text = label
                textSize = 11f
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(dp(50f), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            swatchPalette.forEach { colorVal ->
                val selected = colorVal == activeColor
                val wrap = FrameLayout(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f)).apply { marginEnd = dp(6f) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setStroke(dp(if (selected) 2f else 1f), if (selected) Color.parseColor("#38BDF8") else Color.parseColor("#33FFFFFF"))
                    }
                    addView(View(context).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(colorVal)
                            setStroke(dp(1f), Color.parseColor("#44FFFFFF"))
                        }
                        layoutParams = FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.CENTER)
                    })
                    setOnClickListener { onPick(colorVal) }
                }
                row.addView(wrap)
            }
            return row
        }

        fun makeCyberSlider(label: String, maxVal: Int, initial: Int, valueText: String, onChanged: (Int, TextView) -> Unit): LinearLayout {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38f)).apply {
                    topMargin = dp(2f)
                }
            }
            val tvLabel = TextView(context).apply {
                text = label
                textSize = 11f
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(dp(52f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val tvVal = TextView(context).apply {
                text = valueText
                textSize = 11f
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                gravity = Gravity.END
                setTextColor(Color.parseColor("#E2E8F0"))
                layoutParams = LinearLayout.LayoutParams(dp(44f), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val seek = SeekBar(context).apply {
                max = maxVal
                progress = initial.coerceIn(0, maxVal)
                val cyan = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                progressTintList = cyan
                thumbTintList = cyan
                progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#3364748B"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) onChanged(progress, tvVal)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            row.addView(tvLabel)
            row.addView(seek)
            row.addView(tvVal)
            return row
        }

        rebuildDrawerAndDock = {
            drawerHost.removeAllViews()
            if (activeDrawer == "frame") {
                drawerHost.visibility = View.VISIBLE
                val presetRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                listOf(
                    CutoutEditorCore.PRESET_CLEAN to "Clean",
                    CutoutEditorCore.PRESET_GLOW to "Glow",
                    CutoutEditorCore.PRESET_POLAROID to "Polaroid"
                ).forEach { (id, title) ->
                    presetRow.addView(makeDrawerPill(title, stylePreset == id) {
                        val currentState = CutoutPresetState(stylePreset, solidBg, cornerRadiusDp)
                        val (nextState, saved) = CutoutEditorCore.applyPresetTransition(currentState, savedNonPolaroidState, id)
                        savedNonPolaroidState = saved
                        stylePreset = nextState.preset
                        solidBg = nextState.solidBg
                        cornerRadiusDp = nextState.cornerRadiusDp
                        rebuildDrawerAndDock()
                        rebuildPreviews()
                    })
                }
                presetRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                presetRow.addView(makeDrawerPill("Reset", false, "#F59E0B") {
                    stylePreset = CutoutEditorCore.PRESET_CLEAN
                    opacityPct = 100
                    borderColor = defaultBorderColor
                    borderWidthDp = initialBorderDp
                    cornerRadiusDp = initialCornerDp
                    solidBg = initialSolidBg
                    savedNonPolaroidState = CutoutPresetState(CutoutEditorCore.PRESET_CLEAN, initialSolidBg, initialCornerDp)
                    autoRedactApplied = false
                    undoRedo.clear()
                    zoomScale = 1f
                    panX = 0f
                    panY = 0f
                    applyZoomTransform()
                    rebuildDrawerAndDock()
                    rebuildPreviews()
                })
                drawerHost.addView(presetRow)
                drawerHost.addView(makeSwatchRow("Color", borderColor) { picked ->
                    borderColor = picked
                    rebuildDrawerAndDock()
                    rebuildPreviews()
                })
                drawerHost.addView(makeCyberSlider("Alpha", 90, opacityPct - 10, "${opacityPct}%") { p, tv ->
                    opacityPct = (p + 10).coerceIn(10, 100)
                    tv.text = "${opacityPct}%"
                    rebuildPreviews()
                })
                drawerHost.addView(makeCyberSlider("Border", 16, borderWidthDp, "${borderWidthDp}dp") { p, tv ->
                    borderWidthDp = p.coerceIn(0, 16)
                    tv.text = "${borderWidthDp}dp"
                    rebuildPreviews()
                })
                if (shapes.any { it.kind == MODE_RECT }) {
                    drawerHost.addView(makeCyberSlider("Corner", 48, cornerRadiusDp, "${cornerRadiusDp}dp") { p, tv ->
                        cornerRadiusDp = p.coerceIn(0, 48)
                        tv.text = "${cornerRadiusDp}dp"
                        rebuildPreviews()
                    })
                }
            } else if (activeDrawer == "brush") {
                drawerHost.visibility = View.VISIBLE
                val toolScroll = HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                }
                val toolRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                listOf(
                    CutoutBrushTool.PEN to "Pen",
                    CutoutBrushTool.HIGHLIGHTER to "Mark",
                    CutoutBrushTool.ARROW to "Arrow",
                    CutoutBrushTool.REDACT to "Redact"
                ).forEach { (tool, title) ->
                    toolRow.addView(makeDrawerPill(title, activeBrushTool == tool, if (tool == CutoutBrushTool.REDACT) "#F59E0B" else "#38BDF8") {
                        activeBrushTool = if (activeBrushTool == tool) CutoutBrushTool.NONE else tool
                        rebuildDrawerAndDock()
                    })
                }
                toolRow.addView(makeDrawerPill(if (autoRedactApplied) "Auto On" else "Auto", autoRedactApplied, "#F59E0B") {
                    val active = renderedBitmaps.getOrNull(selectedIndex)
                    if (!OfflineOcrFacade.isSupported) {
                        activeBrushTool = CutoutBrushTool.REDACT
                        Toast.makeText(context, "Core edition: drag over text to redact", Toast.LENGTH_SHORT).show()
                        rebuildDrawerAndDock()
                        return@makeDrawerPill
                    }
                    if (active == null) return@makeDrawerPill
                    Toast.makeText(context, "Scanning lines for emails, phones & codes…", Toast.LENGTH_SHORT).show()
                    OfflineOcrFacade(context).recognizeLineBoxes(
                        active,
                        onSuccess = { lines ->
                            val hits = CutoutEditorCore.filterSensitiveLineBoxes(lines, active.width, active.height)
                            if (hits.isEmpty()) {
                                activeBrushTool = CutoutBrushTool.REDACT
                                Toast.makeText(context, "No sensitive text found — drag to redact", Toast.LENGTH_SHORT).show()
                            } else {
                                autoRedactApplied = true
                                hits.forEach { box -> undoRedo.push(CutoutEditorAction.AddRedact(box)) }
                                Toast.makeText(context, "Redacted ${hits.size} sensitive line(s)", Toast.LENGTH_SHORT).show()
                                rebuildPreviews()
                            }
                            rebuildDrawerAndDock()
                        },
                        onFailure = {
                            activeBrushTool = CutoutBrushTool.REDACT
                            Toast.makeText(context, "Drag over preview to redact manually", Toast.LENGTH_SHORT).show()
                            rebuildDrawerAndDock()
                        }
                    )
                })
                if (OfflineOcrFacade.isSupported) {
                    toolRow.addView(makeDrawerPill("OCR", false, "#22C55E") {
                        val active = renderedBitmaps.getOrNull(selectedIndex) ?: return@makeDrawerPill
                        OfflineOcrFacade(context).recognizeBitmap(
                            active,
                            onSuccess = { text ->
                                val clean = text.trim()
                                if (clean.isEmpty()) {
                                    Toast.makeText(context, "No readable text detected", Toast.LENGTH_SHORT).show()
                                } else {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Ferrite OCR Text", clean))
                                    Toast.makeText(context, "Copied OCR text (${clean.length} chars)", Toast.LENGTH_SHORT).show()
                                }
                            },
                            onFailure = { err -> Toast.makeText(context, err, Toast.LENGTH_SHORT).show() }
                        )
                    })
                }
                toolRow.addView(makeDrawerPill("Sketch", false, "#A855F7") {
                    if (AppLockManager.isDuressSessionActive()) {
                        Toast.makeText(context, "Unavailable in this session", Toast.LENGTH_SHORT).show()
                        return@makeDrawerPill
                    }
                    val active = renderedBitmaps.getOrNull(selectedIndex) ?: return@makeDrawerPill
                    val uri = runCatching {
                        val outFile = File(context.cacheDir, "sketch_import.png")
                        FileOutputStream(outFile).use { fos ->
                            active.compress(Bitmap.CompressFormat.PNG, 100, fos)
                            fos.flush()
                        }
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                    }.getOrNull()
                    if (uri != null) {
                        releasePreviewBitmaps()
                        exitAllCaptureOverlays()
                        runCatching {
                            context.startActivity(
                                Intent(context, com.example.floatingvolume.sketch.SketchMiniActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    putExtra(com.example.floatingvolume.sketch.SketchMiniActivity.EXTRA_SOURCE_URI, uri.toString())
                                    data = uri
                                }
                            )
                        }
                    } else {
                        Toast.makeText(context, "Unable to open in Sketch", Toast.LENGTH_SHORT).show()
                    }
                })
                toolScroll.addView(toolRow)
                drawerHost.addView(toolScroll)
                drawerHost.addView(makeSwatchRow("Ink", brushColor) { picked ->
                    brushColor = picked
                    rebuildDrawerAndDock()
                })
                val sizeRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply {
                        topMargin = dp(4f)
                    }
                }
                sizeRow.addView(TextView(context).apply {
                    text = "Size"
                    textSize = 11f
                    setTextColor(Color.parseColor("#94A3B8"))
                    layoutParams = LinearLayout.LayoutParams(dp(50f), ViewGroup.LayoutParams.WRAP_CONTENT)
                })
                listOf(0 to "S", 1 to "M", 2 to "L").forEach { (lvl, lbl) ->
                    sizeRow.addView(makeDrawerPill(lbl, brushSizeLevel == lvl) {
                        brushSizeLevel = lvl
                        rebuildDrawerAndDock()
                    })
                }
                sizeRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                if (undoRedo.hasEdits()) {
                    sizeRow.addView(makeDrawerPill("Clear", false, "#EF4444") {
                        autoRedactApplied = false
                        undoRedo.clear()
                        rebuildDrawerAndDock()
                        rebuildPreviews()
                    })
                }
                drawerHost.addView(sizeRow)
            } else {
                drawerHost.visibility = View.GONE
            }

            // Rebuild 5-icon bottom dock (zero look-alike icons!)
            bottomDock.removeAllViews()
            val cyan = Color.parseColor("#38BDF8")
            val idle = Color.parseColor("#CBD5E1")
            val dockItems = listOf(
                Triple("frame", "Frame", activeDrawer == "frame") to {
                    activeDrawer = if (activeDrawer == "frame") "none" else "frame"
                    if (activeDrawer != "brush") activeBrushTool = CutoutBrushTool.NONE
                    rebuildDrawerAndDock()
                },
                Triple("brush", "Brush", activeDrawer == "brush") to {
                    activeDrawer = if (activeDrawer == "brush") "none" else "brush"
                    if (activeDrawer == "brush" && activeBrushTool == CutoutBrushTool.NONE) {
                        activeBrushTool = CutoutBrushTool.PEN
                    } else if (activeDrawer == "none") {
                        activeBrushTool = CutoutBrushTool.NONE
                    }
                    rebuildDrawerAndDock()
                },
                Triple("copy", "Copy", false) to {
                    val active = renderedBitmaps.getOrNull(selectedIndex) ?: renderedBitmaps.firstOrNull()
                    if (active != null) copyCutoutBitmapToClipboard(active)
                },
                Triple("pin", "Pin", false) to {
                    val toPin = if (renderedBitmaps.size > 1) {
                        renderedBitmaps.map { it.copy(Bitmap.Config.ARGB_8888, false) }
                    } else {
                        renderedBitmaps.getOrNull(selectedIndex)?.let { listOf(it.copy(Bitmap.Config.ARGB_8888, false)) } ?: emptyList()
                    }
                    releasePreviewBitmaps()
                    exitAllCaptureOverlays()
                    toPin.forEachIndexed { idx, copyBmp -> spawnPinnedStickyCutout(copyBmp, idx) }
                },
                Triple("share", "Share", false) to {
                    shareCutoutBitmaps(renderedBitmaps)
                }
            )
            dockItems.forEach { (meta, action) ->
                val (kind, lbl, active) = meta
                val btn = makeVectorDockButton(kind, lbl, if (active) cyan else idle, compact = false, active = active, onClick = action)
                bottomDock.addView(btn, LinearLayout.LayoutParams(0, dp(52f), 1f))
            }
        }

        rebuildDrawerAndDock()
        rebuildPreviews()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        try {
            windowManager.addView(root, params)
            previewRoot = root
            registerOverlayBackApi33(root, isPreview = true) {
                stepBackAction()
            }
            root.requestFocus()
        } catch (_: Exception) {
            releasePreviewBitmaps()
            exitAllCaptureOverlays()
        }
    }

    private fun brushWidthNormForLevel(level: Int): Float = when (level) {
        0 -> 0.0045f
        2 -> 0.012f
        else -> 0.0075f
    }

    private fun computeDisplayedBitmapRect(iv: ImageView, bmpW: Int, bmpH: Int): RectF? {
        if (bmpW <= 0 || bmpH <= 0) return null
        val availW = (iv.width - iv.paddingLeft - iv.paddingRight).toFloat()
        val availH = (iv.height - iv.paddingTop - iv.paddingBottom).toFloat()
        if (availW <= 1f || availH <= 1f) return null
        val scale = min(availW / bmpW, availH / bmpH)
        val drawW = bmpW * scale
        val drawH = bmpH * scale
        val left = iv.paddingLeft + (availW - drawW) * 0.5f
        val top = iv.paddingTop + (availH - drawH) * 0.5f
        return RectF(left, top, left + drawW, top + drawH)
    }

    private fun drawArrowOnCanvas(
        canvas: Canvas,
        sx: Float,
        sy: Float,
        ex: Float,
        ey: Float,
        color: Int,
        strokeWidthPx: Float,
        paint: Paint
    ) {
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = strokeWidthPx
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(sx, sy, ex, ey, paint)
        val angle = kotlin.math.atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val headLen = max(strokeWidthPx * 3.4f, dpF(10f))
        val a1 = angle + Math.PI * 0.82
        val a2 = angle - Math.PI * 0.82
        val path = Path().apply {
            moveTo(ex, ey)
            lineTo((ex + headLen * kotlin.math.cos(a1)).toFloat(), (ey + headLen * kotlin.math.sin(a1)).toFloat())
            lineTo((ex + headLen * kotlin.math.cos(a2)).toFloat(), (ey + headLen * kotlin.math.sin(a2)).toFloat())
            close()
        }
        paint.style = Paint.Style.FILL
        canvas.drawPath(path, paint)
    }

    private fun makeVectorDockButton(
        kind: String,
        label: String,
        tint: Int,
        compact: Boolean,
        active: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        contentDescription = if (label.isNotEmpty()) label else kind
        if (active) {
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(Color.parseColor("#2A38BDF8"))
            }
        }
        addView(CutoutVectorIconView(context, kind, tint).apply {
            layoutParams = LinearLayout.LayoutParams(dp(if (compact) 20f else 21f), dp(if (compact) 20f else 21f))
        })
        if (label.isNotEmpty()) {
            addView(TextView(context).apply {
                text = label
                textSize = 10f
                setTextColor(tint)
                maxLines = 1
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2f)
                }
            })
        }
        setOnClickListener { onClick() }
    }

    private inner class CutoutVectorIconView(
        ctx: Context,
        private val kind: String,
        private val tint: Int
    ) : View(ctx) {
        private val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = tint
            strokeWidth = dpF(1.8f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = tint
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w * 0.5f
            val cy = h * 0.5f
            val s = min(w, h) * 0.34f
            when (kind) {
                "close" -> {
                    canvas.drawLine(cx - s, cy - s, cx + s, cy + s, sp)
                    canvas.drawLine(cx + s, cy - s, cx - s, cy + s, sp)
                }
                "save" -> {
                    canvas.drawLine(cx, cy - s, cx, cy + s * 0.45f, sp)
                    canvas.drawLine(cx - s * 0.55f, cy - s * 0.05f, cx, cy + s * 0.5f, sp)
                    canvas.drawLine(cx + s * 0.55f, cy - s * 0.05f, cx, cy + s * 0.5f, sp)
                    val tray = Path().apply {
                        moveTo(cx - s, cy + s * 0.4f)
                        lineTo(cx - s, cy + s * 0.9f)
                        lineTo(cx + s, cy + s * 0.9f)
                        lineTo(cx + s, cy + s * 0.4f)
                    }
                    canvas.drawPath(tray, sp)
                }
                "undo" -> {
                    val p = Path().apply {
                        moveTo(cx - s * 0.7f, cy - s * 0.1f)
                        lineTo(cx - s * 0.15f, cy - s * 0.65f)
                        moveTo(cx - s * 0.7f, cy - s * 0.1f)
                        lineTo(cx - s * 0.15f, cy + s * 0.45f)
                    }
                    canvas.drawPath(p, sp)
                    val arc = RectF(cx - s * 0.65f, cy - s * 0.1f, cx + s * 0.85f, cy + s * 1.15f)
                    canvas.drawArc(arc, -180f, 120f, false, sp)
                }
                "redo" -> {
                    val p = Path().apply {
                        moveTo(cx + s * 0.7f, cy - s * 0.1f)
                        lineTo(cx + s * 0.15f, cy - s * 0.65f)
                        moveTo(cx + s * 0.7f, cy - s * 0.1f)
                        lineTo(cx + s * 0.15f, cy + s * 0.45f)
                    }
                    canvas.drawPath(p, sp)
                    val arc = RectF(cx - s * 0.85f, cy - s * 0.1f, cx + s * 0.65f, cy + s * 1.15f)
                    canvas.drawArc(arc, -120f, 120f, false, sp)
                }
                "frame" -> {
                    canvas.drawRoundRect(cx - s, cy - s * 0.85f, cx + s, cy + s * 0.85f, dpF(2.5f), dpF(2.5f), sp)
                    canvas.drawRoundRect(cx - s * 0.55f, cy - s * 0.4f, cx + s * 0.55f, cy + s * 0.4f, dpF(1.5f), dpF(1.5f), sp)
                }
                "brush" -> {
                    val shaft = Path().apply {
                        moveTo(cx + s * 0.85f, cy - s * 0.85f)
                        lineTo(cx - s * 0.1f, cy + s * 0.15f)
                    }
                    canvas.drawPath(shaft, sp)
                    val tip = Path().apply {
                        moveTo(cx - s * 0.1f, cy + s * 0.15f)
                        quadTo(cx - s * 0.65f, cy + s * 0.05f, cx - s * 0.85f, cy + s * 0.85f)
                        quadTo(cx - s * 0.05f, cy + s * 0.65f, cx + s * 0.15f, cy + s * 0.05f)
                        close()
                    }
                    canvas.drawPath(tip, fp)
                }
                "copy" -> {
                    canvas.drawRoundRect(cx - s * 0.65f, cy - s * 0.55f, cx + s * 0.65f, cy + s * 0.9f, dpF(2f), dpF(2f), sp)
                    canvas.drawRoundRect(cx - s * 0.35f, cy - s * 0.9f, cx + s * 0.35f, cy - s * 0.45f, dpF(1.5f), dpF(1.5f), fp)
                }
                "pin" -> {
                    // Angled thumbtack / pushpin (zero resemblance to clipboard!)
                    canvas.save()
                    canvas.rotate(42f, cx, cy)
                    canvas.drawLine(cx - s * 0.55f, cy - s * 0.55f, cx + s * 0.55f, cy - s * 0.55f, sp)
                    canvas.drawLine(cx - s * 0.35f, cy - s * 0.55f, cx - s * 0.2f, cy + s * 0.1f, sp)
                    canvas.drawLine(cx + s * 0.35f, cy - s * 0.55f, cx + s * 0.2f, cy + s * 0.1f, sp)
                    canvas.drawLine(cx - s * 0.6f, cy + s * 0.1f, cx + s * 0.6f, cy + s * 0.1f, sp)
                    canvas.drawLine(cx, cy + s * 0.1f, cx, cy + s * 0.95f, sp)
                    canvas.restore()
                }
                "share" -> {
                    val r = dpF(2.3f)
                    val lx = cx - s * 0.65f
                    val rx = cx + s * 0.65f
                    val ty = cy - s * 0.65f
                    val by = cy + s * 0.65f
                    canvas.drawLine(lx, cy, rx, ty, sp)
                    canvas.drawLine(lx, cy, rx, by, sp)
                    canvas.drawCircle(lx, cy, r, fp)
                    canvas.drawCircle(rx, ty, r, fp)
                    canvas.drawCircle(rx, by, r, fp)
                }
            }
        }
    }

    private fun spawnPinnedStickyCutout(bitmap: Bitmap, offsetIdx: Int) {
        val (sw, sh) = screenSize()
        val aspectRatio = max(1, bitmap.height).toFloat() / max(1, bitmap.width).toFloat()
        val minW = dp(64f)
        val maxW = min(dp(300f), sw - dp(24f))
        var curW = min(dp(185f), maxW).coerceAtLeast(minW)
        var curH = max(dp(48f), (curW * aspectRatio).roundToInt()).coerceAtMost(sh - dp(96f))

        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val imageBox = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(curW, curH)
        }

        val img = ImageView(context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setStroke(dp(1f), Color.parseColor("#66FFFFFF"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val resizeGripHit = FrameLayout(context).apply {
            contentDescription = "Resize pinned cutout"
            layoutParams = FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.BOTTOM or Gravity.END)
        }
        val resizeGrip = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E638BDF8"))
                setStroke(dp(1.5f), Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(4f)
                bottomMargin = dp(4f)
            }
        }
        resizeGripHit.addView(resizeGrip)

        imageBox.addView(img)
        imageBox.addView(resizeGripHit)

        val miniBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(5f), dp(3f), dp(5f), dp(3f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(Color.parseColor("#EE0F172A"))
                setStroke(dp(1f), Color.parseColor("#33FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4f) }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dp(20f) + offsetIdx * dp(24f)).coerceIn(dp(8f), max(dp(8f), sw - curW - dp(8f)))
            y = (dp(88f) + offsetIdx * dp(28f)).coerceIn(dp(28f), max(dp(28f), sh - curH - dp(40f)))
        }

        fun applyPinWidth(nextW: Int) {
            curW = nextW.coerceIn(minW, maxW)
            curH = max(dp(44f), (curW * aspectRatio).roundToInt()).coerceAtMost(sh - dp(96f))
            val lp = imageBox.layoutParams
            lp.width = curW
            lp.height = curH
            imageBox.layoutParams = lp
            try { windowManager.updateViewLayout(wrapper, params) } catch (_: Exception) {}
        }

        val pinAlphaSeek = SeekBar(context).apply {
            max = 75
            progress = 75
            layoutParams = LinearLayout.LayoutParams(dp(76f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(4f)
                marginEnd = dp(4f)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val alphaPct = (progress + 25).coerceIn(25, 100)
                    img.alpha = alphaPct / 100f
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        val btnShrink = TextView(context).apply {
            text = "−"
            textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(44f)
            minHeight = dp(48f)
            setTextColor(Color.WHITE)
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            setOnClickListener { applyPinWidth(curW - dp(24f)) }
        }
        val btnGrow = TextView(context).apply {
            text = "+"
            textSize = 14f
            gravity = Gravity.CENTER
            minWidth = dp(44f)
            minHeight = dp(48f)
            setTextColor(Color.WHITE)
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            setOnClickListener { applyPinWidth(curW + dp(24f)) }
        }
        val btnCopyPin = TextView(context).apply {
            text = "Copy"
            textSize = 11f
            gravity = Gravity.CENTER
            minHeight = dp(48f)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            setOnClickListener { copyCutoutBitmapToClipboard(bitmap) }
        }
        val btnSavePin = TextView(context).apply {
            text = "Save"
            textSize = 11f
            gravity = Gravity.CENTER
            minHeight = dp(48f)
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            setOnClickListener {
                saveCutoutBitmapsToGallery(listOf(bitmap))
                Toast.makeText(context, "Saved pinned cutout PNG", Toast.LENGTH_SHORT).show()
            }
        }
        val btnClosePin = TextView(context).apply {
            text = "✕"
            textSize = 12f
            gravity = Gravity.CENTER
            minWidth = dp(44f)
            minHeight = dp(48f)
            setTextColor(Color.parseColor("#F87171"))
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            setOnClickListener {
                img.setImageDrawable(null)
                pinnedWindows.removeAll { it.root === wrapper }
                try { windowManager.removeView(wrapper) } catch (_: Exception) {}
                safeRecycleDeferred(bitmap)
            }
        }
        miniBar.addView(btnShrink)
        miniBar.addView(btnGrow)
        miniBar.addView(pinAlphaSeek)
        miniBar.addView(btnCopyPin)
        miniBar.addView(btnSavePin)
        miniBar.addView(btnClosePin)

        wrapper.addView(imageBox)
        wrapper.addView(miniBar)

        var downX = 0f
        var downY = 0f
        var origX = 0
        var origY = 0
        var moved = false
        val slop = dpF(6f)
        img.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    origX = params.x
                    origY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > slop) moved = true
                    if (moved) {
                        params.x = (origX + dx).roundToInt()
                        params.y = (origY + dy).roundToInt()
                        try { windowManager.updateViewLayout(wrapper, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        miniBar.visibility = if (miniBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    }
                    true
                }
                else -> false
            }
        }

        var resizeStartX = 0f
        var resizeStartW = curW
        resizeGripHit.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartX = ev.rawX
                    resizeStartW = curW
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - resizeStartX).roundToInt()
                    applyPinWidth(resizeStartW + dx)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }

        if (lastForceHidden || isCapturing || selectionRoot != null || previewRoot != null) {
            wrapper.visibility = View.GONE
        }

        try {
            windowManager.addView(wrapper, params)
            pinnedWindows.add(PinnedWindowEntry(wrapper, img, bitmap, params))
        } catch (_: Exception) {
            img.setImageDrawable(null)
            safeRecycleDeferred(bitmap)
        }
    }

    /** Renders an unclipped cutout with full outer padding (Clean, Glow halo, or Polaroid card) plus vector marks and redaction rects. */
    private fun renderCutoutBitmapEnhanced(
        source: Bitmap,
        shape: CutoutShape,
        preset: String,
        opacity255: Int,
        borderPx: Float,
        borderColor: Int,
        solidBg: Boolean,
        cornerRadiusPx: Float,
        redacts: List<CutoutNormRect>,
        strokes: List<CutoutStrokeMark>
    ): Pair<Bitmap, RectF>? {
        if (source.isRecycled) return null
        val bounds = computeShapeBounds(shape)
        if (bounds.width() < 8f || bounds.height() < 8f) return null

        val pad = CutoutEditorCore.computeOuterPaddingPx(preset, borderPx, context.resources.displayMetrics.density)
        val srcW = bounds.width()
        val srcH = bounds.height()
        val outW = max(1, (srcW + pad.totalX).roundToInt())
        val outH = max(1, (srcH + pad.totalY).roundToInt())
        val offsetX = -(bounds.left - pad.left)
        val offsetY = -(bounds.top - pad.top)

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        if (solidBg && preset != CutoutEditorCore.PRESET_POLAROID) {
            canvas.drawColor(Color.parseColor("#0F172A"))
        }

        // Polaroid outer card with soft elevation shadow and classic white chin
        if (preset == CutoutEditorCore.PRESET_POLAROID) {
            val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#F8FAFC")
                alpha = opacity255.coerceIn(40, 255)
            }
            val cardRect = RectF(0f, 0f, outW.toFloat(), outH.toFloat())
            canvas.drawRoundRect(cardRect, dpF(8f), dpF(8f), cardPaint)
            val cardEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1f)
                color = Color.parseColor("#CBD5E1")
            }
            canvas.drawRoundRect(cardRect, dpF(8f), dpF(8f), cardEdge)
        }

        val innerPath = buildShapePath(shape, offsetX, offsetY, if (preset == CutoutEditorCore.PRESET_POLAROID) 0f else cornerRadiusPx)

        // Outer layered Glow halo (software-canvas safe concentric rings)
        if (preset == CutoutEditorCore.PRESET_GLOW) {
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = borderColor
            }
            val layers = listOf(22f to 28, 15f to 52, 9f to 85, 4f to 140)
            for ((extraDp, a) in layers) {
                glowPaint.strokeWidth = max(borderPx, dpF(3f)) + dpF(extraDp)
                glowPaint.alpha = (a * (opacity255 / 255f)).roundToInt().coerceIn(8, 220)
                canvas.drawPath(innerPath, glowPaint)
            }
        }

        // Outer solid border drawn BEFORE image layer and expanded outward so zero pixels clip inside
        if (borderPx > 0.5f && preset != CutoutEditorCore.PRESET_POLAROID) {
            val outerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = borderPx * 2f
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = borderColor
                alpha = opacity255.coerceIn(40, 255)
            }
            canvas.drawPath(innerPath, outerStroke)
        }

        // Composite unclipped image inside the exact inner mask
        val layerId = canvas.saveLayer(0f, 0f, outW.toFloat(), outH.toFloat(), null)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            alpha = opacity255.coerceIn(25, 255)
        }
        canvas.drawPath(innerPath, maskPaint)

        val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            alpha = opacity255.coerceIn(25, 255)
        }
        canvas.drawBitmap(source, offsetX, offsetY, imgPaint)
        canvas.restoreToCount(layerId)

        // Composite redaction boxes & normalized vector strokes strictly aligned to content area
        val contentLeft = pad.left
        val contentTop = pad.top
        if (redacts.isNotEmpty() || strokes.isNotEmpty()) {
            val clipSave = canvas.save()
            canvas.clipPath(innerPath)
            val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            for (rect in redacts) {
                val r = RectF(
                    contentLeft + rect.left * srcW,
                    contentTop + rect.top * srcH,
                    contentLeft + rect.right * srcW,
                    contentTop + rect.bottom * srcH
                )
                markPaint.style = Paint.Style.FILL
                markPaint.color = Color.parseColor("#F5090D16")
                canvas.drawRoundRect(r, dpF(3f), dpF(3f), markPaint)
            }
            for (st in strokes) {
                val sw = max(2f, st.widthNorm * max(srcW, srcH))
                when (st.kind) {
                    CutoutStrokeKind.ARROW -> {
                        if (st.points.size >= 2) {
                            val p0 = st.points.first()
                            val p1 = st.points.last()
                            drawArrowOnCanvas(
                                canvas,
                                contentLeft + p0.x * srcW,
                                contentTop + p0.y * srcH,
                                contentLeft + p1.x * srcW,
                                contentTop + p1.y * srcH,
                                st.colorArgb,
                                sw,
                                markPaint
                            )
                        }
                    }
                    CutoutStrokeKind.PEN, CutoutStrokeKind.HIGHLIGHTER -> {
                        if (st.points.size >= 2) {
                            markPaint.style = Paint.Style.STROKE
                            markPaint.color = st.colorArgb
                            markPaint.strokeWidth = sw
                            markPaint.alpha = if (st.kind == CutoutStrokeKind.HIGHLIGHTER) 96 else 255
                            val sp = Path()
                            sp.moveTo(contentLeft + st.points[0].x * srcW, contentTop + st.points[0].y * srcH)
                            for (i in 1 until st.points.size) {
                                sp.lineTo(contentLeft + st.points[i].x * srcW, contentTop + st.points[i].y * srcH)
                            }
                            canvas.drawPath(sp, markPaint)
                            markPaint.alpha = 255
                        }
                    }
                }
            }
            canvas.restoreToCount(clipSave)
        }

        val normContentRect = RectF(
            contentLeft / outW.toFloat(),
            contentTop / outH.toFloat(),
            (contentLeft + srcW) / outW.toFloat(),
            (contentTop + srcH) / outH.toFloat()
        )
        return out to normContentRect
    }

    private fun renderCutoutBitmap(
        source: Bitmap,
        shape: CutoutShape,
        opacity255: Int,
        borderPx: Float,
        borderColor: Int,
        solidBg: Boolean,
        cornerRadiusPx: Float = 0f
    ): Bitmap? = renderCutoutBitmapEnhanced(
        source = source,
        shape = shape,
        preset = CutoutEditorCore.PRESET_CLEAN,
        opacity255 = opacity255,
        borderPx = borderPx,
        borderColor = borderColor,
        solidBg = solidBg,
        cornerRadiusPx = cornerRadiusPx,
        redacts = emptyList(),
        strokes = emptyList()
    )?.first

    private fun computeShapeBounds(shape: CutoutShape): RectF {
        if (shape.rect != null) return RectF(shape.rect)
        if (shape.points.isEmpty()) return RectF()
        var minX = shape.points[0].x
        var minY = shape.points[0].y
        var maxX = minX
        var maxY = minY
        for (p in shape.points) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }
        return RectF(minX, minY, maxX, maxY)
    }

    private fun buildShapePath(
        shape: CutoutShape,
        offsetX: Float,
        offsetY: Float,
        cornerRadiusPx: Float = 0f
    ): Path {
        val path = Path()
        when (shape.kind) {
            MODE_RECT -> shape.rect?.let {
                val rect = RectF(it.left + offsetX, it.top + offsetY, it.right + offsetX, it.bottom + offsetY)
                val r = min(cornerRadiusPx, min(rect.width(), rect.height()) / 2f)
                if (r > 0.5f) {
                    path.addRoundRect(rect, r, r, Path.Direction.CW)
                } else {
                    path.addRect(rect, Path.Direction.CW)
                }
            }
            MODE_OVAL -> shape.rect?.let {
                path.addOval(
                    RectF(it.left + offsetX, it.top + offsetY, it.right + offsetX, it.bottom + offsetY),
                    Path.Direction.CW
                )
            }
            else -> {
                if (shape.points.size >= 2) {
                    path.moveTo(shape.points[0].x + offsetX, shape.points[0].y + offsetY)
                    for (i in 1 until shape.points.size) {
                        path.lineTo(shape.points[i].x + offsetX, shape.points[i].y + offsetY)
                    }
                    path.close()
                }
            }
        }
        return path
    }

    private fun copyCutoutBitmapToClipboard(bitmap: Bitmap) {
        try {
            pruneOldCutoutCacheFiles()
            val cacheDir = File(context.cacheDir, "cutouts")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val file = File(cacheDir, "clip_${System.currentTimeMillis()}.png")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Floating Cutout PNG", uri))
                Toast.makeText(context, "Copied PNG cutout to clipboard", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Clipboard unavailable", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to copy cutout to clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    private fun cacheLastSmartShotForChat(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        try {
            val file = File(context.cacheDir, "last_smart_shot.png")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
            prefs.edit()
                .putString(KEY_LAST_SMART_SHOT_PATH, file.absolutePath)
                .putLong(KEY_LAST_SMART_SHOT_TS, System.currentTimeMillis())
                .apply()
            FeedMemoryCatcher.offerScreenshotFeed(context, file, "Smart Screenshot")
        } catch (_: Exception) {}
    }

    private fun saveCutoutBitmapsToGallery(bitmaps: List<Bitmap>): Int {
        var saved = 0
        val stamp = System.currentTimeMillis()
        bitmaps.lastOrNull()?.let { cacheLastSmartShotForChat(it) }
        bitmaps.forEachIndexed { idx, bmp ->
            val fileName = "FerriteCutout_${stamp}_${idx + 1}.png"
            try {
                val pngBytes = ByteArrayOutputStream().use { baos ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                    baos.toByteArray()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Ferrite")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(pngBytes)
                            out.flush()
                        }
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        context.contentResolver.update(uri, values, null, null)
                        if (!AppLockManager.isDuressSessionActive()) {
                            runCatching {
                                AsmModelOrchestrator.getInstance(context).libraryStore.registerOrUpdate(
                                    LibraryEntry(
                                        id = fileName,
                                        canonicalPathOrUri = uri.toString(),
                                        title = fileName,
                                        category = LibraryCategory.IMAGES,
                                        sourceModule = "smart_screenshot",
                                        mimeType = "image/png",
                                        sizeBytes = pngBytes.size.toLong(),
                                        createdAtMs = System.currentTimeMillis(),
                                        tags = listOf("screenshot")
                                    )
                                )
                            }
                        }
                        saved++
                    }
                } else {
                    val dir = File(
                        context.getExternalFilesDir(Environment.DIRECTORY_PICTURES),
                        "Ferrite"
                    )
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, fileName)
                    FileOutputStream(file).use { out ->
                        out.write(pngBytes)
                        out.flush()
                    }
                    if (!AppLockManager.isDuressSessionActive()) {
                        runCatching {
                            AsmModelOrchestrator.getInstance(context).libraryStore.registerOrUpdate(
                                LibraryEntry(
                                    id = fileName,
                                    canonicalPathOrUri = file.absolutePath,
                                    title = fileName,
                                    category = LibraryCategory.IMAGES,
                                    sourceModule = "smart_screenshot",
                                    mimeType = "image/png",
                                    sizeBytes = pngBytes.size.toLong(),
                                    createdAtMs = System.currentTimeMillis(),
                                    tags = listOf("screenshot")
                                )
                            )
                        }
                    }
                    saved++
                }
            } catch (_: Exception) {}
        }
        return saved
    }

    private fun shareCutoutBitmaps(bitmaps: List<Bitmap>) {
        if (bitmaps.isEmpty()) return
        bitmaps.lastOrNull()?.let { cacheLastSmartShotForChat(it) }
        try {
            pruneOldCutoutCacheFiles()
            val cacheDir = File(context.cacheDir, "cutouts")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val uris = ArrayList<Uri>()
            val stamp = System.currentTimeMillis()
            bitmaps.forEachIndexed { idx, bmp ->
                val f = File(cacheDir, "share_${stamp}_${idx + 1}.png")
                FileOutputStream(f).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                uris.add(uri)
            }
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uris[0])
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "image/png"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            val chooser = Intent.createChooser(intent, "Share Cutout PNG").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to open share sheet", Toast.LENGTH_SHORT).show()
        }
    }

    private fun registerOverlayBackApi33(view: View, isPreview: Boolean, onBack: () -> Unit) {
        unregisterOverlayBackApi33(view, isPreview)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val dispatcher = view.findOnBackInvokedDispatcher() ?: return@runCatching
                val cb = android.window.OnBackInvokedCallback { onBack() }
                dispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
                if (isPreview) previewBackCbRef = cb else selectionBackCbRef = cb
            }
        }
    }

    private fun unregisterOverlayBackApi33(view: View?, isPreview: Boolean) {
        val cb = if (isPreview) previewBackCbRef else selectionBackCbRef
        if (isPreview) previewBackCbRef = null else selectionBackCbRef = null
        if (cb != null && view != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                (cb as? android.window.OnBackInvokedCallback)?.let {
                    view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(it)
                }
            }
        }
    }

    private fun removeSelectionOverlay() {
        selectionRoot?.let {
            unregisterOverlayBackApi33(it, isPreview = false)
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        selectionRoot = null
        selectionTopStrip = null
        selectionHintView = null
        selectionCancelBtn = null
        selectionPolyBar = null
        selectionPromptCard = null
        selectionPromptTitle = null
        selectionRecropBtn = null
        selectionPromptInputRow = null
        selectionPromptEdit = null
        selectionQuickChips.clear()
    }

    private fun removePreviewOverlay() {
        previewRoot?.let {
            unregisterOverlayBackApi33(it, isPreview = true)
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        previewRoot = null
        previewHeaderView = null
        previewImageView = null
        previewControlCard = null
        previewSliderValueViews.clear()
    }

    private fun exitAllCaptureOverlays() {
        isCapturing = false
        pendingProjectionCaptureMode = null
        cancelConsentWatchdog()
        cancelFrameTimeout()
        cancelFrameNudge()
        removeSelectionOverlay()
        removePreviewOverlay()
        queuedShapes.clear()
        val oldFrozen = frozenBitmap
        frozenBitmap = null
        safeRecycleDeferred(oldFrozen)
        if (isProjectionSessionActive() && isKeepProjectionAliveEnabled()) {
            scheduleProjectionIdleTimeout()
        } else {
            onEnsureMediaProjectionForeground(false)
        }
        OverlayCoordinator.endCaptureRestore()
        onHideServiceOverlays(false)
        clearPendingAgentCallbacksWithNull()
    }

    private fun makeMiniSymbolButton(symbol: String, color: Int, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = symbol
            setTextColor(color)
            textSize = 18f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(46f), dp(42f)).apply {
                marginStart = dp(4f)
                marginEnd = dp(4f)
            }
            setOnClickListener { onClick() }
        }

    private fun makeActionIconButton(symbol: String, color: Int, label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = symbol
            contentDescription = label
            setTextColor(color)
            textSize = 18f
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
        }

    private fun makeSliderRow(
        icon: String,
        maxVal: Int,
        initial: Int,
        initialLabel: String,
        onChanged: (Int, TextView) -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4f) }
        }
        val tvIcon = TextView(context).apply {
            text = icon
            textSize = 13f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(26f), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val tvValue = TextView(context).apply {
            text = initialLabel
            setTextColor(Color.parseColor(if (isDarkTheme) "#E2E8F0" else "#121318"))
            textSize = 11f
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(42f), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        previewSliderValueViews.add(tvValue)
        val seek = SeekBar(context).apply {
            max = maxVal
            progress = initial.coerceIn(0, maxVal)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) onChanged(progress, tvValue)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        row.addView(tvIcon)
        row.addView(seek)
        row.addView(tvValue)
        return row
    }

    private fun parseColorSafe(hex: String?, fallback: Int): Int {
        return try {
            Color.parseColor(hex ?: "")
        } catch (_: Exception) {
            fallback
        }
    }

    private inner class ConcentricOrbView(ctx: Context) : View(ctx) {
        var accentColor: Int = Color.parseColor("#2563EB")
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val maxR = min(cx, cy) - dpF(2f)
            fillPaint.color = Color.parseColor("#B80F172A")
            canvas.drawCircle(cx, cy, maxR, fillPaint)

            ringPaint.color = accentColor
            ringPaint.strokeWidth = dpF(2.2f)
            ringPaint.alpha = 245
            canvas.drawCircle(cx, cy, maxR, ringPaint)

            ringPaint.strokeWidth = dpF(1.8f)
            ringPaint.alpha = 215
            canvas.drawCircle(cx, cy, maxR * 0.68f, ringPaint)

            ringPaint.strokeWidth = dpF(1.6f)
            ringPaint.alpha = 235
            canvas.drawCircle(cx, cy, maxR * 0.40f, ringPaint)

            fillPaint.color = accentColor
            canvas.drawCircle(cx, cy, maxR * 0.18f, fillPaint)
        }
    }

    private inner class ToolIconButton(
        ctx: Context,
        private val modeId: String,
        private val highlighted: Boolean
    ) : View(ctx) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = dpF(1.8f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val iconInk = if (isDarkTheme) Color.WHITE else if (highlighted) Color.parseColor("#0284C7") else Color.parseColor("#121318")
            strokePaint.color = iconInk
            fillPaint.color = iconInk
            if (highlighted) {
                bgPaint.color = Color.parseColor(if (isDarkTheme) "#3D2563EB" else "#E0F2FE")
                canvas.drawRoundRect(dpF(2f), dpF(2f), width - dpF(2f), height - dpF(2f), dpF(8f), dpF(8f), bgPaint)
            }
            val cx = width / 2f
            val cy = height / 2f
            val r = min(width, height) * 0.28f
            when (modeId) {
                MODE_RECT -> {
                    strokePaint.pathEffect = DashPathEffect(floatArrayOf(dpF(3.5f), dpF(2.5f)), 0f)
                    canvas.drawRect(cx - r, cy - r, cx + r, cy + r, strokePaint)
                }
                MODE_OVAL -> {
                    strokePaint.pathEffect = DashPathEffect(floatArrayOf(dpF(3.5f), dpF(2.5f)), 0f)
                    canvas.drawCircle(cx, cy, r, strokePaint)
                }
                MODE_LASSO -> {
                    strokePaint.pathEffect = DashPathEffect(floatArrayOf(dpF(3f), dpF(2f)), 0f)
                    val p = Path().apply {
                        moveTo(cx - r, cy)
                        cubicTo(cx - r, cy - r, cx + r, cy - r, cx + r * 0.8f, cy + r * 0.1f)
                        cubicTo(cx + r * 0.5f, cy + r, cx - r * 0.7f, cy + r, cx - r, cy)
                    }
                    canvas.drawPath(p, strokePaint)
                    canvas.drawCircle(cx + r * 0.6f, cy + r * 0.7f, dpF(2f), fillPaint)
                }
                MODE_POLYGON -> {
                    strokePaint.pathEffect = null
                    val p = Path().apply {
                        moveTo(cx - r * 0.9f, cy - r * 0.6f)
                        lineTo(cx + r * 0.2f, cy - r)
                        lineTo(cx + r, cy - r * 0.1f)
                        lineTo(cx + r * 0.3f, cy + r)
                        lineTo(cx - r * 0.7f, cy + r * 0.5f)
                        close()
                    }
                    canvas.drawPath(p, strokePaint)
                }
                MODE_MULTI -> {
                    strokePaint.pathEffect = DashPathEffect(floatArrayOf(dpF(2.8f), dpF(2f)), 0f)
                    canvas.drawRect(cx - r, cy - r, cx + r, cy + r, strokePaint)
                    val cell = r * 0.48f
                    val gap = r * 0.16f
                    canvas.drawRect(cx - cell - gap, cy - cell - gap, cx - gap, cy - gap, fillPaint)
                    canvas.drawRect(cx + gap, cy - cell - gap, cx + cell + gap, cy - gap, fillPaint)
                    canvas.drawRect(cx - cell - gap, cy + gap, cx - gap, cy + cell + gap, fillPaint)
                    canvas.drawRect(cx + gap, cy + gap, cx + cell + gap, cy + cell + gap, fillPaint)
                }
            }
        }
    }

    private inner class CutoutSelectionView(
        ctx: Context,
        private val sourceBitmap: Bitmap,
        private val initialMode: String,
        initialSubMode: String,
        private val existingBatch: List<CutoutShape>
    ) : View(ctx) {

        var onShapeCompleted: ((CutoutShape) -> Unit)? = null
        var onPinCountChanged: ((Int) -> Unit)? = null
        var onLockedOutsideTap: (() -> Unit)? = null
        var inputLocked: Boolean = false

        private var subMode: String = initialSubMode
        private var startX = 0f
        private var startY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var moved = false
        private var draftRect: RectF? = null
        private val draftLasso = mutableListOf<PointF>()
        private val polygonPins = mutableListOf<PointF>()
        private var cursorX = -1f
        private var cursorY = -1f
        private var loupeVisible = false
        private var loupeX = 0f
        private var loupeY = 0f
        private val loupeClipPath = Path()
        private val loupeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dpF(2.4f)
        }
        private val loupeBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC0F172A")
            style = Paint.Style.FILL
        }
        private val loupeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dpF(9.5f)
            textAlign = Paint.Align.CENTER
        }

        private val scrimPaint = Paint().apply { color = Color.parseColor("#8C020617") }
        private val fillHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2E3B82F6")
            style = Paint.Style.FILL
        }
        private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dpF(2.2f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val glowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#288B5CF6")
            style = Paint.Style.FILL
        }
        private val glowOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#558B5CF6")
            style = Paint.Style.STROKE
            strokeWidth = dpF(11f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val glowMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9938BDF8")
            style = Paint.Style.STROKE
            strokeWidth = dpF(5f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#60A5FA")
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.8f)
            pathEffect = DashPathEffect(floatArrayOf(dpF(5f), dpF(4f)), 0f)
        }
        private val pinFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2563EB")
            style = Paint.Style.FILL
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dpF(11f)
            textAlign = Paint.Align.CENTER
        }
        private val cursorDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.STROKE
            strokeWidth = dpF(3.2f)
        }
        private val cursorLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.6f)
        }

        private var modeOverride: String? = null
        private var committedBitmapShape: CutoutShape? = null
        private var pulseFraction: Float = 0.5f
        private var pulseAnimator: ValueAnimator? = null

        private fun activeKind(): String = modeOverride ?: if (initialMode == MODE_MULTI) subMode else initialMode

        private fun isVisualSearchCanvas(): Boolean = pendingAgentVisualSearchCallback != null

        private fun stopGlowPulse() {
            pulseAnimator?.cancel()
            pulseAnimator = null
            pulseFraction = 0.5f
        }

        private fun startGlowPulse() {
            stopGlowPulse()
            pulseAnimator = ValueAnimator.ofFloat(0.25f, 1f).apply {
                duration = 1100L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener { anim ->
                    pulseFraction = (anim.animatedValue as? Float) ?: 0.5f
                    invalidate()
                }
                start()
            }
        }

        override fun onDetachedFromWindow() {
            stopGlowPulse()
            super.onDetachedFromWindow()
        }

        fun setSelectionKind(kind: String) {
            modeOverride = kind
            subMode = kind
            inputLocked = false
            committedBitmapShape = null
            stopGlowPulse()
            polygonPins.clear()
            draftRect = null
            draftLasso.clear()
            loupeVisible = false
            onPinCountChanged?.invoke(0)
            invalidate()
        }

        fun setCommittedHighlightShape(shape: CutoutShape?) {
            committedBitmapShape = shape
            draftRect = null
            draftLasso.clear()
            loupeVisible = false
            if (shape != null) {
                startGlowPulse()
            } else {
                stopGlowPulse()
            }
            invalidate()
        }

        fun setActiveSubMode(mode: String) {
            subMode = mode
            polygonPins.clear()
            draftRect = null
            draftLasso.clear()
            loupeVisible = false
            onPinCountChanged?.invoke(0)
            invalidate()
        }

        fun clearPolygonPins() {
            polygonPins.clear()
            onPinCountChanged?.invoke(0)
            invalidate()
        }

        fun undoLastPolygonPin() {
            if (polygonPins.isNotEmpty()) {
                polygonPins.removeAt(polygonPins.lastIndex)
                onPinCountChanged?.invoke(polygonPins.size)
                invalidate()
            }
        }

        private fun toBitmapShape(shape: CutoutShape): CutoutShape {
            val sx = if (width > 0) sourceBitmap.width.toFloat() / width.toFloat() else 1f
            val sy = if (height > 0) sourceBitmap.height.toFloat() / height.toFloat() else 1f
            val scaledRect = shape.rect?.let {
                RectF(it.left * sx, it.top * sy, it.right * sx, it.bottom * sy)
            }
            val scaledPts = shape.points.map { PointF(it.x * sx, it.y * sy) }
            return CutoutShape(shape.kind, rect = scaledRect, points = scaledPts)
        }

        private fun toViewShape(shape: CutoutShape): CutoutShape {
            val sx = if (sourceBitmap.width > 0 && width > 0) width.toFloat() / sourceBitmap.width.toFloat() else 1f
            val sy = if (sourceBitmap.height > 0 && height > 0) height.toFloat() / sourceBitmap.height.toFloat() else 1f
            val scaledRect = shape.rect?.let {
                RectF(it.left * sx, it.top * sy, it.right * sx, it.bottom * sy)
            }
            val scaledPts = shape.points.map { PointF(it.x * sx, it.y * sy) }
            return CutoutShape(shape.kind, rect = scaledRect, points = scaledPts)
        }

        fun confirmPolygonSelection() {
            if (polygonPins.size < 3) {
                Toast.makeText(context, "Tap to place at least 3 pins", Toast.LENGTH_SHORT).show()
                return
            }
            val pts = polygonPins.map { PointF(it.x, it.y) }
            polygonPins.clear()
            loupeVisible = false
            onPinCountChanged?.invoke(0)
            onShapeCompleted?.invoke(toBitmapShape(CutoutShape(MODE_POLYGON, points = pts)))
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (cursorX < 0f) {
                cursorX = w * 0.5f
                cursorY = h * 0.45f
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (inputLocked || committedBitmapShape != null) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onLockedOutsideTap?.invoke()
                }
                return true
            }
            val x = event.x.coerceIn(0f, width.toFloat())
            val y = event.y.coerceIn(0f, height.toFloat())
            val kind = activeKind()
            val slop = dpF(7f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = x
                    startY = y
                    lastX = x
                    lastY = y
                    moved = false
                    loupeVisible = true
                    if (kind == MODE_POLYGON) {
                        loupeX = cursorX
                        loupeY = cursorY
                    } else {
                        loupeX = x
                        loupeY = y
                    }
                    if (kind == MODE_RECT || kind == MODE_OVAL) {
                        draftRect = RectF(x, y, x, y)
                    } else if (kind == MODE_LASSO) {
                        draftLasso.clear()
                        draftLasso.add(PointF(x, y))
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = x - lastX
                    val dy = y - lastY
                    lastX = x
                    lastY = y
                    if (!moved && hypot((x - startX).toDouble(), (y - startY).toDouble()) > slop) {
                        moved = true
                    }
                    loupeVisible = true
                    when (kind) {
                        MODE_POLYGON -> {
                            if (moved) {
                                cursorX = (cursorX + dx * 1.15f).coerceIn(dpF(6f), max(dpF(6f), width - dpF(6f)))
                                cursorY = (cursorY + dy * 1.15f).coerceIn(dpF(24f), max(dpF(24f), height - dpF(24f)))
                            }
                            loupeX = cursorX
                            loupeY = cursorY
                        }
                        MODE_RECT, MODE_OVAL -> {
                            draftRect = RectF(min(startX, x), min(startY, y), max(startX, x), max(startY, y))
                            loupeX = x
                            loupeY = y
                        }
                        MODE_LASSO -> {
                            val prev = draftLasso.lastOrNull()
                            if (prev == null || hypot((x - prev.x).toDouble(), (y - prev.y).toDouble()) >= dpF(3f)) {
                                draftLasso.add(PointF(x, y))
                            }
                            loupeX = x
                            loupeY = y
                        }
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    loupeVisible = false
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        when (kind) {
                            MODE_POLYGON -> {
                                if (!moved) {
                                    polygonPins.add(PointF(cursorX, cursorY))
                                    onPinCountChanged?.invoke(polygonPins.size)
                                }
                            }
                            MODE_RECT, MODE_OVAL -> {
                                val r = draftRect
                                draftRect = null
                                if (r != null && r.width() >= dpF(16f) && r.height() >= dpF(16f)) {
                                    onShapeCompleted?.invoke(toBitmapShape(CutoutShape(kind, rect = RectF(r))))
                                }
                            }
                            MODE_LASSO -> {
                                val pts = draftLasso.toList()
                                draftLasso.clear()
                                if (pts.size >= 4) {
                                    val shape = CutoutShape(MODE_LASSO, points = pts)
                                    val b = computeShapeBounds(shape)
                                    if (b.width() >= dpF(16f) && b.height() >= dpF(16f)) {
                                        onShapeCompleted?.invoke(toBitmapShape(shape))
                                    }
                                }
                            }
                        }
                    } else {
                        draftRect = null
                        draftLasso.clear()
                    }
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun drawMagnifierLoupe(canvas: Canvas) {
            if (!loupeVisible || width <= 0 || height <= 0 || sourceBitmap.isRecycled) return
            if (!prefs.getBoolean(KEY_MAGNIFIER_ENABLED, DEFAULT_MAGNIFIER_ENABLED)) return

            val radius = dpF(44f)
            val margin = dpF(16f)
            val topOffset = if (initialMode == MODE_MULTI) dpF(132f) else dpF(92f)
            val centerX = if (loupeX < width * 0.5f) width - margin - radius else margin + radius
            val centerY = topOffset + radius

            val sx = sourceBitmap.width.toFloat() / width.toFloat()
            val sy = sourceBitmap.height.toFloat() / height.toFloat()
            val bmpFocusX = loupeX * sx
            val bmpFocusY = loupeY * sy
            val zoom = 2.5f
            val srcHalfW = (radius / zoom) * sx
            val srcHalfH = (radius / zoom) * sy

            val srcRect = Rect(
                (bmpFocusX - srcHalfW).roundToInt().coerceIn(0, max(0, sourceBitmap.width - 2)),
                (bmpFocusY - srcHalfH).roundToInt().coerceIn(0, max(0, sourceBitmap.height - 2)),
                (bmpFocusX + srcHalfW).roundToInt().coerceIn(1, sourceBitmap.width),
                (bmpFocusY + srcHalfH).roundToInt().coerceIn(1, sourceBitmap.height)
            )
            val dstRect = RectF(centerX - radius, centerY - radius, centerX + radius, centerY + radius)

            canvas.save()
            loupeClipPath.reset()
            loupeClipPath.addCircle(centerX, centerY, radius, Path.Direction.CW)
            canvas.clipPath(loupeClipPath)
            canvas.drawColor(Color.parseColor("#020617"))
            canvas.drawBitmap(sourceBitmap, srcRect, dstRect, null)

            // Center precision crosshair inside loupe
            val arm = dpF(10f)
            canvas.drawLine(centerX - arm, centerY, centerX + arm, centerY, cursorDarkPaint)
            canvas.drawLine(centerX, centerY - arm, centerX, centerY + arm, cursorDarkPaint)
            canvas.drawLine(centerX - arm + dpF(1f), centerY, centerX + arm - dpF(1f), centerY, cursorLightPaint)
            canvas.drawLine(centerX, centerY - arm + dpF(1f), centerX, centerY + arm - dpF(1f), cursorLightPaint)
            canvas.drawCircle(centerX, centerY, dpF(2.2f), pinFillPaint)
            canvas.restore()

            canvas.drawCircle(centerX, centerY, radius, loupeBorderPaint)
            val badgeRect = RectF(centerX - dpF(18f), centerY + radius - dpF(15f), centerX + dpF(18f), centerY + radius - dpF(2f))
            canvas.drawRoundRect(badgeRect, dpF(6f), dpF(6f), loupeBadgeBgPaint)
            canvas.drawText("2.5×", centerX, badgeRect.bottom - dpF(3f), loupeLabelPaint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (sourceBitmap.isRecycled) return
            val destRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawBitmap(sourceBitmap, null, destRect, null)
            canvas.drawRect(destRect, scrimPaint)

            // Queued batch shapes
            existingBatch.forEachIndexed { idx, rawShape ->
                val shape = toViewShape(rawShape)
                val p = buildShapePath(shape, 0f, 0f)
                canvas.drawPath(p, fillHighlightPaint)
                canvas.drawPath(p, outlinePaint)
                val b = computeShapeBounds(shape)
                val bx = b.left + dpF(14f)
                val by = b.top + dpF(14f)
                canvas.drawCircle(bx, by, dpF(11f), pinFillPaint)
                canvas.drawText("${idx + 1}", bx, by + dpF(4f), badgeTextPaint)
            }

            // Highlighted frozen crop while visual search prompt pill is shown (luminous pulsing halo)
            committedBitmapShape?.let { rawCommitted ->
                val viewShape = toViewShape(rawCommitted)
                val p = buildShapePath(viewShape, 0f, 0f)
                glowOuterPaint.alpha = (65 + (pulseFraction * 95f).roundToInt()).coerceIn(60, 170)
                glowMidPaint.alpha = (115 + (pulseFraction * 95f).roundToInt()).coerceIn(110, 225)
                canvas.drawPath(p, glowFillPaint)
                canvas.drawPath(p, glowOuterPaint)
                canvas.drawPath(p, glowMidPaint)
                canvas.drawPath(p, outlinePaint)
            }

            // Active draft rect/oval
            draftRect?.let { r ->
                val visualGlow = isVisualSearchCanvas()
                if (activeKind() == MODE_OVAL) {
                    canvas.drawOval(r, if (visualGlow) glowFillPaint else fillHighlightPaint)
                    if (visualGlow) {
                        glowOuterPaint.alpha = 115
                        glowMidPaint.alpha = 180
                        canvas.drawOval(r, glowOuterPaint)
                        canvas.drawOval(r, glowMidPaint)
                    }
                    canvas.drawOval(r, outlinePaint)
                } else {
                    canvas.drawRect(r, if (visualGlow) glowFillPaint else fillHighlightPaint)
                    if (visualGlow) {
                        glowOuterPaint.alpha = 115
                        glowMidPaint.alpha = 180
                        canvas.drawRect(r, glowOuterPaint)
                        canvas.drawRect(r, glowMidPaint)
                    }
                    canvas.drawRect(r, outlinePaint)
                }
            }

            // Active draft lasso
            if (draftLasso.size >= 2) {
                val p = Path().apply {
                    moveTo(draftLasso[0].x, draftLasso[0].y)
                    for (i in 1 until draftLasso.size) lineTo(draftLasso[i].x, draftLasso[i].y)
                }
                val visualGlow = isVisualSearchCanvas()
                canvas.drawPath(p, if (visualGlow) glowFillPaint else fillHighlightPaint)
                if (visualGlow) {
                    glowOuterPaint.alpha = 120
                    glowMidPaint.alpha = 185
                    canvas.drawPath(p, glowOuterPaint)
                    canvas.drawPath(p, glowMidPaint)
                }
                canvas.drawPath(p, outlinePaint)
            }

            // Active Trackpad-Cursor Polygon pins & crosshair
            if (activeKind() == MODE_POLYGON) {
                if (polygonPins.size >= 2) {
                    val p = Path().apply {
                        moveTo(polygonPins[0].x, polygonPins[0].y)
                        for (i in 1 until polygonPins.size) lineTo(polygonPins[i].x, polygonPins[i].y)
                    }
                    if (polygonPins.size >= 3) {
                        val closed = Path(p).apply { close() }
                        canvas.drawPath(closed, fillHighlightPaint)
                    }
                    canvas.drawPath(p, outlinePaint)
                }
                if (polygonPins.isNotEmpty()) {
                    val last = polygonPins.last()
                    canvas.drawLine(last.x, last.y, cursorX, cursorY, dashedPaint)
                }
                polygonPins.forEach { pt ->
                    canvas.drawCircle(pt.x, pt.y, dpF(5.5f), pinFillPaint)
                    canvas.drawCircle(pt.x, pt.y, dpF(5.5f), cursorLightPaint)
                }
                // Precision Crosshair Cursor
                val arm = dpF(12f)
                canvas.drawLine(cursorX - arm, cursorY, cursorX + arm, cursorY, cursorDarkPaint)
                canvas.drawLine(cursorX, cursorY - arm, cursorX, cursorY + arm, cursorDarkPaint)
                canvas.drawLine(cursorX - arm + dpF(1.5f), cursorY, cursorX + arm - dpF(1.5f), cursorY, cursorLightPaint)
                canvas.drawLine(cursorX, cursorY - arm + dpF(1.5f), cursorX, cursorY + arm - dpF(1.5f), cursorLightPaint)
                canvas.drawCircle(cursorX, cursorY, dpF(2.5f), pinFillPaint)
            }

            drawMagnifierLoupe(canvas)
        }
    }

    private fun isFerriteFlagSecureActive(): Boolean = runCatching {
        AppLockManager.getInstance(context).shouldUseFlagSecure()
    }.getOrDefault(false)

    companion object {
        const val MSG_BLOCKED_BY_SHIELD = "Screen capture blocked by App Lock Screenshot Shield"

        /** Pure-JVM helper: blocks self-window capture when FLAG_SECURE is active on FERRITE. */
        fun isSelfCaptureBlockedByFlagSecure(
            flagSecureActive: Boolean,
            targetIsOwnApp: Boolean
        ): Boolean = flagSecureActive && targetIsOwnApp

        fun computePruneCutoutCutoffMs(nowMs: Long, maxAgeMs: Long = 24L * 60L * 60L * 1000L): Long =
            (nowMs - maxAgeMs).coerceAtLeast(0L)

        fun detectSensitiveTextLines(text: String): List<String> {
            if (text.isBlank()) return emptyList()
            val emailRx = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
            val phoneRx = Regex("""(?:\+?\d[\d\s().-]{6,15}\d)""")
            val otpRx = Regex("""\b\d{4,8}\b""")
            return text.lineSequence()
                .map { it.trim() }
                .filter { line ->
                    line.isNotEmpty() && (emailRx.containsMatchIn(line) || phoneRx.containsMatchIn(line) || otpRx.containsMatchIn(line))
                }
                .take(8)
                .toList()
        }

        fun stitchScrollBitmapsVertical(bitmaps: List<Bitmap>, overlapPx: Int = 96): Bitmap? {
            val valid = bitmaps.filter { !it.isRecycled && it.width > 0 && it.height > 0 }
            if (valid.isEmpty()) return null
            if (valid.size == 1) return valid[0].copy(Bitmap.Config.ARGB_8888, false)
            val safeOverlap = overlapPx.coerceAtLeast(0)
            val targetW = valid.maxOf { it.width }
            var totalH = valid[0].height
            for (i in 1 until valid.size) {
                val trimTop = min(safeOverlap, valid[i].height / 2)
                totalH += (valid[i].height - trimTop).coerceAtLeast(1)
            }
            val out = Bitmap.createBitmap(targetW, totalH.coerceAtMost(8192), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            var yCursor = 0f
            valid.forEachIndexed { idx, bmp ->
                val trimTop = if (idx == 0) 0 else min(safeOverlap, bmp.height / 2)
                val srcRect = Rect(0, trimTop, bmp.width, bmp.height)
                val dstH = (bmp.height - trimTop).toFloat()
                val dstRect = RectF(0f, yCursor, bmp.width.toFloat(), yCursor + dstH)
                canvas.drawBitmap(bmp, srcRect, dstRect, null)
                yCursor += dstH
            }
            return out
        }

        @Volatile
        var consentActivityOpened: Boolean = false

        const val CAPTURE_NOTIFICATION_ID = 4202
        const val CAPTURE_CHANNEL_ID = "floating_volume_capture_prompt"

        const val KEY_SMART_SHOT_ENABLED = "smart_screenshot_enabled"
        const val KEY_ORB_SIZE_DP = "screenshot_orb_size_dp"
        const val KEY_ORB_OPACITY = "screenshot_orb_opacity_pct"
        const val KEY_ORB_COLOR = "screenshot_orb_color_hex"
        const val KEY_ORB_AUTO_FADE = "screenshot_orb_auto_fade"
        const val KEY_MAGNIFIER_ENABLED = "screenshot_magnifier_enabled"
        const val KEY_DEFAULT_CORNER_RADIUS_DP = "screenshot_default_corner_radius_dp"
        const val KEY_ORB_PORT_X = "screenshot_orb_port_x"
        const val KEY_ORB_PORT_Y = "screenshot_orb_port_y"
        const val KEY_ORB_LAND_X = "screenshot_orb_land_x"
        const val KEY_ORB_LAND_Y = "screenshot_orb_land_y"
        const val KEY_DEFAULT_MODE = "screenshot_default_mode"
        const val KEY_DEFAULT_BORDER_DP = "screenshot_default_border_dp"
        const val KEY_DEFAULT_BORDER_COLOR = "screenshot_default_border_color"
        const val KEY_SAVE_FORMAT = "screenshot_save_format"
        const val KEY_KEEP_PROJECTION_ALIVE = "screenshot_keep_projection_alive"
        const val KEY_PROJECTION_TIMEOUT_MIN = "screenshot_projection_timeout_min"
        const val KEY_PROJECTION_ACTIVE_UNTIL_MS = "screenshot_projection_active_until_ms"
        const val KEY_LAST_SMART_SHOT_PATH = "screenshot_last_cutout_path"
        const val KEY_LAST_SMART_SHOT_TS = "screenshot_last_cutout_ts"

        const val MODE_RECT = "rect"
        const val MODE_OVAL = "oval"
        const val MODE_LASSO = "lasso"
        const val MODE_POLYGON = "polygon"
        const val MODE_MULTI = "multi"
        const val MODE_AGENT_FULL = "agent_full"

        const val FORMAT_PNG_TRANSPARENT = "png_transparent"
        const val FORMAT_PNG_SOLID = "png_solid"

        const val DEFAULT_ENABLED = true
        const val DEFAULT_ORB_SIZE_DP = 48
        const val DEFAULT_ORB_OPACITY = 88
        const val DEFAULT_ORB_COLOR = "#2563EB"
        const val DEFAULT_ORB_AUTO_FADE = true
        const val DEFAULT_MAGNIFIER_ENABLED = true
        const val DEFAULT_CORNER_RADIUS_DP = 48
        const val DEFAULT_MODE = "rect"
        const val DEFAULT_BORDER_WIDTH_DP = 13
        const val DEFAULT_BORDER_COLOR = "#FFFFFF"
        const val DEFAULT_SAVE_FORMAT = "png_transparent"
        const val DEFAULT_KEEP_PROJECTION_ALIVE = true
        const val DEFAULT_PROJECTION_TIMEOUT_MIN = 10
    }
}
