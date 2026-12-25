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
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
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
    private val onEnsureMediaProjectionForeground: (Boolean) -> Unit,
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
        onEnsureMediaProjectionForeground(true)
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
        val usedAccessibility = FloatingAccessibilityService.captureScreenBitmapWithStatus { bmp, errorCode ->
            handler.post {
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
        if (!usedAccessibility) {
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
                    .setPendingIntentCreatorBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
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
                val plane = img.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val fullBmp = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                fullBmp.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(fullBmp, 0, 0, width, height)
                if (cropped !== fullBmp) fullBmp.recycle()
                img.close()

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
            } catch (_: Exception) {
                try { img.close() } catch (_: Exception) {}
                abortCaptureAndRestore("Unable to capture screen frame", releaseProjection = true)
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
        try {
            // Android 14/15 safe resize: keep existing VirtualDisplay alive (never call createVirtualDisplay twice)
            val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            attachImageReaderListener(newReader, width, height)
            vd.resize(width, height, densityDpi)
            vd.setSurface(newReader.surface)
            val oldReader = imageReader
            imageReader = newReader
            projectionWidth = width
            projectionHeight = height
            projectionDensityDpi = densityDpi
            try { oldReader?.close() } catch (_: Exception) {}
        } catch (_: Exception) {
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

        var opacity255 = 255
        var borderHue = 0
        var borderWidthDp = prefs.getInt(KEY_DEFAULT_BORDER_DP, DEFAULT_BORDER_WIDTH_DP).coerceIn(0, 16)
        var cornerRadiusDp = prefs.getInt(KEY_DEFAULT_CORNER_RADIUS_DP, DEFAULT_CORNER_RADIUS_DP).coerceIn(0, 48)
        var stylePreset = "clean"
        var autoRedactEnabled = false
        val manualRedactRects = mutableListOf<RectF>()
        var redactedOverlayText = ""
        val defaultBorderColor = parseColorSafe(
            prefs.getString(KEY_DEFAULT_BORDER_COLOR, DEFAULT_BORDER_COLOR),
            Color.WHITE
        )
        var solidBg = prefs.getString(KEY_SAVE_FORMAT, DEFAULT_SAVE_FORMAT) == FORMAT_PNG_SOLID
        var selectedIndex = 0
        var renderedBitmaps: List<Bitmap> = emptyList()

        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        previewSliderValueViews.clear()
        var stepBackAction: () -> Unit = { exitAllCaptureOverlays() }
        val root = BackInterceptFrameLayout(context) {
            stepBackAction()
        }.apply {
            setBackgroundColor(Color.parseColor(if (isDarkTheme) "#EB020617" else "#F2F8F9FB"))
        }

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(42f), dp(14f), dp(20f))
        }

        val tvHeader = TextView(context).apply {
            setTextColor(Color.parseColor(if (isDarkTheme) "#FFFFFF" else "#121318"))
            textSize = 13f
            text = if (shapes.size > 1) "Batch Cutouts (1/${shapes.size})" else "Cutout Preview · PNG"
        }
        previewHeaderView = tvHeader
        contentCol.addView(tvHeader)

        val previewImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor(if (isDarkTheme) "#1E293B" else "#FFFFFF"))
                setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#26FFFFFF" else "#CBD5E1"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(10f)
                bottomMargin = dp(10f)
            }
        }
        previewImageView = previewImage
        contentCol.addView(previewImage)

        // Optional thumbnail row for Multi-Cutout batch
        val thumbRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        if (shapes.size > 1) {
            val hScroll = HorizontalScrollView(context).apply {
                addView(thumbRow)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8f) }
            }
            contentCol.addView(hScroll)
        }

        fun resolveBorderColor(): Int {
            return when {
                borderHue != 0 -> Color.HSVToColor(floatArrayOf(borderHue.toFloat(), 0.9f, 0.96f))
                stylePreset == "glow" -> Color.parseColor("#38BDF8")
                stylePreset == "polaroid" -> Color.parseColor("#F8FAFC")
                else -> defaultBorderColor
            }
        }

        fun applyRedactionMask(base: Bitmap): Bitmap {
            if (!autoRedactEnabled && manualRedactRects.isEmpty()) return base
            val mutable = base.copy(Bitmap.Config.ARGB_8888, true) ?: return base
            val c = Canvas(mutable)
            val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#F2090D16")
                style = Paint.Style.FILL
            }
            val borderMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#8838BDF8")
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.5f)
            }
            for (normRect in manualRedactRects) {
                val r = RectF(
                    normRect.left * mutable.width,
                    normRect.top * mutable.height,
                    normRect.right * mutable.width,
                    normRect.bottom * mutable.height
                )
                c.drawRoundRect(r, dpF(4f), dpF(4f), maskPaint)
                c.drawRoundRect(r, dpF(4f), dpF(4f), borderMaskPaint)
            }
            if (autoRedactEnabled) {
                val sensitiveLines = detectSensitiveTextLines(redactedOverlayText)
                val bandCount = sensitiveLines.size.coerceIn(if (redactedOverlayText.isBlank()) 1 else 0, 4)
                for (idx in 0 until bandCount) {
                    val topFrac = 0.22f + idx * 0.16f
                    val r = RectF(
                        mutable.width * 0.08f,
                        mutable.height * topFrac,
                        mutable.width * 0.92f,
                        mutable.height * (topFrac + 0.10f).coerceAtMost(0.95f)
                    )
                    c.drawRoundRect(r, dpF(6f), dpF(6f), maskPaint)
                }
            }
            return mutable
        }

        fun releasePreviewBitmaps() {
            previewImage.setImageDrawable(null)
            thumbRow.removeAllViews()
            val old = renderedBitmaps
            renderedBitmaps = emptyList()
            old.forEach { safeRecycleDeferred(it) }
        }

        stepBackAction = {
            releasePreviewBitmaps()
            val keepBmp = frozenBitmap
            if (keepBmp != null && !keepBmp.isRecycled) {
                openSelectionWithBitmap(keepBmp, currentMode)
            } else {
                exitAllCaptureOverlays()
            }
        }

        fun rebuildPreviews() {
            releasePreviewBitmaps()
            val strokeColor = resolveBorderColor()
            val cornerPx = dpF(cornerRadiusDp.toFloat())
            val effectiveBorderPx = when (stylePreset) {
                "glow" -> dpF(max(borderWidthDp, 4).toFloat())
                "polaroid" -> dpF(max(borderWidthDp, 8).toFloat())
                else -> dpF(borderWidthDp.toFloat())
            }
            renderedBitmaps = shapes.mapNotNull { shape ->
                val rawCutout = renderCutoutBitmap(src, shape, opacity255, effectiveBorderPx, strokeColor, solidBg, cornerPx)
                    ?: return@mapNotNull null
                val finalBmp = applyRedactionMask(rawCutout)
                if (finalBmp !== rawCutout) safeRecycleDeferred(rawCutout)
                finalBmp
            }
            if (renderedBitmaps.isNotEmpty()) {
                val safeIdx = selectedIndex.coerceIn(0, renderedBitmaps.lastIndex)
                selectedIndex = safeIdx
                val active = renderedBitmaps[safeIdx]
                previewImage.setImageBitmap(active)
                tvHeader.text = if (renderedBitmaps.size > 1) {
                    "Batch Cutouts (${safeIdx + 1}/${renderedBitmaps.size}) · ${active.width}×${active.height}px"
                } else {
                    "Cutout Preview · ${active.width}×${active.height}px PNG"
                }
                if (shapes.size > 1) {
                    renderedBitmaps.forEachIndexed { idx, bmp ->
                        val iv = ImageView(context).apply {
                            setImageBitmap(bmp)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
                            background = GradientDrawable().apply {
                                cornerRadius = dpF(8f)
                                setColor(Color.parseColor("#0F172A"))
                                setStroke(
                                    dp(if (idx == safeIdx) 2f else 1f),
                                    if (idx == safeIdx) Color.parseColor("#3B82F6") else Color.parseColor("#33FFFFFF")
                                )
                            }
                            layoutParams = LinearLayout.LayoutParams(dp(46f), dp(46f)).apply {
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
        }

        // Manual Redact touch overlay when Auto-Redact toggled on Core flavor (or manual box refinement)
        var redactDownX = 0f
        var redactDownY = 0f
        previewImage.setOnTouchListener { v, ev ->
            if (!autoRedactEnabled && manualRedactRects.isEmpty()) return@setOnTouchListener false
            val w = max(1f, v.width.toFloat())
            val h = max(1f, v.height.toFloat())
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    redactDownX = (ev.x / w).coerceIn(0f, 1f)
                    redactDownY = (ev.y / h).coerceIn(0f, 1f)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val upX = (ev.x / w).coerceIn(0f, 1f)
                    val upY = (ev.y / h).coerceIn(0f, 1f)
                    val l = min(redactDownX, upX)
                    val r = max(redactDownX, upX)
                    val t = min(redactDownY, upY)
                    val b = max(redactDownY, upY)
                    val box = if (abs(r - l) < 0.04f || abs(b - t) < 0.04f) {
                        RectF((upX - 0.16f).coerceIn(0f, 0.7f), (upY - 0.04f).coerceIn(0f, 0.9f), (upX + 0.16f).coerceIn(0.3f, 1f), (upY + 0.04f).coerceIn(0.1f, 1f))
                    } else {
                        RectF(l, t, r, b)
                    }
                    manualRedactRects.add(box)
                    rebuildPreviews()
                    true
                }
                else -> false
            }
        }

        // Post-selection control card (Top 6 icons + Style/Redact/OCR pills + 3-4 adjustment sliders)
        val controlCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(12f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor(if (isDarkTheme) "#F20F172A" else "#FAF8F9FB"))
                setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#33FFFFFF" else "#CBD5E1"))
            }
        }
        previewControlCard = controlCard

        val iconRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) }
        }

        val btnDiscard = makeActionIconButton("🗑", Color.parseColor("#EF4444"), "Discard") {
            releasePreviewBitmaps()
            exitAllCaptureOverlays()
        }
        val btnCopy = makeActionIconButton("📋", Color.parseColor(if (isDarkTheme) "#38BDF8" else "#0284C7"), "Copy") {
            val active = renderedBitmaps.getOrNull(selectedIndex) ?: renderedBitmaps.firstOrNull()
            if (active != null) {
                copyCutoutBitmapToClipboard(active)
            }
        }
        val btnShare = makeActionIconButton("•••", Color.parseColor(if (isDarkTheme) "#FFFFFF" else "#121318"), "Share") {
            shareCutoutBitmaps(renderedBitmaps)
        }
        val btnRedraw = makeActionIconButton("✕", Color.parseColor(if (isDarkTheme) "#E2E8F0" else "#475569"), "Back") {
            stepBackAction()
        }
        val btnPin = makeActionIconButton("❐", Color.parseColor(if (isDarkTheme) "#60A5FA" else "#7C3AED"), "Pin") {
            val toPin = if (renderedBitmaps.size > 1) {
                renderedBitmaps.map { it.copy(Bitmap.Config.ARGB_8888, false) }
            } else {
                renderedBitmaps.getOrNull(selectedIndex)?.let { listOf(it.copy(Bitmap.Config.ARGB_8888, false)) }
                    ?: emptyList()
            }
            releasePreviewBitmaps()
            exitAllCaptureOverlays()
            toPin.forEachIndexed { idx, copyBmp ->
                spawnPinnedStickyCutout(copyBmp, idx)
            }
        }
        val btnAnnotate = makeActionIconButton("✎", Color.parseColor("#06B6D4"), "Annotate") {
            if (AppLockManager.isDuressSessionActive()) {
                Toast.makeText(context, "Unavailable in this session", Toast.LENGTH_SHORT).show()
                return@makeActionIconButton
            }
            val active = renderedBitmaps.getOrNull(selectedIndex) ?: renderedBitmaps.firstOrNull()
            if (active != null && !active.isRecycled) {
                val uri = runCatching {
                    val outFile = File(context.cacheDir, "sketch_import.png")
                    FileOutputStream(outFile).use { fos ->
                        active.compress(Bitmap.CompressFormat.PNG, 100, fos)
                        fos.flush()
                    }
                    FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        outFile
                    )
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
                    return@makeActionIconButton
                }
            }
            Toast.makeText(context, "Unable to open in Sketch", Toast.LENGTH_SHORT).show()
        }
        val btnSave = makeActionIconButton("✓", Color.parseColor(if (isDarkTheme) "#22C55E" else "#059669"), "Save") {
            val savedCount = saveCutoutBitmapsToGallery(renderedBitmaps)
            Toast.makeText(
                context,
                if (savedCount > 1) "Saved $savedCount PNG cutouts to Pictures/FloatingVolume"
                else if (savedCount == 1) "Saved PNG cutout to Pictures/FloatingVolume"
                else "Unable to save cutout",
                Toast.LENGTH_SHORT
            ).show()
            releasePreviewBitmaps()
            exitAllCaptureOverlays()
        }

        listOf(btnDiscard, btnCopy, btnShare, btnAnnotate, btnRedraw, btnPin, btnSave).forEach { b ->
            b.minHeight = dp(48f)
            iconRow.addView(
                b,
                LinearLayout.LayoutParams(0, dp(48f), 1f)
            )
        }
        controlCard.addView(iconRow)

        // v7.2 Cutout Style & Smart Tools Row (Clean / Glow / Polaroid + Auto-Redact + Copy Text)
        val smartRowScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            }
        }
        val smartRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun makePreviewPill(label: String, active: Boolean, accentHex: String = "#38BDF8", onTap: () -> Unit): TextView {
            val ink = Color.parseColor(accentHex)
            return TextView(context).apply {
                text = label
                textSize = 11.5f
                gravity = Gravity.CENTER
                minHeight = dp(48f)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                setTextColor(if (active) Color.WHITE else Color.parseColor(if (isDarkTheme) "#CBD5E1" else "#334155"))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(12f)
                    setColor(if (active) Color.argb(65, Color.red(ink), Color.green(ink), Color.blue(ink)) else Color.TRANSPARENT)
                    setStroke(dp(1f), if (active) ink else Color.parseColor(if (isDarkTheme) "#33FFFFFF" else "#CBD5E1"))
                }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48f)).apply {
                    marginEnd = dp(6f)
                }
                setOnClickListener { onTap() }
            }
        }
        var styleButtonsHost: LinearLayout? = null
        fun rebuildSmartRow() {
            val host = styleButtonsHost ?: return
            host.removeAllViews()
            listOf("clean" to "Clean", "glow" to "Glow", "polaroid" to "Polaroid").forEach { (id, title) ->
                host.addView(makePreviewPill(title, stylePreset == id) {
                    stylePreset = id
                    if (id == "polaroid") {
                        solidBg = true
                        cornerRadiusDp = 4
                    } else if (id == "glow") {
                        cornerRadiusDp = 16
                    }
                    rebuildSmartRow()
                    rebuildPreviews()
                })
            }
            val redactLabel = if (autoRedactEnabled) {
                if (OfflineOcrFacade.isSupported) "🛡 Auto-Redact ✓" else "🛡 Manual Redact ✓"
            } else {
                if (OfflineOcrFacade.isSupported) "🛡 Auto-Redact" else "🛡 Manual Redact"
            }
            host.addView(makePreviewPill(redactLabel, autoRedactEnabled || manualRedactRects.isNotEmpty(), "#F59E0B") {
                val active = renderedBitmaps.getOrNull(selectedIndex) ?: renderedBitmaps.firstOrNull()
                if (autoRedactEnabled) {
                    autoRedactEnabled = false
                    manualRedactRects.clear()
                    rebuildSmartRow()
                    rebuildPreviews()
                } else if (OfflineOcrFacade.isSupported && active != null) {
                    autoRedactEnabled = true
                    Toast.makeText(context, "Scanning text to blur emails, phones & OTPs…", Toast.LENGTH_SHORT).show()
                    OfflineOcrFacade(context).recognizeBitmap(
                        active,
                        onSuccess = { text ->
                            redactedOverlayText = text
                            rebuildSmartRow()
                            rebuildPreviews()
                        },
                        onFailure = {
                            Toast.makeText(context, "Tap/drag preview to add redaction box", Toast.LENGTH_SHORT).show()
                            rebuildSmartRow()
                            rebuildPreviews()
                        }
                    )
                } else {
                    autoRedactEnabled = true
                    Toast.makeText(context, "Tap or drag over preview image to add black blur boxes", Toast.LENGTH_SHORT).show()
                    rebuildSmartRow()
                    rebuildPreviews()
                }
            })
            if (OfflineOcrFacade.isSupported) {
                host.addView(makePreviewPill("📄 Copy Text", false, "#22C55E") {
                    val active = renderedBitmaps.getOrNull(selectedIndex) ?: renderedBitmaps.firstOrNull() ?: return@makePreviewPill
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
                        onFailure = { err ->
                            Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                        }
                    )
                })
            }
        }
        styleButtonsHost = smartRow
        rebuildSmartRow()
        smartRowScroll.addView(smartRow)
        controlCard.addView(smartRowScroll)

        // Slider 1: Opacity (25..255)
        controlCard.addView(
            makeSliderRow("💧", 230, opacity255 - 25, "$opacity255") { progress, tvVal ->
                opacity255 = (progress + 25).coerceIn(25, 255)
                tvVal.text = "$opacity255"
                rebuildPreviews()
            }
        )
        // Slider 2: Border Hue (0..360)
        controlCard.addView(
            makeSliderRow("🎨", 360, borderHue, "${borderHue}°") { progress, tvVal ->
                borderHue = progress
                tvVal.text = "${borderHue}°"
                rebuildPreviews()
            }
        )
        // Slider 3: Border Thickness (0..16 dp)
        controlCard.addView(
            makeSliderRow("✎", 16, borderWidthDp, "${borderWidthDp}dp") { progress, tvVal ->
                borderWidthDp = progress
                tvVal.text = "${borderWidthDp}dp"
                rebuildPreviews()
            }
        )
        // Slider 4 (Rectangle only): Corner Radius (0..48 dp)
        if (shapes.any { it.kind == MODE_RECT }) {
            controlCard.addView(
                makeSliderRow("▢", 48, cornerRadiusDp, "${cornerRadiusDp}dp") { progress, tvVal ->
                    cornerRadiusDp = progress.coerceIn(0, 48)
                    tvVal.text = "${cornerRadiusDp}dp"
                    rebuildPreviews()
                }
            )
        }

        contentCol.addView(controlCard)
        root.addView(
            contentCol,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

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
                exitAllCaptureOverlays()
            }
            root.requestFocus()
        } catch (_: Exception) {
            releasePreviewBitmaps()
            exitAllCaptureOverlays()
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

        val resizeGrip = TextView(context).apply {
            text = "⤡"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E62563EB"))
                setStroke(dp(1.2f), Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(3f)
                bottomMargin = dp(3f)
            }
        }

        imageBox.addView(img)
        imageBox.addView(resizeGrip)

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
        resizeGrip.setOnTouchListener { _, ev ->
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

    private fun renderCutoutBitmap(
        source: Bitmap,
        shape: CutoutShape,
        opacity255: Int,
        borderPx: Float,
        borderColor: Int,
        solidBg: Boolean,
        cornerRadiusPx: Float = 0f
    ): Bitmap? {
        if (source.isRecycled) return null
        val bounds = computeShapeBounds(shape)
        if (bounds.width() < 8f || bounds.height() < 8f) return null
        val pad = (borderPx + 4f).roundToInt()
        val outW = max(1, (bounds.width() + pad * 2).roundToInt())
        val outH = max(1, (bounds.height() + pad * 2).roundToInt())

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val path = buildShapePath(shape, -(bounds.left - pad), -(bounds.top - pad), cornerRadiusPx)

        if (solidBg) {
            canvas.drawColor(Color.parseColor("#0F172A"))
        }

        val layerId = canvas.saveLayer(0f, 0f, outW.toFloat(), outH.toFloat(), null)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            alpha = opacity255.coerceIn(25, 255)
        }
        canvas.drawPath(path, maskPaint)

        val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            alpha = opacity255.coerceIn(25, 255)
        }
        canvas.drawBitmap(source, -(bounds.left - pad), -(bounds.top - pad), imgPaint)
        canvas.restoreToCount(layerId)

        if (borderPx > 0.5f) {
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = borderPx
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = borderColor
                alpha = opacity255.coerceIn(40, 255)
            }
            canvas.drawPath(path, strokePaint)
        }
        return out
    }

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
            val fileName = "FloatingCutout_${stamp}_${idx + 1}.png"
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FloatingVolume")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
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
                                        sizeBytes = 0L,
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
                        "FloatingVolume"
                    )
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, fileName)
                    FileOutputStream(file).use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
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
                                    sizeBytes = file.length(),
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
