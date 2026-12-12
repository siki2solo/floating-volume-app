package com.example.floatingvolume

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothA2dp
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FloatingVolumeService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var windowManager: WindowManager
    private lateinit var audioManager: AudioManager
    private lateinit var displayManager: DisplayManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var powerManager: PowerManager
    private lateinit var prefs: SharedPreferences

    private var floatingView: LinearLayout? = null
    private var handleView: FrameLayout? = null
    private var handleGlyphView: View? = null
    private var innerBadgeView: TextView? = null
    private var sideBadgeView: TextView? = null
    private var fullscreenSentinelView: View? = null
    private var miniSliderView: View? = null
    private var syncMiniSliderCallback: (() -> Unit)? = null
    private var repositionMiniSliderCallback: (() -> Unit)? = null
    private var deviceBannerView: LinearLayout? = null
    private var deviceBannerLayoutParams: WindowManager.LayoutParams? = null
    private var brightnessFloatingView: FrameLayout? = null
    private var extraDimOverlayView: View? = null
    private var smartScreenshotController: SmartScreenshotController? = null
    private var aiAgentController: LocalAiAgentController? = null
    private var isSmartCaptureHidingOverlays: Boolean = false
    private var drawerTab: String = "vol"
    private var sleepFadeInitialVol: Int? = null
    private var sleepFadeStream: Int? = null
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var brightnessLayoutParams: WindowManager.LayoutParams
    private val overlayDrawable = GradientDrawable()
    private val brightnessDrawable = GradientDrawable()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isDragging = false
    private var isScrubbing = false
    private var repeatActive = false
    private var lockedLongPressTriggered = false
    private var repeatUpperHalf = true
    private var isIdleDimmed = false
    private var isFullscreenHidden = false
    private var isProtectedAppHidden = false
    private var isCustomRuleHidden = false
    private var touchSlop = 0
    private var scrubAccumY = 0f
    private var handleWidthPx = 0
    private var handleHeightPx = 0
    private var safeInsetLeft = 0
    private var safeInsetTop = 0
    private var safeInsetRight = 0
    private var safeInsetBottom = 0
    private var lastAppliedLandscape: Boolean? = null
    private var lastHeadphoneConnected: Boolean? = null
    private val preMuteVolumes = mutableMapOf<Int, Int>()
    private var preAppSavedStream: Int? = null
    private var preAppSavedVolume: Int? = null
    private var preAppRestoreOnExit = false

    private var isBrightnessDragging = false
    private var isBrightnessScrubbing = false
    private var brightnessScrubAccumY = 0f
    private var brightnessInitialX = 0
    private var brightnessInitialY = 0
    private var brightnessInitialTouchX = 0f
    private var brightnessInitialTouchY = 0f
    private var brightnessHandleW = 0
    private var brightnessHandleH = 0

    private var oledStepIndex = 0
    private var oledOffsetPxY = 0
    private var lastQuietActive = false
    private var lastForegroundPackage = ""
    private var lastFullscreenDetected = false
    private var receiversRegistered = false
    private var writeSettingsPromptedThisSession = false
    private var dndWarningShownThisSession = false
    private var isHostAppForeground = isHostAppInForeground
    private var hostForegroundTempWoken = false

    private var tapCount = 0
    private var tapUpperHalf = true
    private var tapResolveRunnable: Runnable? = null
    private var audioRouteCheckRunnable: Runnable? = null

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    private val longPressRunnable = Runnable {
        if (isPositionLocked() || isScrubbing) return@Runnable
        isDragging = true
        dismissMiniSlider()
        handleGlyphView?.invalidate()
        floatingView?.apply {
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            animate().scaleX(1.08f).scaleY(1.08f).setDuration(120).start()
        }
    }

    private val brightnessLongPressRunnable = Runnable {
        if (isPositionLocked() || isBrightnessScrubbing) return@Runnable
        isBrightnessDragging = true
        dismissMiniSlider()
        brightnessFloatingView?.apply {
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            animate().scaleX(1.08f).scaleY(1.08f).setDuration(120).start()
        }
    }

    private val repeatVolumeRunnable = object : Runnable {
        override fun run() {
            if (!repeatActive) return
            val view = floatingView ?: return
            triggerHapticIfEnabled(view)
            adjustVolumeByStep(if (repeatUpperHalf) 1 else -1)
            mainHandler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    private val startRepeatRunnable = Runnable {
        val view = floatingView ?: return@Runnable
        if (!isPositionLocked()) return@Runnable
        val lockedAction = prefs.getString(KEY_GESTURE_LOCKED_LONG_PRESS, DEFAULT_GESTURE_LOCKED_LONG_PRESS)
            ?: ACTION_ID_NONE
        if (lockedAction != ACTION_ID_NONE) {
            lockedLongPressTriggered = true
            executeGestureAction(lockedAction, view)
            return@Runnable
        }
        if (!prefs.getBoolean(KEY_HOLD_TO_REPEAT, true)) return@Runnable
        repeatActive = true
        triggerHapticIfEnabled(view)
        adjustVolumeByStep(if (repeatUpperHalf) 1 else -1)
        mainHandler.postDelayed(repeatVolumeRunnable, REPEAT_INTERVAL_MS)
    }

    private val autoDimRunnable = Runnable {
        var changed = false
        if (hostForegroundTempWoken) {
            hostForegroundTempWoken = false
            changed = true
        }
        if (prefs.getInt(KEY_AUTO_DIM_SEC, DEFAULT_AUTO_DIM_SEC) > 0 && !isIdleDimmed) {
            isIdleDimmed = true
            changed = true
        }
        if (changed) {
            applyAppearanceFromPrefs()
            applyBrightnessAppearance()
        }
    }

    private val dismissSliderRunnable = Runnable {
        dismissMiniSlider()
    }

    private val dismissBannerRunnable = Runnable {
        dismissDeviceBanner()
    }

    private val oledShiftRunnable = object : Runnable {
        override fun run() {
            if (!prefs.getBoolean(KEY_OLED_PIXEL_SHIFT, false)) {
                resetOledShiftToZero()
                return
            }
            if (!isDragging && !isScrubbing && !isBrightnessDragging && !isBrightnessScrubbing) {
                val patternY = intArrayOf(0, 2, 3, 1, -1, -3, -2)
                oledStepIndex = (oledStepIndex + 1) % patternY.size
                val dpY = patternY[oledStepIndex]
                val nextOffY = if (dpY == 0) 0 else dpToPx(abs(dpY)) * if (dpY > 0) 1 else -1
                applyOledShiftOffset(nextOffY)
            }
            mainHandler.postDelayed(this, OLED_SHIFT_INTERVAL_MS)
        }
    }

    private val automationRunnable = object : Runnable {
        override fun run() {
            if (powerManager.isInteractive) {
                evaluateQuietHoursAndAppRules()
            }
            mainHandler.postDelayed(this, AUTOMATION_TICK_MS)
        }
    }

    private val sleepTimerTickRunnable = object : Runnable {
        override fun run() {
            val endMs = prefs.getLong(KEY_SLEEP_TIMER_END_MS, 0L)
            if (endMs <= 0L) {
                sleepFadeInitialVol = null
                sleepFadeStream = null
                return
            }
            val remMs = endMs - System.currentTimeMillis()
            if (remMs <= 0L) {
                prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, 0L).apply()
                sleepFadeInitialVol = null
                sleepFadeStream = null
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "Sleep timer finished — media paused")
                refreshPercentBadge()
                handleGlyphView?.invalidate()
                syncMiniSliderCallback?.invoke()
                refreshForegroundNotification()
                FloatingControlWidgetProvider.requestUpdate(this@FloatingVolumeService)
                return
            }
            if (remMs <= 15_000L && prefs.getBoolean(KEY_SLEEP_TIMER_FADE_AUDIO, true)) {
                val fadeStream = AudioManager.STREAM_MUSIC
                if (sleepFadeInitialVol == null || sleepFadeStream != fadeStream) {
                    sleepFadeStream = fadeStream
                    sleepFadeInitialVol = audioManager.getStreamVolume(fadeStream)
                }
                val initVol = sleepFadeInitialVol ?: 0
                if (initVol > 0) {
                    val ratio = (remMs.toFloat() / 15_000f).coerceIn(0f, 1f)
                    val target = (initVol * ratio).roundToInt().coerceIn(0, initVol)
                    if (audioManager.getStreamVolume(fadeStream) != target) {
                        safeSetStreamVolume(fadeStream, target, 0)
                        refreshPercentBadge()
                    }
                }
            }
            syncMiniSliderCallback?.invoke()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val pendingAppearanceSyncRunnable = Runnable {
        applyAppearanceFromPrefs()
        applyBrightnessAppearance()
        syncMiniSliderCallback?.invoke()
    }

    private fun scheduleCoalescedAppearanceSync() {
        mainHandler.removeCallbacks(pendingAppearanceSyncRunnable)
        mainHandler.post(pendingAppearanceSyncRunnable)
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            handleOrientationCheck(showNotice = true)
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            scheduleAudioDeviceCheck(forceApplyOnEnable = false)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            scheduleAudioDeviceCheck(forceApplyOnEnable = false)
        }
    }

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                VOLUME_CHANGED_ACTION -> {
                    refreshPercentBadge()
                    handleGlyphView?.invalidate()
                    syncMiniSliderCallback?.invoke()
                    refreshForegroundNotification()
                }
                Intent.ACTION_HEADSET_PLUG,
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    scheduleAudioDeviceCheck(forceApplyOnEnable = false)
                }
            }
        }
    }

    private fun safeAddView(view: View, lp: WindowManager.LayoutParams): Boolean {
        return try {
            if (!view.isAttachedToWindow) {
                windowManager.addView(view, lp)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun safeUpdateViewLayout(view: View, lp: WindowManager.LayoutParams) {
        if (!view.isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(view, lp)
        } catch (_: Exception) {
            // Window detached or token invalidated
        }
    }

    private fun safeRemoveView(view: View?) {
        if (view == null || !view.isAttachedToWindow) return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
            // View already removed
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        startAsForegroundService()
        if (!Settings.canDrawOverlays(this)) {
            isInstanceRunning = false
            prefs.edit().putBoolean(KEY_IS_SERVICE_RUNNING, false).apply()
            requestTileRefresh()
            stopSelf()
            return
        }

        isInstanceRunning = true
        prefs.edit().putBoolean(KEY_IS_SERVICE_RUNNING, true).apply()
        requestTileRefresh()

        createFullscreenSentinel()
        createFloatingOverlay()
        enforceActiveStreamMaxCap()
        syncBrightnessOverlay()
        syncExtraDimOverlay()
        smartScreenshotController = SmartScreenshotController(
            context = this,
            windowManager = windowManager,
            prefs = prefs,
            onHideServiceOverlays = { hide ->
                isSmartCaptureHidingOverlays = hide
                updateOverlayVisibilityState()
            },
            onEnsureMediaProjectionForeground = { enableMp ->
                updateForegroundTypeForMediaProjection(enableMp)
            },
            onProjectionSessionStateChanged = { _ ->
                refreshForegroundNotification()
            }
        )
        smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
        aiAgentController = LocalAiAgentController(
            context = this,
            windowManager = windowManager,
            prefs = prefs,
            screenshotController = smartScreenshotController!!,
            onRequestHideAllOverlays = { hide ->
                isSmartCaptureHidingOverlays = hide
                updateOverlayVisibilityState()
            }
        )
        aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
        syncSleepTimerLoop()
        syncOledShiftState()
        scheduleAutoDim()

        displayManager.registerDisplayListener(displayListener, mainHandler)
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        prefs.registerOnSharedPreferenceChangeListener(this)

        val filter = IntentFilter().apply {
            addAction(VOLUME_CHANGED_ACTION)
            addAction(Intent.ACTION_HEADSET_PLUG)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, systemEventReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiversRegistered = true

        lastHeadphoneConnected = null
        scheduleAudioDeviceCheck(forceApplyOnEnable = true)
        mainHandler.post(automationRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isInstanceRunning || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_VOL_UP -> {
                wakeFromIdleAndScheduleDim()
                adjustVolumeByStep(1)
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            ACTION_VOL_DOWN -> {
                wakeFromIdleAndScheduleDim()
                adjustVolumeByStep(-1)
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            ACTION_CYCLE_PRESET -> {
                wakeFromIdleAndScheduleDim()
                cycleNextPresetFromNotification()
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            ACTION_TOGGLE_MUTE -> {
                wakeFromIdleAndScheduleDim()
                toggleMuteSelectedStream()
                refreshForegroundNotification()
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            ACTION_TOGGLE_LOCK -> {
                val nextLocked = !isPositionLocked()
                prefs.edit().putBoolean(KEY_POSITION_LOCKED, nextLocked).apply()
                refreshForegroundNotification()
            }
            ACTION_OPEN_PANEL -> {
                wakeFromIdleAndScheduleDim()
                showMiniSlider("vol")
            }
            ACTION_OPEN_ASSISTIVE -> {
                wakeFromIdleAndScheduleDim()
                showMiniSlider("assist")
            }
            ACTION_TOGGLE_EXTRA_DIM -> {
                val next = !prefs.getBoolean(KEY_EXTRA_DIM_ENABLED, false)
                prefs.edit().putBoolean(KEY_EXTRA_DIM_ENABLED, next).apply()
                syncExtraDimOverlay()
                syncMiniSliderCallback?.invoke()
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            ACTION_TOGGLE_TORCH -> {
                wakeFromIdleAndScheduleDim()
                toggleTorch()
            }
            ACTION_START_SLEEP_TIMER -> {
                startOrExtendSleepTimer()
            }
            ACTION_CANCEL_SLEEP_TIMER -> {
                cancelSleepTimer()
            }
            ACTION_SMART_SCREENSHOT -> {
                wakeFromIdleAndScheduleDim()
                dismissMiniSlider()
                val directMode = intent.getStringExtra(EXTRA_SMART_SHOT_MODE)
                smartScreenshotController?.triggerToolbarOrCapture(directMode)
            }
            ACTION_MEDIA_PROJECTION_RESULT -> {
                val resCode = intent.getIntExtra(ScreenCaptureConsentActivity.EXTRA_RESULT_CODE, 0)
                val resData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(ScreenCaptureConsentActivity.EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(ScreenCaptureConsentActivity.EXTRA_RESULT_DATA)
                }
                val mode = intent.getStringExtra(ScreenCaptureConsentActivity.EXTRA_CAPTURE_MODE)
                    ?: SmartScreenshotController.MODE_RECT
                smartScreenshotController?.handleMediaProjectionResult(resCode, resData, mode)
            }
            ACTION_STOP_CAPTURE_SESSION -> {
                smartScreenshotController?.stopKeepAliveProjectionSession(
                    showToast = true,
                    reason = "Capture session stopped"
                )
                refreshForegroundNotification()
            }
            ACTION_OPEN_AI_AGENT -> {
                wakeFromIdleAndScheduleDim()
                dismissMiniSlider()
                aiAgentController?.openAgentCardFromExternalTrigger()
            }
            ACTION_UNLOAD_AI_RAM -> {
                aiAgentController?.unloadModelRam()
            }
            ACTION_HOST_APP_FOREGROUND -> {
                val inApp = intent.getBooleanExtra(EXTRA_IN_APP_FOREGROUND, false)
                isHostAppForeground = inApp
                hostForegroundTempWoken = false
                applyAppearanceFromPrefs(addIfMissing = false)
                applyBrightnessAppearance()
                aiAgentController?.setHostAppForeground(inApp)
            }
            else -> {
                enforceActiveStreamMaxCap()
                applyAppearanceFromPrefs()
                syncBrightnessOverlay()
                syncExtraDimOverlay()
                smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
                aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
                syncSleepTimerLoop()
                syncOledShiftState()
                handleOrientationCheck(showNotice = false)
                scheduleAutoDim()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isInstanceRunning = false
        super.onDestroy()
        restorePreAppVolumeIfNeeded()
        if (prefs.getBoolean(KEY_FLASHLIGHT_ON, false)) {
            setTorchEnabled(false, showToast = false)
        }
        mainHandler.removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacks(brightnessLongPressRunnable)
        mainHandler.removeCallbacks(startRepeatRunnable)
        mainHandler.removeCallbacks(repeatVolumeRunnable)
        mainHandler.removeCallbacks(autoDimRunnable)
        mainHandler.removeCallbacks(dismissSliderRunnable)
        mainHandler.removeCallbacks(dismissBannerRunnable)
        mainHandler.removeCallbacks(oledShiftRunnable)
        mainHandler.removeCallbacks(automationRunnable)
        mainHandler.removeCallbacks(sleepTimerTickRunnable)
        mainHandler.removeCallbacks(pendingAppearanceSyncRunnable)
        tapResolveRunnable?.let { mainHandler.removeCallbacks(it) }
        audioRouteCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        if (receiversRegistered) {
            receiversRegistered = false
            try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
            try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) } catch (_: Exception) {}
            try { prefs.unregisterOnSharedPreferenceChangeListener(this) } catch (_: Exception) {}
            try { unregisterReceiver(systemEventReceiver) } catch (_: Exception) {}
        }

        prefs.edit().putBoolean(KEY_IS_SERVICE_RUNNING, false).apply()
        requestTileRefresh()
        FloatingControlWidgetProvider.requestUpdate(this)

        dismissMiniSlider()
        dismissDeviceBanner()
        removeBrightnessOverlay()
        removeExtraDimOverlay()
        aiAgentController?.destroy()
        aiAgentController = null
        smartScreenshotController?.destroy()
        smartScreenshotController = null
        safeRemoveView(fullscreenSentinelView)
        fullscreenSentinelView = null
        safeRemoveView(floatingView)
        floatingView = null
        handleView = null
        handleGlyphView = null
        innerBadgeView = null
        sideBadgeView = null
        mainHandler.removeCallbacksAndMessages(null)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            aiAgentController?.onLowMemoryTrim()
            AsmModelOrchestrator.getInstance(this).onTrimMemory(level)
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            KEY_WIDTH_DP, KEY_HEIGHT_DP, KEY_TRANSPARENCY_PCT, KEY_OVERLAY_COLOR, KEY_DISPLAY_MODE, KEY_HANDLE_ICON_STYLE, KEY_AUDIO_STREAM -> {
                if (key == KEY_AUDIO_STREAM) {
                    enforceActiveStreamMaxCap()
                }
                scheduleCoalescedAppearanceSync()
                if (key == KEY_AUDIO_STREAM) {
                    refreshForegroundNotification()
                    FloatingControlWidgetProvider.requestUpdate(this)
                }
            }
            KEY_PRESET_APPLY_SEQ -> {
                enforceActiveStreamMaxCap()
                scheduleCoalescedAppearanceSync()
                wakeFromIdleAndScheduleDim()
                applyFullscreenState(lastFullscreenDetected)
                refreshForegroundNotification()
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            KEY_PRESETS_JSON -> {
                refreshForegroundNotification()
            }
            KEY_MAX_VOLUME_LIMIT_PCT -> {
                enforceActiveStreamMaxCap()
                refreshPercentBadge()
                handleGlyphView?.invalidate()
                syncMiniSliderCallback?.invoke()
                refreshForegroundNotification()
            }
            KEY_AUTO_DIM_SEC, KEY_DIM_OPACITY_PCT -> {
                wakeFromIdleAndScheduleDim()
            }
            KEY_HIDE_FULLSCREEN -> {
                applyFullscreenState(lastFullscreenDetected)
            }
            KEY_POSITION_LOCKED -> {
                refreshForegroundNotification()
            }
            KEY_OLED_PIXEL_SHIFT -> {
                syncOledShiftState()
            }
            KEY_AVOID_SAFE_ZONES -> {
                reapplyOverlayPositionFromSaved()
            }
            KEY_BRIGHTNESS_HANDLE_ENABLED, KEY_BRIGHTNESS_COLOR, KEY_BRIGHTNESS_WIDTH_DP, KEY_BRIGHTNESS_HEIGHT_DP -> {
                syncBrightnessOverlay()
                syncMiniSliderCallback?.invoke()
            }
            KEY_SHOW_BRIGHTNESS_IN_SLIDER -> {
                if (miniSliderView != null) {
                    showMiniSlider(drawerTab)
                }
            }
            KEY_VOLUME_PANEL_SKIN, KEY_SHOW_ALL_STREAMS,
            KEY_ASSISTIVE_MENU_ENABLED, KEY_ASSISTIVE_ACTIONS,
            KEY_EDGE_DOCK_ENABLED, KEY_EDGE_DOCK_JSON -> {
                if (miniSliderView != null) {
                    showMiniSlider(drawerTab)
                }
            }
            KEY_EXTRA_DIM_ENABLED, KEY_EXTRA_DIM_OPACITY_PCT, KEY_EXTRA_DIM_WARMTH_PCT -> {
                syncExtraDimOverlay()
                syncMiniSliderCallback?.invoke()
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            KEY_SLEEP_TIMER_END_MS -> {
                syncSleepTimerLoop()
                syncMiniSliderCallback?.invoke()
            }
            KEY_FLASHLIGHT_ON -> {
                syncMiniSliderCallback?.invoke()
                FloatingControlWidgetProvider.requestUpdate(this)
            }
            KEY_QUIET_HOURS_ENABLED, KEY_QUIET_START, KEY_QUIET_END, KEY_QUIET_PRESET_ID,
            KEY_PER_APP_RULES_ENABLED, KEY_PER_APP_RULES_JSON,
            KEY_PAUSE_IN_PROTECTED_APPS, KEY_TEMP_PAUSE_UNTIL_MS -> {
                if (key != KEY_PAUSE_IN_PROTECTED_APPS && key != KEY_TEMP_PAUSE_UNTIL_MS) {
                    prefs.edit().putBoolean(KEY_MANUAL_OVERRIDE, false).apply()
                }
                lastForegroundPackage = ""
                evaluateQuietHoursAndAppRules()
                updateOverlayVisibilityState()
            }
            KEY_AUDIO_DEVICE_MODE, KEY_HEADPHONE_PRESET_ID, KEY_SPEAKER_PRESET_ID -> {
                val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
                if (mode == DEVICE_MODE_AUTO) {
                    scheduleAudioDeviceCheck(forceApplyOnEnable = true)
                }
            }
            KEY_POS_X_PORTRAIT, KEY_POS_Y_PORTRAIT, KEY_POS_X_LANDSCAPE, KEY_POS_Y_LANDSCAPE -> {
                moveOverlayToOrientationPosition(isCurrentlyLandscape(), showNotice = false)
            }
            KEY_BRIGHTNESS_POS_X_PORTRAIT, KEY_BRIGHTNESS_POS_Y_PORTRAIT,
            KEY_BRIGHTNESS_POS_X_LANDSCAPE, KEY_BRIGHTNESS_POS_Y_LANDSCAPE -> {
                if (!isBrightnessDragging) {
                    reapplyOverlayPositionFromSaved()
                }
            }
            SmartScreenshotController.KEY_SMART_SHOT_ENABLED,
            SmartScreenshotController.KEY_ORB_SIZE_DP,
            SmartScreenshotController.KEY_ORB_OPACITY,
            SmartScreenshotController.KEY_ORB_COLOR,
            SmartScreenshotController.KEY_ORB_AUTO_FADE,
            SmartScreenshotController.KEY_MAGNIFIER_ENABLED,
            SmartScreenshotController.KEY_DEFAULT_CORNER_RADIUS_DP,
            SmartScreenshotController.KEY_DEFAULT_MODE -> {
                smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
            }
            SmartScreenshotController.KEY_KEEP_PROJECTION_ALIVE -> {
                val keepAlive = prefs.getBoolean(
                    SmartScreenshotController.KEY_KEEP_PROJECTION_ALIVE,
                    SmartScreenshotController.DEFAULT_KEEP_PROJECTION_ALIVE
                )
                if (!keepAlive && smartScreenshotController?.isProjectionSessionActive() == true) {
                    smartScreenshotController?.stopKeepAliveProjectionSession(showToast = false)
                }
            }
            LocalAiAgentController.KEY_AI_ORB_ENABLED,
            LocalAiAgentController.KEY_AI_ORB_SIZE_DP,
            LocalAiAgentController.KEY_AI_ORB_OPACITY,
            LocalAiAgentController.KEY_AI_ORB_COLOR,
            LocalAiAgentController.KEY_AI_ORB_AUTO_FADE -> {
                aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
            }
            LocalAiAgentController.KEY_SEARCH_PROVIDER,
            LocalAiAgentController.KEY_CIRCLE_TO_SEARCH_DEFAULT,
            LocalAiAgentController.KEY_AUTO_SPEAK_SUMMARY -> {
                aiAgentController?.refreshLivePreferences()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            isCurrentlyLandscape()
        if (lastAppliedLandscape != isLandscape) {
            moveOverlayToOrientationPosition(isLandscape, showNotice = true)
            smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
            smartScreenshotController?.repositionForOrientation()
            aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
            aiAgentController?.repositionForOrientation()
        }
    }

    private fun isExternalAudioConnected(): Boolean {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                )
            }
        }
    }

    private fun scheduleAudioDeviceCheck(forceApplyOnEnable: Boolean) {
        audioRouteCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            handleAudioDeviceChange(forceApplyOnEnable)
        }
        audioRouteCheckRunnable = runnable
        mainHandler.postDelayed(runnable, 180L)
    }

    private fun handleAudioDeviceChange(forceApplyOnEnable: Boolean = false) {
        val connected = isExternalAudioConnected()
        val previous = lastHeadphoneConnected
        val routeChanged = previous != null && previous != connected
        lastHeadphoneConnected = connected

        if (routeChanged) {
            prefs.edit().putBoolean(KEY_MANUAL_OVERRIDE, false).apply()
        }

        val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
        if (mode == DEVICE_MODE_OFF) return
        if (!routeChanged && !(forceApplyOnEnable && mode == DEVICE_MODE_AUTO)) return

        // Priority: Quiet Hours (#1) > Per-App Rule (#2) > Headphone/Bluetooth (#3)
        if (isQuietHoursCurrentlyActive()) return
        if (prefs.getBoolean(KEY_PER_APP_RULES_ENABLED, false)) {
            val fgPkg = lastForegroundPackage.ifEmpty { queryForegroundAppPackage() ?: "" }
            if (!getMatchedPerAppRulePresetId(fgPkg).isNullOrEmpty()) return
        }
        if (prefs.getBoolean(KEY_MANUAL_OVERRIDE, false) && !routeChanged) return

        val targetPresetId = if (connected) {
            prefs.getString(KEY_HEADPHONE_PRESET_ID, DEFAULT_HEADPHONE_PRESET_ID)
        } else {
            prefs.getString(KEY_SPEAKER_PRESET_ID, DEFAULT_SPEAKER_PRESET_ID)
        } ?: return

        val presetObj = findPresetById(targetPresetId) ?: return
        val presetName = presetObj.optString("name", "Preset")
        val routeLabel = if (connected) "Headphones / Bluetooth" else "Phone Speaker"

        if (mode == DEVICE_MODE_AUTO) {
            val activeId = prefs.getString("active_preset_id", "")
            if (activeId != presetObj.optString("id", "")) {
                applyPresetFromService(presetObj, isManualTap = false)
                if (routeChanged) {
                    Toast.makeText(this, "$routeLabel -> $presetName", Toast.LENGTH_SHORT).show()
                }
            }
        } else if (mode == DEVICE_MODE_TOAST && routeChanged) {
            showDeviceSwitchBanner(routeLabel, presetObj)
        }
    }

    private fun findPresetById(presetId: String, allowFallbackToFirst: Boolean = false): JSONObject? {
        val raw = prefs.getString(KEY_PRESETS_JSON, null) ?: return null
        return try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == presetId) return obj
            }
            if (allowFallbackToFirst) arr.optJSONObject(0) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun applyPresetFromService(obj: JSONObject, isManualTap: Boolean = false) {
        val colorStr = obj.optString("colorHex", "#2563EB")
        val parsedColor = try { Color.parseColor(colorStr) } catch (_: Exception) { DEFAULT_COLOR }
        val hapticStrength = obj.optString(
            "hapticStrength",
            if (obj.optBoolean("hapticTap", true)) HAPTIC_MEDIUM else HAPTIC_OFF
        )
        val gestures = obj.optJSONObject("gestureActions")
        val gDouble = gestures?.optString("doubleTap")?.takeIf { it.isNotEmpty() }
            ?: if (obj.optBoolean("doubleTapMute", false)) ACTION_ID_MUTE else ACTION_ID_NONE
        val gTriple = gestures?.optString("tripleTap")?.takeIf { it.isNotEmpty() }
            ?: if (obj.optBoolean("tripleTapPlayPause", false)) ACTION_ID_PLAY_PAUSE else ACTION_ID_NONE
        val gFlick = gestures?.optString("inwardFlick")?.takeIf { it.isNotEmpty() }
            ?: ACTION_ID_MINI_SLIDER
        val gLocked = gestures?.optString("lockedLongPress")?.takeIf { it.isNotEmpty() }
            ?: ACTION_ID_NONE
        val gSwipeUpDiag = gestures?.optString("swipeUpDiagonal")?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_GESTURE_SWIPE_UP_DIAGONAL
        val gSwipeDownDiag = gestures?.optString("swipeDownDiagonal")?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_GESTURE_SWIPE_DOWN_DIAGONAL
        val rawDisplay = obj.optString("overlayDisplayMode", DISPLAY_MINIMAL)
        val cleanDisplay = if (rawDisplay == DISPLAY_PERCENT_BADGE) DISPLAY_PERCENT_BADGE else DISPLAY_MINIMAL
        val singleTap = when {
            obj.has("singleTapBehavior") -> {
                if (obj.optString("singleTapBehavior") == SINGLE_TAP_OPEN_PANEL) SINGLE_TAP_OPEN_PANEL else SINGLE_TAP_STEP
            }
            obj.optString("popoutSliderMode", "") == "single_tap" || rawDisplay == "slider_focus" -> SINGLE_TAP_OPEN_PANEL
            else -> SINGLE_TAP_STEP
        }
        val nextSeq = prefs.getInt(KEY_PRESET_APPLY_SEQ, 0) + 1

        prefs.edit()
            .putString("active_preset_id", obj.optString("id", ""))
            .putBoolean(KEY_MANUAL_OVERRIDE, isManualTap)
            .putInt(KEY_PRESET_APPLY_SEQ, nextSeq)
            .putInt(KEY_WIDTH_DP, obj.optInt("widthDp", DEFAULT_WIDTH_DP).coerceIn(12, 48))
            .putInt(KEY_HEIGHT_DP, obj.optInt("heightDp", DEFAULT_HEIGHT_DP).coerceIn(48, 180))
            .putInt(KEY_TRANSPARENCY_PCT, obj.optInt("transparencyPct", DEFAULT_TRANSPARENCY_PCT))
            .putInt(KEY_OVERLAY_COLOR, parsedColor)
            .putString(KEY_AUDIO_STREAM, obj.optString("audioStream", STREAM_MUSIC))
            .putString(KEY_HAPTIC_STRENGTH, hapticStrength)
            .putString(KEY_GESTURE_DOUBLE_TAP, gDouble)
            .putString(KEY_GESTURE_TRIPLE_TAP, gTriple)
            .putString(KEY_GESTURE_INWARD_FLICK, gFlick)
            .putString(KEY_GESTURE_LOCKED_LONG_PRESS, gLocked)
            .putString(KEY_GESTURE_SWIPE_UP_DIAGONAL, gSwipeUpDiag)
            .putString(KEY_GESTURE_SWIPE_DOWN_DIAGONAL, gSwipeDownDiag)
            .putBoolean(KEY_HOLD_TO_REPEAT, obj.optBoolean("holdToRepeat", true))
            .putInt(KEY_AUTO_DIM_SEC, obj.optInt("autoDimSeconds", 0))
            .putInt(KEY_DIM_OPACITY_PCT, obj.optInt("dimOpacityPct", 15))
            .putInt(KEY_VOLUME_STEP, obj.optInt("volumeStep", 1))
            .putInt(KEY_MAX_VOLUME_LIMIT_PCT, obj.optInt("maxVolumeLimitPct", 100))
            .putBoolean(KEY_SWIPE_SCRUB, obj.optBoolean("swipeScrub", true))
            .putString(KEY_SINGLE_TAP_BEHAVIOR, singleTap)
            .putString(KEY_DISPLAY_MODE, cleanDisplay)
            .putString(KEY_HANDLE_ICON_STYLE, obj.optString("handleIconStyle", DEFAULT_HANDLE_ICON_STYLE))
            .putBoolean(KEY_SMOOTH_FADE, obj.optBoolean("smoothFadeAnimation", true))
            .putBoolean(KEY_HIDE_FULLSCREEN, obj.optBoolean("hideInFullscreen", false))
            .apply()
        enforceActiveStreamMaxCap()
        scheduleCoalescedAppearanceSync()
        refreshForegroundNotification()
        FloatingControlWidgetProvider.requestUpdate(this)
    }

    private fun cycleNextPresetFromNotification() {
        val raw = prefs.getString(KEY_PRESETS_JSON, null) ?: return
        val arr = try { JSONArray(raw) } catch (_: Exception) { return }
        if (arr.length() == 0) return

        val curId = prefs.getString("active_preset_id", "") ?: ""
        var curIdx = -1
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("id") == curId) {
                curIdx = i
                break
            }
        }
        val nextObj = arr.optJSONObject((curIdx + 1) % arr.length()) ?: return
        val deviceMode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
        val anyRuleActive = isQuietHoursCurrentlyActive() ||
            (prefs.getBoolean(KEY_PER_APP_RULES_ENABLED, false) &&
                !prefs.getString(KEY_ACTIVE_APP_RULE_LABEL, "").isNullOrEmpty()) ||
            (deviceMode == DEVICE_MODE_AUTO && isExternalAudioConnected())
        applyPresetFromService(nextObj, isManualTap = anyRuleActive)
        Toast.makeText(this, "Preset: ${nextObj.optString("name", "Preset")}", Toast.LENGTH_SHORT).show()
    }

    private fun makeServicePill(fillHex: String, strokeHex: String, radiusDp: Float = 8f): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = radiusDp * resources.displayMetrics.density
            setStroke(dpToPx(1), Color.parseColor(strokeHex))
        }
    }

    private fun showDeviceSwitchBanner(routeLabel: String, presetObj: JSONObject) {
        dismissDeviceBanner()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val presetName = presetObj.optString("name", "Preset")
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val hPad = dpToPx(12)
            val vPad = dpToPx(10)
            setPadding(hPad, vPad, hPad, vPad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F50F172A"))
                cornerRadius = dpToPx(14).toFloat()
                setStroke(dpToPx(1), Color.parseColor("#38BDF8"))
            }
        }

        val labelTv = TextView(this).apply {
            text = "$routeLabel connected"
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        banner.addView(labelTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val applyBtn = Button(this).apply {
            text = "Apply $presetName"
            textSize = 11f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.WHITE)
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
            background = makeServicePill("#2563EB", "#3B82F6", 8f)
            setOnClickListener {
                applyPresetFromService(presetObj, isManualTap = true)
                dismissDeviceBanner()
            }
        }
        val applyLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dpToPx(6) }
        banner.addView(applyBtn, applyLp)

        val dismissBtn = Button(this).apply {
            text = "✕"
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            background = makeServicePill("#1E293B", "#334155", 8f)
            setOnClickListener { dismissDeviceBanner() }
        }
        banner.addView(dismissBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val (screenW, _) = getScreenDimensionsPx()
        val avoidSafe = prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)
        val sLeft = if (avoidSafe) safeInsetLeft else 0
        val sRight = if (avoidSafe) safeInsetRight else 0
        val sTop = if (avoidSafe) safeInsetTop else 0
        val bannerW = min(
            dpToPx(300),
            (screenW - sLeft - sRight - dpToPx(24)).coerceAtLeast(dpToPx(180))
        )
        val lp = WindowManager.LayoutParams(
            bannerW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = max(dpToPx(36), sTop + dpToPx(8))
        }

        deviceBannerView = banner
        deviceBannerLayoutParams = lp
        if (safeAddView(banner, lp)) {
            repositionMiniSliderCallback?.invoke()
            mainHandler.postDelayed(dismissBannerRunnable, 6500L)
        } else {
            deviceBannerView = null
            deviceBannerLayoutParams = null
        }
    }

    private fun repositionDeviceBannerForOrientation() {
        val banner = deviceBannerView ?: return
        val lp = deviceBannerLayoutParams ?: return
        if (!banner.isAttachedToWindow) return
        val (screenW, _) = getScreenDimensionsPx()
        val avoidSafe = prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)
        val sLeft = if (avoidSafe) safeInsetLeft else 0
        val sRight = if (avoidSafe) safeInsetRight else 0
        val sTop = if (avoidSafe) safeInsetTop else 0
        lp.width = min(
            dpToPx(300),
            (screenW - sLeft - sRight - dpToPx(24)).coerceAtLeast(dpToPx(180))
        )
        lp.y = max(dpToPx(36), sTop + dpToPx(8))
        safeUpdateViewLayout(banner, lp)
    }

    private fun dismissDeviceBanner() {
        mainHandler.removeCallbacks(dismissBannerRunnable)
        safeRemoveView(deviceBannerView)
        deviceBannerView = null
        deviceBannerLayoutParams = null
        repositionMiniSliderCallback?.invoke()
    }

    private fun requestTileRefresh() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, FloatingVolumeTileService::class.java)
            )
        } catch (_: Exception) {
            // Ignored on restricted OEM builds
        }
    }

    private fun handleOrientationCheck(showNotice: Boolean) {
        val isLandscape = isCurrentlyLandscape()
        if (lastAppliedLandscape != isLandscape) {
            moveOverlayToOrientationPosition(isLandscape, showNotice = showNotice)
            smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
            smartScreenshotController?.repositionForOrientation()
            aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
            aiAgentController?.repositionForOrientation()
        }
    }

    private fun isCurrentlyLandscape(): Boolean {
        val (screenW, screenH) = getScreenDimensionsPx()
        return screenW > screenH
    }

    private fun getDockedEdgeX(rawX: Int, totalW: Int): Int {
        val (screenW, _) = getScreenDimensionsPx()
        val rawMaxX = (screenW - totalW).coerceAtLeast(0)
        val avoidSafe = prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)
        val minX = if (avoidSafe) safeInsetLeft.coerceIn(0, rawMaxX) else 0
        val maxX = if (avoidSafe) (screenW - safeInsetRight - totalW).coerceIn(minX, rawMaxX) else rawMaxX
        return if (rawX + totalW / 2 < screenW / 2) minX else maxX
    }

    private fun resolveBrightnessNonOverlap(
        volX: Int,
        volY: Int,
        brightX: Int,
        brightY: Int
    ): Pair<Int, Int> {
        val bw = brightnessHandleW.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_WIDTH_DP)
        val bh = brightnessHandleH.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_HEIGHT_DP)
        val (rawClampedBX, clampedBY) = clampBrightnessCoordinates(brightX, brightY)
        val clampedBX = getDockedEdgeX(rawClampedBX, bw)
        val (screenW, screenH) = getScreenDimensionsPx()
        val avoidSafe = prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)
        val minBX = if (avoidSafe) safeInsetLeft.coerceIn(0, (screenW - bw).coerceAtLeast(0)) else 0
        val maxBX = if (avoidSafe) (screenW - safeInsetRight - bw).coerceIn(minBX, (screenW - bw).coerceAtLeast(0)) else (screenW - bw).coerceAtLeast(0)
        val minBY = if (avoidSafe) safeInsetTop.coerceIn(0, (screenH - bh).coerceAtLeast(0)) else 0
        val maxBY = if (avoidSafe) (screenH - safeInsetBottom - bh).coerceIn(minBY, (screenH - bh).coerceAtLeast(0)) else (screenH - bh).coerceAtLeast(0)

        val volW = currentRootWidthPx()
        val volH = currentHandleHeightPx()
        val pad = dpToPx(6)

        fun overlaps(cx: Int, cy: Int): Boolean {
            return cx < volX + volW + pad &&
                cx + bw + pad > volX &&
                cy < volY + volH + pad &&
                cy + bh + pad > volY
        }

        if (!overlaps(clampedBX, clampedBY)) {
            return clampedBX to clampedBY
        }

        val gap = dpToPx(8)
        val volOnRight = isOverlayOnRightHalf(volX)
        val candidates = listOf(
            clampedBX to (volY + volH + gap).coerceIn(minBY, maxBY),
            clampedBX to (volY - bh - gap).coerceIn(minBY, maxBY),
            (if (volOnRight) minBX else maxBX) to clampedBY
        )
        return candidates.firstOrNull { (cx, cy) -> !overlaps(cx, cy) } ?: candidates[2]
    }

    private fun moveOverlayToOrientationPosition(isLandscape: Boolean, showNotice: Boolean) {
        val view = floatingView ?: return
        val (savedX, savedY) = loadPositionForOrientation(isLandscape)
        val (rawX, clampedY) = clampCoordinates(savedX, savedY + oledOffsetPxY)
        val clampedX = getDockedEdgeX(rawX, currentRootWidthPx())

        layoutParams.x = clampedX
        layoutParams.y = clampedY
        lastAppliedLandscape = isLandscape

        applyAppearanceFromPrefs(addIfMissing = false)

        safeUpdateViewLayout(view, layoutParams)

        brightnessFloatingView?.let { bView ->
            if (bView.isAttachedToWindow && !isBrightnessDragging) {
                val (screenW, screenH) = getScreenDimensionsPx()
                val savedBX = if (isLandscape) {
                    prefs.getInt(KEY_BRIGHTNESS_POS_X_LANDSCAPE, screenW)
                } else {
                    prefs.getInt(KEY_BRIGHTNESS_POS_X_PORTRAIT, 0)
                }
                val savedBY = if (isLandscape) {
                    prefs.getInt(KEY_BRIGHTNESS_POS_Y_LANDSCAPE, (screenH * 0.30f).toInt())
                } else {
                    prefs.getInt(KEY_BRIGHTNESS_POS_Y_PORTRAIT, (screenH * 0.56f).toInt())
                }
                val (rawBX, by) = clampBrightnessCoordinates(savedBX, savedBY + oledOffsetPxY)
                val dockedBX = getDockedEdgeX(rawBX, brightnessHandleW)
                val resolved = resolveBrightnessNonOverlap(layoutParams.x, layoutParams.y, dockedBX, by)
                brightnessLayoutParams.x = resolved.first
                brightnessLayoutParams.y = resolved.second
                updateBrightnessTabCorners(brightnessLayoutParams.x)
                safeUpdateViewLayout(bView, brightnessLayoutParams)
            }
        }

        repositionDeviceBannerForOrientation()
        repositionMiniSliderCallback?.invoke()
        refreshForegroundNotification()

        val modeLabel = if (isLandscape) "Landscape" else "Portrait"
        if (showNotice && prefs.getBoolean(KEY_ROTATE_TOAST, true)) {
            Toast.makeText(
                this,
                "$modeLabel detected -> moved to ($clampedX, $clampedY)",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun snapCurrentOverlayToNearestEdge() {
        val view = floatingView ?: return
        val snappedX = getDockedEdgeX(layoutParams.x, currentRootWidthPx())

        layoutParams.x = snappedX
        applyAppearanceFromPrefs(addIfMissing = false)
        safeUpdateViewLayout(view, layoutParams)
        savePositionForCurrentOrientation(layoutParams.x, layoutParams.y)
        brightnessFloatingView?.let { bView ->
            if (bView.isAttachedToWindow && !isBrightnessDragging) {
                val resolved = resolveBrightnessNonOverlap(
                    layoutParams.x,
                    layoutParams.y,
                    brightnessLayoutParams.x,
                    brightnessLayoutParams.y
                )
                brightnessLayoutParams.x = resolved.first
                brightnessLayoutParams.y = resolved.second
                updateBrightnessTabCorners(brightnessLayoutParams.x)
                safeUpdateViewLayout(bView, brightnessLayoutParams)
            }
        }
        repositionMiniSliderCallback?.invoke()
    }

    private fun isPositionLocked(): Boolean {
        return prefs.getBoolean(KEY_POSITION_LOCKED, false)
    }

    private fun startAsForegroundService() {
        createNotificationChannel()
        val notification = buildForegroundNotification(buildNotificationStatusText())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateForegroundTypeForMediaProjection(includeMediaProjection: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val notification = buildForegroundNotification(buildNotificationStatusText())
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val fgsType = if (includeMediaProjection) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } else if (includeMediaProjection) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            }
        } catch (_: Exception) {
            // Fallback silently if OS declines FGS type transition
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Floating Volume Control",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the floating volume overlay active across apps"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotificationStatusText(): String {
        val modeLabel = if (isCurrentlyLandscape()) "Landscape" else "Portrait"
        val lockState = if (isPositionLocked()) "Locked" else "Unlocked"
        val activeId = prefs.getString("active_preset_id", "") ?: ""
        val presetName = if (activeId == "custom" || activeId.isEmpty()) {
            "Custom"
        } else {
            findPresetById(activeId)?.takeIf { it.optString("id") == activeId }?.optString("name", "Custom") ?: "Custom"
        }
        val castSuffix = if (smartScreenshotController?.isProjectionSessionActive() == true) " · Cast Ready" else ""
        return "$modeLabel · $presetName · $lockState$castSuffix"
    }

    private fun refreshForegroundNotification() {
        notificationManager.notify(
            NOTIFICATION_ID,
            buildForegroundNotification(buildNotificationStatusText())
        )
    }

    private fun buildServiceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val actionIntent = Intent(this, FloatingVolumeService::class.java).apply {
            this.action = action
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, requestCode, actionIntent, piFlags)
        } else {
            PendingIntent.getService(this, requestCode, actionIntent, piFlags)
        }
    }

    private fun buildForegroundNotification(statusText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stream = getSelectedAudioStream()
        val muted = audioManager.getStreamVolume(stream) == 0 || audioManager.isStreamMute(stream)
        val muteLabel = if (muted) "Unmute" else "Mute"
        val lockLabel = if (isPositionLocked()) "Unlock" else "Lock"
        val castActive = smartScreenshotController?.isProjectionSessionActive() == true

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .addAction(0, "Preset ↻", buildServiceActionPendingIntent(ACTION_CYCLE_PRESET, 13))
            .addAction(0, muteLabel, buildServiceActionPendingIntent(ACTION_TOGGLE_MUTE, 14))
        if (castActive) {
            builder.addAction(0, "Stop Cast", buildServiceActionPendingIntent(ACTION_STOP_CAPTURE_SESSION, 15))
        } else {
            builder.addAction(0, lockLabel, buildServiceActionPendingIntent(ACTION_TOGGLE_LOCK, 12))
        }
        return builder.build()
    }

    private fun handleWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val statusHidden = !insets.isVisible(WindowInsets.Type.statusBars())
            applyFullscreenState(statusHidden)
            val sysCutout = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.displayCutout() or WindowInsets.Type.systemBars()
            )
            val imeInsets = insets.getInsets(WindowInsets.Type.ime())
            val nextL = kotlin.math.max(sysCutout.left, imeInsets.left)
            val nextT = kotlin.math.max(sysCutout.top, imeInsets.top)
            val nextR = kotlin.math.max(sysCutout.right, imeInsets.right)
            val nextB = kotlin.math.max(sysCutout.bottom, imeInsets.bottom)
            if (nextL != safeInsetLeft || nextT != safeInsetTop || nextR != safeInsetRight || nextB != safeInsetBottom) {
                safeInsetLeft = nextL
                safeInsetTop = nextT
                safeInsetRight = nextR
                safeInsetBottom = nextB
                repositionOverlaysForSafeZones()
            }
        } else {
            @Suppress("DEPRECATION")
            val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
            @Suppress("DEPRECATION")
            val nextL = kotlin.math.max(insets.systemWindowInsetLeft, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) (cutout?.safeInsetLeft ?: 0) else 0)
            @Suppress("DEPRECATION")
            val nextT = kotlin.math.max(insets.systemWindowInsetTop, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) (cutout?.safeInsetTop ?: 0) else 0)
            @Suppress("DEPRECATION")
            val nextR = kotlin.math.max(insets.systemWindowInsetRight, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) (cutout?.safeInsetRight ?: 0) else 0)
            @Suppress("DEPRECATION")
            val nextB = kotlin.math.max(insets.systemWindowInsetBottom, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) (cutout?.safeInsetBottom ?: 0) else 0)
            if (nextL != safeInsetLeft || nextT != safeInsetTop || nextR != safeInsetRight || nextB != safeInsetBottom) {
                safeInsetLeft = nextL
                safeInsetTop = nextT
                safeInsetRight = nextR
                safeInsetBottom = nextB
                repositionOverlaysForSafeZones()
            }
        }
        return insets
    }

    private fun syncWindowMetricsInsets() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                handleWindowInsets(windowManager.currentWindowMetrics.windowInsets)
            } catch (_: Exception) {}
        }
    }

    private fun createFullscreenSentinel() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Zero-area (0x0 px) corner window so Google Play Store, Package Installer, and
        // Android Permission Controller never detect a screen-covering overlay.
        val sentinel = View(this).apply {
            alpha = 0f
        }
        val lp = WindowManager.LayoutParams(
            0,
            0,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        sentinel.setOnApplyWindowInsetsListener { _, insets ->
            handleWindowInsets(insets)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            sentinel.setOnSystemUiVisibilityChangeListener { visibility ->
                val statusHidden = (visibility and View.SYSTEM_UI_FLAG_FULLSCREEN) != 0
                applyFullscreenState(statusHidden)
            }
        }

        fullscreenSentinelView = sentinel
        if (safeAddView(sentinel, lp)) {
            sentinel.requestApplyInsets()
        }
        syncWindowMetricsInsets()
    }

    private fun reapplyOverlayPositionFromSaved() {
        val view = floatingView
        if (view != null && view.isAttachedToWindow && !isDragging) {
            val (savedX, savedY) = loadPositionForOrientation(isCurrentlyLandscape())
            val (rawX, cy) = clampCoordinates(savedX, savedY + oledOffsetPxY)
            val cx = getDockedEdgeX(rawX, currentRootWidthPx())
            layoutParams.x = cx
            layoutParams.y = cy
            applyAppearanceFromPrefs(addIfMissing = true)
        }
        val bView = brightnessFloatingView
        if (bView != null && bView.isAttachedToWindow && !isBrightnessDragging) {
            val isLand = isCurrentlyLandscape()
            val (screenW, screenH) = getScreenDimensionsPx()
            val savedBX = if (isLand) {
                prefs.getInt(KEY_BRIGHTNESS_POS_X_LANDSCAPE, screenW)
            } else {
                prefs.getInt(KEY_BRIGHTNESS_POS_X_PORTRAIT, 0)
            }
            val savedBY = if (isLand) {
                prefs.getInt(KEY_BRIGHTNESS_POS_Y_LANDSCAPE, (screenH * 0.30f).toInt())
            } else {
                prefs.getInt(KEY_BRIGHTNESS_POS_Y_PORTRAIT, (screenH * 0.56f).toInt())
            }
            val (rawBX, by) = clampBrightnessCoordinates(savedBX, savedBY + oledOffsetPxY)
            val bx = getDockedEdgeX(rawBX, brightnessHandleW)
            val resolved = resolveBrightnessNonOverlap(layoutParams.x, layoutParams.y, bx, by)
            brightnessLayoutParams.x = resolved.first
            brightnessLayoutParams.y = resolved.second
            updateBrightnessTabCorners(brightnessLayoutParams.x)
            safeUpdateViewLayout(bView, brightnessLayoutParams)
        }
    }

    private fun repositionOverlaysForSafeZones() {
        if (prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)) {
            reapplyOverlayPositionFromSaved()
        }
        repositionDeviceBannerForOrientation()
        repositionMiniSliderCallback?.invoke()
    }

    private fun isTempPaused(): Boolean {
        val until = prefs.getLong(KEY_TEMP_PAUSE_UNTIL_MS, 0L)
        return until > System.currentTimeMillis()
    }

    private fun isOverlayCurrentlyHidden(): Boolean {
        return isFullscreenHidden || isProtectedAppHidden || isCustomRuleHidden || isTempPaused() || isSmartCaptureHidingOverlays
    }

    private fun updateOverlayVisibilityState() {
        val hide = isOverlayCurrentlyHidden()
        val targetVis = if (hide) View.GONE else View.VISIBLE
        if (floatingView?.visibility != targetVis) {
            floatingView?.visibility = targetVis
        }
        if (brightnessFloatingView?.visibility != targetVis) {
            brightnessFloatingView?.visibility = targetVis
        }
        if (extraDimOverlayView?.visibility != targetVis) {
            extraDimOverlayView?.visibility = targetVis
        }
        smartScreenshotController?.syncOrbVisibility(hide)
        aiAgentController?.syncVisibility(hide)
        if (hide) {
            dismissMiniSlider()
            dismissDeviceBanner()
        }
    }

    private fun syncExtraDimOverlay() {
        val enabled = prefs.getBoolean(KEY_EXTRA_DIM_ENABLED, false)
        if (!enabled) {
            removeExtraDimOverlay()
            return
        }
        val opacityPct = prefs.getInt(KEY_EXTRA_DIM_OPACITY_PCT, DEFAULT_EXTRA_DIM_OPACITY_PCT).coerceIn(5, 85)
        val warmthPct = prefs.getInt(KEY_EXTRA_DIM_WARMTH_PCT, DEFAULT_EXTRA_DIM_WARMTH_PCT).coerceIn(0, 100)
        val alphaInt = ((opacityPct / 100f) * 217f).roundToInt().coerceIn(12, 220)
        val r = ((warmthPct / 100f) * 245f).roundToInt().coerceIn(0, 245)
        val g = ((warmthPct / 100f) * 115f).roundToInt().coerceIn(0, 115)
        val filterColor = Color.argb(alphaInt, r, g, 0)
        val targetVis = if (isOverlayCurrentlyHidden()) View.GONE else View.VISIBLE

        val existing = extraDimOverlayView
        if (existing != null) {
            existing.setBackgroundColor(filterColor)
            if (existing.visibility != targetVis) existing.visibility = targetVis
            return
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val dimView = View(this).apply {
            setBackgroundColor(filterColor)
            isClickable = false
            isFocusable = false
            visibility = targetVis
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        extraDimOverlayView = dimView
        if (!safeAddView(dimView, lp)) {
            extraDimOverlayView = null
        }
    }

    private fun removeExtraDimOverlay() {
        safeRemoveView(extraDimOverlayView)
        extraDimOverlayView = null
    }

    private fun setTorchEnabled(enabled: Boolean, showToast: Boolean = true): Boolean {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val backId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (backId == null) {
                if (showToast) Toast.makeText(this, "No flashlight available", Toast.LENGTH_SHORT).show()
                return false
            }
            cm.setTorchMode(backId, enabled)
            prefs.edit().putBoolean(KEY_FLASHLIGHT_ON, enabled).apply()
            syncMiniSliderCallback?.invoke()
            FloatingControlWidgetProvider.requestUpdate(this)
            if (showToast) {
                Toast.makeText(this, if (enabled) "Flashlight ON" else "Flashlight OFF", Toast.LENGTH_SHORT).show()
            }
            true
        } catch (_: Exception) {
            if (showToast) Toast.makeText(this, "Flashlight unavailable", Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun toggleTorch() {
        val next = !prefs.getBoolean(KEY_FLASHLIGHT_ON, false)
        setTorchEnabled(next, showToast = true)
    }

    private fun syncSleepTimerLoop() {
        mainHandler.removeCallbacks(sleepTimerTickRunnable)
        val endMs = prefs.getLong(KEY_SLEEP_TIMER_END_MS, 0L)
        if (endMs > System.currentTimeMillis()) {
            mainHandler.post(sleepTimerTickRunnable)
        } else {
            sleepFadeInitialVol = null
            sleepFadeStream = null
            if (endMs > 0L) {
                prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, 0L).apply()
            }
        }
    }

    private fun startOrExtendSleepTimer() {
        val mins = prefs.getInt(KEY_SLEEP_TIMER_MINUTES, DEFAULT_SLEEP_TIMER_MINUTES).coerceAtLeast(1)
        val endMs = System.currentTimeMillis() + mins * 60_000L
        sleepFadeInitialVol = null
        sleepFadeStream = null
        prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, endMs).apply()
        syncSleepTimerLoop()
        Toast.makeText(this, "Sleep timer started (${mins}m)", Toast.LENGTH_SHORT).show()
    }

    private fun cancelSleepTimer() {
        mainHandler.removeCallbacks(sleepTimerTickRunnable)
        sleepFadeInitialVol = null
        sleepFadeStream = null
        prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, 0L).apply()
        syncMiniSliderCallback?.invoke()
        Toast.makeText(this, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
    }

    private fun applyFullscreenState(fullscreenDetected: Boolean) {
        lastFullscreenDetected = fullscreenDetected
        val shouldHide = fullscreenDetected && prefs.getBoolean(KEY_HIDE_FULLSCREEN, false)
        if (isFullscreenHidden == shouldHide) return
        isFullscreenHidden = shouldHide
        updateOverlayVisibilityState()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createFloatingOverlay() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val isLandscape = isCurrentlyLandscape()
        lastAppliedLandscape = isLandscape
        val (startX, startY) = loadPositionForOrientation(isLandscape)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = startY
        }

        val innerBadge = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            textSize = 10f
            setSingleLine(true)
            includeFontPadding = false
            visibility = View.GONE
        }

        val glyphView = object : View(this) {
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val glyphPath = Path()
            private val barRect = RectF()

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return
                val basePct = prefs.getInt(KEY_TRANSPARENCY_PCT, DEFAULT_TRANSPARENCY_PCT).coerceIn(0, 100)
                val dimPct = prefs.getInt(KEY_DIM_OPACITY_PCT, DEFAULT_DIM_OPACITY_PCT).coerceIn(0, 50)
                val effectivePct = if (isIdleDimmed) min(basePct, dimPct) else basePct
                val contentAlpha = if (effectivePct == 0) 0 else ((effectivePct / 100f) * 235f).toInt().coerceIn(50, 245)
                if (contentAlpha == 0) return

                val cx = w / 2f
                val cy = h / 2f
                val minSide = min(w, h)
                val strokeW = (minSide * 0.085f).coerceIn(dpToPx(1).toFloat(), dpToPx(3).toFloat())
                fillPaint.color = Color.argb(contentAlpha, 255, 255, 255)
                strokePaint.color = Color.argb(contentAlpha, 255, 255, 255)
                strokePaint.strokeWidth = strokeW

                if (isDragging) {
                    val arm = (minSide * 0.24f).coerceIn(dpToPx(5).toFloat(), dpToPx(12).toFloat())
                    canvas.drawLine(cx - arm, cy, cx + arm, cy, strokePaint)
                    canvas.drawLine(cx, cy - arm, cx, cy + arm, strokePaint)
                    return
                }

                val iconStyle = prefs.getString(KEY_HANDLE_ICON_STYLE, DEFAULT_HANDLE_ICON_STYLE) ?: ICON_STYLE_ARROWS
                when (iconStyle) {
                    ICON_STYLE_NONE -> Unit
                    ICON_STYLE_DOT -> {
                        val r = (minSide * 0.14f).coerceIn(dpToPx(2).toFloat(), dpToPx(5).toFloat())
                        canvas.drawCircle(cx, cy, r, fillPaint)
                    }
                    ICON_STYLE_BARS -> {
                        val s = getSelectedAudioStream()
                        val maxVol = audioManager.getStreamMaxVolume(s).coerceAtLeast(1)
                        val curVol = audioManager.getStreamVolume(s).coerceIn(0, maxVol)
                        val muted = curVol == 0 || audioManager.isStreamMute(s)
                        val volPct = if (muted) 0 else ((curVol.toFloat() / maxVol) * 100f).roundToInt()
                        val barW = (minSide * 0.11f).coerceIn(dpToPx(2).toFloat(), dpToPx(4).toFloat())
                        val gap = barW * 0.9f
                        val heights = floatArrayOf(0.24f, 0.36f, 0.48f)
                        val thresholds = intArrayOf(5, 40, 75)
                        val baseY = cy + (minSide * 0.24f)
                        val startX = cx - (3f * barW + 2f * gap) / 2f
                        for (i in 0..2) {
                            val bh = (minSide * heights[i]).coerceAtLeast(dpToPx(4).toFloat())
                            val x0 = startX + i * (barW + gap)
                            barRect.set(x0, baseY - bh, x0 + barW, baseY)
                            val activeAlpha = if (volPct >= thresholds[i]) contentAlpha else (contentAlpha * 0.3f).toInt()
                            fillPaint.color = Color.argb(activeAlpha, 255, 255, 255)
                            canvas.drawRoundRect(barRect, barW / 2f, barW / 2f, fillPaint)
                        }
                    }
                    ICON_STYLE_SPEAKER -> {
                        val s = getSelectedAudioStream()
                        val curVol = audioManager.getStreamVolume(s)
                        val muted = curVol == 0 || audioManager.isStreamMute(s)
                        val u = (minSide * 0.22f).coerceIn(dpToPx(4).toFloat(), dpToPx(11).toFloat())
                        glyphPath.reset()
                        glyphPath.moveTo(cx - u * 0.85f, cy - u * 0.36f)
                        glyphPath.lineTo(cx - u * 0.35f, cy - u * 0.36f)
                        glyphPath.lineTo(cx + u * 0.18f, cy - u * 0.82f)
                        glyphPath.lineTo(cx + u * 0.18f, cy + u * 0.82f)
                        glyphPath.lineTo(cx - u * 0.35f, cy + u * 0.36f)
                        glyphPath.lineTo(cx - u * 0.85f, cy + u * 0.36f)
                        glyphPath.close()
                        canvas.drawPath(glyphPath, fillPaint)
                        if (muted) {
                            canvas.drawLine(cx + u * 0.38f, cy - u * 0.38f, cx + u * 0.92f, cy + u * 0.38f, strokePaint)
                            canvas.drawLine(cx + u * 0.92f, cy - u * 0.38f, cx + u * 0.38f, cy + u * 0.38f, strokePaint)
                        } else {
                            barRect.set(cx + u * 0.05f, cy - u * 0.45f, cx + u * 0.65f, cy + u * 0.45f)
                            canvas.drawArc(barRect, -48f, 96f, false, strokePaint)
                            barRect.set(cx + u * 0.22f, cy - u * 0.78f, cx + u * 1.02f, cy + u * 0.78f)
                            canvas.drawArc(barRect, -48f, 96f, false, strokePaint)
                        }
                    }
                    else -> {
                        val chevW = (minSide * 0.20f).coerceIn(dpToPx(4).toFloat(), dpToPx(9).toFloat())
                        val chevH = chevW * 0.58f
                        val gapY = (min(h * 0.18f, minSide * 0.22f)).coerceAtLeast(dpToPx(4).toFloat())
                        glyphPath.reset()
                        glyphPath.moveTo(cx - chevW, cy - gapY + chevH * 0.5f)
                        glyphPath.lineTo(cx, cy - gapY - chevH * 0.5f)
                        glyphPath.lineTo(cx + chevW, cy - gapY + chevH * 0.5f)
                        glyphPath.moveTo(cx - chevW, cy + gapY - chevH * 0.5f)
                        glyphPath.lineTo(cx, cy + gapY + chevH * 0.5f)
                        glyphPath.lineTo(cx + chevW, cy + gapY - chevH * 0.5f)
                        canvas.drawPath(glyphPath, strokePaint)
                    }
                }
            }
        }

        val handle = FrameLayout(this).apply {
            background = overlayDrawable
            addView(
                glyphView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            )
            addView(
                innerBadge,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            )
        }

        val sideBadge = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            textSize = 10f
            setSingleLine(true)
            includeFontPadding = false
            setPadding(dpToPx(7), dpToPx(4), dpToPx(7), dpToPx(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60F172A"))
                cornerRadius = dpToPx(99).toFloat()
                setStroke(dpToPx(1), Color.parseColor("#475569"))
            }
            visibility = View.GONE
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            addView(handle, LinearLayout.LayoutParams(dpToPx(DEFAULT_WIDTH_DP), dpToPx(DEFAULT_HEIGHT_DP)))
            addView(sideBadge, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        val scrubStepPx = dpToPx(18).toFloat()
        val inwardFlickPx = dpToPx(20).toFloat()

        root.setOnTouchListener { v, event ->
            val targetH = handle.height.takeIf { it > 0 } ?: currentHandleHeightPx()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeFromIdleAndScheduleDim()
                    resetOledShiftToZero()
                    isDragging = false
                    isScrubbing = false
                    repeatActive = false
                    lockedLongPressTriggered = false
                    scrubAccumY = 0f
                    repeatUpperHalf = event.y < targetH / 2f
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY

                    if (!isPositionLocked()) {
                        mainHandler.postDelayed(longPressRunnable, LONG_PRESS_TIMEOUT_MS)
                    } else {
                        val lockedAction = prefs.getString(
                            KEY_GESTURE_LOCKED_LONG_PRESS,
                            DEFAULT_GESTURE_LOCKED_LONG_PRESS
                        ) ?: ACTION_ID_NONE
                        if (lockedAction != ACTION_ID_NONE || prefs.getBoolean(KEY_HOLD_TO_REPEAT, true)) {
                            mainHandler.postDelayed(startRepeatRunnable, REPEAT_START_DELAY_MS)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY

                    if (!isDragging) {
                        if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                            mainHandler.removeCallbacks(longPressRunnable)
                            mainHandler.removeCallbacks(startRepeatRunnable)
                            mainHandler.removeCallbacks(repeatVolumeRunnable)

                            if (prefs.getBoolean(KEY_SWIPE_SCRUB, true) && abs(dy) > abs(dx) * 1.65f) {
                                if (!isScrubbing) {
                                    isScrubbing = true
                                    scrubAccumY = 0f
                                }
                                val deltaY = dy - scrubAccumY
                                if (abs(deltaY) >= scrubStepPx) {
                                    val steps = (deltaY / scrubStepPx).toInt()
                                    scrubAccumY += steps * scrubStepPx
                                    triggerHapticIfEnabled(v)
                                    adjustVolumeByDelta(-steps)
                                }
                            }
                        }
                    } else if (!isPositionLocked()) {
                        val (clampedX, clampedY) = clampCoordinates(
                            initialX + dx.toInt(),
                            initialY + dy.toInt()
                        )
                        layoutParams.x = clampedX
                        layoutParams.y = clampedY
                        applyAppearanceFromPrefs()
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.removeCallbacks(startRepeatRunnable)
                    mainHandler.removeCallbacks(repeatVolumeRunnable)
                    scheduleAutoDim()

                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    val startedOnRight = isOverlayOnRightHalf(initialX)
                    val inwardDx = if (startedOnRight) -dx else dx

                    if (repeatActive || isScrubbing || lockedLongPressTriggered) {
                        repeatActive = false
                        isScrubbing = false
                        lockedLongPressTriggered = false
                    } else if (isDragging) {
                        isDragging = false
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        snapCurrentOverlayToNearestEdge()
                    } else if (
                        prefs.getBoolean(KEY_EDGE_GESTURES_ENABLED, DEFAULT_EDGE_GESTURES_ENABLED) &&
                        inwardDx >= inwardFlickPx &&
                        abs(dy) >= dpToPx(18) &&
                        abs(dy) <= inwardDx * 1.6f
                    ) {
                        val diagAction = if (dy < 0f) {
                            prefs.getString(KEY_GESTURE_SWIPE_UP_DIAGONAL, DEFAULT_GESTURE_SWIPE_UP_DIAGONAL)
                                ?: DEFAULT_GESTURE_SWIPE_UP_DIAGONAL
                        } else {
                            prefs.getString(KEY_GESTURE_SWIPE_DOWN_DIAGONAL, DEFAULT_GESTURE_SWIPE_DOWN_DIAGONAL)
                                ?: DEFAULT_GESTURE_SWIPE_DOWN_DIAGONAL
                        }
                        executeGestureAction(diagAction, v)
                    } else if (inwardDx >= inwardFlickPx && inwardDx > abs(dy) * 1.15f) {
                        val flickAction = prefs.getString(
                            KEY_GESTURE_INWARD_FLICK,
                            DEFAULT_GESTURE_INWARD_FLICK
                        ) ?: ACTION_ID_MINI_SLIDER
                        executeGestureAction(flickAction, v)
                    } else if (hypot(dx.toDouble(), dy.toDouble()) <= touchSlop) {
                        handleOverlayTap(v, event.y < targetH / 2f)
                        v.performClick()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.removeCallbacks(startRepeatRunnable)
                    mainHandler.removeCallbacks(repeatVolumeRunnable)
                    repeatActive = false
                    isScrubbing = false
                    lockedLongPressTriggered = false
                    scheduleAutoDim()
                    if (isDragging) {
                        isDragging = false
                        handleGlyphView?.invalidate()
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    }
                    true
                }

                else -> false
            }
        }

        floatingView = root
        handleView = handle
        handleGlyphView = glyphView
        innerBadgeView = innerBadge
        sideBadgeView = sideBadge
        applyAppearanceFromPrefs(addIfMissing = false)

        val (clampedX, clampedY) = clampCoordinates(layoutParams.x, layoutParams.y)
        layoutParams.x = clampedX
        layoutParams.y = clampedY
        reorderSideBadgeForScreenEdge()

        root.setOnApplyWindowInsetsListener { _, insets ->
            handleWindowInsets(insets)
        }
        root.visibility = if (isOverlayCurrentlyHidden()) View.GONE else View.VISIBLE
        safeAddView(root, layoutParams)
    }

    private fun reorderSideBadgeForScreenEdge() {
        val root = floatingView ?: return
        val handle = handleView ?: return
        val sideBadge = sideBadgeView ?: return
        val onRightSide = isOverlayOnRightHalf(layoutParams.x)

        val sideLp = (sideBadge.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        if (onRightSide) {
            sideLp.marginStart = 0
            sideLp.marginEnd = dpToPx(6)
        } else {
            sideLp.marginStart = dpToPx(6)
            sideLp.marginEnd = 0
        }
        sideBadge.layoutParams = sideLp

        val firstChild = root.getChildAt(0)
        val wantSideFirst = onRightSide
        if ((wantSideFirst && firstChild != sideBadge) || (!wantSideFirst && firstChild != handle)) {
            root.removeView(handle)
            root.removeView(sideBadge)
            if (wantSideFirst) {
                root.addView(sideBadge)
                root.addView(handle)
            } else {
                root.addView(handle)
                root.addView(sideBadge)
            }
        }
    }

    private fun handleOverlayTap(view: View, isUpperHalf: Boolean) {
        val doubleAction = prefs.getString(KEY_GESTURE_DOUBLE_TAP, DEFAULT_GESTURE_DOUBLE_TAP) ?: ACTION_ID_NONE
        val tripleAction = prefs.getString(KEY_GESTURE_TRIPLE_TAP, DEFAULT_GESTURE_TRIPLE_TAP) ?: ACTION_ID_NONE
        val singleTapBehavior = prefs.getString(KEY_SINGLE_TAP_BEHAVIOR, DEFAULT_SINGLE_TAP_BEHAVIOR)
        val openSliderOnSingleTap = singleTapBehavior == SINGLE_TAP_OPEN_PANEL

        if (doubleAction == ACTION_ID_NONE && tripleAction == ACTION_ID_NONE) {
            triggerHapticIfEnabled(view)
            if (openSliderOnSingleTap) {
                toggleMiniSlider()
            } else {
                adjustVolumeByStep(if (isUpperHalf) 1 else -1)
            }
            return
        }

        tapCount += 1
        tapUpperHalf = isUpperHalf
        tapResolveRunnable?.let { mainHandler.removeCallbacks(it) }

        if (tapCount >= 3 && tripleAction != ACTION_ID_NONE) {
            tapCount = 0
            tapResolveRunnable = null
            executeGestureAction(tripleAction, view)
            return
        }

        val runnable = Runnable {
            val count = tapCount
            tapCount = 0
            tapResolveRunnable = null
            when {
                count >= 3 && tripleAction != ACTION_ID_NONE -> executeGestureAction(tripleAction, view)
                count == 2 && doubleAction != ACTION_ID_NONE -> executeGestureAction(doubleAction, view)
                openSliderOnSingleTap -> {
                    triggerHapticIfEnabled(view)
                    toggleMiniSlider()
                }
                else -> {
                    triggerHapticIfEnabled(view)
                    val stepMultiplier = if (count >= 2) count else 1
                    adjustVolumeByDelta((if (tapUpperHalf) 1 else -1) * stepMultiplier * prefs.getInt(KEY_VOLUME_STEP, DEFAULT_VOLUME_STEP).coerceAtLeast(1))
                }
            }
        }
        tapResolveRunnable = runnable
        mainHandler.postDelayed(runnable, MULTI_TAP_WINDOW_MS)
    }

    private fun executeGestureAction(actionId: String, view: View) {
        if (actionId == ACTION_ID_NONE) return
        triggerHapticIfEnabled(view)
        when (actionId) {
            ACTION_ID_MUTE -> toggleMuteSelectedStream()
            ACTION_ID_PLAY_PAUSE -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "Media Play / Pause")
            ACTION_ID_NEXT_TRACK -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "Next Track")
            ACTION_ID_PREV_TRACK -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous Track")
            ACTION_ID_MINI_SLIDER -> toggleMiniSlider()
            ACTION_ID_ASSISTIVE_MENU -> showMiniSlider("assist")
            ACTION_ID_EDGE_DOCK -> showMiniSlider("dock")
            ACTION_ID_FLASHLIGHT -> toggleTorch()
            ACTION_ID_TOGGLE_EXTRA_DIM -> {
                val next = !prefs.getBoolean(KEY_EXTRA_DIM_ENABLED, false)
                prefs.edit().putBoolean(KEY_EXTRA_DIM_ENABLED, next).apply()
                syncExtraDimOverlay()
                syncMiniSliderCallback?.invoke()
                FloatingControlWidgetProvider.requestUpdate(this)
                Toast.makeText(
                    this,
                    if (next) "Extra Dim ON" else "Extra Dim OFF",
                    Toast.LENGTH_SHORT
                ).show()
            }
            ACTION_ID_TOGGLE_LOCK -> {
                val nextLocked = !isPositionLocked()
                prefs.edit().putBoolean(KEY_POSITION_LOCKED, nextLocked).apply()
                refreshForegroundNotification()
                Toast.makeText(
                    this,
                    if (nextLocked) "Overlay Position Locked" else "Overlay Position Unlocked",
                    Toast.LENGTH_SHORT
                ).show()
            }
            ACTION_ID_TOGGLE_BRIGHTNESS -> {
                val nextEnabled = !prefs.getBoolean(KEY_BRIGHTNESS_HANDLE_ENABLED, false)
                prefs.edit().putBoolean(KEY_BRIGHTNESS_HANDLE_ENABLED, nextEnabled).apply()
                syncBrightnessOverlay()
                syncMiniSliderCallback?.invoke()
                Toast.makeText(
                    this,
                    if (nextEnabled) "Brightness Handle ON" else "Brightness Handle OFF",
                    Toast.LENGTH_SHORT
                ).show()
            }
            ACTION_ID_SMART_SCREENSHOT -> {
                dismissMiniSlider()
                smartScreenshotController?.openFiveToolPill()
            }
            ACTION_ID_AI_AGENT -> {
                dismissMiniSlider()
                aiAgentController?.openAgentCardFromExternalTrigger()
            }
            ACTION_ID_BACK,
            ACTION_ID_HOME,
            ACTION_ID_RECENTS,
            ACTION_ID_SPLIT_SCREEN,
            ACTION_ID_LOCK_SCREEN,
            ACTION_ID_SCREENSHOT -> {
                if (actionId == ACTION_ID_LOCK_SCREEN || actionId == ACTION_ID_SCREENSHOT) {
                    dismissMiniSlider()
                }
                val ok = FloatingAccessibilityService.performNavAction(this, actionId)
                if (!ok) {
                    Toast.makeText(
                        this,
                        "Enable Floating Volume Accessibility Service in Permissions tab",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun dispatchMediaKey(keyCode: Int, toastLabel: String) {
        val eventTime = SystemClock.uptimeMillis()
        val down = KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0)
        audioManager.dispatchMediaKeyEvent(down)
        audioManager.dispatchMediaKeyEvent(up)
        Toast.makeText(this, toastLabel, Toast.LENGTH_SHORT).show()
    }

    private fun safeSetStreamVolume(stream: Int, index: Int, flags: Int): Boolean {
        return try {
            audioManager.setStreamVolume(stream, index, flags)
            true
        } catch (_: SecurityException) {
            notifyDndRestricted()
            false
        }
    }

    private fun safeAdjustStreamVolume(stream: Int, direction: Int, flags: Int): Boolean {
        return try {
            audioManager.adjustStreamVolume(stream, direction, flags)
            true
        } catch (_: SecurityException) {
            notifyDndRestricted()
            false
        }
    }

    private fun notifyDndRestricted() {
        if (!dndWarningShownThisSession) {
            dndWarningShownThisSession = true
            mainHandler.post {
                Toast.makeText(
                    this,
                    "Do Not Disturb restricts Ringtone mute/volume changes",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun toggleMuteSelectedStream() {
        val stream = getSelectedAudioStream()
        val wasMuted = audioManager.isStreamMute(stream)
        val curVol = audioManager.getStreamVolume(stream)
        if (wasMuted || curVol == 0) {
            safeAdjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            if (audioManager.getStreamVolume(stream) == 0) {
                val restoreVol = (preMuteVolumes[stream] ?: (audioManager.getStreamMaxVolume(stream) / 3).coerceAtLeast(1))
                    .coerceIn(1, getMaxAllowedVolume(stream))
                safeSetStreamVolume(stream, restoreVol, AudioManager.FLAG_SHOW_UI)
            }
        } else {
            preMuteVolumes[stream] = curVol
            safeAdjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            if (!audioManager.isStreamMute(stream) && audioManager.getStreamVolume(stream) > 0) {
                safeSetStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI)
            }
        }
        refreshPercentBadge()
        handleGlyphView?.invalidate()
        syncMiniSliderCallback?.invoke()
        refreshForegroundNotification()
    }

    private fun toggleMiniSlider() {
        if (miniSliderView != null) {
            dismissMiniSlider()
        } else {
            showMiniSlider("vol")
        }
    }

    private fun buildDefaultEdgeDockJsonFallback(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("id", "dock_youtube")
                put("label", "YouTube")
                put("packageName", "com.google.android.youtube")
                put("accentHex", "#EF4444")
            })
            put(JSONObject().apply {
                put("id", "dock_spotify")
                put("label", "Spotify")
                put("packageName", "com.spotify.music")
                put("accentHex", "#10B981")
            })
            put(JSONObject().apply {
                put("id", "dock_chrome")
                put("label", "Chrome")
                put("packageName", "com.android.chrome")
                put("accentHex", "#3B82F6")
            })
            put(JSONObject().apply {
                put("id", "dock_camera")
                put("label", "Camera")
                put("packageName", "com.android.camera2")
                put("accentHex", "#F59E0B")
            })
            put(JSONObject().apply {
                put("id", "dock_settings")
                put("label", "Settings")
                put("packageName", "com.android.settings")
                put("accentHex", "#64748B")
            })
        }
    }

    private fun showMiniSlider(initialTab: String = drawerTab) {
        dismissMiniSlider()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val skin = prefs.getString(KEY_VOLUME_PANEL_SKIN, DEFAULT_VOLUME_PANEL_SKIN) ?: SKIN_ANDROID14
        val panelFillHex: String
        val panelStrokeHex: String
        val panelRadiusDp: Int
        val pillFillHex: String
        val pillStrokeHex: String
        val accentFillHex: String
        val accentStrokeHex: String
        val textPrimaryHex: String
        val textSecondaryHex: String
        val accentTextHex: String
        val dividerHex: String
        when (skin) {
            SKIN_IOS -> {
                panelFillHex = "#F5F8FAFC"
                panelStrokeHex = "#CBD5E1"
                panelRadiusDp = 24
                pillFillHex = "#E2E8F0"
                pillStrokeHex = "#CBD5E1"
                accentFillHex = "#DBEAFE"
                accentStrokeHex = "#2563EB"
                textPrimaryHex = "#0F172A"
                textSecondaryHex = "#475569"
                accentTextHex = "#1D4ED8"
                dividerHex = "#CBD5E1"
            }
            SKIN_MIUI -> {
                panelFillHex = "#F5111827"
                panelStrokeHex = "#4B5563"
                panelRadiusDp = 24
                pillFillHex = "#1F2937"
                pillStrokeHex = "#374151"
                accentFillHex = "#0C4A6E"
                accentStrokeHex = "#38BDF8"
                textPrimaryHex = "#F8FAFC"
                textSecondaryHex = "#9CA3AF"
                accentTextHex = "#7DD3FC"
                dividerHex = "#374151"
            }
            SKIN_ONEUI -> {
                panelFillHex = "#F5FFFFFF"
                panelStrokeHex = "#CBD5E1"
                panelRadiusDp = 26
                pillFillHex = "#F1F5F9"
                pillStrokeHex = "#CBD5E1"
                accentFillHex = "#E0F2FE"
                accentStrokeHex = "#0284C7"
                textPrimaryHex = "#0F172A"
                textSecondaryHex = "#475569"
                accentTextHex = "#0369A1"
                dividerHex = "#E2E8F0"
            }
            SKIN_WAVE -> {
                panelFillHex = "#F50B1324"
                panelStrokeHex = "#2563EB"
                panelRadiusDp = 20
                pillFillHex = "#111C33"
                pillStrokeHex = "#1D4ED8"
                accentFillHex = "#1E1B4B"
                accentStrokeHex = "#818CF8"
                textPrimaryHex = "#F8FAFC"
                textSecondaryHex = "#94A3B8"
                accentTextHex = "#A5B4FC"
                dividerHex = "#1E293B"
            }
            else -> {
                panelFillHex = "#F50F172A"
                panelStrokeHex = "#334155"
                panelRadiusDp = 22
                pillFillHex = "#1E293B"
                pillStrokeHex = "#334155"
                accentFillHex = "#172554"
                accentStrokeHex = "#3B82F6"
                textPrimaryHex = "#FFFFFF"
                textSecondaryHex = "#94A3B8"
                accentTextHex = "#93C5FD"
                dividerHex = "#334155"
            }
        }

        val assistiveEnabled = prefs.getBoolean(KEY_ASSISTIVE_MENU_ENABLED, DEFAULT_ASSISTIVE_MENU_ENABLED)
        val dockEnabled = prefs.getBoolean(KEY_EDGE_DOCK_ENABLED, DEFAULT_EDGE_DOCK_ENABLED)
        drawerTab = when (initialTab) {
            "assist" -> if (assistiveEnabled) "assist" else "vol"
            "dock" -> if (dockEnabled) "dock" else "vol"
            else -> "vol"
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(12)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(panelFillHex))
                cornerRadius = dpToPx(panelRadiusDp).toFloat()
                setStroke(dpToPx(1), Color.parseColor(panelStrokeHex))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            setTextColor(Color.parseColor(textPrimaryHex))
            setTypeface(null, Typeface.BOLD)
            textSize = 12f
        }
        headerRow.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        var mixerExpanded = prefs.getBoolean(KEY_SHOW_ALL_STREAMS, DEFAULT_SHOW_ALL_STREAMS)
        val mixerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (mixerExpanded) View.VISIBLE else View.GONE
        }
        val btnMixerToggle = Button(this).apply {
            text = if (mixerExpanded) "Mixer ▴" else "Mixer ▾"
            textSize = 10f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(accentTextHex))
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            background = makeServicePill(accentFillHex, accentStrokeHex, 8f)
            visibility = if (drawerTab == "vol") View.VISIBLE else View.GONE
            setOnClickListener {
                mixerExpanded = !mixerExpanded
                mixerContainer.visibility = if (mixerExpanded) View.VISIBLE else View.GONE
                text = if (mixerExpanded) "Mixer ▴" else "Mixer ▾"
                repositionMiniSliderCallback?.invoke()
                resetMiniSliderTimeout()
            }
        }
        headerRow.addView(btnMixerToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dpToPx(6)
        })

        val closeBtn = Button(this).apply {
            text = "✕"
            textSize = 11f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(textSecondaryHex))
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener { dismissMiniSlider() }
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        panel.addView(headerRow)

        val volContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (drawerTab == "vol") View.VISIBLE else View.GONE
        }
        val assistContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (drawerTab == "assist") View.VISIBLE else View.GONE
        }
        val dockContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (drawerTab == "dock") View.VISIBLE else View.GONE
        }

        val gap = dpToPx(4)

        if (assistiveEnabled || dockEnabled) {
            val tabStrip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dpToPx(8), 0, dpToPx(2))
            }
            val btnTabVol = Button(this)
            val btnTabAssist = Button(this)
            val btnTabDock = Button(this)

            fun styleHubTab(btn: Button, selected: Boolean) {
                btn.textSize = 10f
                btn.isAllCaps = false
                btn.setSingleLine(true)
                btn.minWidth = 0
                btn.minimumWidth = 0
                btn.minHeight = 0
                btn.minimumHeight = 0
                btn.setPadding(dpToPx(6), dpToPx(5), dpToPx(6), dpToPx(5))
                btn.background = makeServicePill(
                    if (selected) accentFillHex else pillFillHex,
                    if (selected) accentStrokeHex else pillStrokeHex,
                    8f
                )
                btn.setTextColor(Color.parseColor(if (selected) accentTextHex else textSecondaryHex))
            }

            fun switchHubTab(targetTab: String) {
                drawerTab = targetTab
                volContainer.visibility = if (targetTab == "vol") View.VISIBLE else View.GONE
                assistContainer.visibility = if (targetTab == "assist") View.VISIBLE else View.GONE
                dockContainer.visibility = if (targetTab == "dock") View.VISIBLE else View.GONE
                btnMixerToggle.visibility = if (targetTab == "vol") View.VISIBLE else View.GONE
                styleHubTab(btnTabVol, targetTab == "vol")
                styleHubTab(btnTabAssist, targetTab == "assist")
                styleHubTab(btnTabDock, targetTab == "dock")
                syncMiniSliderCallback?.invoke()
                repositionMiniSliderCallback?.invoke()
                resetMiniSliderTimeout()
            }

            btnTabVol.apply {
                text = "Volume"
                setOnClickListener { switchHubTab("vol") }
            }
            btnTabAssist.apply {
                text = "Assistive"
                visibility = if (assistiveEnabled) View.VISIBLE else View.GONE
                setOnClickListener { switchHubTab("assist") }
            }
            btnTabDock.apply {
                text = "App Dock"
                visibility = if (dockEnabled) View.VISIBLE else View.GONE
                setOnClickListener { switchHubTab("dock") }
            }

            styleHubTab(btnTabVol, drawerTab == "vol")
            styleHubTab(btnTabAssist, drawerTab == "assist")
            styleHubTab(btnTabDock, drawerTab == "dock")

            tabStrip.addView(btnTabVol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (assistiveEnabled || dockEnabled) marginEnd = gap
            })
            if (assistiveEnabled) {
                tabStrip.addView(btnTabAssist, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (dockEnabled) marginEnd = gap
                })
            }
            if (dockEnabled) {
                tabStrip.addView(btnTabDock, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            panel.addView(tabStrip)
        }

        val seekBar = SeekBar(this)
        val streamRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(8), 0, dpToPx(4))
        }

        val btnMute = Button(this)
        val btnQuickDim = Button(this)
        val btnQuickSleep = Button(this)
        val showBrightness = prefs.getBoolean(KEY_SHOW_BRIGHTNESS_IN_SLIDER, true)
        val tvBrightLabel = TextView(this)
        val brightSeekBar = SeekBar(this).apply { max = 245 }
        val btnBrightHandleToggle = Button(this)
        val btnSmartOrbToggle = Button(this)
        val btnQuickSmartSnap = Button(this)
        var isPrimaryBarScrubbing = false
        var isBrightBarScrubbing = false

        var assistTorchBtn: Button? = null
        var assistMuteBtn: Button? = null

        data class MixerRowUi(
            val androidStream: Int,
            val muteBtn: Button,
            val sb: SeekBar,
            val valTv: TextView,
            var isScrubbing: Boolean = false
        )
        val mixerRows = mutableListOf<MixerRowUi>()

        fun syncSliderUi() {
            val s = getSelectedAudioStream()
            val maxVol = audioManager.getStreamMaxVolume(s).coerceAtLeast(1)
            val maxAllowed = getMaxAllowedVolume(s)
            val curVol = audioManager.getStreamVolume(s).coerceIn(0, maxAllowed)
            val muted = curVol == 0 || audioManager.isStreamMute(s)
            seekBar.max = maxAllowed
            if (!isPrimaryBarScrubbing && seekBar.progress != curVol) {
                seekBar.progress = curVol
            }
            val pct = ((curVol.toFloat() / maxVol) * 100f).roundToInt().coerceIn(0, 100)
            titleTv.text = when (drawerTab) {
                "assist" -> "Assistive Touch Hub"
                "dock" -> "Edge App Dock"
                else -> "${getStreamLabel()} $pct% ($curVol/$maxVol)"
            }
            btnMute.text = if (muted) "Unmute" else "Mute"

            val dimOn = prefs.getBoolean(KEY_EXTRA_DIM_ENABLED, false)
            btnQuickDim.text = if (dimOn) "Dim: ON" else "Extra Dim"
            btnQuickDim.background = makeServicePill(
                if (dimOn) "#451A03" else pillFillHex,
                if (dimOn) "#F59E0B" else pillStrokeHex,
                8f
            )
            btnQuickDim.setTextColor(Color.parseColor(if (dimOn) "#FCD34D" else textSecondaryHex))

            val endMs = prefs.getLong(KEY_SLEEP_TIMER_END_MS, 0L)
            val nowMs = System.currentTimeMillis()
            val sleepMins = prefs.getInt(KEY_SLEEP_TIMER_MINUTES, DEFAULT_SLEEP_TIMER_MINUTES)
            if (endMs > nowMs) {
                val remSec = ((endMs - nowMs) / 1000L).coerceAtLeast(0L)
                btnQuickSleep.text = String.format("Sleep %d:%02d", remSec / 60L, remSec % 60L)
                btnQuickSleep.background = makeServicePill("#2E1065", "#8B5CF6", 8f)
                btnQuickSleep.setTextColor(Color.parseColor("#DDD6FE"))
            } else {
                btnQuickSleep.text = "Sleep ${sleepMins}m"
                btnQuickSleep.background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
                btnQuickSleep.setTextColor(Color.parseColor(textSecondaryHex))
            }

            assistTorchBtn?.let { tBtn ->
                val torchOn = prefs.getBoolean(KEY_FLASHLIGHT_ON, false)
                tBtn.text = if (torchOn) "🔦 Torch: ON" else "🔦 Flashlight"
                tBtn.background = makeServicePill(
                    if (torchOn) "#064E3B" else pillFillHex,
                    if (torchOn) "#10B981" else pillStrokeHex,
                    8f
                )
                tBtn.setTextColor(Color.parseColor(if (torchOn) "#6EE7B7" else textPrimaryHex))
            }
            assistMuteBtn?.let { mBtn ->
                mBtn.text = if (muted) "🔊 Unmute" else "🔇 Mute"
                mBtn.background = makeServicePill(
                    if (muted) "#450A0A" else pillFillHex,
                    if (muted) "#EF4444" else pillStrokeHex,
                    8f
                )
                mBtn.setTextColor(Color.parseColor(if (muted) "#FCA5A5" else textPrimaryHex))
            }

            mixerRows.forEach { mRow ->
                val mMax = audioManager.getStreamMaxVolume(mRow.androidStream).coerceAtLeast(1)
                val mAllowed = getMaxAllowedVolume(mRow.androidStream)
                val mCur = audioManager.getStreamVolume(mRow.androidStream).coerceIn(0, mAllowed)
                val mMuted = mCur == 0 || audioManager.isStreamMute(mRow.androidStream)
                mRow.sb.max = mAllowed
                if (!mRow.isScrubbing && mRow.sb.progress != mCur) {
                    mRow.sb.progress = mCur
                }
                val mPct = ((mCur.toFloat() / mMax) * 100f).roundToInt().coerceIn(0, 100)
                mRow.valTv.text = if (mMuted) "0%" else "$mPct%"
                mRow.muteBtn.text = if (mMuted) "✕" else "🔊"
                mRow.muteBtn.background = makeServicePill(
                    if (mMuted) "#450A0A" else pillFillHex,
                    if (mMuted) "#EF4444" else pillStrokeHex,
                    6f
                )
            }

            if (showBrightness) {
                val curBright = readSystemBrightness().coerceIn(10, 255)
                val brightPct = (((curBright - 10) / 245f) * 100f).roundToInt().coerceIn(4, 100)
                val targetBrightProgress = (curBright - 10).coerceIn(0, 245)
                if (!isBrightBarScrubbing && brightSeekBar.progress != targetBrightProgress) {
                    brightSeekBar.progress = targetBrightProgress
                }
                tvBrightLabel.text = "☀ Brightness $brightPct%"
                val handleOn = prefs.getBoolean(KEY_BRIGHTNESS_HANDLE_ENABLED, false)
                btnBrightHandleToggle.text = if (handleOn) "Handle ON" else "Handle OFF"
                btnBrightHandleToggle.background = makeServicePill(
                    if (handleOn) "#451A03" else pillFillHex,
                    if (handleOn) "#F59E0B" else pillStrokeHex,
                    8f
                )
                btnBrightHandleToggle.setTextColor(
                    Color.parseColor(if (handleOn) "#FCD34D" else textSecondaryHex)
                )
            }

            val orbOn = prefs.getBoolean(
                LocalAiAgentController.KEY_AI_ORB_ENABLED,
                LocalAiAgentController.DEFAULT_ORB_ENABLED
            )
            btnSmartOrbToggle.text = if (orbOn) "✦ AI ON" else "✦ AI OFF"
            btnSmartOrbToggle.background = makeServicePill(
                if (orbOn) "#2E1065" else pillFillHex,
                if (orbOn) "#8B5CF6" else pillStrokeHex,
                8f
            )
            btnSmartOrbToggle.setTextColor(
                Color.parseColor(if (orbOn) "#DDD6FE" else textSecondaryHex)
            )
        }
        syncMiniSliderCallback = { syncSliderUi() }

        val streams = listOf(
            STREAM_MUSIC to "Med",
            STREAM_RING to "Ring",
            STREAM_ALARM to "Alrm",
            STREAM_VOICE to "Call"
        )
        val streamButtons = mutableListOf<Pair<String, Button>>()
        fun refreshStreamButtonColors() {
            val active = prefs.getString(KEY_AUDIO_STREAM, DEFAULT_STREAM) ?: STREAM_MUSIC
            streamButtons.forEach { (key, btn) ->
                val isSelected = key == active
                btn.background = makeServicePill(
                    fillHex = if (isSelected) accentFillHex else pillFillHex,
                    strokeHex = if (isSelected) accentStrokeHex else pillStrokeHex,
                    radiusDp = 8f
                )
                btn.setTextColor(Color.parseColor(if (isSelected) accentTextHex else textSecondaryHex))
            }
        }
        streams.forEachIndexed { index, (streamKey, label) ->
            val btn = Button(this).apply {
                text = label
                textSize = 11f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dpToPx(4), dpToPx(6), dpToPx(4), dpToPx(6))
                setOnClickListener {
                    prefs.edit().putString(KEY_AUDIO_STREAM, streamKey).apply()
                    refreshStreamButtonColors()
                    syncSliderUi()
                    refreshPercentBadge()
                    refreshForegroundNotification()
                    resetMiniSliderTimeout()
                }
            }
            streamButtons.add(streamKey to btn)
            val sLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index < streams.size - 1) marginEnd = dpToPx(4)
            }
            streamRow.addView(btn, sLp)
        }
        refreshStreamButtonColors()
        volContainer.addView(streamRow)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    setVolumeClamped(progress)
                    syncSliderUi()
                    resetMiniSliderTimeout()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                isPrimaryBarScrubbing = true
                resetMiniSliderTimeout()
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                isPrimaryBarScrubbing = false
                syncSliderUi()
                resetMiniSliderTimeout()
            }
        })
        volContainer.addView(seekBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpToPx(4)
            bottomMargin = dpToPx(6)
        })

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnDown = Button(this).apply {
            text = "−"
            textSize = 13f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(textPrimaryHex))
            setPadding(dpToPx(4), dpToPx(7), dpToPx(4), dpToPx(7))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener {
                adjustVolumeByStep(-1)
                syncSliderUi()
                resetMiniSliderTimeout()
            }
        }
        btnMute.apply {
            text = "Mute"
            textSize = 11f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor("#FCA5A5"))
            setPadding(dpToPx(4), dpToPx(7), dpToPx(4), dpToPx(7))
            background = makeServicePill("#450A0A", "#EF4444", 8f)
            setOnClickListener {
                toggleMuteSelectedStream()
                syncSliderUi()
                resetMiniSliderTimeout()
            }
        }
        val btnUp = Button(this).apply {
            text = "+"
            textSize = 13f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(textPrimaryHex))
            setPadding(dpToPx(4), dpToPx(7), dpToPx(4), dpToPx(7))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener {
                adjustVolumeByStep(1)
                syncSliderUi()
                resetMiniSliderTimeout()
            }
        }

        actionRow.addView(btnDown, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
        actionRow.addView(btnMute, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f).apply { marginEnd = gap })
        actionRow.addView(btnUp, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        volContainer.addView(actionRow)

        val mediaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnPrev = Button(this).apply {
            text = "⏮ Prev"
            textSize = 11f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(textSecondaryHex))
            setPadding(dpToPx(4), dpToPx(6), dpToPx(4), dpToPx(6))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous Track")
                resetMiniSliderTimeout()
            }
        }
        val btnPlayPause = Button(this).apply {
            text = "⏯ Play"
            textSize = 11f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(accentTextHex))
            setPadding(dpToPx(4), dpToPx(6), dpToPx(4), dpToPx(6))
            background = makeServicePill(accentFillHex, accentStrokeHex, 8f)
            setOnClickListener {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "Media Play / Pause")
                resetMiniSliderTimeout()
            }
        }
        val btnNext = Button(this).apply {
            text = "⏭ Next"
            textSize = 11f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(textSecondaryHex))
            setPadding(dpToPx(4), dpToPx(6), dpToPx(4), dpToPx(6))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "Next Track")
                resetMiniSliderTimeout()
            }
        }
        mediaRow.addView(btnPrev, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
        mediaRow.addView(btnPlayPause, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginEnd = gap })
        mediaRow.addView(btnNext, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        volContainer.addView(mediaRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpToPx(6)
        })

        val toolQuickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnQuickDim.apply {
            textSize = 10f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dpToPx(6), dpToPx(6), dpToPx(6), dpToPx(6))
            setOnClickListener {
                val nextDim = !prefs.getBoolean(KEY_EXTRA_DIM_ENABLED, false)
                prefs.edit().putBoolean(KEY_EXTRA_DIM_ENABLED, nextDim).apply()
                syncExtraDimOverlay()
                syncSliderUi()
                FloatingControlWidgetProvider.requestUpdate(this@FloatingVolumeService)
                resetMiniSliderTimeout()
            }
        }
        btnQuickSleep.apply {
            textSize = 10f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dpToPx(6), dpToPx(6), dpToPx(6), dpToPx(6))
            setOnClickListener {
                val endMs = prefs.getLong(KEY_SLEEP_TIMER_END_MS, 0L)
                if (endMs > System.currentTimeMillis()) {
                    cancelSleepTimer()
                } else {
                    startOrExtendSleepTimer()
                }
                syncSliderUi()
                resetMiniSliderTimeout()
            }
        }
        toolQuickRow.addView(btnQuickDim, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
        toolQuickRow.addView(btnQuickSleep, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        volContainer.addView(toolQuickRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpToPx(6)
        })

        // Expandable 4-stream multi-stream mixer
        val mixerDivider = View(this).apply { setBackgroundColor(Color.parseColor(dividerHex)) }
        mixerContainer.addView(mixerDivider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(1)).apply {
            topMargin = dpToPx(8)
            bottomMargin = dpToPx(6)
        })
        val mixerHeaderTv = TextView(this).apply {
            text = "Multi-Stream Mixer"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(textSecondaryHex))
        }
        mixerContainer.addView(mixerHeaderTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dpToPx(4)
        })
        val mixerStreamDefs = listOf(
            AudioManager.STREAM_MUSIC to "Med",
            AudioManager.STREAM_RING to "Ring",
            AudioManager.STREAM_ALARM to "Alrm",
            AudioManager.STREAM_VOICE_CALL to "Call"
        )
        mixerStreamDefs.forEach { (mStream, mLabel) ->
            val mRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(2), 0, dpToPx(2))
            }
            val mMuteBtn = Button(this).apply {
                text = "🔊"
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setTextColor(Color.parseColor(textPrimaryHex))
                setPadding(dpToPx(6), dpToPx(3), dpToPx(6), dpToPx(3))
                setOnClickListener {
                    val wasMuted = audioManager.isStreamMute(mStream) || audioManager.getStreamVolume(mStream) == 0
                    if (wasMuted) {
                        val restore = (preMuteVolumes[mStream] ?: (audioManager.getStreamMaxVolume(mStream) / 3).coerceAtLeast(1))
                            .coerceIn(1, getMaxAllowedVolume(mStream))
                        safeSetStreamVolume(mStream, restore, 0)
                    } else {
                        preMuteVolumes[mStream] = audioManager.getStreamVolume(mStream)
                        safeSetStreamVolume(mStream, 0, 0)
                    }
                    syncSliderUi()
                    refreshPercentBadge()
                    handleGlyphView?.invalidate()
                    refreshForegroundNotification()
                    FloatingControlWidgetProvider.requestUpdate(this@FloatingVolumeService)
                    resetMiniSliderTimeout()
                }
            }
            val mNameTv = TextView(this).apply {
                text = mLabel
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(textSecondaryHex))
                setSingleLine(true)
            }
            val mSb = SeekBar(this)
            val mValTv = TextView(this).apply {
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(accentTextHex))
                gravity = Gravity.END
                setSingleLine(true)
            }
            val rowUi = MixerRowUi(mStream, mMuteBtn, mSb, mValTv)
            mSb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val clamped = progress.coerceIn(0, getMaxAllowedVolume(mStream))
                        safeSetStreamVolume(mStream, clamped, 0)
                        syncSliderUi()
                        refreshPercentBadge()
                        handleGlyphView?.invalidate()
                        refreshForegroundNotification()
                        FloatingControlWidgetProvider.requestUpdate(this@FloatingVolumeService)
                        resetMiniSliderTimeout()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    rowUi.isScrubbing = true
                    resetMiniSliderTimeout()
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    rowUi.isScrubbing = false
                    syncSliderUi()
                    resetMiniSliderTimeout()
                }
            })
            mRow.addView(mMuteBtn, LinearLayout.LayoutParams(dpToPx(26), LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dpToPx(4) })
            mRow.addView(mNameTv, LinearLayout.LayoutParams(dpToPx(32), LinearLayout.LayoutParams.WRAP_CONTENT))
            mRow.addView(mSb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            mRow.addView(mValTv, LinearLayout.LayoutParams(dpToPx(30), LinearLayout.LayoutParams.WRAP_CONTENT))
            mixerContainer.addView(mRow)
            mixerRows.add(rowUi)
        }
        volContainer.addView(mixerContainer)

        if (showBrightness) {
            val divider = View(this).apply { setBackgroundColor(Color.parseColor(dividerHex)) }
            volContainer.addView(divider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(1)).apply {
                topMargin = dpToPx(8)
                bottomMargin = dpToPx(6)
            })

            val brightHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            tvBrightLabel.apply {
                setTextColor(Color.parseColor("#F59E0B"))
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setSingleLine(true)
            }
            btnBrightHandleToggle.apply {
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
                setOnClickListener {
                    val nextOn = !prefs.getBoolean(KEY_BRIGHTNESS_HANDLE_ENABLED, false)
                    prefs.edit().putBoolean(KEY_BRIGHTNESS_HANDLE_ENABLED, nextOn).apply()
                    syncBrightnessOverlay()
                    syncSliderUi()
                    resetMiniSliderTimeout()
                }
            }
            brightHeader.addView(tvBrightLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            brightHeader.addView(btnBrightHandleToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            volContainer.addView(brightHeader)

            brightSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        setSystemBrightness(10 + progress)
                        val bPct = ((progress / 245f) * 100f).roundToInt().coerceIn(4, 100)
                        tvBrightLabel.text = "☀ Brightness $bPct%"
                        resetMiniSliderTimeout()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isBrightBarScrubbing = true
                    resetMiniSliderTimeout()
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isBrightBarScrubbing = false
                    syncSliderUi()
                    resetMiniSliderTimeout()
                }
            })
            volContainer.addView(brightSeekBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpToPx(4)
            })
        }

        // Smart Shape Screenshot Quick Row (directly below Brightness Handle in Edge Tab)
        val smartShotDivider = View(this).apply { setBackgroundColor(Color.parseColor(dividerHex)) }
        volContainer.addView(smartShotDivider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(1)).apply {
            topMargin = dpToPx(8)
            bottomMargin = dpToPx(6)
        })
        val smartShotRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvSmartShotLabel = TextView(this).apply {
            text = "✦ AI Orb / Snap"
            setTextColor(Color.parseColor("#A78BFA"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setSingleLine(true)
        }
        btnSmartOrbToggle.apply {
            textSize = 10f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            setOnClickListener {
                val curOn = prefs.getBoolean(
                    LocalAiAgentController.KEY_AI_ORB_ENABLED,
                    LocalAiAgentController.DEFAULT_ORB_ENABLED
                )
                val nextOn = !curOn
                prefs.edit().putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, nextOn).apply()
                aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
                syncSliderUi()
                resetMiniSliderTimeout()
            }
        }
        btnQuickSmartSnap.apply {
            text = "✂ Snap"
            textSize = 10f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.WHITE)
            background = makeServicePill("#2563EB", "#60A5FA", 8f)
            setPadding(dpToPx(9), dpToPx(4), dpToPx(9), dpToPx(4))
            setOnClickListener {
                dismissMiniSlider()
                smartScreenshotController?.openFiveToolPill()
            }
        }
        smartShotRow.addView(tvSmartShotLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        smartShotRow.addView(btnSmartOrbToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dpToPx(6)
        })
        smartShotRow.addView(btnQuickSmartSnap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        volContainer.addView(smartShotRow)

        panel.addView(volContainer)

        // Assistive Touch Grid Tab
        if (assistiveEnabled) {
            val assistCsv = prefs.getString(KEY_ASSISTIVE_ACTIONS, DEFAULT_ASSISTIVE_ACTIONS) ?: DEFAULT_ASSISTIVE_ACTIONS
            val selectedIds = assistCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .ifEmpty { DEFAULT_ASSISTIVE_ACTIONS.split(",").map { it.trim() }.filter { it.isNotEmpty() } }

            val assistPadSpacer = View(this)
            assistContainer.addView(assistPadSpacer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(6)))

            var rowLayout: LinearLayout? = null
            selectedIds.forEachIndexed { idx, actId ->
                if (idx % 2 == 0) {
                    rowLayout = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    assistContainer.addView(
                        rowLayout,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dpToPx(6)
                        }
                    )
                }
                val actionLabel = when (actId) {
                    "flashlight" -> "🔦 Flashlight"
                    "lock_screen" -> "🔒 Lock Screen"
                    "smart_screenshot" -> "✂ Shape Shot"
                    "ai_agent" -> "✦ AI Agent"
                    "screenshot" -> "📸 Screenshot"
                    "back" -> "◀ Back"
                    "home" -> "⌂ Home"
                    "recents" -> "▢ Recents"
                    "rotate_toggle" -> "⟳ Auto-Rotate"
                    "mute" -> "🔇 Mute"
                    else -> actId
                }
                val aBtn = Button(this).apply {
                    text = actionLabel
                    textSize = 11f
                    isAllCaps = false
                    setSingleLine(true)
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    setTextColor(Color.parseColor(textPrimaryHex))
                    setPadding(dpToPx(6), dpToPx(9), dpToPx(6), dpToPx(9))
                    background = makeServicePill(pillFillHex, pillStrokeHex, 10f)
                    setOnClickListener {
                        when (actId) {
                            "flashlight" -> toggleTorch()
                            "mute" -> toggleMuteSelectedStream()
                            ACTION_ID_SMART_SCREENSHOT -> {
                                dismissMiniSlider()
                                smartScreenshotController?.openFiveToolPill()
                            }
                            ACTION_ID_AI_AGENT -> {
                                dismissMiniSlider()
                                aiAgentController?.openAgentCardFromExternalTrigger()
                            }
                            "rotate_toggle" -> {
                                if (!Settings.System.canWrite(this@FloatingVolumeService)) {
                                    Toast.makeText(
                                        this@FloatingVolumeService,
                                        "Allow Modify System Settings in Permissions tab",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    val curRot = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
                                    val nextRot = if (curRot == 1) 0 else 1
                                    Settings.System.putInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, nextRot)
                                    Toast.makeText(
                                        this@FloatingVolumeService,
                                        if (nextRot == 1) "Auto-Rotate ON" else "Rotation Locked",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                            ACTION_ID_BACK,
                            ACTION_ID_HOME,
                            ACTION_ID_RECENTS,
                            ACTION_ID_LOCK_SCREEN,
                            ACTION_ID_SCREENSHOT -> {
                                if (actId == ACTION_ID_LOCK_SCREEN || actId == ACTION_ID_SCREENSHOT) {
                                    dismissMiniSlider()
                                }
                                val ok = FloatingAccessibilityService.performNavAction(this@FloatingVolumeService, actId)
                                if (!ok) {
                                    Toast.makeText(
                                        this@FloatingVolumeService,
                                        "Enable Accessibility Service in Permissions tab",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                        syncSliderUi()
                        resetMiniSliderTimeout()
                    }
                }
                if (actId == "flashlight") assistTorchBtn = aBtn
                if (actId == "mute") assistMuteBtn = aBtn
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx % 2 == 0) marginEnd = gap
                }
                rowLayout?.addView(aBtn, lp)
            }
            if (selectedIds.size % 2 == 1) {
                rowLayout?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            val assistHint = TextView(this).apply {
                text = "Nav, Lock & Screenshot use optional Accessibility Service."
                textSize = 10f
                setTextColor(Color.parseColor(textSecondaryHex))
            }
            assistContainer.addView(assistHint)
            panel.addView(assistContainer)
        }

        // Edge App Dock Tab
        if (dockEnabled) {
            val dockSpacer = View(this)
            dockContainer.addView(dockSpacer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(6)))

            val rawDock = prefs.getString(KEY_EDGE_DOCK_JSON, null)
            val dockArr = try {
                if (rawDock.isNullOrBlank()) buildDefaultEdgeDockJsonFallback() else JSONArray(rawDock)
            } catch (_: Exception) {
                buildDefaultEdgeDockJsonFallback()
            }

            if (dockArr.length() == 0) {
                dockContainer.addView(TextView(this).apply {
                    text = "No apps in Edge Dock yet. Add apps in the app Settings tab."
                    textSize = 11f
                    setTextColor(Color.parseColor(textSecondaryHex))
                    setPadding(0, dpToPx(8), 0, dpToPx(8))
                })
            } else {
                for (i in 0 until dockArr.length()) {
                    val obj = dockArr.optJSONObject(i) ?: continue
                    val appLabel = obj.optString("label", "App")
                    val appPkg = obj.optString("packageName", "")
                    val accentHex = obj.optString("accentHex", "#2563EB")

                    val appRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
                        background = makeServicePill(pillFillHex, pillStrokeHex, 10f)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            val launchIntent = if (appPkg.isNotEmpty()) {
                                packageManager.getLaunchIntentForPackage(appPkg)
                            } else null
                            if (launchIntent != null) {
                                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                try {
                                    startActivity(launchIntent)
                                    dismissMiniSlider()
                                } catch (_: Exception) {
                                    Toast.makeText(
                                        this@FloatingVolumeService,
                                        "Unable to open $appLabel",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            } else {
                                Toast.makeText(
                                    this@FloatingVolumeService,
                                    "Not installed: $appLabel",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                    val dotView = View(this).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(try { Color.parseColor(accentHex) } catch (_: Exception) { Color.parseColor("#2563EB") })
                        }
                    }
                    appRow.addView(dotView, LinearLayout.LayoutParams(dpToPx(10), dpToPx(10)).apply { marginEnd = dpToPx(8) })
                    val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    textCol.addView(TextView(this).apply {
                        text = appLabel
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(textPrimaryHex))
                        setSingleLine(true)
                    })
                    textCol.addView(TextView(this).apply {
                        text = appPkg
                        textSize = 9f
                        setTextColor(Color.parseColor(textSecondaryHex))
                        setSingleLine(true)
                    })
                    appRow.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    appRow.addView(TextView(this).apply {
                        text = "Open ›"
                        textSize = 10f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(accentTextHex))
                    })
                    dockContainer.addView(appRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dpToPx(6)
                    })
                }
            }
            panel.addView(dockContainer)
        }

        syncSliderUi()
        val scrollContainer = object : ScrollView(this@FloatingVolumeService) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val (_, sh) = getScreenDimensionsPx()
                val avoidSafeNow = prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)
                val insetT = if (avoidSafeNow) safeInsetTop else dpToPx(24)
                val insetB = if (avoidSafeNow) safeInsetBottom else dpToPx(16)
                val availableH = (sh - insetT - insetB - dpToPx(16)).coerceAtLeast(dpToPx(120))
                val maxH = min((sh * 0.72f).toInt().coerceAtLeast(dpToPx(120)), availableH)
                val cappedSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(panel)
        }

        val (_, rawScreenH) = getScreenDimensionsPx()
        val (rawScreenW, _) = getScreenDimensionsPx()
        val initAvoidSafe = prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)
        val initLeft = if (initAvoidSafe) safeInsetLeft else 0
        val initRight = if (initAvoidSafe) safeInsetRight else 0
        val sliderWidth = min(
            dpToPx(264),
            (rawScreenW - initLeft - initRight - dpToPx(16)).coerceAtLeast(dpToPx(170))
        )
        fun computeSliderWindowCoords(): Pair<Int, Int> {
            val (screenW, screenH) = getScreenDimensionsPx()
            val avoidSafe = prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)
            val sLeft = if (avoidSafe) safeInsetLeft else 0
            val sTop = if (avoidSafe) safeInsetTop else 0
            val sRight = if (avoidSafe) safeInsetRight else 0
            val sBottom = if (avoidSafe) safeInsetBottom else 0
            scrollContainer.measure(
                View.MeasureSpec.makeMeasureSpec(sliderWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(screenH, View.MeasureSpec.AT_MOST)
            )
            val measuredH = scrollContainer.measuredHeight.takeIf { it > 0 } ?: dpToPx(240)
            val rootW = currentRootWidthPx()
            val rootH = currentHandleHeightPx()
            val minX = (sLeft + dpToPx(8)).coerceAtMost((screenW - sliderWidth).coerceAtLeast(0))
            val maxX = (screenW - sRight - sliderWidth - dpToPx(8)).coerceAtLeast(minX)
            val rightCandidateX = (layoutParams.x + rootW + dpToPx(10)).coerceIn(minX, maxX)
            val leftCandidateX = (layoutParams.x - sliderWidth - dpToPx(10)).coerceIn(minX, maxX)
            val preferredX = if (isOverlayOnRightHalf(layoutParams.x)) leftCandidateX else rightCandidateX
            val altX = if (isOverlayOnRightHalf(layoutParams.x)) rightCandidateX else leftCandidateX

            val bannerReserveY = if (deviceBannerView?.isAttachedToWindow == true) {
                max(dpToPx(78), sTop + dpToPx(64))
            } else {
                0
            }
            val minY = max(max(sTop, dpToPx(16)), bannerReserveY)
            val maxY = (screenH - sBottom - measuredH - dpToPx(8)).coerceAtLeast(minY)
            val midY = (layoutParams.y - dpToPx(16)).coerceIn(minY, maxY)

            fun rectOverlap(
                ax: Int, ay: Int, aw: Int, ah: Int,
                bx: Int, by: Int, bw: Int, bh: Int
            ): Long {
                val ox = (min(ax + aw, bx + bw) - max(ax, bx)).coerceAtLeast(0)
                val oy = (min(ay + ah, by + bh) - max(ay, by)).coerceAtLeast(0)
                return ox.toLong() * oy.toLong()
            }

            fun scoreCandidate(cx: Int, cy: Int): Long {
                val volOv = rectOverlap(cx, cy, sliderWidth, measuredH, layoutParams.x, layoutParams.y, rootW, rootH)
                val bView = brightnessFloatingView
                val brightOv = if (bView != null && bView.isAttachedToWindow &&
                    prefs.getBoolean(KEY_BRIGHTNESS_HANDLE_ENABLED, false)
                ) {
                    val bw = brightnessHandleW.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_WIDTH_DP)
                    val bh = brightnessHandleH.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_HEIGHT_DP)
                    rectOverlap(cx, cy, sliderWidth, measuredH, brightnessLayoutParams.x, brightnessLayoutParams.y, bw, bh)
                } else 0L
                return volOv * 3L + brightOv * 2L + abs(cy - midY).toLong()
            }

            val candidates = listOf(
                preferredX to midY,
                preferredX to minY,
                preferredX to maxY,
                altX to midY,
                altX to minY
            )
            return candidates.minByOrNull { (cx, cy) -> scoreCandidate(cx, cy) } ?: (preferredX to midY)
        }

        val (targetX, targetY) = computeSliderWindowCoords()
        val sliderLp = WindowManager.LayoutParams(
            sliderWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
        }

        repositionMiniSliderCallback = {
            if (scrollContainer.isAttachedToWindow) {
                val (nx, ny) = computeSliderWindowCoords()
                sliderLp.x = nx
                sliderLp.y = ny
                safeUpdateViewLayout(scrollContainer, sliderLp)
            }
        }

        if (prefs.getBoolean(KEY_SMOOTH_FADE, true)) {
            scrollContainer.alpha = 0f
            scrollContainer.animate().alpha(1f).setDuration(160).start()
        }

        miniSliderView = scrollContainer
        if (safeAddView(scrollContainer, sliderLp)) {
            resetMiniSliderTimeout()
        } else {
            miniSliderView = null
            syncMiniSliderCallback = null
            repositionMiniSliderCallback = null
        }
    }

    private fun resetMiniSliderTimeout() {
        mainHandler.removeCallbacks(dismissSliderRunnable)
        mainHandler.postDelayed(dismissSliderRunnable, 4500L)
    }

    private fun dismissMiniSlider() {
        mainHandler.removeCallbacks(dismissSliderRunnable)
        syncMiniSliderCallback = null
        repositionMiniSliderCallback = null
        safeRemoveView(miniSliderView)
        miniSliderView = null
    }

    private fun triggerHapticIfEnabled(view: View) {
        val strength = prefs.getString(KEY_HAPTIC_STRENGTH, DEFAULT_HAPTIC_STRENGTH) ?: HAPTIC_MEDIUM
        if (strength == HAPTIC_OFF) return

        val durationMs = when (strength) {
            HAPTIC_LIGHT -> 14L
            HAPTIC_STRONG -> 34L
            else -> 22L
        }
        val amplitude = when (strength) {
            HAPTIC_LIGHT -> 85
            HAPTIC_STRONG -> 255
            else -> 165
        }

        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (vibrator.hasVibrator()) {
                val safeAmp = if (vibrator.hasAmplitudeControl()) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
                val effect = VibrationEffect.createOneShot(durationMs, safeAmp)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val attrs = VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_TOUCH)
                        .build()
                    vibrator.vibrate(effect, attrs)
                } else {
                    @Suppress("DEPRECATION")
                    val audioAttrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(effect, audioAttrs)
                }
                return
            }
        } catch (_: Exception) {
            // Fall back to View haptic feedback
        }
        @Suppress("DEPRECATION")
        view.performHapticFeedback(
            HapticFeedbackConstants.KEYBOARD_TAP,
            HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
        )
    }

    private fun getStreamLabel(): String {
        return when (prefs.getString(KEY_AUDIO_STREAM, DEFAULT_STREAM)) {
            STREAM_RING -> "RING"
            STREAM_ALARM -> "ALARM"
            STREAM_VOICE -> "CALL"
            else -> "MEDIA"
        }
    }

    private fun getSelectedAudioStream(): Int {
        return when (prefs.getString(KEY_AUDIO_STREAM, DEFAULT_STREAM)) {
            STREAM_RING -> AudioManager.STREAM_RING
            STREAM_ALARM -> AudioManager.STREAM_ALARM
            STREAM_VOICE -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
    }

    private fun getMaxAllowedVolume(stream: Int): Int {
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        val limitPct = prefs.getInt(KEY_MAX_VOLUME_LIMIT_PCT, DEFAULT_MAX_VOLUME_LIMIT_PCT).coerceIn(30, 100)
        return ((maxVol * limitPct) / 100f).roundToInt().coerceIn(1, maxVol)
    }

    private fun adjustVolumeByStep(stepSign: Int) {
        val stepSize = prefs.getInt(KEY_VOLUME_STEP, DEFAULT_VOLUME_STEP).coerceAtLeast(1)
        adjustVolumeByDelta(stepSign * stepSize)
    }

    private fun adjustVolumeByDelta(delta: Int) {
        if (delta == 0) return
        val stream = getSelectedAudioStream()
        val current = audioManager.getStreamVolume(stream)
        setVolumeClamped(current + delta)
    }

    private fun enforceActiveStreamMaxCap() {
        val stream = getSelectedAudioStream()
        val maxAllowed = getMaxAllowedVolume(stream)
        val cur = audioManager.getStreamVolume(stream)
        if (cur > maxAllowed) {
            safeSetStreamVolume(stream, maxAllowed, 0)
        }
    }

    private fun setVolumeClamped(target: Int) {
        val stream = getSelectedAudioStream()
        val maxAllowed = getMaxAllowedVolume(stream)
        val clamped = target.coerceIn(0, maxAllowed)
        safeSetStreamVolume(stream, clamped, AudioManager.FLAG_SHOW_UI)
        refreshPercentBadge()
        syncMiniSliderCallback?.invoke()
        refreshForegroundNotification()
    }

    private fun wakeFromIdleAndScheduleDim() {
        mainHandler.removeCallbacks(autoDimRunnable)
        var needsApply = false
        if (isIdleDimmed) {
            isIdleDimmed = false
            needsApply = true
        }
        if (isHostAppForeground && !hostForegroundTempWoken) {
            hostForegroundTempWoken = true
            needsApply = true
        }
        if (needsApply) {
            applyAppearanceFromPrefs()
            applyBrightnessAppearance()
        }
        scheduleAutoDim()
    }

    private fun scheduleAutoDim() {
        mainHandler.removeCallbacks(autoDimRunnable)
        val dimSec = prefs.getInt(KEY_AUTO_DIM_SEC, DEFAULT_AUTO_DIM_SEC)
        if (isHostAppForeground && hostForegroundTempWoken) {
            mainHandler.postDelayed(autoDimRunnable, 2200L)
        } else if (dimSec > 0) {
            mainHandler.postDelayed(autoDimRunnable, dimSec * 1000L)
        } else if (isIdleDimmed) {
            isIdleDimmed = false
            applyAppearanceFromPrefs()
            applyBrightnessAppearance()
        }
    }

    private fun refreshPercentBadge(repositionIfNeeded: Boolean = true) {
        val inner = innerBadgeView ?: return
        val side = sideBadgeView ?: return
        val glyph = handleGlyphView
        val displayMode = prefs.getString(KEY_DISPLAY_MODE, DEFAULT_DISPLAY_MODE) ?: DISPLAY_MINIMAL
        val basePct = prefs.getInt(KEY_TRANSPARENCY_PCT, DEFAULT_TRANSPARENCY_PCT).coerceIn(0, 100)
        val dimPct = prefs.getInt(KEY_DIM_OPACITY_PCT, DEFAULT_DIM_OPACITY_PCT).coerceIn(0, 50)
        val effectivePct = if (isIdleDimmed) min(basePct, dimPct) else basePct

        val widthDp = prefs.getInt(KEY_WIDTH_DP, DEFAULT_WIDTH_DP).coerceIn(12, 48)
        val heightDp = prefs.getInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP).coerceIn(48, 180)
        val fitsInside = widthDp >= 44 && heightDp >= 32
        val hideGlyphForBadge = displayMode == DISPLAY_PERCENT_BADGE && fitsInside
        if (effectivePct == 0 || widthDp < 14 || heightDp < 24 || hideGlyphForBadge) {
            glyph?.visibility = View.GONE
        } else {
            glyph?.visibility = View.VISIBLE
            glyph?.invalidate()
        }

        if (displayMode != DISPLAY_PERCENT_BADGE || effectivePct == 0) {
            inner.visibility = View.GONE
            side.visibility = View.GONE
            if (repositionIfNeeded) {
                floatingView?.let { root ->
                    if (root.isAttachedToWindow) {
                        val (cx, cy) = clampCoordinates(layoutParams.x, layoutParams.y)
                        val dockedX = if (!isDragging) getDockedEdgeX(cx, currentRootWidthPx()) else cx
                        if (dockedX != layoutParams.x || cy != layoutParams.y) {
                            layoutParams.x = dockedX
                            layoutParams.y = cy
                            windowManager.updateViewLayout(root, layoutParams)
                        }
                    }
                }
            }
            return
        }

        val stream = getSelectedAudioStream()
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(stream).coerceIn(0, maxVol)
        val muted = curVol == 0 || audioManager.isStreamMute(stream)
        val volPct = ((curVol.toFloat() / maxVol) * 100f).roundToInt().coerceIn(0, 100)
        val label = if (muted) "MUTE" else "$volPct%"

        val badgeAlpha = (effectivePct / 100f).coerceIn(0.3f, 1f)

        if (fitsInside) {
            inner.text = label
            inner.alpha = badgeAlpha
            inner.visibility = View.VISIBLE
            side.visibility = View.GONE
        } else {
            inner.visibility = View.GONE
            side.text = label
            side.alpha = badgeAlpha
            side.visibility = View.VISIBLE
            side.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            if (repositionIfNeeded) {
                floatingView?.let { root ->
                    if (root.isAttachedToWindow && !isDragging) {
                        val targetX = getDockedEdgeX(layoutParams.x, currentRootWidthPx())
                        reorderSideBadgeForScreenEdge()
                        if (targetX != layoutParams.x) {
                            layoutParams.x = targetX
                            windowManager.updateViewLayout(root, layoutParams)
                        }
                    }
                }
            }
        }
    }

    private fun applyAppearanceFromPrefs(addIfMissing: Boolean = true) {
        val root = floatingView ?: return
        val handle = handleView ?: return

        val widthDp = prefs.getInt(KEY_WIDTH_DP, DEFAULT_WIDTH_DP).coerceIn(12, 48)
        val heightDp = prefs.getInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP).coerceIn(48, 180)
        val basePct =
            prefs.getInt(KEY_TRANSPARENCY_PCT, DEFAULT_TRANSPARENCY_PCT).coerceIn(0, 100)
        val dimPct =
            prefs.getInt(KEY_DIM_OPACITY_PCT, DEFAULT_DIM_OPACITY_PCT).coerceIn(0, 50)
        val softHostTuck = isHostAppForeground && !hostForegroundTempWoken && !isDragging && !isScrubbing
        val effectivePct = when {
            softHostTuck -> min(basePct, 26)
            isIdleDimmed -> min(basePct, dimPct)
            else -> basePct
        }
        val baseColor = prefs.getInt(KEY_OVERLAY_COLOR, DEFAULT_COLOR)
        val smoothFade = prefs.getBoolean(KEY_SMOOTH_FADE, true)

        val widthPx = dpToPx(widthDp)
        val heightPx = dpToPx(heightDp)
        handleWidthPx = widthPx
        handleHeightPx = heightPx

        refreshPercentBadge(repositionIfNeeded = false)

        val alphaInt = ((effectivePct / 100f) * 255).toInt().coerceIn(0, 255)
        val strokeAlpha = if (alphaInt == 0) 0 else min(255, alphaInt + 45)

        val (clampedX, clampedY) = clampCoordinates(layoutParams.x, layoutParams.y)
        val onRightSide = isOverlayOnRightHalf(clampedX)
        val dockedX = if (!isDragging) {
            getDockedEdgeX(clampedX, currentRootWidthPx())
        } else {
            clampedX
        }
        layoutParams.x = dockedX
        layoutParams.y = clampedY

        overlayDrawable.shape = GradientDrawable.RECTANGLE
        val r = (min(widthPx, heightPx) * 0.85f).coerceAtLeast(dpToPx(8).toFloat())
        overlayDrawable.cornerRadii = if (onRightSide) {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }

        overlayDrawable.setColor(
            Color.argb(alphaInt, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        )
        overlayDrawable.setStroke(dpToPx(2), Color.argb(strokeAlpha, 255, 255, 255))

        handle.layoutParams = (handle.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(widthPx, heightPx)).apply {
            width = widthPx
            height = heightPx
        }
        handle.background = overlayDrawable

        reorderSideBadgeForScreenEdge()
        handleGlyphView?.invalidate()

        val tuckTranslationX = if (softHostTuck) {
            if (onRightSide) (widthPx * 0.42f) else -(widthPx * 0.42f)
        } else {
            0f
        }
        val targetRootAlpha = if (softHostTuck) 0.65f else 1f

        if (root.isAttachedToWindow) {
            if (addIfMissing) {
                root.visibility = if (isOverlayCurrentlyHidden()) View.GONE else View.VISIBLE
                safeUpdateViewLayout(root, layoutParams)
            }
            if (!isOverlayCurrentlyHidden()) {
                if (smoothFade) {
                    root.animate()
                        .alpha(targetRootAlpha)
                        .translationX(tuckTranslationX)
                        .setDuration(180)
                        .start()
                } else {
                    root.alpha = targetRootAlpha
                    root.translationX = tuckTranslationX
                }
            }
        }
    }

    private fun syncOledShiftState() {
        mainHandler.removeCallbacks(oledShiftRunnable)
        if (prefs.getBoolean(KEY_OLED_PIXEL_SHIFT, false)) {
            mainHandler.postDelayed(oledShiftRunnable, OLED_SHIFT_INTERVAL_MS)
        } else {
            resetOledShiftToZero()
        }
    }

    private fun resetOledShiftToZero() {
        if (oledOffsetPxY == 0) return
        applyOledShiftOffset(0)
    }

    private fun applyOledShiftOffset(nextOffY: Int) {
        val deltaY = nextOffY - oledOffsetPxY
        oledOffsetPxY = nextOffY

        floatingView?.let { view ->
            if (view.isAttachedToWindow) {
                val (cx, cy) = clampCoordinates(layoutParams.x, layoutParams.y + deltaY)
                layoutParams.x = getDockedEdgeX(cx, currentRootWidthPx())
                layoutParams.y = cy
                windowManager.updateViewLayout(view, layoutParams)
            }
        }
        brightnessFloatingView?.let { bView ->
            if (bView.isAttachedToWindow) {
                val (bx, by) = clampBrightnessCoordinates(brightnessLayoutParams.x, brightnessLayoutParams.y + deltaY)
                brightnessLayoutParams.x = getDockedEdgeX(bx, brightnessHandleW)
                brightnessLayoutParams.y = by
                windowManager.updateViewLayout(bView, brightnessLayoutParams)
            }
        }
    }

    private fun syncBrightnessOverlay() {
        val enabled = prefs.getBoolean(KEY_BRIGHTNESS_HANDLE_ENABLED, false)
        if (!enabled) {
            removeBrightnessOverlay()
            return
        }
        if (brightnessFloatingView == null) {
            createBrightnessOverlay()
        } else {
            applyBrightnessAppearance()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBrightnessOverlay() {
        removeBrightnessOverlay()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val isLandscape = isCurrentlyLandscape()
        val (screenW, screenH) = getScreenDimensionsPx()
        val rawX = if (isLandscape) {
            prefs.getInt(KEY_BRIGHTNESS_POS_X_LANDSCAPE, screenW)
        } else {
            prefs.getInt(KEY_BRIGHTNESS_POS_X_PORTRAIT, 0)
        }
        val rawY = if (isLandscape) {
            prefs.getInt(KEY_BRIGHTNESS_POS_Y_LANDSCAPE, (screenH * 0.30f).toInt())
        } else {
            prefs.getInt(KEY_BRIGHTNESS_POS_Y_PORTRAIT, (screenH * 0.56f).toInt())
        }

        brightnessLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rawX
            y = rawY
        }

        val sunTv = TextView(this).apply {
            text = "☀"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setSingleLine(true)
            includeFontPadding = false
        }

        val bView = FrameLayout(this).apply {
            isClickable = true
            isFocusable = false
            background = brightnessDrawable
            addView(
                sunTv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            )
            visibility = if (isOverlayCurrentlyHidden()) View.GONE else View.VISIBLE
        }

        val scrubStepPx = dpToPx(16).toFloat()
        bView.setOnTouchListener { v, event ->
            val targetH = v.height.takeIf { it > 0 } ?: brightnessHandleH.coerceAtLeast(dpToPx(64))
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resetOledShiftToZero()
                    isBrightnessDragging = false
                    isBrightnessScrubbing = false
                    brightnessScrubAccumY = 0f
                    brightnessInitialX = brightnessLayoutParams.x
                    brightnessInitialY = brightnessLayoutParams.y
                    brightnessInitialTouchX = event.rawX
                    brightnessInitialTouchY = event.rawY
                    if (!isPositionLocked()) {
                        mainHandler.postDelayed(brightnessLongPressRunnable, LONG_PRESS_TIMEOUT_MS)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - brightnessInitialTouchX
                    val dy = event.rawY - brightnessInitialTouchY
                    if (!isBrightnessDragging) {
                        if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                            mainHandler.removeCallbacks(brightnessLongPressRunnable)
                            if (abs(dy) > abs(dx) * 1.35f) {
                                if (!isBrightnessScrubbing) {
                                    isBrightnessScrubbing = true
                                    brightnessScrubAccumY = 0f
                                }
                                val deltaY = dy - brightnessScrubAccumY
                                if (abs(deltaY) >= scrubStepPx) {
                                    val steps = (deltaY / scrubStepPx).toInt()
                                    brightnessScrubAccumY += steps * scrubStepPx
                                    triggerHapticIfEnabled(v)
                                    adjustSystemBrightnessDelta(-steps * 14)
                                }
                            }
                        }
                    } else if (!isPositionLocked()) {
                        val (cx, cy) = clampBrightnessCoordinates(
                            brightnessInitialX + dx.toInt(),
                            brightnessInitialY + dy.toInt()
                        )
                        brightnessLayoutParams.x = cx
                        brightnessLayoutParams.y = cy
                        updateBrightnessTabCorners(cx)
                        windowManager.updateViewLayout(v, brightnessLayoutParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(brightnessLongPressRunnable)
                    val dx = event.rawX - brightnessInitialTouchX
                    val dy = event.rawY - brightnessInitialTouchY
                    if (isBrightnessScrubbing) {
                        isBrightnessScrubbing = false
                    } else if (isBrightnessDragging) {
                        isBrightnessDragging = false
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        val dockedX = getDockedEdgeX(brightnessLayoutParams.x, brightnessHandleW)
                        val resolved = resolveBrightnessNonOverlap(
                            layoutParams.x,
                            layoutParams.y,
                            dockedX,
                            brightnessLayoutParams.y
                        )
                        brightnessLayoutParams.x = resolved.first
                        brightnessLayoutParams.y = resolved.second
                        updateBrightnessTabCorners(brightnessLayoutParams.x)
                        windowManager.updateViewLayout(v, brightnessLayoutParams)
                        saveBrightnessPosition(brightnessLayoutParams.x, brightnessLayoutParams.y)
                    } else if (hypot(dx.toDouble(), dy.toDouble()) <= touchSlop) {
                        triggerHapticIfEnabled(v)
                        val isUpper = event.y < targetH / 2f
                        adjustSystemBrightnessDelta(if (isUpper) 20 else -20)
                        v.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(brightnessLongPressRunnable)
                    isBrightnessScrubbing = false
                    if (isBrightnessDragging) {
                        isBrightnessDragging = false
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    }
                    true
                }
                else -> false
            }
        }

        brightnessFloatingView = bView
        applyBrightnessAppearance(addIfMissing = false)
        val dockedInitX = getDockedEdgeX(brightnessLayoutParams.x, brightnessHandleW)
        val resolvedInit = resolveBrightnessNonOverlap(
            layoutParams.x,
            layoutParams.y,
            dockedInitX,
            brightnessLayoutParams.y
        )
        brightnessLayoutParams.x = resolvedInit.first
        brightnessLayoutParams.y = resolvedInit.second
        updateBrightnessTabCorners(brightnessLayoutParams.x)
        if (!safeAddView(bView, brightnessLayoutParams)) {
            brightnessFloatingView = null
        }
    }

    private fun removeBrightnessOverlay() {
        mainHandler.removeCallbacks(brightnessLongPressRunnable)
        safeRemoveView(brightnessFloatingView)
        brightnessFloatingView = null
    }

    private fun updateBrightnessTabCorners(posX: Int) {
        val (screenW, _) = getScreenDimensionsPx()
        val bw = brightnessHandleW.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_WIDTH_DP)
        val bh = brightnessHandleH.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_HEIGHT_DP)
        val onRight = posX + bw / 2 >= screenW / 2
        val r = (min(bw, bh) * 0.85f).coerceAtLeast(dpToPx(8).toFloat())
        brightnessDrawable.shape = GradientDrawable.RECTANGLE
        brightnessDrawable.cornerRadii = if (onRight) {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
    }

    private fun applyBrightnessAppearance(addIfMissing: Boolean = true) {
        val bView = brightnessFloatingView ?: return
        val wDp = prefs.getInt(KEY_BRIGHTNESS_WIDTH_DP, DEFAULT_BRIGHTNESS_WIDTH_DP).coerceIn(12, 40)
        val hDp = prefs.getInt(KEY_BRIGHTNESS_HEIGHT_DP, DEFAULT_BRIGHTNESS_HEIGHT_DP).coerceIn(48, 160)
        val basePct = prefs.getInt(KEY_TRANSPARENCY_PCT, DEFAULT_TRANSPARENCY_PCT).coerceIn(20, 100)
        val dimPct = prefs.getInt(KEY_DIM_OPACITY_PCT, DEFAULT_DIM_OPACITY_PCT).coerceIn(0, 50)
        val effectivePct = if (isIdleDimmed) min(basePct, dimPct) else basePct
        val baseColor = prefs.getInt(KEY_BRIGHTNESS_COLOR, DEFAULT_BRIGHTNESS_COLOR)

        brightnessHandleW = dpToPx(wDp)
        brightnessHandleH = dpToPx(hDp)
        val alphaInt = ((effectivePct / 100f) * 255).toInt().coerceIn(25, 255)

        brightnessDrawable.setColor(
            Color.argb(alphaInt, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        )
        brightnessDrawable.setStroke(dpToPx(2), Color.argb(if (isIdleDimmed) 120 else 200, 255, 255, 255))

        brightnessLayoutParams.width = brightnessHandleW
        brightnessLayoutParams.height = brightnessHandleH
        val targetBX = if (!isBrightnessDragging) {
            getDockedEdgeX(brightnessLayoutParams.x, brightnessHandleW)
        } else {
            brightnessLayoutParams.x
        }
        val resolved = resolveBrightnessNonOverlap(
            layoutParams.x,
            layoutParams.y,
            targetBX,
            brightnessLayoutParams.y
        )
        brightnessLayoutParams.x = resolved.first
        brightnessLayoutParams.y = resolved.second
        updateBrightnessTabCorners(brightnessLayoutParams.x)

        if (addIfMissing) {
            safeUpdateViewLayout(bView, brightnessLayoutParams)
        }
    }

    private fun clampBrightnessCoordinates(x: Int, y: Int): Pair<Int, Int> {
        val (screenW, screenH) = getScreenDimensionsPx()
        val bw = brightnessHandleW.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_WIDTH_DP)
        val bh = brightnessHandleH.takeIf { it > 0 } ?: dpToPx(DEFAULT_BRIGHTNESS_HEIGHT_DP)
        val maxX = (screenW - bw).coerceAtLeast(0)
        val maxY = (screenH - bh).coerceAtLeast(0)
        if (!prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)) {
            return x.coerceIn(0, maxX) to y.coerceIn(0, maxY)
        }
        val minX = safeInsetLeft.coerceIn(0, maxX)
        val safeMaxX = (screenW - safeInsetRight - bw).coerceIn(minX, maxX)
        val minY = safeInsetTop.coerceIn(0, maxY)
        val safeMaxY = (screenH - safeInsetBottom - bh).coerceIn(minY, maxY)
        return x.coerceIn(minX, safeMaxX) to y.coerceIn(minY, safeMaxY)
    }

    private fun saveBrightnessPosition(x: Int, y: Int) {
        val editor = prefs.edit()
        if (isCurrentlyLandscape()) {
            editor.putInt(KEY_BRIGHTNESS_POS_X_LANDSCAPE, x)
            editor.putInt(KEY_BRIGHTNESS_POS_Y_LANDSCAPE, y)
        } else {
            editor.putInt(KEY_BRIGHTNESS_POS_X_PORTRAIT, x)
            editor.putInt(KEY_BRIGHTNESS_POS_Y_PORTRAIT, y)
        }
        editor.apply()
    }

    private fun readSystemBrightness(): Int {
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 170)
        } catch (_: Exception) {
            170
        }
    }

    private fun adjustSystemBrightnessDelta(delta: Int) {
        val current = readSystemBrightness()
        setSystemBrightness(current + delta)
    }

    private fun setSystemBrightness(target: Int) {
        val clamped = target.coerceIn(10, 255)
        if (!Settings.System.canWrite(this)) {
            Toast.makeText(
                this,
                "Allow Modify System Settings to control screen brightness",
                Toast.LENGTH_SHORT
            ).show()
            if (!writeSettingsPromptedThisSession) {
                writeSettingsPromptedThisSession = true
                prefs.edit().putLong(KEY_TEMP_PAUSE_UNTIL_MS, System.currentTimeMillis() + 15_000L).apply()
                updateOverlayVisibilityState()
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:$packageName")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (_: Exception) {
                    // Ignored
                }
            }
            return
        }
        try {
            Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, clamped)
            syncMiniSliderCallback?.invoke()
        } catch (_: Exception) {
            // Permission revoked mid-session
        }
    }

    private fun parseMinutesOfDay(hhMm: String, fallback: Int): Int {
        val parts = hhMm.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return fallback
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return fallback
        return (h.coerceIn(0, 23) * 60) + m.coerceIn(0, 59)
    }

    private fun isUsageAccessGranted(): Boolean {
        return try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(),
                    packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(),
                    packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    private fun queryForegroundAppPackage(): String? {
        if (!isUsageAccessGranted()) return null
        return try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val end = System.currentTimeMillis()
            val begin = end - 600_000L
            val events = usm.queryEvents(begin, end)
            val event = UsageEvents.Event()
            var latestPkg: String? = null
            var latestTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val isForegroundEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                        event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                } else {
                    @Suppress("DEPRECATION")
                    event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                if (isForegroundEvent && event.timeStamp >= latestTs && !event.packageName.isNullOrEmpty()) {
                    latestTs = event.timeStamp
                    latestPkg = event.packageName
                }
            }
            if (latestPkg != null) {
                latestPkg
            } else {
                usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, begin, end)
                    ?.maxByOrNull { it.lastTimeUsed }
                    ?.packageName
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isQuietHoursCurrentlyActive(): Boolean {
        if (!prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, false)) return false
        val cal = Calendar.getInstance()
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val startMin = parseMinutesOfDay(prefs.getString(KEY_QUIET_START, DEFAULT_QUIET_START) ?: DEFAULT_QUIET_START, 22 * 60 + 30)
        val endMin = parseMinutesOfDay(prefs.getString(KEY_QUIET_END, DEFAULT_QUIET_END) ?: DEFAULT_QUIET_END, 7 * 60)
        return if (startMin <= endMin) {
            nowMin in startMin until endMin
        } else {
            nowMin >= startMin || nowMin < endMin
        }
    }

    private fun getMatchedPerAppRuleObject(fgPkg: String): JSONObject? {
        if (fgPkg.isEmpty() || !prefs.getBoolean(KEY_PER_APP_RULES_ENABLED, false)) return null
        val rulesRaw = prefs.getString(KEY_PER_APP_RULES_JSON, null) ?: return null
        return try {
            val arr = JSONArray(rulesRaw)
            var found: JSONObject? = null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optBoolean("enabled", true) &&
                    obj.optString("packageName").equals(fgPkg, ignoreCase = true)
                ) {
                    found = obj
                    break
                }
            }
            found
        } catch (_: Exception) {
            null
        }
    }

    private fun getMatchedPerAppRulePresetId(fgPkg: String): String? {
        return getMatchedPerAppRuleObject(fgPkg)?.optString("presetId")
    }

    private fun restorePreAppVolumeIfNeeded() {
        val savedStream = preAppSavedStream ?: return
        val savedVol = preAppSavedVolume
        val shouldRestore = preAppRestoreOnExit
        preAppSavedStream = null
        preAppSavedVolume = null
        preAppRestoreOnExit = false
        if (shouldRestore && savedVol != null) {
            val maxAllowed = getMaxAllowedVolume(savedStream)
            safeSetStreamVolume(savedStream, savedVol.coerceIn(0, maxAllowed), 0)
            refreshPercentBadge()
            handleGlyphView?.invalidate()
            syncMiniSliderCallback?.invoke()
            refreshForegroundNotification()
        }
    }

    private fun applyTargetVolumeForRule(ruleObj: JSONObject) {
        val tVol = ruleObj.optInt("targetVolumePct", -1)
        val rExit = ruleObj.optBoolean("restoreVolumeOnExit", true)
        if (tVol in 0..100) {
            val s = getSelectedAudioStream()
            if (preAppSavedStream != null && preAppSavedStream != s) {
                restorePreAppVolumeIfNeeded()
            }
            if (preAppSavedStream == null) {
                preAppSavedStream = s
                preAppSavedVolume = audioManager.getStreamVolume(s)
                preAppRestoreOnExit = rExit
            } else {
                preAppRestoreOnExit = preAppRestoreOnExit || rExit
            }
            val maxV = audioManager.getStreamMaxVolume(s).coerceAtLeast(1)
            val maxAllowed = getMaxAllowedVolume(s)
            val targetLevel = ((tVol / 100f) * maxV).roundToInt().coerceIn(0, maxAllowed)
            safeSetStreamVolume(s, targetLevel, 0)
            refreshPercentBadge()
            handleGlyphView?.invalidate()
            syncMiniSliderCallback?.invoke()
            refreshForegroundNotification()
        } else {
            restorePreAppVolumeIfNeeded()
        }
    }

    private fun isProtectedSystemPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val lower = pkg.lowercase()
        return lower == "com.android.vending" ||
            lower == "com.android.settings" ||
            lower.contains("packageinstaller") ||
            lower.contains("permissioncontroller") ||
            lower == "com.oplus.appdetail" ||
            lower == "com.miui.securitycenter"
    }

    private fun evaluateQuietHoursAndAppRules() {
        syncWindowMetricsInsets()

        val fgPkgNow = queryForegroundAppPackage() ?: ""
        val pauseInProtected = prefs.getBoolean(KEY_PAUSE_IN_PROTECTED_APPS, DEFAULT_PAUSE_IN_PROTECTED_APPS)
        val nextProtectedHidden = pauseInProtected && isProtectedSystemPackage(fgPkgNow)
        val matchedRuleNow = getMatchedPerAppRuleObject(fgPkgNow)
        val nextCustomHidden = matchedRuleNow?.optBoolean("hideOverlay", false) == true

        if (nextProtectedHidden != isProtectedAppHidden || nextCustomHidden != isCustomRuleHidden || isTempPaused()) {
            isProtectedAppHidden = nextProtectedHidden
            isCustomRuleHidden = nextCustomHidden
            val statusHidden = nextProtectedHidden || nextCustomHidden
            if (prefs.getBoolean(KEY_IS_PROTECTED_APP_HIDDEN, false) != statusHidden) {
                prefs.edit().putBoolean(KEY_IS_PROTECTED_APP_HIDDEN, statusHidden).apply()
            }
            updateOverlayVisibilityState()
        }

        val inQuietHours = isQuietHoursCurrentlyActive()

        if (inQuietHours) {
            val targetQuietId = prefs.getString(KEY_QUIET_PRESET_ID, DEFAULT_QUIET_PRESET_ID) ?: DEFAULT_QUIET_PRESET_ID
            if (!lastQuietActive) {
                lastQuietActive = true
                restorePreAppVolumeIfNeeded()
                lastForegroundPackage = ""
                prefs.edit()
                    .remove(KEY_ACTIVE_APP_RULE_LABEL)
                    .putBoolean(KEY_MANUAL_OVERRIDE, false)
                    .apply()
                val prevId = prefs.getString("active_preset_id", "") ?: ""
                if (prevId.isNotEmpty() && prevId != targetQuietId) {
                    prefs.edit().putString("pre_quiet_preset_id", prevId).apply()
                }
                val quietObj = findPresetById(targetQuietId)
                if (quietObj != null && prefs.getString("active_preset_id", "") != quietObj.optString("id")) {
                    applyPresetFromService(quietObj, isManualTap = false)
                }
            }
            return
        } else if (lastQuietActive) {
            lastQuietActive = false
            prefs.edit().putBoolean(KEY_MANUAL_OVERRIDE, false).apply()
            val restoreId = prefs.getString("pre_quiet_preset_id", "") ?: ""
            prefs.edit().remove("pre_quiet_preset_id").apply()
            if (prefs.getBoolean(KEY_PER_APP_RULES_ENABLED, false)) {
                val fgPkg = fgPkgNow
                val matchedOnExitQuiet = getMatchedPerAppRuleObject(fgPkg)
                val appPresetId = matchedOnExitQuiet?.optString("presetId")
                if (!appPresetId.isNullOrEmpty()) {
                    lastForegroundPackage = fgPkg
                    prefs.edit().putString(KEY_ACTIVE_APP_RULE_LABEL, matchedOnExitQuiet.optString("appLabel") ?: "").apply()
                    findPresetById(appPresetId)?.let { applyPresetFromService(it, isManualTap = false) }
                    applyTargetVolumeForRule(matchedOnExitQuiet)
                    return
                }
            }
            lastForegroundPackage = ""
            val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
            if (mode == DEVICE_MODE_AUTO) {
                val devId = if (isExternalAudioConnected()) {
                    prefs.getString(KEY_HEADPHONE_PRESET_ID, DEFAULT_HEADPHONE_PRESET_ID) ?: ""
                } else {
                    prefs.getString(KEY_SPEAKER_PRESET_ID, DEFAULT_SPEAKER_PRESET_ID) ?: ""
                }
                if (devId.isNotEmpty()) {
                    findPresetById(devId)?.let { applyPresetFromService(it, isManualTap = false) }
                    return
                }
            }
            if (restoreId.isNotEmpty() && restoreId != "custom") {
                findPresetById(restoreId)?.let { applyPresetFromService(it, isManualTap = false) }
            }
        }

        if (!prefs.getBoolean(KEY_PER_APP_RULES_ENABLED, false)) {
            restorePreAppVolumeIfNeeded()
            if (!prefs.getString(KEY_ACTIVE_APP_RULE_LABEL, "").isNullOrEmpty()) {
                prefs.edit().remove(KEY_ACTIVE_APP_RULE_LABEL).apply()
            }
            return
        }
        if (fgPkgNow.isEmpty() || fgPkgNow == packageName || fgPkgNow == lastForegroundPackage) return
        lastForegroundPackage = fgPkgNow
        prefs.edit().putBoolean(KEY_MANUAL_OVERRIDE, false).apply()

        val matchedRuleObj = matchedRuleNow
        val matchedPresetId = matchedRuleObj?.optString("presetId")
        val matchedLabel = matchedRuleObj?.optString("appLabel") ?: ""
        if (!matchedPresetId.isNullOrEmpty()) {
            prefs.edit().putString(KEY_ACTIVE_APP_RULE_LABEL, matchedLabel).apply()
            val currentActive = prefs.getString("active_preset_id", "") ?: ""
            if (!prefs.contains("pre_app_rule_preset_id") && currentActive.isNotEmpty() && currentActive != matchedPresetId) {
                prefs.edit().putString("pre_app_rule_preset_id", currentActive).apply()
            }
            findPresetById(matchedPresetId)?.let { targetObj ->
                if (prefs.getString("active_preset_id", "") != targetObj.optString("id")) {
                    applyPresetFromService(targetObj, isManualTap = false)
                }
            }
            applyTargetVolumeForRule(matchedRuleObj)
        } else {
            restorePreAppVolumeIfNeeded()
            if (!prefs.getString(KEY_ACTIVE_APP_RULE_LABEL, "").isNullOrEmpty()) {
                prefs.edit().remove(KEY_ACTIVE_APP_RULE_LABEL).apply()
            }
            if (prefs.contains("pre_app_rule_preset_id")) {
                val restoreId = prefs.getString("pre_app_rule_preset_id", "") ?: ""
                prefs.edit().remove("pre_app_rule_preset_id").apply()
                val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
                if (mode == DEVICE_MODE_AUTO) {
                    val devId = if (isExternalAudioConnected()) {
                        prefs.getString(KEY_HEADPHONE_PRESET_ID, DEFAULT_HEADPHONE_PRESET_ID) ?: ""
                    } else {
                        prefs.getString(KEY_SPEAKER_PRESET_ID, DEFAULT_SPEAKER_PRESET_ID) ?: ""
                    }
                    findPresetById(devId)?.let { applyPresetFromService(it, isManualTap = false) }
                } else if (restoreId.isNotEmpty() && restoreId != "custom") {
                    findPresetById(restoreId)?.let { applyPresetFromService(it, isManualTap = false) }
                }
            }
        }
    }

    private fun savePositionForCurrentOrientation(x: Int, y: Int) {
        val cleanX = x.coerceAtLeast(0)
        val cleanY = (y - oledOffsetPxY).coerceAtLeast(0)
        val isLandscape = isCurrentlyLandscape()
        val editor = prefs.edit()
        if (isLandscape) {
            editor.putInt(KEY_POS_X_LANDSCAPE, cleanX)
            editor.putInt(KEY_POS_Y_LANDSCAPE, cleanY)
        } else {
            editor.putInt(KEY_POS_X_PORTRAIT, cleanX)
            editor.putInt(KEY_POS_Y_PORTRAIT, cleanY)
        }
        editor.apply()
    }

    private fun loadPositionForOrientation(isLandscape: Boolean): Pair<Int, Int> {
        val (screenW, screenH) = getScreenDimensionsPx()
        return if (isLandscape) {
            val defaultX = prefs.getInt(KEY_POS_X_LANDSCAPE, 0)
            val defaultY = prefs.getInt(KEY_POS_Y_LANDSCAPE, (screenH * 0.25f).toInt())
            defaultX to defaultY
        } else {
            val defaultX = prefs.getInt(KEY_POS_X_PORTRAIT, screenW)
            val defaultY = prefs.getInt(KEY_POS_Y_PORTRAIT, (screenH * 0.38f).toInt())
            defaultX to defaultY
        }
    }

    private fun currentHandleWidthPx(): Int {
        return handleWidthPx.takeIf { it > 0 }
            ?: dpToPx(prefs.getInt(KEY_WIDTH_DP, DEFAULT_WIDTH_DP).coerceAtLeast(1))
    }

    private fun currentHandleHeightPx(): Int {
        return handleHeightPx.takeIf { it > 0 }
            ?: dpToPx(prefs.getInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP).coerceAtLeast(1))
    }

    private fun isSideBadgeActive(): Boolean {
        val displayMode = prefs.getString(KEY_DISPLAY_MODE, DEFAULT_DISPLAY_MODE) ?: DISPLAY_MINIMAL
        if (displayMode != DISPLAY_PERCENT_BADGE) return false
        val basePct = prefs.getInt(KEY_TRANSPARENCY_PCT, DEFAULT_TRANSPARENCY_PCT).coerceIn(0, 100)
        val dimPct = prefs.getInt(KEY_DIM_OPACITY_PCT, DEFAULT_DIM_OPACITY_PCT).coerceIn(0, 50)
        val effectivePct = if (isIdleDimmed) min(basePct, dimPct) else basePct
        if (effectivePct == 0) return false
        val widthDp = prefs.getInt(KEY_WIDTH_DP, DEFAULT_WIDTH_DP).coerceAtLeast(1)
        val heightDp = prefs.getInt(KEY_HEIGHT_DP, DEFAULT_HEIGHT_DP).coerceAtLeast(1)
        return !(widthDp >= 44 && heightDp >= 32)
    }

    private fun currentSideBadgeWidthPx(): Int {
        if (!isSideBadgeActive()) return 0
        val side = sideBadgeView
        if (side != null && side.visibility == View.VISIBLE) {
            val mw = if (side.measuredWidth > 0) side.measuredWidth else {
                side.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                side.measuredWidth
            }
            if (mw > 0) return mw + dpToPx(6)
        }
        return dpToPx(42) + dpToPx(6)
    }

    private fun currentRootWidthPx(): Int {
        return currentHandleWidthPx() + currentSideBadgeWidthPx()
    }

    private fun isOverlayOnRightHalf(rootX: Int = layoutParams.x): Boolean {
        val (screenW, _) = getScreenDimensionsPx()
        val totalW = currentRootWidthPx()
        return rootX + totalW / 2 >= screenW / 2
    }

    private fun clampCoordinates(x: Int, y: Int): Pair<Int, Int> {
        val (screenW, screenH) = getScreenDimensionsPx()
        val viewW = currentRootWidthPx()
        val viewH = currentHandleHeightPx()
        val maxX = (screenW - viewW).coerceAtLeast(0)
        val maxY = (screenH - viewH).coerceAtLeast(0)
        if (!prefs.getBoolean(KEY_AVOID_SAFE_ZONES, DEFAULT_AVOID_SAFE_ZONES)) {
            return x.coerceIn(0, maxX) to y.coerceIn(0, maxY)
        }
        val minY = safeInsetTop.coerceIn(0, maxY)
        val safeMaxY = (screenH - safeInsetBottom - viewH).coerceIn(minY, maxY)
        val minX = safeInsetLeft.coerceIn(0, maxX)
        val safeMaxX = (screenW - safeInsetRight - viewW).coerceIn(minX, maxX)
        return x.coerceIn(minX, safeMaxX) to y.coerceIn(minY, safeMaxY)
    }

    private fun getScreenDimensionsPx(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt().coerceAtLeast(1)
    }

    companion object {
        @Volatile
        var isInstanceRunning: Boolean = false
        @Volatile
        var isHostAppInForeground: Boolean = false
        const val PREFS_NAME = "FloatingVolumePrefs"
        const val KEY_PRESETS_JSON = "profile_presets_json"
        const val KEY_WIDTH_DP = "width_dp"
        const val KEY_HEIGHT_DP = "height_dp"
        const val KEY_TRANSPARENCY_PCT = "transparency_pct"
        const val KEY_OVERLAY_COLOR = "overlay_color"
        const val KEY_POSITION_LOCKED = "position_locked"
        const val KEY_DARK_THEME = "dark_theme"
        const val KEY_ROTATE_TOAST = "rotate_toast"

        const val KEY_AUDIO_STREAM = "audio_stream"
        const val KEY_VOLUME_STEP = "volume_step"
        const val KEY_MAX_VOLUME_LIMIT_PCT = "max_volume_limit_pct"
        const val KEY_SWIPE_SCRUB = "swipe_scrub"
        const val KEY_SINGLE_TAP_BEHAVIOR = "single_tap_behavior"
        const val KEY_DISPLAY_MODE = "overlay_display_mode"
        const val KEY_HANDLE_ICON_STYLE = "handle_icon_style"
        const val KEY_SMOOTH_FADE = "smooth_fade_animation"
        const val KEY_HIDE_FULLSCREEN = "hide_in_fullscreen"
        const val KEY_PAUSE_IN_PROTECTED_APPS = "pause_in_protected_apps"
        const val KEY_IS_PROTECTED_APP_HIDDEN = "is_protected_app_hidden"
        const val KEY_TEMP_PAUSE_UNTIL_MS = "temp_pause_until_ms"

        const val KEY_HAPTIC_STRENGTH = "haptic_strength"
        const val KEY_HOLD_TO_REPEAT = "hold_to_repeat"
        const val KEY_AUTO_BOOT = "auto_start_boot"
        const val KEY_AUTO_DIM_SEC = "auto_dim_seconds"
        const val KEY_DIM_OPACITY_PCT = "dim_opacity_pct"
        const val KEY_IS_SERVICE_RUNNING = "is_service_running"

        const val KEY_OLED_PIXEL_SHIFT = "oled_pixel_shift"
        const val KEY_AVOID_SAFE_ZONES = "avoid_safe_zones"
        const val KEY_BRIGHTNESS_HANDLE_ENABLED = "brightness_handle_enabled"
        const val KEY_BRIGHTNESS_COLOR = "brightness_color"
        const val KEY_BRIGHTNESS_WIDTH_DP = "brightness_width_dp"
        const val KEY_BRIGHTNESS_HEIGHT_DP = "brightness_height_dp"
        const val KEY_SHOW_BRIGHTNESS_IN_SLIDER = "show_brightness_in_slider"
        const val KEY_BRIGHTNESS_POS_X_PORTRAIT = "brightness_pos_x_portrait"
        const val KEY_BRIGHTNESS_POS_Y_PORTRAIT = "brightness_pos_y_portrait"
        const val KEY_BRIGHTNESS_POS_X_LANDSCAPE = "brightness_pos_x_landscape"
        const val KEY_BRIGHTNESS_POS_Y_LANDSCAPE = "brightness_pos_y_landscape"

        const val KEY_GESTURE_DOUBLE_TAP = "gesture_double_tap"
        const val KEY_GESTURE_TRIPLE_TAP = "gesture_triple_tap"
        const val KEY_GESTURE_INWARD_FLICK = "gesture_inward_flick"
        const val KEY_GESTURE_LOCKED_LONG_PRESS = "gesture_locked_long_press"
        const val KEY_GESTURE_SWIPE_UP_DIAGONAL = "gesture_swipe_up_diagonal"
        const val KEY_GESTURE_SWIPE_DOWN_DIAGONAL = "gesture_swipe_down_diagonal"

        const val KEY_VOLUME_PANEL_SKIN = "volume_panel_skin"
        const val KEY_SHOW_ALL_STREAMS = "show_all_streams_in_panel"
        const val KEY_EXTRA_DIM_ENABLED = "extra_dim_enabled"
        const val KEY_EXTRA_DIM_OPACITY_PCT = "extra_dim_opacity_pct"
        const val KEY_EXTRA_DIM_WARMTH_PCT = "extra_dim_warmth_pct"
        const val KEY_EDGE_DOCK_ENABLED = "edge_dock_enabled"
        const val KEY_EDGE_DOCK_JSON = "edge_dock_apps_json"
        const val KEY_EDGE_GESTURES_ENABLED = "edge_gestures_enabled"
        const val KEY_ASSISTIVE_MENU_ENABLED = "assistive_menu_enabled"
        const val KEY_ASSISTIVE_ACTIONS = "assistive_actions_csv"
        const val KEY_SLEEP_TIMER_MINUTES = "sleep_timer_minutes"
        const val KEY_SLEEP_TIMER_END_MS = "sleep_timer_end_ms"
        const val KEY_SLEEP_TIMER_FADE_AUDIO = "sleep_timer_fade_audio"
        const val KEY_FLASHLIGHT_ON = "flashlight_torch_on"
        const val KEY_WIDGET_ENABLED = "widget_enabled"
        const val KEY_WIDGET_SHOW_PRESET_ROW = "widget_show_preset_row"

        const val KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled"
        const val KEY_QUIET_START = "quiet_start_time"
        const val KEY_QUIET_END = "quiet_end_time"
        const val KEY_QUIET_PRESET_ID = "quiet_preset_id"

        const val KEY_PER_APP_RULES_ENABLED = "per_app_rules_enabled"
        const val KEY_PER_APP_RULES_JSON = "per_app_rules_json"

        const val KEY_AUDIO_DEVICE_MODE = "audio_device_mode"
        const val KEY_HEADPHONE_PRESET_ID = "headphone_preset_id"
        const val KEY_SPEAKER_PRESET_ID = "speaker_preset_id"
        const val KEY_MANUAL_OVERRIDE = "manual_preset_override"
        const val KEY_PRESET_APPLY_SEQ = "preset_apply_seq"
        const val KEY_ACTIVE_APP_RULE_LABEL = "active_app_rule_label"

        const val KEY_POS_X_PORTRAIT = "pos_x_portrait"
        const val KEY_POS_Y_PORTRAIT = "pos_y_portrait"
        const val KEY_POS_X_LANDSCAPE = "pos_x_landscape"
        const val KEY_POS_Y_LANDSCAPE = "pos_y_landscape"

        const val SKIN_ANDROID14 = "android14"
        const val SKIN_IOS = "ios"
        const val SKIN_MIUI = "miui"
        const val SKIN_ONEUI = "oneui"
        const val SKIN_WAVE = "wave"

        const val ICON_STYLE_ARROWS = "arrows"
        const val ICON_STYLE_SPEAKER = "speaker"
        const val ICON_STYLE_BARS = "bars"
        const val ICON_STYLE_DOT = "dot"
        const val ICON_STYLE_NONE = "none"

        const val ACTION_ID_NONE = "none"
        const val ACTION_ID_MUTE = "mute"
        const val ACTION_ID_PLAY_PAUSE = "play_pause"
        const val ACTION_ID_NEXT_TRACK = "next_track"
        const val ACTION_ID_PREV_TRACK = "prev_track"
        const val ACTION_ID_MINI_SLIDER = "mini_slider"
        const val ACTION_ID_TOGGLE_LOCK = "toggle_lock"
        const val ACTION_ID_TOGGLE_BRIGHTNESS = "toggle_brightness"
        const val ACTION_ID_ASSISTIVE_MENU = "assistive_menu"
        const val ACTION_ID_EDGE_DOCK = "edge_dock"
        const val ACTION_ID_FLASHLIGHT = "flashlight"
        const val ACTION_ID_TOGGLE_EXTRA_DIM = "toggle_extra_dim"
        const val ACTION_ID_BACK = "back"
        const val ACTION_ID_HOME = "home"
        const val ACTION_ID_RECENTS = "recents"
        const val ACTION_ID_SPLIT_SCREEN = "split_screen"
        const val ACTION_ID_LOCK_SCREEN = "lock_screen"
        const val ACTION_ID_SCREENSHOT = "screenshot"
        const val ACTION_ID_SMART_SCREENSHOT = "smart_screenshot"
        const val ACTION_ID_AI_AGENT = "ai_agent"

        const val SINGLE_TAP_STEP = "step_volume"
        const val SINGLE_TAP_OPEN_PANEL = "open_panel"

        const val DISPLAY_MINIMAL = "minimal"
        const val DISPLAY_PERCENT_BADGE = "percent_badge"

        const val HAPTIC_OFF = "off"
        const val HAPTIC_LIGHT = "light"
        const val HAPTIC_MEDIUM = "medium"
        const val HAPTIC_STRONG = "strong"

        const val DEVICE_MODE_OFF = "off"
        const val DEVICE_MODE_AUTO = "auto_apply"
        const val DEVICE_MODE_TOAST = "toast_confirm"

        const val STREAM_MUSIC = "music"
        const val STREAM_RING = "ring"
        const val STREAM_ALARM = "alarm"
        const val STREAM_VOICE = "voice"
        const val DEFAULT_STREAM = "music"
        const val DEFAULT_DISPLAY_MODE = "minimal"
        const val DEFAULT_SINGLE_TAP_BEHAVIOR = "open_panel"
        const val DEFAULT_HANDLE_ICON_STYLE = "arrows"
        const val DEFAULT_AVOID_SAFE_ZONES = true
        const val DEFAULT_PAUSE_IN_PROTECTED_APPS = true
        const val DEFAULT_HAPTIC_STRENGTH = "medium"
        const val DEFAULT_AUDIO_DEVICE_MODE = "toast_confirm"
        const val DEFAULT_HEADPHONE_PRESET_ID = "bedtime"
        const val DEFAULT_SPEAKER_PRESET_ID = "gaming"
        const val DEFAULT_VOLUME_PANEL_SKIN = "android14"
        const val DEFAULT_ASSISTIVE_ACTIONS = "flashlight,lock_screen,screenshot,back,home,recents,rotate_toggle,mute"
        const val DEFAULT_EXTRA_DIM_OPACITY_PCT = 35
        const val DEFAULT_EXTRA_DIM_WARMTH_PCT = 30
        const val DEFAULT_SLEEP_TIMER_MINUTES = 15
        const val DEFAULT_SHOW_ALL_STREAMS = true
        const val DEFAULT_ASSISTIVE_MENU_ENABLED = true
        const val DEFAULT_EDGE_DOCK_ENABLED = true
        const val DEFAULT_EDGE_GESTURES_ENABLED = true
        const val DEFAULT_SLEEP_TIMER_FADE_AUDIO = true
        const val DEFAULT_WIDGET_ENABLED = true
        const val DEFAULT_WIDGET_SHOW_PRESET_ROW = true

        const val DEFAULT_WIDTH_DP = 17
        const val DEFAULT_HEIGHT_DP = 80
        const val DEFAULT_TRANSPARENCY_PCT = 45
        const val DEFAULT_AUTO_DIM_SEC = 5
        const val DEFAULT_DIM_OPACITY_PCT = 15
        const val DEFAULT_VOLUME_STEP = 1
        const val DEFAULT_MAX_VOLUME_LIMIT_PCT = 100
        val DEFAULT_COLOR = 0xFF06B6D4.toInt()

        const val DEFAULT_BRIGHTNESS_WIDTH_DP = 20
        const val DEFAULT_BRIGHTNESS_HEIGHT_DP = 102
        val DEFAULT_BRIGHTNESS_COLOR = 0xFFF59E0B.toInt()

        const val DEFAULT_GESTURE_DOUBLE_TAP = "none"
        const val DEFAULT_GESTURE_TRIPLE_TAP = "none"
        const val DEFAULT_GESTURE_INWARD_FLICK = "mini_slider"
        const val DEFAULT_GESTURE_LOCKED_LONG_PRESS = "none"
        const val DEFAULT_GESTURE_SWIPE_UP_DIAGONAL = "assistive_menu"
        const val DEFAULT_GESTURE_SWIPE_DOWN_DIAGONAL = "back"

        const val DEFAULT_QUIET_START = "22:30"
        const val DEFAULT_QUIET_END = "07:00"
        const val DEFAULT_QUIET_PRESET_ID = "bedtime"

        const val ACTION_VOL_UP = "com.example.floatingvolume.ACTION_VOL_UP"
        const val ACTION_VOL_DOWN = "com.example.floatingvolume.ACTION_VOL_DOWN"
        const val ACTION_CYCLE_PRESET = "com.example.floatingvolume.ACTION_CYCLE_PRESET"
        const val ACTION_TOGGLE_MUTE = "com.example.floatingvolume.ACTION_TOGGLE_MUTE"
        const val ACTION_TOGGLE_LOCK = "com.example.floatingvolume.ACTION_TOGGLE_LOCK"
        const val ACTION_OPEN_PANEL = "com.example.floatingvolume.ACTION_OPEN_PANEL"
        const val ACTION_OPEN_ASSISTIVE = "com.example.floatingvolume.ACTION_OPEN_ASSISTIVE"
        const val ACTION_TOGGLE_EXTRA_DIM = "com.example.floatingvolume.ACTION_TOGGLE_EXTRA_DIM"
        const val ACTION_TOGGLE_TORCH = "com.example.floatingvolume.ACTION_TOGGLE_TORCH"
        const val ACTION_START_SLEEP_TIMER = "com.example.floatingvolume.ACTION_START_SLEEP_TIMER"
        const val ACTION_CANCEL_SLEEP_TIMER = "com.example.floatingvolume.ACTION_CANCEL_SLEEP_TIMER"
        const val ACTION_SMART_SCREENSHOT = "com.example.floatingvolume.ACTION_SMART_SCREENSHOT"
        const val ACTION_MEDIA_PROJECTION_RESULT = "com.example.floatingvolume.ACTION_MEDIA_PROJECTION_RESULT"
        const val ACTION_STOP_CAPTURE_SESSION = "com.example.floatingvolume.ACTION_STOP_CAPTURE_SESSION"
        const val ACTION_OPEN_AI_AGENT = "com.example.floatingvolume.ACTION_OPEN_AI_AGENT"
        const val ACTION_UNLOAD_AI_RAM = "com.example.floatingvolume.ACTION_UNLOAD_AI_RAM"
        const val ACTION_HOST_APP_FOREGROUND = "com.example.floatingvolume.ACTION_HOST_APP_FOREGROUND"
        const val EXTRA_IN_APP_FOREGROUND = "extra_in_app_foreground"
        const val EXTRA_SMART_SHOT_MODE = "extra_smart_shot_mode"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        private const val CHANNEL_ID = "floating_volume_channel"
        private const val NOTIFICATION_ID = 1001
        private const val LONG_PRESS_TIMEOUT_MS = 400L
        private const val REPEAT_START_DELAY_MS = 380L
        private const val REPEAT_INTERVAL_MS = 130L
        private const val MULTI_TAP_WINDOW_MS = 295L
        private const val OLED_SHIFT_INTERVAL_MS = 60_000L
        private const val AUTOMATION_TICK_MS = 1_500L
    }
}
