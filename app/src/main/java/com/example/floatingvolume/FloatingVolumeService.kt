package com.example.floatingvolume

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.database.ContentObserver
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
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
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
import android.view.animation.DecelerateInterpolator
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
import java.util.concurrent.Executors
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
    private var miniSliderLayoutParams: WindowManager.LayoutParams? = null
    private var syncMiniSliderCallback: (() -> Unit)? = null
    private var repositionMiniSliderCallback: (() -> Unit)? = null
    private var deviceBannerView: LinearLayout? = null
    private var deviceBannerLayoutParams: WindowManager.LayoutParams? = null
    private var brightnessFloatingView: FrameLayout? = null
    private var secondaryFloatingView: FrameLayout? = null
    private lateinit var secondaryLayoutParams: WindowManager.LayoutParams
    private var secondaryDrawable = GradientDrawable()
    private var extraDimOverlayView: View? = null
    private var smartScreenshotController: SmartScreenshotController? = null
    private var aiAgentController: LocalAiAgentController? = null
    private var thermalStatusListener: Any? = null
    private var isSmartCaptureHidingOverlays: Boolean = false
    private val appLockShieldListener: (Boolean) -> Unit = { _ ->
        mainHandler.post {
            if (isInstanceRunning) {
                updateOverlayVisibilityState()
            }
        }
    }
    private val captureHideListener: (Boolean) -> Unit = { _ ->
        mainHandler.post {
            if (isInstanceRunning) {
                updateOverlayVisibilityState()
            }
        }
    }
    private var drawerTab: String = "vol"
    private var sleepFadeInitialVol: Int? = null
    private var sleepFadeStream: Int? = null
    private var fineScrubMode = false
    private var fineScrubStartX = 0f
    private var lastDetentMilestone = -1
    private var sleepShakeListener: SensorEventListener? = null
    private var lastShakeExtendMs = 0L
    private var lastClipSearchQuery = ""
    private var lastAppliedScheduleId = ""
    private var preSchedulePresetId = ""
    private var volumeContentObserver: ContentObserver? = null
    private lateinit var layoutParams: WindowManager.LayoutParams
    private lateinit var brightnessLayoutParams: WindowManager.LayoutParams
    private val overlayDrawable = GradientDrawable()
    private val brightnessDrawable = GradientDrawable()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val clipboardIoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VolumeClipboardVaultIo").apply { isDaemon = true }
    }
    private val ragStore by lazy { AsmChatRagStore(applicationContext) }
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
    private val lastObservedVolByStream = mutableMapOf<Int, Int>()
    private val internalVolSuppressUntilMs = mutableMapOf<Int, Long>()
    private val trackedHistoryStreams = intArrayOf(
        AudioManager.STREAM_MUSIC,
        AudioManager.STREAM_RING,
        AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_ALARM,
        AudioManager.STREAM_VOICE_CALL
    )
    private val preMuteVolumes = mutableMapOf<Int, Int>()
    private val multiAppVolumeRestore = CoreVolumeStateHelper.MultiAppVolumeRestoreMap()
    private var preAppSavedStream: Int? = null
    private var preAppSavedVolume: Int? = null
    private var preAppRestoreOnExit = false
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var activeBtEqHeld: Boolean = false
    private var activeBtRuleId: String? = null
    private var preBtSavedStream: Int? = null
    private var preBtSavedVolume: Int? = null
    private var preBtRestoreOnDisconnect: Boolean = false
    private var lastConnectedBtAddress: String = ""
    private var lastConnectedBtName: String = ""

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
    private var lastDndActive = false
    private var lastForegroundPackage = ""
    private var lastFullscreenDetected = false
    private var receiversRegistered = false
    private var writeSettingsPromptedThisSession = false
    @Volatile private var lastDndWarningMs = 0L
    @Volatile private var lastFixedVolumeHintMs = 0L
    private var lastForegroundMatchedRule = false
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
            if (!prefs.getBoolean(KEY_OLED_PIXEL_SHIFT, true)) {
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
            HeadphoneSafetyGuard.tickSession(this@FloatingVolumeService, prefs, audioManager)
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
                syncSleepShakeSensor(false)
                return
            }
            val remMs = endMs - System.currentTimeMillis()
            if (remMs <= 0L) {
                prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, 0L).apply()
                val restoreStream = sleepFadeStream ?: AudioManager.STREAM_MUSIC
                val restoreVol = sleepFadeInitialVol
                sleepFadeInitialVol = null
                sleepFadeStream = null
                syncSleepShakeSensor(false)
                val endAction = prefs.getString(KEY_SLEEP_TIMER_END_ACTION, "pause") ?: "pause"
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "Sleep timer finished — media paused")
                if (endAction == "mute_pause") {
                    safeSetStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                } else {
                    if (restoreVol != null && restoreVol > 0) {
                        mainHandler.postDelayed({
                            safeSetStreamVolume(restoreStream, restoreVol, 0)
                        }, 600L)
                    }
                    if (endAction == "pause_lock") {
                        FloatingAccessibilityService.performNavAction(this@FloatingVolumeService, ACTION_ID_LOCK_SCREEN)
                    }
                }
                refreshPercentBadge()
                handleGlyphView?.invalidate()
                syncMiniSliderCallback?.invoke()
                refreshForegroundNotification()
                requestTileRefresh()
                return
            }
            syncSleepShakeSensor(prefs.getBoolean(KEY_SLEEP_TIMER_SHAKE_EXTEND, false))
            if (remMs <= 15_000L && prefs.getBoolean(KEY_SLEEP_TIMER_FADE_AUDIO, true)) {
                val fadeStream = AudioManager.STREAM_MUSIC
                if (sleepFadeInitialVol == null || sleepFadeStream != fadeStream) {
                    sleepFadeStream = fadeStream
                    sleepFadeInitialVol = audioManager.getStreamVolume(fadeStream)
                }
                val initVol = sleepFadeInitialVol ?: 0
                if (initVol > 0) {
                    val linear = (remMs.toFloat() / 15_000f).coerceIn(0f, 1f)
                    val curve = prefs.getString(KEY_SLEEP_TIMER_FADE_CURVE, "linear") ?: "linear"
                    val ratio = if (curve == "exponential") linear * linear else linear
                    val target = (initVol * ratio).roundToInt().coerceIn(0, initVol)
                    val prevVol = audioManager.getStreamVolume(fadeStream)
                    if (prevVol != target) {
                        safeSetStreamVolume(fadeStream, target, 0)
                        val actual = audioManager.getStreamVolume(fadeStream)
                        recordTrackedVolumeHistory(fadeStream, prevVol, actual, "Sleep Timer")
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
                    val changedStream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                    if (changedStream == -1 || changedStream == AudioManager.STREAM_MUSIC) {
                        val capRes = HeadphoneSafetyGuard.enforceCeilingIfHeadphones(
                            context = this@FloatingVolumeService,
                            prefs = prefs,
                            audioManager = audioManager,
                            stream = AudioManager.STREAM_MUSIC,
                            showToast = true
                        )
                        if (capRes.clamped) {
                            recordTrackedVolumeHistory(
                                AudioManager.STREAM_MUSIC,
                                capRes.oldVol,
                                capRes.newVol,
                                "Headphone Guard",
                                "Ceiling ${HeadphoneSafetyGuard.getCeilingPct(prefs)}%"
                            )
                        }
                    }
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val pendingRecords = mutableListOf<Triple<Int, Int, Int>>()
                    trackedHistoryStreams.forEach { s ->
                        if (changedStream == -1 || s == changedStream) {
                            val cur = audioManager.getStreamVolume(s)
                            val prev = lastObservedVolByStream[s]
                            if (prev != null && prev != cur && nowElapsed > (internalVolSuppressUntilMs[s] ?: 0L)) {
                                pendingRecords.add(Triple(s, prev, cur))
                            }
                            lastObservedVolByStream[s] = cur
                        }
                    }
                    if (pendingRecords.isNotEmpty()) {
                        clipboardIoExecutor.execute {
                            pendingRecords.forEach { (s, prev, cur) ->
                                val maxV = audioManager.getStreamMaxVolume(s).coerceAtLeast(1)
                                VolumeHistoryStore.record(
                                    context = this@FloatingVolumeService,
                                    stream = s,
                                    oldVol = prev,
                                    newVol = cur,
                                    maxVol = maxV,
                                    source = "System / Key"
                                )
                            }
                        }
                    }
                    refreshPercentBadge()
                    handleGlyphView?.invalidate()
                    syncMiniSliderCallback?.invoke()
                    refreshForegroundNotification()
                }
                Intent.ACTION_HEADSET_PLUG -> {
                    scheduleAudioDeviceCheck(forceApplyOnEnable = false)
                }
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> {
                    val guardOn = prefs.getBoolean(KEY_UNPLUG_MUTE_GUARD, false)
                    val curMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val isMuted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
                    if (CoreVolumeStateHelper.shouldTriggerUnplugMuteGuard(guardOn, curMusic, isMuted)) {
                        preMuteVolumes[AudioManager.STREAM_MUSIC] = curMusic
                        persistPreMuteVolumes()
                        safeAdjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                        recordTrackedVolumeHistory(AudioManager.STREAM_MUSIC, curMusic, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC), "Unplug Guard")
                        refreshPercentBadge()
                        handleGlyphView?.invalidate()
                        syncMiniSliderCallback?.invoke()
                        refreshForegroundNotification()
                        Toast.makeText(this@FloatingVolumeService, "Audio unplugged · Media muted", Toast.LENGTH_SHORT).show()
                    }
                    scheduleAudioDeviceCheck(forceApplyOnEnable = false)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    AppLockManager.clearDuressSession()
                    updateOverlayVisibilityState()
                    aiAgentController?.onScreenInteractiveChanged(false)
                }
                Intent.ACTION_SCREEN_ON -> {
                    aiAgentController?.onScreenInteractiveChanged(true)
                }
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    syncSystemDndState()
                }
            }
        }
    }

    // Android 14+: com.android.bluetooth runs in its own privileged UID so BLUETOOTH_* requires RECEIVER_EXPORTED
    private val bluetoothEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    scheduleAudioDeviceCheck(forceApplyOnEnable = false)
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (dev != null) {
                        lastConnectedBtAddress = try { dev.address ?: "" } catch (_: Exception) { "" }
                        lastConnectedBtName = readBluetoothDeviceNameSafe(dev)
                    }
                    scheduleAudioDeviceCheck(forceApplyOnEnable = false)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val discAddr = try { dev?.address ?: "" } catch (_: Exception) { "" }
                    val matchesActive = lastConnectedBtAddress.isEmpty() || discAddr.isEmpty() ||
                        discAddr.equals(lastConnectedBtAddress, ignoreCase = true)
                    if (matchesActive) {
                        lastConnectedBtAddress = ""
                        lastConnectedBtName = ""
                        val ov = ScheduleRuleEngine.getTempOverrideStatus(prefs)
                        if (ov.active && ov.untilBtDisconnect) {
                            ScheduleRuleEngine.clearTempOverride(prefs)
                        }
                    }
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
        } catch (_: IllegalArgumentException) {
            // View detached concurrently
        } catch (_: WindowManager.BadTokenException) {
            // Window token invalidated
        } catch (_: Exception) {
            // Defensive guard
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
        prefs = openCanonicalPrefs(this)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        startAsForegroundService()
        if (!Settings.canDrawOverlays(this)) {
            isInstanceRunning = false
            prefs.edit().putBoolean(KEY_IS_SERVICE_RUNNING, false).apply()
            requestTileRefresh()
            runCatching { notificationManager.cancel(NOTIFICATION_ID) }
            stopSelf()
            return
        }

        isInstanceRunning = true
        prefs.edit().putBoolean(KEY_IS_SERVICE_RUNNING, true).apply()
        requestTileRefresh()

        preMuteVolumes.clear()
        preMuteVolumes.putAll(CoreVolumeStateHelper.parsePreMuteVolumes(prefs.getString(KEY_PRE_MUTE_VOLUMES, "")))
        seedObservedStreamVolumes()
        createFullscreenSentinel()
        createFloatingOverlay()
        enforceActiveStreamMaxCap()
        syncBrightnessOverlay()
        syncDualSecondaryOverlay()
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
        val ssc = smartScreenshotController ?: SmartScreenshotController(
            context = this,
            windowManager = windowManager,
            prefs = prefs,
            onHideServiceOverlays = {},
            onEnsureMediaProjectionForeground = { false },
            onProjectionSessionStateChanged = {}
        ).also { smartScreenshotController = it }
        aiAgentController = LocalAiAgentController(
            context = this,
            windowManager = windowManager,
            prefs = prefs,
            screenshotController = ssc,
            onRequestHideAllOverlays = { hide ->
                isSmartCaptureHidingOverlays = hide
                updateOverlayVisibilityState()
            }
        )
        // Wave 3 (#17): Ping-pong-free shared sleep-tuck & wake sync between both orbs
        smartScreenshotController?.onOrbUserInteraction = {
            aiAgentController?.notifyUserInteraction(fromSync = true)
        }
        smartScreenshotController?.onOrbSleepStateChanged = { sleeping ->
            aiAgentController?.setSharedSleepState(sleeping, fromSync = true)
        }
        aiAgentController?.onOrbUserInteraction = {
            smartScreenshotController?.notifyUserInteraction(fromSync = true)
        }
        aiAgentController?.onOrbSleepStateChanged = { sleeping ->
            smartScreenshotController?.setSharedSleepState(sleeping, fromSync = true)
        }
        val initialDark = prefs.getBoolean(KEY_DARK_THEME, true)
        smartScreenshotController?.applyThemePalette(initialDark)
        aiAgentController?.applyThemePalette(initialDark)
        aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
        DeviceAppLockOverlay.addShieldVisibilityListener(appLockShieldListener)
        OverlayCoordinator.addCaptureHideListener(captureHideListener)
        syncSleepTimerLoop()
        syncOledShiftState()
        scheduleAutoDim()

        displayManager.registerDisplayListener(displayListener, mainHandler)
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        prefs.registerOnSharedPreferenceChangeListener(this)

        val sysFilter = IntentFilter().apply {
            addAction(VOLUME_CHANGED_ACTION)
            addAction(Intent.ACTION_HEADSET_PLUG)
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        }
        ContextCompat.registerReceiver(this, systemEventReceiver, sysFilter, ContextCompat.RECEIVER_NOT_EXPORTED)

        val btFilter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, bluetoothEventReceiver, btFilter, ContextCompat.RECEIVER_EXPORTED)
        // Supplement hidden VOLUME_CHANGED_ACTION OEM broadcast with a lifecycle-paired ContentObserver
        val volObserver = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                if (!isInstanceRunning) return
                refreshPercentBadge()
                handleGlyphView?.invalidate()
                syncMiniSliderCallback?.invoke()
            }
        }
        runCatching {
            contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, volObserver)
            volumeContentObserver = volObserver
        }
        receiversRegistered = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    val warm = status >= PowerManager.THERMAL_STATUS_MODERATE
                    AsmModelOrchestrator.getInstance(applicationContext).setThermalCoolMode(warm)
                }
                powerManager.addThermalStatusListener(listener)
                thermalStatusListener = listener
            }
        }

        lastHeadphoneConnected = null
        scheduleAudioDeviceCheck(forceApplyOnEnable = true)
        syncSystemDndState()
        mainHandler.post(automationRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isInstanceRunning || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        BootRecoveryState.clearBootBlock(prefs)
        when (intent?.action) {
            ACTION_VOL_UP -> {
                wakeFromIdleAndScheduleDim()
                adjustVolumeByStep(1)
            }
            ACTION_VOL_DOWN -> {
                wakeFromIdleAndScheduleDim()
                adjustVolumeByStep(-1)
            }
            ACTION_CYCLE_PRESET -> {
                wakeFromIdleAndScheduleDim()
                cycleNextPresetFromNotification()
            }
            ACTION_TOGGLE_MUTE -> {
                wakeFromIdleAndScheduleDim()
                toggleMuteSelectedStream()
                refreshForegroundNotification()
            }
            ACTION_TOGGLE_LOCK -> {
                val nextLocked = !isPositionLocked()
                prefs.edit().putBoolean(KEY_POSITION_LOCKED, nextLocked).apply()
                refreshForegroundNotification()
            }
            ACTION_UNDO_VOLUME -> {
                wakeFromIdleAndScheduleDim()
                performQuickUndoVolume()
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
                ExtraDimActions.toggle(this)
                syncExtraDimOverlay()
                syncMiniSliderCallback?.invoke()
                requestTileRefresh()
            }
            ACTION_TOGGLE_TORCH -> {
                wakeFromIdleAndScheduleDim()
                toggleTorch()
            }
            ACTION_START_SLEEP_TIMER -> {
                if (intent.hasExtra("target_end_ms")) {
                    syncSleepTimerLoop()
                    requestTileRefresh()
                } else {
                    startOrExtendSleepTimer()
                }
            }
            ACTION_EXTEND_SLEEP_TIMER_15M -> {
                if (intent.hasExtra("target_end_ms")) {
                    syncSleepTimerLoop()
                    requestTileRefresh()
                } else {
                    extendSleepTimer15m()
                }
            }
            ACTION_CANCEL_SLEEP_TIMER -> {
                cancelSleepTimer()
            }
            ACTION_HEADPHONE_LOWER_TO_CEILING -> {
                val capRes = HeadphoneSafetyGuard.enforceCeilingIfHeadphones(
                    context = this,
                    prefs = prefs,
                    audioManager = audioManager,
                    stream = AudioManager.STREAM_MUSIC,
                    showToast = false
                )
                if (capRes.clamped) {
                    recordTrackedVolumeHistory(
                        AudioManager.STREAM_MUSIC,
                        capRes.oldVol,
                        capRes.newVol,
                        "Headphone Guard",
                        "Break action ${HeadphoneSafetyGuard.getCeilingPct(prefs)}%"
                    )
                }
                runCatching { notificationManager.cancel(HeadphoneSafetyGuard.NOTIFICATION_ID) }
                refreshPercentBadge()
                handleGlyphView?.invalidate()
                syncMiniSliderCallback?.invoke()
                refreshForegroundNotification()
                Toast.makeText(
                    this,
                    "Media lowered to ${HeadphoneSafetyGuard.getCeilingPct(prefs)}%",
                    Toast.LENGTH_SHORT
                ).show()
            }
            ACTION_HEADPHONE_SNOOZE_REMINDER -> {
                HeadphoneSafetyGuard.snoozeReminder30m(this)
                Toast.makeText(this, "Listening reminder snoozed 30m", Toast.LENGTH_SHORT).show()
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
            ACTION_APPLY_AI_TOOL -> {
                handleConfirmedAiToolIntent(intent)
            }
            ACTION_REVERT_AI_TOOL -> {
                handleRevertAiToolIntent(intent)
            }
            ACTION_HOST_APP_FOREGROUND -> {
                val inApp = intent.getBooleanExtra(EXTRA_IN_APP_FOREGROUND, false)
                isHostAppForeground = inApp
                hostForegroundTempWoken = false
                applyAppearanceFromPrefs(addIfMissing = false)
                applyBrightnessAppearance()
                aiAgentController?.setHostAppForeground(inApp)
            }
            ACTION_RESTART_OVERLAY -> {
                val isDark = prefs.getBoolean(KEY_DARK_THEME, true)
                prefs.edit()
                    .putBoolean(KEY_USER_WANTED_SERVICE_RUNNING, true)
                    .putInt(KEY_USER_WANTED_BOOT_COUNT, readDeviceBootCount(this))
                    .apply()
                dismissMiniSlider()
                dismissDeviceBanner()
                applyAppearanceFromPrefs(addIfMissing = true)
                applyBrightnessAppearance()
                syncBrightnessOverlay()
                syncExtraDimOverlay()
                smartScreenshotController?.applyThemePalette(isDark)
                smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
                aiAgentController?.applyThemePalette(isDark)
                aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
                handleOrientationCheck(showNotice = false)
                scheduleAutoDim()
                refreshForegroundNotification()
                Toast.makeText(this, "Floating overlay restarted", Toast.LENGTH_SHORT).show()
            }
            ACTION_REFRESH_APPEARANCE -> {
                val isDark = prefs.getBoolean(KEY_DARK_THEME, true)
                enforceActiveStreamMaxCap()
                applyAppearanceFromPrefs()
                applyBrightnessAppearance()
                syncBrightnessOverlay()
                syncDualSecondaryOverlay()
                syncExtraDimOverlay()
                smartScreenshotController?.applyThemePalette(isDark)
                smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
                aiAgentController?.applyThemePalette(isDark)
                aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
                aiAgentController?.refreshLivePreferences()
                if (miniSliderView != null) {
                    showMiniSlider(drawerTab)
                }
                syncSleepTimerLoop()
                syncOledShiftState()
                scheduleAutoDim()
                refreshForegroundNotification()
            }
            else -> {
                val isDark = prefs.getBoolean(KEY_DARK_THEME, true)
                enforceActiveStreamMaxCap()
                applyAppearanceFromPrefs()
                syncBrightnessOverlay()
                syncDualSecondaryOverlay()
                syncExtraDimOverlay()
                smartScreenshotController?.applyThemePalette(isDark)
                smartScreenshotController?.syncOrbVisibility(isOverlayCurrentlyHidden())
                aiAgentController?.applyThemePalette(isDark)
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
        restorePreBtVolumeIfNeeded()
        activeBtEqHeld = false
        releaseHardwareEq(force = true)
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
            try { unregisterReceiver(bluetoothEventReceiver) } catch (_: Exception) {}
            volumeContentObserver?.let { obs ->
                runCatching { contentResolver.unregisterContentObserver(obs) }
                volumeContentObserver = null
            }
        }
        runCatching { clipboardIoExecutor.shutdownNow() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (thermalStatusListener as? PowerManager.OnThermalStatusChangedListener)?.let { listener ->
                runCatching { powerManager.removeThermalStatusListener(listener) }
            }
            thermalStatusListener = null
        }

        prefs.edit().putBoolean(KEY_IS_SERVICE_RUNNING, false).apply()
        requestTileRefresh()

        dismissMiniSlider()
        dismissDeviceBanner()
        syncSleepShakeSensor(false)
        removeDualSecondaryOverlay()
        removeBrightnessOverlay()
        removeExtraDimOverlay()
        DeviceAppLockOverlay.removeShieldVisibilityListener(appLockShieldListener)
        OverlayCoordinator.removeCaptureHideListener(captureHideListener)
        FeedMemoryCatcher.destroy()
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
        val decision = MemoryPressureAndroidHelper.evaluate(this, level)
        if (decision.trimIconCache) {
            runCatching { FerriteAppIconCache.onTrimMemory(level) }
        }
        if (decision.pruneStaging || TrimMemoryCompat.shouldTrimBackgroundCaches(level)) {
            runCatching { ZArchiverController.pruneStagingDirs(this, forceAll = false) }
            aiAgentController?.onLowMemoryTrim()
        }
        if (decision.unloadHeavyModels || TrimMemoryCompat.shouldTrimBackgroundCaches(level)) {
            AsmModelOrchestrator.getInstance(this).onTrimMemory(level)
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            KEY_DARK_THEME -> {
                val isDark = prefs.getBoolean(KEY_DARK_THEME, true)
                smartScreenshotController?.applyThemePalette(isDark)
                aiAgentController?.applyThemePalette(isDark)
                if (miniSliderView != null) {
                    showMiniSlider(drawerTab)
                }
            }
            KEY_WIDTH_DP, KEY_HEIGHT_DP, KEY_TRANSPARENCY_PCT, KEY_OVERLAY_COLOR, KEY_DISPLAY_MODE, KEY_HANDLE_ICON_STYLE, KEY_AUDIO_STREAM -> {
                if (key == KEY_AUDIO_STREAM) {
                    enforceActiveStreamMaxCap()
                }
                scheduleCoalescedAppearanceSync()
                if (key == KEY_AUDIO_STREAM) {
                    refreshForegroundNotification()
                }
            }
            KEY_PRESET_APPLY_SEQ -> {
                enforceActiveStreamMaxCap()
                scheduleCoalescedAppearanceSync()
                wakeFromIdleAndScheduleDim()
                applyFullscreenState(lastFullscreenDetected)
                refreshForegroundNotification()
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
            KEY_EDGE_HANDLE_ENABLED -> {
                updateOverlayVisibilityState()
            }
            KEY_CUSTOM_PANEL_ENABLED -> {
                if (!prefs.getBoolean(KEY_CUSTOM_PANEL_ENABLED, true)) {
                    dismissMiniSlider()
                }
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
            KEY_CLIPBOARD_VAULT_ENABLED -> {
                if (miniSliderView != null) {
                    showMiniSlider(drawerTab)
                }
            }
            KEY_CLIPBOARD_VAULT_JSON -> {
                syncMiniSliderCallback?.invoke()
            }
            KEY_EQ_ENABLED, KEY_EQ_PRESET_ID, KEY_EQ_BANDS_CSV, KEY_EQ_BASS_BOOST_PCT -> {
                val eqOn = prefs.getBoolean(KEY_EQ_ENABLED, DEFAULT_EQ_ENABLED)
                if (eqOn && (activeBtEqHeld || (miniSliderView != null && drawerTab == "eq"))) {
                    ensureHardwareEqAttached()
                    applyEqSettingsToHardware()
                } else if (!eqOn) {
                    activeBtEqHeld = false
                    releaseHardwareEq(force = true)
                }
                syncMiniSliderCallback?.invoke()
            }
            KEY_EXTRA_DIM_ENABLED, KEY_EXTRA_DIM_OPACITY_PCT, KEY_EXTRA_DIM_WARMTH_PCT -> {
                syncExtraDimOverlay()
                syncMiniSliderCallback?.invoke()
                if (key == KEY_EXTRA_DIM_ENABLED) {
                    requestTileRefresh()
                }
            }
            KEY_SLEEP_TIMER_END_MS -> {
                syncSleepTimerLoop()
                syncMiniSliderCallback?.invoke()
                requestTileRefresh()
            }
            KEY_FLASHLIGHT_ON -> {
                syncMiniSliderCallback?.invoke()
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
            KEY_DND_SYNC_ENABLED, KEY_DND_PRESET_ID -> {
                syncSystemDndState()
            }
            KEY_AUDIO_DEVICE_MODE, KEY_HEADPHONE_PRESET_ID, KEY_SPEAKER_PRESET_ID,
            KEY_BT_DEVICE_RULES_ENABLED, KEY_BT_DEVICE_RULES_JSON -> {
                val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
                val btRulesOn = prefs.getBoolean(KEY_BT_DEVICE_RULES_ENABLED, DEFAULT_BT_DEVICE_RULES_ENABLED)
                if (mode == DEVICE_MODE_AUTO || btRulesOn) {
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
            LocalAiAgentController.KEY_AI_ORB_SKIN,
            LocalAiAgentController.KEY_AI_ORB_COLOR_MODE,
            LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE,
            LocalAiAgentController.KEY_AI_ORB_REACTIVITY,
            LocalAiAgentController.KEY_AI_ORB_AUTO_FADE,
            LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN,
            LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT -> {
                aiAgentController?.syncVisibility(isOverlayCurrentlyHidden())
                aiAgentController?.refreshLivePreferences()
            }
            LocalAiAgentController.KEY_SEARCH_PROVIDER,
            LocalAiAgentController.KEY_CIRCLE_TO_SEARCH_DEFAULT,
            LocalAiAgentController.KEY_AI_TAP_MODE,
            LocalAiAgentController.KEY_AUTO_SPEAK_SUMMARY,
            SlimeEvolutionManager.KEY_ACTIVE_FORM,
            SlimeEvolutionManager.KEY_UNLOCK_ALL,
            SlimeEvolutionManager.KEY_POKE_QUIPS_ENABLED -> {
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
            FeedMemoryCatcher.onConfigurationChanged(this)
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    private fun readBluetoothDeviceNameSafe(device: BluetoothDevice): String {
        if (!hasBluetoothConnectPermission()) return ""
        return try {
            device.name ?: ""
        } catch (_: SecurityException) {
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun eqBandsCsvForPreset(presetId: String): String {
        return when (presetId) {
            "bass" -> "6,4,0,1,2"
            "vocal" -> "-2,1,5,4,1"
            "treble" -> "0,0,2,5,7"
            "flat" -> "0,0,0,0,0"
            else -> prefs.getString(KEY_EQ_BANDS_CSV, DEFAULT_EQ_BANDS_CSV) ?: DEFAULT_EQ_BANDS_CSV
        }
    }

    private fun parseEqBandsDb(csv: String?): IntArray {
        val parts = (csv ?: DEFAULT_EQ_BANDS_CSV).split(",")
        val result = IntArray(5) { 0 }
        for (i in 0 until 5) {
            result[i] = parts.getOrNull(i)?.trim()?.toIntOrNull()?.coerceIn(-12, 12) ?: 0
        }
        return result
    }

    private fun ensureHardwareEqAttached() {
        val eqOn = prefs.getBoolean(KEY_EQ_ENABLED, DEFAULT_EQ_ENABLED)
        if (!eqOn) return
        if (equalizer == null) {
            try {
                equalizer = Equalizer(0, 0).apply { enabled = true }
            } catch (_: Exception) {
                equalizer = null
            }
        }
        if (bassBoost == null) {
            try {
                bassBoost = BassBoost(0, 0).apply { enabled = true }
            } catch (_: Exception) {
                bassBoost = null
            }
        }
        applyEqSettingsToHardware()
    }

    private fun applyEqSettingsToHardware() {
        val eqOn = prefs.getBoolean(KEY_EQ_ENABLED, DEFAULT_EQ_ENABLED)
        val bandsDb = parseEqBandsDb(prefs.getString(KEY_EQ_BANDS_CSV, DEFAULT_EQ_BANDS_CSV))
        val bassPct = prefs.getInt(KEY_EQ_BASS_BOOST_PCT, DEFAULT_EQ_BASS_BOOST_PCT).coerceIn(0, 100)

        try {
            equalizer?.let { eq ->
                eq.enabled = eqOn
                if (eqOn) {
                    val range = eq.bandLevelRange
                    val minMb = range.getOrNull(0)?.toInt() ?: -1500
                    val maxMb = range.getOrNull(1)?.toInt() ?: 1500
                    val numBands = eq.numberOfBands.toInt().coerceAtLeast(1)
                    for (b in 0 until numBands) {
                        val mappedIdx = if (numBands == 1) 0 else ((b * 4f) / (numBands - 1).toFloat()).roundToInt().coerceIn(0, 4)
                        val targetMb = (bandsDb[mappedIdx] * 100).coerceIn(minMb, maxMb)
                        eq.setBandLevel(b.toShort(), targetMb.toShort())
                    }
                }
            }
        } catch (_: Exception) {}

        try {
            bassBoost?.let { bb ->
                bb.enabled = eqOn && bassPct > 0
                if (eqOn && bb.strengthSupported) {
                    bb.setStrength((bassPct * 10).coerceIn(0, 1000).toShort())
                }
            }
        } catch (_: Exception) {}
    }

    private fun releaseHardwareEq(force: Boolean = false) {
        if (!force && (activeBtEqHeld || (miniSliderView != null && drawerTab == "eq"))) {
            return
        }
        try {
            equalizer?.enabled = false
            equalizer?.release()
        } catch (_: Exception) {}
        equalizer = null
        try {
            bassBoost?.enabled = false
            bassBoost?.release()
        } catch (_: Exception) {}
        bassBoost = null
    }

    private fun findConnectedBluetoothAudioDevices(): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        var anyBtActive = false
        for (dev in devices) {
            val isBt = dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                    ))
            if (isBt) {
                anyBtActive = true
                val prodName = dev.productName?.toString()?.trim().orEmpty()
                val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    dev.address.trim()
                } else {
                    ""
                }
                if (addr.isNotEmpty() || prodName.isNotEmpty()) {
                    list.add(addr to prodName)
                }
            }
        }
        if (anyBtActive && (lastConnectedBtAddress.isNotEmpty() || lastConnectedBtName.isNotEmpty())) {
            list.add(lastConnectedBtAddress to lastConnectedBtName)
        }
        return list
    }

    private fun findMatchingBtDeviceRule(connectedBt: List<Pair<String, String>>): JSONObject? {
        if (connectedBt.isEmpty()) return null
        val raw = prefs.getString(KEY_BT_DEVICE_RULES_JSON, null)
        val arr = try {
            if (raw.isNullOrBlank()) buildDefaultBtDeviceRulesFallback() else JSONArray(raw)
        } catch (_: Exception) {
            buildDefaultBtDeviceRulesFallback()
        }
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (!obj.optBoolean("enabled", true)) continue
            val ruleAddr = obj.optString("deviceAddress", "").trim()
            val ruleName = obj.optString("deviceName", "").trim()
            val matched = connectedBt.any { (addr, name) ->
                (ruleAddr.isNotEmpty() && addr.equals(ruleAddr, ignoreCase = true)) ||
                    (ruleName.isNotEmpty() && name.isNotEmpty() &&
                        (name.contains(ruleName, ignoreCase = true) || ruleName.contains(name, ignoreCase = true)))
            }
            if (matched) return obj
        }
        return null
    }

    private fun restorePreBtVolumeIfNeeded() {
        val savedStream = preBtSavedStream ?: return
        val savedVol = preBtSavedVolume
        val shouldRestore = preBtRestoreOnDisconnect
        preBtSavedStream = null
        preBtSavedVolume = null
        preBtRestoreOnDisconnect = false
        if (shouldRestore && savedVol != null) {
            val maxAllowed = getMaxAllowedVolume(savedStream)
            safeSetStreamVolume(savedStream, savedVol.coerceIn(0, maxAllowed), 0)
            refreshPercentBadge()
            handleGlyphView?.invalidate()
            syncMiniSliderCallback?.invoke()
            refreshForegroundNotification()
        }
    }

    private fun applyTargetVolumeForBtRule(targetVolPct: Int, restoreOnDisconnect: Boolean, streamOverride: Int? = null) {
        if (targetVolPct !in 0..100) return
        if (CoreVolumeStateHelper.shouldSuppressBtAutoRuleForCallMode(audioManager.mode)) return
        val s = streamOverride ?: AudioManager.STREAM_MUSIC
        if (preBtSavedStream != null && preBtSavedStream != s) {
            restorePreBtVolumeIfNeeded()
        }
        if (preBtSavedStream == null) {
            preBtSavedStream = s
            preBtSavedVolume = audioManager.getStreamVolume(s)
            preBtRestoreOnDisconnect = restoreOnDisconnect
        } else {
            preBtRestoreOnDisconnect = preBtRestoreOnDisconnect || restoreOnDisconnect
        }
        val curVolBeforeBt = audioManager.getStreamVolume(s)
        val maxV = audioManager.getStreamMaxVolume(s).coerceAtLeast(1)
        val maxAllowed = getMaxAllowedVolume(s)
        val targetLevel = ((targetVolPct / 100f) * maxV).roundToInt().coerceIn(0, maxAllowed)
        if (targetLevel != curVolBeforeBt) {
            recordVolumeUndoSnapshot(s, curVolBeforeBt, "Bluetooth rule")
        }
        safeSetStreamVolume(s, targetLevel, 0)
        val actualBtVol = audioManager.getStreamVolume(s)
        val activeBtName = prefs.getString(KEY_ACTIVE_BT_RULE_NAME, "") ?: ""
        recordTrackedVolumeHistory(s, curVolBeforeBt, actualBtVol, "Bluetooth Rule", activeBtName)
        refreshPercentBadge()
        handleGlyphView?.invalidate()
        syncMiniSliderCallback?.invoke()
        refreshForegroundNotification()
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
        enforceActiveStreamMaxCap()

        // Check Per-Device Bluetooth Rules (#3) cleanup when disconnected or disabled
        val btRulesEnabled = prefs.getBoolean(KEY_BT_DEVICE_RULES_ENABLED, DEFAULT_BT_DEVICE_RULES_ENABLED)
        val connectedBt = if (btRulesEnabled) findConnectedBluetoothAudioDevices() else emptyList()
        val matchedBtRule = if (btRulesEnabled) findMatchingBtDeviceRule(connectedBt) else null
        val matchedBtId = matchedBtRule?.optString("id", "")

        if (activeBtRuleId != null && (!btRulesEnabled || matchedBtRule == null || matchedBtId != activeBtRuleId)) {
            restorePreBtVolumeIfNeeded()
            activeBtRuleId = null
            prefs.edit().remove(KEY_ACTIVE_BT_RULE_NAME).apply()
            if (activeBtEqHeld) {
                activeBtEqHeld = false
                releaseHardwareEq()
            }
        }

        // Priority: Quiet Hours (#1) > Per-App Rule (#2) > Per-Device BT Rule (#3) > Generic Headphone/Speaker (#4)
        if (isQuietHoursCurrentlyActive()) return
        if (prefs.getBoolean(KEY_PER_APP_RULES_ENABLED, false)) {
            val fgPkg = lastForegroundPackage.ifEmpty { queryForegroundAppPackage() ?: "" }
            if (!getMatchedPerAppRulePresetId(fgPkg).isNullOrEmpty()) return
        }

        if (btRulesEnabled && matchedBtRule != null && !matchedBtId.isNullOrEmpty()) {
            if (activeBtRuleId != matchedBtId || forceApplyOnEnable) {
                val devName = matchedBtRule.optString("deviceName", "Bluetooth").ifBlank { "Bluetooth" }
                val targetVolPct = matchedBtRule.optInt("targetVolumePct", 55)
                val targetPresetId = matchedBtRule.optString("presetId", "")
                val eqPresetId = matchedBtRule.optString("eqPresetId", "flat")
                val restoreOnDisc = matchedBtRule.optBoolean("restoreOnDisconnect", true)

                activeBtRuleId = matchedBtId
                prefs.edit().putString(KEY_ACTIVE_BT_RULE_NAME, devName).apply()

                findPresetById(targetPresetId)?.let { targetObj ->
                    if (prefs.getString("active_preset_id", "") != targetObj.optString("id")) {
                        applyPresetFromService(targetObj, isManualTap = false)
                    }
                }
                applyTargetVolumeForBtRule(targetVolPct, restoreOnDisc)

                if (eqPresetId != "flat") {
                    val csv = eqBandsCsvForPreset(eqPresetId)
                    prefs.edit()
                        .putBoolean(KEY_EQ_ENABLED, true)
                        .putString(KEY_EQ_PRESET_ID, eqPresetId)
                        .putString(KEY_EQ_BANDS_CSV, csv)
                        .apply()
                    activeBtEqHeld = true
                    ensureHardwareEqAttached()
                    applyEqSettingsToHardware()
                } else if (activeBtEqHeld) {
                    activeBtEqHeld = false
                    releaseHardwareEq()
                }
                if (routeChanged) {
                    Toast.makeText(this, "BT Rule: $devName", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
        if (mode == DEVICE_MODE_OFF) return
        if (!routeChanged && !(forceApplyOnEnable && mode == DEVICE_MODE_AUTO)) return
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
            .putInt(KEY_AUTO_DIM_SEC, obj.optInt("autoDimSeconds", DEFAULT_AUTO_DIM_SEC))
            .putInt(KEY_DIM_OPACITY_PCT, obj.optInt("dimOpacityPct", DEFAULT_DIM_OPACITY_PCT))
            .putInt(KEY_VOLUME_STEP, obj.optInt("volumeStep", 1))
            .putInt(KEY_MAX_VOLUME_LIMIT_PCT, obj.optInt("maxVolumeLimitPct", DEFAULT_MAX_VOLUME_LIMIT_PCT))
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
        val tiles = listOf(
            FloatingVolumeTileService::class.java,
            ExtraDimTileService::class.java,
            SleepTimerTileService::class.java
        )
        tiles.forEach { cls ->
            try {
                TileService.requestListeningState(this, ComponentName(this, cls))
            } catch (_: Exception) {
                // Ignored on restricted OEM builds
            }
        }
        FloatingVolumeWidgetProvider.requestRefresh(this)
        FloatingSleepTimerWidgetProvider.requestRefresh(this)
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
        val edgeSnapEnabled = prefs.getBoolean(KEY_EDGE_SNAP_ENABLED, true)
        val targetX = if (edgeSnapEnabled) {
            getDockedEdgeX(layoutParams.x, currentRootWidthPx())
        } else {
            clampCoordinates(layoutParams.x, layoutParams.y).first
        }

        fun finalizeSnapPosition() {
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

        val startX = layoutParams.x
        if (edgeSnapEnabled && abs(targetX - startX) > dpToPx(6) && view.isAttachedToWindow) {
            ValueAnimator.ofInt(startX, targetX).apply {
                duration = 175L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val v = floatingView ?: return@addUpdateListener
                    if (!v.isAttachedToWindow) return@addUpdateListener
                    layoutParams.x = anim.animatedValue as Int
                    safeUpdateViewLayout(v, layoutParams)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        layoutParams.x = targetX
                        finalizeSnapPosition()
                    }
                })
                start()
            }
        } else {
            layoutParams.x = targetX
            finalizeSnapPosition()
        }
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

    private fun updateForegroundTypeForMediaProjection(includeMediaProjection: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        val notification = buildForegroundNotification(buildNotificationStatusText())
        return try {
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
            true
        } catch (e: Exception) {
            android.util.Log.w("FerriteOverlay", "mediaProjection FGS transition rejected (enable=$includeMediaProjection)", e)
            if (includeMediaProjection) {
                mainHandler.post {
                    Toast.makeText(
                        this,
                        "Screen capture permission denied by Android. Please retry.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "FERRITE Control",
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
            .addAction(0, muteLabel, buildServiceActionPendingIntent(ACTION_TOGGLE_MUTE, 14))
            .addAction(0, lockLabel, buildServiceActionPendingIntent(ACTION_TOGGLE_LOCK, 12))
        if (castActive) {
            builder.addAction(0, "Stop Cast", buildServiceActionPendingIntent(ACTION_STOP_CAPTURE_SESSION, 15))
        } else {
            // Immutable PendingIntent to cleanly rebuild/recover a glitched live overlay from the shade
            builder.addAction(0, "↻ Restart Overlay", buildServiceActionPendingIntent(ACTION_RESTART_OVERLAY, 16))
        }
        return builder.build()
    }

    private fun handleWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val statusHidden = !insets.isVisible(WindowInsets.Type.statusBars())
            applyFullscreenState(statusHidden)
            val sysCutout = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.displayCutout() or WindowInsets.Type.systemBars() or WindowInsets.Type.systemGestures()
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
        return isFullscreenHidden ||
            isProtectedAppHidden ||
            isCustomRuleHidden ||
            isTempPaused() ||
            isSmartCaptureHidingOverlays ||
            OverlayCoordinator.isHiddenForCapture() ||
            DeviceAppLockOverlay.isShieldOrAudioGuardActive() ||
            AppLockManager.isDuressSessionActive()
    }

    private fun isEdgeHandleHidden(): Boolean {
        return isOverlayCurrentlyHidden() || !prefs.getBoolean(KEY_EDGE_HANDLE_ENABLED, true)
    }

    private fun updateOverlayVisibilityState() {
        val hide = isOverlayCurrentlyHidden()
        val handleVis = if (isEdgeHandleHidden()) View.GONE else View.VISIBLE
        val targetVis = if (hide) View.GONE else View.VISIBLE
        if (floatingView?.visibility != handleVis) {
            floatingView?.visibility = handleVis
        }
        if (brightnessFloatingView?.visibility != targetVis) {
            brightnessFloatingView?.visibility = targetVis
        }
        if (secondaryFloatingView?.visibility != targetVis) {
            secondaryFloatingView?.visibility = targetVis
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

    private fun syncDualSecondaryOverlay() {
        val enabled = prefs.getBoolean(KEY_DUAL_HANDLE_ENABLED, false) && prefs.getBoolean(KEY_EDGE_HANDLE_ENABLED, true)
        if (!enabled) {
            removeDualSecondaryOverlay()
            return
        }
        if (secondaryFloatingView == null) {
            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val (screenW, screenH) = getScreenDimensionsPx()
            val wPx = dpToPx(18)
            val hPx = dpToPx(84)
            val onRight = !isOverlayOnRightHalf(layoutParams.x)
            val xPos = if (onRight) (screenW - wPx).coerceAtLeast(0) else 0
            val yPos = (screenH * 0.44f).toInt()
            secondaryLayoutParams = WindowManager.LayoutParams(
                wPx,
                hPx,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = xPos
                y = yPos
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val baseColor = prefs.getInt(KEY_OVERLAY_COLOR, DEFAULT_COLOR)
            val r = dpToPx(10).toFloat()
            secondaryDrawable.shape = GradientDrawable.RECTANGLE
            secondaryDrawable.setColor(Color.argb(180, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor)))
            secondaryDrawable.setStroke(dpToPx(1), Color.argb(200, 255, 255, 255))
            secondaryDrawable.cornerRadii = if (onRight) {
                floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            } else {
                floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            }
            val secView = FrameLayout(this).apply {
                background = secondaryDrawable
                isClickable = true
                visibility = if (isOverlayCurrentlyHidden()) View.GONE else View.VISIBLE
                val dot = TextView(this@FloatingVolumeService).apply {
                    text = "◈"
                    textSize = 10f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                }
                addView(dot, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                setOnClickListener {
                    triggerHapticIfEnabled(this)
                    val binding = prefs.getString(KEY_SECONDARY_HANDLE_BINDING, "panel") ?: "panel"
                    when (binding) {
                        "brightness" -> adjustSystemBrightnessDelta(20)
                        "mute" -> toggleMuteSelectedStream()
                        else -> toggleMiniSlider()
                    }
                }
            }
            secondaryFloatingView = secView
            if (!safeAddView(secView, secondaryLayoutParams)) {
                secondaryFloatingView = null
            }
        }
    }

    private fun removeDualSecondaryOverlay() {
        safeRemoveView(secondaryFloatingView)
        secondaryFloatingView = null
    }

    private fun syncSleepShakeSensor(enable: Boolean) {
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        if (!enable) {
            sleepShakeListener?.let { runCatching { sm.unregisterListener(it) } }
            sleepShakeListener = null
            return
        }
        if (sleepShakeListener != null) return
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val vals = event?.values ?: return
                if (vals.size < 3) return
                val gForce = kotlin.math.sqrt((vals[0] * vals[0] + vals[1] * vals[1] + vals[2] * vals[2]).toDouble()) / 9.81
                if (gForce > 2.1) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastShakeExtendMs > 4000L) {
                        lastShakeExtendMs = now
                        val curEnd = prefs.getLong(KEY_SLEEP_TIMER_END_MS, 0L)
                        if (curEnd > System.currentTimeMillis()) {
                            prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, curEnd + 10 * 60_000L).apply()
                            mainHandler.post {
                                Toast.makeText(this@FloatingVolumeService, "Sleep timer extended +10m", Toast.LENGTH_SHORT).show()
                                syncMiniSliderCallback?.invoke()
                            }
                        }
                    }
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        sleepShakeListener = listener
        runCatching { sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI) }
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
        requestTileRefresh()
        Toast.makeText(this, "Sleep timer started (${mins}m)", Toast.LENGTH_SHORT).show()
    }

    private fun extendSleepTimer15m() {
        val now = System.currentTimeMillis()
        val curEnd = prefs.getLong(KEY_SLEEP_TIMER_END_MS, 0L)
        val (endMs, minsLeft) = VolumeRulesAndStateEvaluator.extendSleepTimerByMinutes(now, curEnd, 15, 240)
        sleepFadeInitialVol = null
        sleepFadeStream = null
        prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, endMs).apply()
        syncSleepTimerLoop()
        requestTileRefresh()
        Toast.makeText(this, "Sleep timer extended (${minsLeft}m left)", Toast.LENGTH_SHORT).show()
    }

    private fun syncSystemDndState() {
        val syncEnabled = prefs.getBoolean(KEY_DND_SYNC_ENABLED, true)
        val filter = runCatching { notificationManager.currentInterruptionFilter }
            .getOrDefault(NotificationManager.INTERRUPTION_FILTER_ALL)
        val dndActive = syncEnabled &&
            filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        if (dndActive && !lastDndActive) {
            if (isQuietHoursCurrentlyActive()) return
            lastDndActive = true
            val targetId = prefs.getString(KEY_DND_PRESET_ID, DEFAULT_QUIET_PRESET_ID) ?: DEFAULT_QUIET_PRESET_ID
            val curId = prefs.getString("active_preset_id", "") ?: ""
            if (curId.isNotEmpty() && curId != targetId) {
                prefs.edit().putString(KEY_DND_PREV_PRESET_ID, curId).apply()
            }
            findPresetById(targetId)?.let { obj ->
                if (prefs.getString("active_preset_id", "") != obj.optString("id")) {
                    applyPresetFromService(obj, isManualTap = false)
                }
            }
        } else if (!dndActive && lastDndActive) {
            lastDndActive = false
            val restoreId = prefs.getString(KEY_DND_PREV_PRESET_ID, "") ?: ""
            prefs.edit().remove(KEY_DND_PREV_PRESET_ID).apply()
            if (restoreId.isNotEmpty() && restoreId != "custom" && !isQuietHoursCurrentlyActive()) {
                findPresetById(restoreId)?.let { applyPresetFromService(it, isManualTap = false) }
            }
        }
    }

    private fun cancelSleepTimer() {
        mainHandler.removeCallbacks(sleepTimerTickRunnable)
        sleepFadeInitialVol = null
        sleepFadeStream = null
        prefs.edit().putLong(KEY_SLEEP_TIMER_END_MS, 0L).apply()
        syncMiniSliderCallback?.invoke()
        requestTileRefresh()
        Toast.makeText(this, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
    }

    private fun handleConfirmedAiToolIntent(intent: Intent) {
        val tool = intent.getStringExtra(EXTRA_AI_TOOL_NAME)?.trim()?.lowercase().orEmpty()
        val arg1 = intent.getStringExtra(EXTRA_AI_TOOL_ARG1)?.trim().orEmpty()
        val arg2 = intent.getStringExtra(EXTRA_AI_TOOL_ARG2)?.trim().orEmpty()
        when (tool) {
            "set_volume" -> {
                val pctStr = intent.getStringExtra("arg_percent")?.trim().orEmpty().ifBlank { arg1 }
                val streamStr = intent.getStringExtra("arg_stream")?.trim().orEmpty().ifBlank { arg2 }
                val pct = pctStr.toIntOrNull()?.coerceIn(0, 100) ?: return
                val stream = when (streamStr.lowercase()) {
                    "ring" -> AudioManager.STREAM_RING
                    "alarm" -> AudioManager.STREAM_ALARM
                    "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
                    "voice" -> AudioManager.STREAM_VOICE_CALL
                    else -> AudioManager.STREAM_MUSIC
                }
                val maxAllowed = getMaxAllowedVolume(stream)
                val target = ((pct / 100f) * audioManager.getStreamMaxVolume(stream).coerceAtLeast(1))
                    .roundToInt()
                    .coerceIn(0, maxAllowed)
                val prevVol = audioManager.getStreamVolume(stream)
                if (!safeSetStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)) return
                val actual = audioManager.getStreamVolume(stream)
                recordTrackedVolumeHistory(stream, prevVol, actual, "AI Agent")
                wakeFromIdleAndScheduleDim()
                syncMiniSliderCallback?.invoke()
            }
            "set_brightness" -> {
                val pctStr = intent.getStringExtra("arg_percent")?.trim().orEmpty().ifBlank { arg1 }
                val pct = pctStr.toIntOrNull()?.coerceIn(5, 100) ?: return
                if (Settings.System.canWrite(this)) {
                    try {
                        Settings.System.putInt(
                            contentResolver,
                            Settings.System.SCREEN_BRIGHTNESS_MODE,
                            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                        )
                        Settings.System.putInt(
                            contentResolver,
                            Settings.System.SCREEN_BRIGHTNESS,
                            ((pct / 100f) * 255f).roundToInt().coerceIn(1, 255)
                        )
                    } catch (_: Exception) {}
                }
            }
            "set_extra_dim" -> {
                val enabledRaw = intent.getStringExtra("arg_enabled")?.trim().orEmpty().ifBlank { arg1 }
                val opacityRaw = intent.getStringExtra("arg_intensity")?.trim().orEmpty().ifBlank { arg2 }
                val enabled = enabledRaw.equals("true", ignoreCase = true) || enabledRaw == "1" || enabledRaw.equals("on", ignoreCase = true)
                val opacity = opacityRaw.toIntOrNull()?.coerceIn(5, 85)
                val ed = prefs.edit().putBoolean(KEY_EXTRA_DIM_ENABLED, enabled)
                if (opacity != null) ed.putInt(KEY_EXTRA_DIM_OPACITY_PCT, opacity)
                ed.apply()
                syncExtraDimOverlay()
                syncMiniSliderCallback?.invoke()
                requestTileRefresh()
            }
            "set_sleep_timer" -> {
                val minsStr = intent.getStringExtra("arg_minutes")?.trim().orEmpty().ifBlank { arg1 }
                val mins = minsStr.toIntOrNull()?.coerceIn(0, 120) ?: 0
                if (mins <= 0) {
                    cancelSleepTimer()
                } else {
                    prefs.edit().putInt(KEY_SLEEP_TIMER_MINUTES, mins).apply()
                    startOrExtendSleepTimer()
                }
            }
            "apply_eq_preset" -> {
                val pid = intent.getStringExtra("arg_preset")?.trim()?.lowercase().orEmpty().ifBlank { arg1.lowercase().ifBlank { "flat" } }
                val bands = when (pid) {
                    "bass" -> "8,5,1,-1,2"
                    "vocal" -> "-2,1,6,5,1"
                    "treble" -> "-1,0,2,6,8"
                    else -> "0,0,0,0,0"
                }
                prefs.edit()
                    .putBoolean(KEY_EQ_ENABLED, true)
                    .putString(KEY_EQ_PRESET_ID, pid)
                    .putString(KEY_EQ_BANDS_CSV, bands)
                    .apply()
                applyEqSettingsToHardware()
                syncMiniSliderCallback?.invoke()
            }
            "apply_handle_preset" -> {
                val targetName = intent.getStringExtra("arg_preset")?.trim()?.lowercase().orEmpty().ifBlank { arg1.lowercase() }
                val raw = prefs.getString(KEY_PRESETS_JSON, null) ?: return
                val arr = try { JSONArray(raw) } catch (_: Exception) { return }
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").lowercase()
                    val name = obj.optString("name", "").lowercase()
                    if (id == targetName || name.contains(targetName)) {
                        applyPresetFromService(obj, isManualTap = true)
                        break
                    }
                }
            }
        }
    }

    private fun handleRevertAiToolIntent(intent: Intent) {
        val changedFields = intent.getStringArrayListExtra(Tier0CommandRouter.EXTRA_CHANGED_FIELDS)
            ?.filter { it.isNotBlank() }
            ?.toSet()
            .orEmpty()
        if (changedFields.isEmpty()) return

        val ed = prefs.edit()
        var touchedExtraDim = false
        var touchedSleep = false
        var touchedEq = false

        if (Tier0CommandRouter.FIELD_EXTRA_DIM in changedFields) {
            val snapDim = intent.getBooleanExtra("snap_extra_dim", false)
            val snapDimOpacity = intent.getIntExtra("snap_extra_dim_opacity", 35).coerceIn(5, 85)
            ed.putBoolean(KEY_EXTRA_DIM_ENABLED, snapDim)
                .putInt(KEY_EXTRA_DIM_OPACITY_PCT, snapDimOpacity)
            touchedExtraDim = true
        }
        if (Tier0CommandRouter.FIELD_SLEEP_TIMER in changedFields) {
            val snapSleepMin = intent.getIntExtra("snap_sleep_min", 15).coerceIn(1, 120)
            val snapSleepEnd = intent.getLongExtra("snap_sleep_end", 0L)
            ed.putInt(KEY_SLEEP_TIMER_MINUTES, snapSleepMin)
                .putLong(KEY_SLEEP_TIMER_END_MS, snapSleepEnd)
            touchedSleep = true
        }
        if (Tier0CommandRouter.FIELD_EQ in changedFields) {
            val snapEq = intent.getStringExtra("snap_eq_preset")?.trim()?.lowercase().orEmpty().ifBlank { "flat" }
            val bands = when (snapEq) {
                "bass" -> "8,5,1,-1,2"
                "vocal" -> "-2,1,6,5,1"
                "treble" -> "-1,0,2,6,8"
                else -> "0,0,0,0,0"
            }
            ed.putString(KEY_EQ_PRESET_ID, snapEq)
                .putString(KEY_EQ_BANDS_CSV, bands)
            touchedEq = true
        }
        ed.apply()

        if (touchedExtraDim) syncExtraDimOverlay()
        if (touchedSleep) syncSleepTimerLoop()
        if (touchedEq) applyEqSettingsToHardware()

        if (Tier0CommandRouter.FIELD_PRESET in changedFields) {
            val snapPreset = intent.getStringExtra("snap_preset")?.trim().orEmpty()
            if (snapPreset.isNotBlank() && snapPreset != "custom") {
                findPresetById(snapPreset)?.let { applyPresetFromService(it, isManualTap = true) }
            }
        }
        syncMiniSliderCallback?.invoke()
        requestTileRefresh()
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

                            val volumeGuardOn = prefs.getBoolean(KEY_ACCIDENTAL_VOLUME_GUARD, false)
                            if (!volumeGuardOn && prefs.getBoolean(KEY_SWIPE_SCRUB, true) && (isScrubbing || abs(dy) > abs(dx) * 1.65f)) {
                                if (!isScrubbing) {
                                    isScrubbing = true
                                    fineScrubMode = false
                                    fineScrubStartX = event.rawX
                                    scrubAccumY = 0f
                                    val s = getSelectedAudioStream()
                                    recordVolumeUndoSnapshot(s, audioManager.getStreamVolume(s), "Edge scrub")
                                }
                                val startedRight = isOverlayOnRightHalf(initialX)
                                val inwardShift = if (startedRight) (fineScrubStartX - event.rawX) else (event.rawX - fineScrubStartX)
                                if (!fineScrubMode && inwardShift >= dpToPx(22)) {
                                    fineScrubMode = true
                                    triggerHapticIfEnabled(v)
                                    sideBadgeView?.text = "FINE 1%"
                                    sideBadgeView?.visibility = View.VISIBLE
                                }
                                val effStepPx = if (fineScrubMode) dpToPx(28).toFloat() else scrubStepPx
                                val deltaY = dy - scrubAccumY
                                if (abs(deltaY) >= effStepPx) {
                                    val steps = (deltaY / effStepPx).toInt()
                                    scrubAccumY += steps * effStepPx
                                    triggerHapticIfEnabled(v)
                                    adjustVolumeByDelta(-steps, recordUndo = false)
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
                        if (fineScrubMode) {
                            fineScrubMode = false
                            refreshPercentBadge()
                        }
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

        root.contentDescription = "Floating volume edge handle. Tap to adjust or mute, swipe inward for mini volume panel, or drag to reposition."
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
        root.visibility = if (isEdgeHandleHidden()) View.GONE else View.VISIBLE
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
        val volumeGuardOn = prefs.getBoolean(KEY_ACCIDENTAL_VOLUME_GUARD, false)
        val doubleAction = prefs.getString(KEY_GESTURE_DOUBLE_TAP, DEFAULT_GESTURE_DOUBLE_TAP) ?: ACTION_ID_NONE
        val tripleAction = prefs.getString(KEY_GESTURE_TRIPLE_TAP, DEFAULT_GESTURE_TRIPLE_TAP) ?: ACTION_ID_NONE
        val singleTapBehavior = prefs.getString(KEY_SINGLE_TAP_BEHAVIOR, DEFAULT_SINGLE_TAP_BEHAVIOR)
        val openSliderOnSingleTap = volumeGuardOn || singleTapBehavior == SINGLE_TAP_OPEN_PANEL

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
        val lockScope = prefs.getString(KEY_GESTURE_LOCKSCREEN_SCOPE, "always") ?: "always"
        if (lockScope == "unlocked_only") {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km?.isKeyguardLocked == true) return
        }
        val orientScope = prefs.getString(KEY_GESTURE_ORIENTATION_SCOPE, "both") ?: "both"
        val curOrient = resources.configuration.orientation
        if (orientScope == "portrait" && curOrient != Configuration.ORIENTATION_PORTRAIT) return
        if (orientScope == "landscape" && curOrient != Configuration.ORIENTATION_LANDSCAPE) return
        triggerHapticIfEnabled(view)
        when (actionId) {
            ACTION_ID_MUTE -> toggleMuteSelectedStream()
            ACTION_ID_PLAY_PAUSE -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "Media Play / Pause")
            ACTION_ID_NEXT_TRACK -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "Next Track")
            ACTION_ID_PREV_TRACK -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous Track")
            ACTION_ID_MINI_SLIDER -> toggleMiniSlider()
            ACTION_ID_ASSISTIVE_MENU -> showMiniSlider("assist")
            ACTION_ID_FLASHLIGHT -> toggleTorch()
            ACTION_ID_TOGGLE_EXTRA_DIM -> {
                val next = !prefs.getBoolean(KEY_EXTRA_DIM_ENABLED, false)
                prefs.edit().putBoolean(KEY_EXTRA_DIM_ENABLED, next).apply()
                syncExtraDimOverlay()
                syncMiniSliderCallback?.invoke()
                requestTileRefresh()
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
                        "Enable FERRITE Accessibility Service in Permissions tab",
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

    private fun persistPreMuteVolumes() {
        val raw = CoreVolumeStateHelper.serializePreMuteVolumes(preMuteVolumes)
        prefs.edit().putString(KEY_PRE_MUTE_VOLUMES, raw).apply()
    }

    private fun showFixedVolumeHint() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFixedVolumeHintMs > 4_000L) {
            lastFixedVolumeHintMs = now
            mainHandler.post {
                Toast.makeText(
                    this,
                    "Fixed volume output · opening system volume panel",
                    Toast.LENGTH_SHORT
                ).show()
                runCatching {
                    audioManager.adjustStreamVolume(getSelectedAudioStream(), AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
                }
            }
        }
    }

    private fun setRingerModeSafe(targetMode: Int) {
        val policyOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            notificationManager.isNotificationPolicyAccessGranted
        } else true
        if (CoreVolumeStateHelper.requiresDndPolicyForRingerMode(targetMode, policyOk)) {
            notifyDndRestricted()
            return
        }
        try {
            audioManager.ringerMode = targetMode
            syncMiniSliderCallback?.invoke()
            refreshForegroundNotification()
        } catch (_: SecurityException) {
            notifyDndRestricted()
        }
    }

    private fun notifyDndRestricted() {
        val now = SystemClock.elapsedRealtime()
        if (CoreVolumeStateHelper.shouldNotifyDndCooldown(lastDndWarningMs, now, 30_000L)) {
            lastDndWarningMs = now
            mainHandler.post {
                Toast.makeText(
                    this,
                    "Do Not Disturb restricts Ringtone changes · Grant DND access in Home Health",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun toggleMuteSelectedStream() {
        val stream = getSelectedAudioStream()
        if (audioManager.isVolumeFixed) {
            showFixedVolumeHint()
            return
        }
        val wasMuted = audioManager.isStreamMute(stream)
        val curVol = audioManager.getStreamVolume(stream)
        recordVolumeUndoSnapshot(stream, curVol, if (wasMuted || curVol == 0) "Unmute" else "Mute")
        if (wasMuted || curVol == 0) {
            val adjOk = safeAdjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            if (adjOk && audioManager.getStreamVolume(stream) == 0) {
                val restoreVol = (preMuteVolumes[stream] ?: (audioManager.getStreamMaxVolume(stream) / 3).coerceAtLeast(1))
                    .coerceIn(1, getMaxAllowedVolume(stream))
                safeSetStreamVolume(stream, restoreVol, AudioManager.FLAG_SHOW_UI)
            }
        } else {
            preMuteVolumes[stream] = curVol
            persistPreMuteVolumes()
            val adjOk = safeAdjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            if (CoreVolumeStateHelper.shouldAttemptFallbackSetZero(adjOk, audioManager.isStreamMute(stream), audioManager.getStreamVolume(stream))) {
                safeSetStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI)
            }
        }
        val actualAfterMute = audioManager.getStreamVolume(stream)
        recordTrackedVolumeHistory(
            stream,
            curVol,
            actualAfterMute,
            if (wasMuted || curVol == 0) "Unmute" else "Mute"
        )
        refreshPercentBadge()
        handleGlyphView?.invalidate()
        syncMiniSliderCallback?.invoke()
        refreshForegroundNotification()
    }

    private fun toggleMiniSlider() {
        // Guard #9: when custom panel is disabled, fall back cleanly to Android native system volume UI
        if (!prefs.getBoolean(KEY_CUSTOM_PANEL_ENABLED, true)) {
            dismissMiniSlider()
            runCatching {
                audioManager.adjustStreamVolume(getSelectedAudioStream(), AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
            }
            return
        }
        if (miniSliderView != null) {
            dismissMiniSlider()
        } else {
            showMiniSlider("vol")
        }
    }

    private fun buildDefaultBtDeviceRulesFallback(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("id", "bt_earbuds")
                put("deviceName", "Pixel Buds Pro")
                put("deviceAddress", "A4:C1:38:91:0B:2E")
                put("targetVolumePct", 45)
                put("presetId", "bedtime")
                put("eqPresetId", "vocal")
                put("restoreOnDisconnect", true)
                put("enabled", true)
            })
            put(JSONObject().apply {
                put("id", "bt_car")
                put("deviceName", "Car Audio BT")
                put("deviceAddress", "00:1A:7D:DA:71:13")
                put("targetVolumePct", 90)
                put("presetId", "gaming")
                put("eqPresetId", "bass")
                put("restoreOnDisconnect", true)
                put("enabled", false)
            })
        }
    }

    private fun buildDefaultClipboardVaultFallback(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("id", "clip_sample_1")
                put("text", "Summarize key action items from this snippet offline.")
                put("pinned", true)
                put("createdAt", 1733900000000L)
            })
        }
    }

    private fun showMiniSlider(initialTab: String = drawerTab) {
        if (!prefs.getBoolean(KEY_CUSTOM_PANEL_ENABLED, true)) {
            dismissMiniSlider()
            runCatching {
                audioManager.adjustStreamVolume(getSelectedAudioStream(), AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
            }
            return
        }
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
            SKIN_LIQUID_GLASS -> {
                panelFillHex = "#D90F172A"
                panelStrokeHex = "#7DD3FC"
                panelRadiusDp = 28
                pillFillHex = "#801E293B"
                pillStrokeHex = "#64748B"
                accentFillHex = "#990284C7"
                accentStrokeHex = "#BAE6FD"
                textPrimaryHex = "#F8FAFC"
                textSecondaryHex = "#CBD5E1"
                accentTextHex = "#E0F2FE"
                dividerHex = "#475569"
            }
            SKIN_NOTHING_DOT -> {
                panelFillHex = "#F7050505"
                panelStrokeHex = "#D4D4D8"
                panelRadiusDp = 20
                pillFillHex = "#141416"
                pillStrokeHex = "#27272A"
                accentFillHex = "#450A0A"
                accentStrokeHex = "#EF4444"
                textPrimaryHex = "#FAFAFA"
                textSecondaryHex = "#A1A1AA"
                accentTextHex = "#FCA5A5"
                dividerHex = "#27272A"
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
        val clipsEnabled = prefs.getBoolean(KEY_CLIPBOARD_VAULT_ENABLED, DEFAULT_CLIPBOARD_VAULT_ENABLED)
        drawerTab = when (initialTab) {
            "assist" -> if (assistiveEnabled) "assist" else "vol"
            "eq" -> "eq"
            "clips" -> if (clipsEnabled) "clips" else "vol"
            else -> "vol"
        }

        val customRadiusDp = prefs.getInt(KEY_PANEL_CORNER_RADIUS_DP, panelRadiusDp).coerceIn(8, 30)
        val customOpacityPct = prefs.getInt(KEY_PANEL_OPACITY_PCT, 95).coerceIn(50, 100)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(12)
            setPadding(pad, pad, pad, pad)
            val parsedBg = Color.parseColor(panelFillHex)
            val adjAlpha = ((customOpacityPct / 100f) * Color.alpha(parsedBg).coerceAtLeast(180)).toInt().coerceIn(115, 255)
            val alphaBg = Color.argb(adjAlpha, Color.red(parsedBg), Color.green(parsedBg), Color.blue(parsedBg))
            background = if (skin == SKIN_LIQUID_GLASS) {
                GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.parseColor("#E01E293B"), Color.parseColor("#CC090D16"))
                ).apply {
                    cornerRadius = dpToPx(customRadiusDp).toFloat()
                    setStroke(dpToPx(1), Color.parseColor(panelStrokeHex))
                }
            } else {
                GradientDrawable().apply {
                    setColor(alphaBg)
                    cornerRadius = dpToPx(customRadiusDp).toFloat()
                    setStroke(dpToPx(1), Color.parseColor(panelStrokeHex))
                }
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
            if (skin == SKIN_NOTHING_DOT) {
                letterSpacing = 0.06f
            }
        }
        headerRow.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        var compactMode = prefs.getBoolean(KEY_PANEL_COMPACT_MODE, false)
        var mixerExpanded = prefs.getBoolean(KEY_SHOW_ALL_STREAMS, DEFAULT_SHOW_ALL_STREAMS)
        val mixerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (!compactMode && mixerExpanded) View.VISIBLE else View.GONE
        }

        val btnLockQuick = Button(this).apply {
            textSize = 10f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dpToPx(6), dpToPx(4), dpToPx(6), dpToPx(4))
            setOnClickListener {
                val nextLocked = !isPositionLocked()
                prefs.edit().putBoolean(KEY_POSITION_LOCKED, nextLocked).apply()
                refreshForegroundNotification()
                Toast.makeText(
                    this@FloatingVolumeService,
                    if (nextLocked) "Handle Locked (no accidental drags)" else "Handle Unlocked",
                    Toast.LENGTH_SHORT
                ).show()
                syncMiniSliderCallback?.invoke()
                resetMiniSliderTimeout()
            }
        }
        headerRow.addView(btnLockQuick, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dpToPx(4)
        })

        var applyPanelLayoutMode: (() -> Unit)? = null
        val btnCompactToggle = Button(this).apply {
            text = if (compactMode) "Expand" else "Compact"
            textSize = 10f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor(textSecondaryHex))
            setPadding(dpToPx(7), dpToPx(4), dpToPx(7), dpToPx(4))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener {
                compactMode = !compactMode
                prefs.edit().putBoolean(KEY_PANEL_COMPACT_MODE, compactMode).apply()
                text = if (compactMode) "Expand" else "Compact"
                applyPanelLayoutMode?.invoke()
                repositionMiniSliderCallback?.invoke()
                resetMiniSliderTimeout()
            }
        }
        headerRow.addView(btnCompactToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dpToPx(4)
        })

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
            setPadding(dpToPx(7), dpToPx(4), dpToPx(7), dpToPx(4))
            background = makeServicePill(accentFillHex, accentStrokeHex, 8f)
            visibility = if (!compactMode && drawerTab == "vol") View.VISIBLE else View.GONE
            setOnClickListener {
                mixerExpanded = !mixerExpanded
                mixerContainer.visibility = if (mixerExpanded) View.VISIBLE else View.GONE
                text = if (mixerExpanded) "Mixer ▴" else "Mixer ▾"
                repositionMiniSliderCallback?.invoke()
                resetMiniSliderTimeout()
            }
        }
        headerRow.addView(btnMixerToggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dpToPx(4)
        })

        val closeBtn = Button(this).apply {
            text = "✕"
            textSize = 12f
            isAllCaps = false
            setSingleLine(true)
            contentDescription = "Close floating panel"
            minWidth = dpToPx(44)
            minimumWidth = dpToPx(44)
            minHeight = dpToPx(44)
            minimumHeight = dpToPx(44)
            setTextColor(Color.parseColor(textSecondaryHex))
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener { dismissMiniSlider() }
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        panel.addView(headerRow)

        // Live Automation Context & Rule Winner Pill Strip + Quick Exclude App action
        val bannerStripRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvActiveRuleBanner = TextView(this).apply {
            textSize = 10f
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(accentTextHex))
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener {
                Toast.makeText(
                    this@FloatingVolumeService,
                    "Priority: Override > BT > App Rule > Schedule > Quiet Hours",
                    Toast.LENGTH_LONG
                ).show()
                resetMiniSliderTimeout()
            }
        }
        val btnQuickExcludeApp = Button(this).apply {
            text = "Exclude App"
            textSize = 9.5f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = dpToPx(36)
            minimumHeight = dpToPx(36)
            setTextColor(Color.parseColor(textSecondaryHex))
            setPadding(dpToPx(8), dpToPx(3), dpToPx(8), dpToPx(3))
            background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            setOnClickListener {
                val pkgNow = queryForegroundAppPackage()
                if (pkgNow.isNullOrBlank() || pkgNow == packageName) {
                    Toast.makeText(this@FloatingVolumeService, "Switch to an app first or grant Usage Access", Toast.LENGTH_SHORT).show()
                } else {
                    val rulesRaw = prefs.getString(KEY_PER_APP_RULES_JSON, "[]") ?: "[]"
                    val arr = runCatching { JSONArray(rulesRaw) }.getOrDefault(JSONArray())
                    val newArr = JSONArray()
                    var found = false
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        if (obj.optString("packageName").equals(pkgNow, ignoreCase = true)) {
                            found = true
                        } else {
                            newArr.put(obj)
                        }
                    }
                    if (!found) {
                        newArr.put(JSONObject().apply {
                            put("packageName", pkgNow)
                            put("appLabel", pkgNow.substringAfterLast('.'))
                            put("hideOverlay", true)
                            put("enabled", true)
                        })
                        prefs.edit()
                            .putBoolean(KEY_PER_APP_RULES_ENABLED, true)
                            .putString(KEY_PER_APP_RULES_JSON, newArr.toString())
                            .apply()
                        Toast.makeText(this@FloatingVolumeService, "Excluded $pkgNow", Toast.LENGTH_SHORT).show()
                        dismissMiniSlider()
                    } else {
                        prefs.edit().putString(KEY_PER_APP_RULES_JSON, newArr.toString()).apply()
                        Toast.makeText(this@FloatingVolumeService, "Un-excluded $pkgNow", Toast.LENGTH_SHORT).show()
                    }
                    syncMiniSliderCallback?.invoke()
                }
                resetMiniSliderTimeout()
            }
        }
        bannerStripRow.addView(tvActiveRuleBanner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpToPx(4) })
        bannerStripRow.addView(btnQuickExcludeApp, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        panel.addView(bannerStripRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpToPx(6)
        })

        val volContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (drawerTab == "vol") View.VISIBLE else View.GONE
        }
        val eqContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (drawerTab == "eq") View.VISIBLE else View.GONE
        }
        val clipsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (drawerTab == "clips") View.VISIBLE else View.GONE
        }
        val assistContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (drawerTab == "assist") View.VISIBLE else View.GONE
        }

        val gap = dpToPx(4)

        val tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(8), 0, dpToPx(2))
        }
        val btnTabVol = Button(this)
        val btnTabEq = Button(this)
        val btnTabClips = Button(this)
        val btnTabAssist = Button(this)
        var scrollContainerRef: ScrollView? = null

        fun styleHubTab(btn: Button, selected: Boolean) {
            btn.textSize = 10.5f
            btn.isAllCaps = false
            btn.setSingleLine(true)
            btn.minWidth = 0
            btn.minimumWidth = 0
            btn.minHeight = dpToPx(40)
            btn.minimumHeight = dpToPx(40)
            btn.setPadding(dpToPx(4), dpToPx(6), dpToPx(4), dpToPx(6))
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
            eqContainer.visibility = if (targetTab == "eq") View.VISIBLE else View.GONE
            clipsContainer.visibility = if (targetTab == "clips") View.VISIBLE else View.GONE
            assistContainer.visibility = if (targetTab == "assist") View.VISIBLE else View.GONE
            btnMixerToggle.visibility = if (targetTab == "vol") View.VISIBLE else View.GONE
            styleHubTab(btnTabVol, targetTab == "vol")
            styleHubTab(btnTabEq, targetTab == "eq")
            styleHubTab(btnTabClips, targetTab == "clips")
            styleHubTab(btnTabAssist, targetTab == "assist")

            if (targetTab == "eq") {
                if (prefs.getBoolean(KEY_EQ_ENABLED, DEFAULT_EQ_ENABLED)) {
                    ensureHardwareEqAttached()
                }
            } else if (!activeBtEqHeld) {
                releaseHardwareEq()
            }

            miniSliderLayoutParams?.let { sLp ->
                sLp.flags = if (targetTab == "clips") {
                    sLp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                } else {
                    sLp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                }
                scrollContainerRef?.let { sc ->
                    safeUpdateViewLayout(sc, sLp)
                }
            }

            syncMiniSliderCallback?.invoke()
            repositionMiniSliderCallback?.invoke()
            resetMiniSliderTimeout()
        }

        btnTabVol.apply {
            text = "Vol"
            setOnClickListener { switchHubTab("vol") }
        }
        btnTabEq.apply {
            text = "EQ"
            setOnClickListener { switchHubTab("eq") }
        }
        btnTabClips.apply {
            text = "Clips"
            visibility = if (clipsEnabled) View.VISIBLE else View.GONE
            setOnClickListener { switchHubTab("clips") }
        }
        btnTabAssist.apply {
            text = "Assist"
            visibility = if (assistiveEnabled) View.VISIBLE else View.GONE
            setOnClickListener { switchHubTab("assist") }
        }

        styleHubTab(btnTabVol, drawerTab == "vol")
        styleHubTab(btnTabEq, drawerTab == "eq")
        styleHubTab(btnTabClips, drawerTab == "clips")
        styleHubTab(btnTabAssist, drawerTab == "assist")

        tabStrip.addView(btnTabVol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
        tabStrip.addView(btnTabEq, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (clipsEnabled || assistiveEnabled) marginEnd = gap
        })
        if (clipsEnabled) {
            tabStrip.addView(btnTabClips, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (assistiveEnabled) marginEnd = gap
            })
        }
        if (assistiveEnabled) {
            tabStrip.addView(btnTabAssist, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        panel.addView(tabStrip)

        val seekBar = SeekBar(this)
        val streamRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(8), 0, dpToPx(4))
        }

        val btnMute = Button(this)
        val btnQuickUndoVol = Button(this)
        val btnQuickDim = Button(this)
        val btnQuickSleep = Button(this)
        val showBrightness = prefs.getBoolean(KEY_SHOW_BRIGHTNESS_IN_SLIDER, true)
        val tvBrightLabel = TextView(this)
        val brightSeekBar = SeekBar(this).apply { max = 245 }
        val btnBrightHandleToggle = Button(this)
        val btnSmartOrbToggle = Button(this)
        val btnQuickSmartSnap = Button(this)
        val expandedExtrasGroup = mutableListOf<View>()
        var isPrimaryBarScrubbing = false
        var isBrightBarScrubbing = false

        var assistTorchBtn: Button? = null
        var assistMuteBtn: Button? = null
        var syncEqTabCallback: (() -> Unit)? = null
        var syncClipsTabCallback: (() -> Unit)? = null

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
            val isFixed = audioManager.isVolumeFixed
            seekBar.max = maxAllowed
            seekBar.isEnabled = !isFixed
            seekBar.alpha = if (isFixed) 0.45f else 1f
            if (!isPrimaryBarScrubbing && seekBar.progress != curVol) {
                seekBar.progress = curVol
            }
            val pct = CoreVolumeStateHelper.levelToPercent(curVol, maxVol)
            val useDb = prefs.getString(KEY_PANEL_DB_READOUT, "pct") == "db"
            val readoutTxt = if (useDb) {
                if (curVol <= 0) "-∞ dB" else String.format(java.util.Locale.US, "%.1f dB", 20.0 * kotlin.math.log10(curVol.toDouble() / maxVol.toDouble()))
            } else {
                "$pct%"
            }
            val fixedSuffix = if (isFixed) " · Fixed" else ""
            titleTv.text = when (drawerTab) {
                "eq" -> if (skin == SKIN_NOTHING_DOT) "5-BAND EQ // DSP" else "5-Band Equalizer"
                "clips" -> if (skin == SKIN_NOTHING_DOT) "CLIPBOARD // VAULT" else "Clipboard Vault"
                "assist" -> if (skin == SKIN_NOTHING_DOT) "ASSISTIVE // HUB" else "Assistive Touch Hub"
                else -> "${getStreamLabel()} $readoutTxt ($curVol/$maxVol)$fixedSuffix"
            }
            val posLocked = isPositionLocked()
            btnLockQuick.text = if (posLocked) "🔒" else "🔓"
            btnLockQuick.background = makeServicePill(
                if (posLocked) "#451A03" else pillFillHex,
                if (posLocked) "#F59E0B" else pillStrokeHex,
                8f
            )
            btnLockQuick.setTextColor(Color.parseColor(if (posLocked) "#FCD34D" else textSecondaryHex))

            tvActiveRuleBanner.text = buildActiveRuleSummaryText()

            val undoTs = prefs.getLong(KEY_LAST_UNDO_TS_MS, 0L)
            val undoVol = prefs.getInt(KEY_LAST_UNDO_VOL, -1)
            val undoPct = prefs.getInt(KEY_LAST_UNDO_PCT, -1)
            val undoAvailable = undoVol >= 0 && (System.currentTimeMillis() - undoTs) in 0L..300_000L
            btnQuickUndoVol.visibility = if (undoAvailable) View.VISIBLE else View.GONE
            if (undoAvailable) {
                val reason = prefs.getString(KEY_LAST_UNDO_REASON, "") ?: ""
                val tag = if (reason.isNotBlank()) " ($reason)" else ""
                btnQuickUndoVol.text = "↩ Undo to ${undoPct.coerceIn(0, 100)}%$tag"
            }

            syncEqTabCallback?.invoke()
            syncClipsTabCallback?.invoke()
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
                btnQuickSleep.text = String.format(java.util.Locale.ROOT, "Sleep %d:%02d", remSec / 60L, remSec % 60L)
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
            STREAM_NOTIFICATION to "Notif",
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
                    setVolumeClamped(progress, source = "Slider")
                    syncSliderUi()
                    resetMiniSliderTimeout()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                isPrimaryBarScrubbing = true
                val s = getSelectedAudioStream()
                recordVolumeUndoSnapshot(s, audioManager.getStreamVolume(s), "Slider")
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

        val ringerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val ringerDefs = listOf(
            AudioManager.RINGER_MODE_NORMAL to "Ring",
            AudioManager.RINGER_MODE_VIBRATE to "Vibrate",
            AudioManager.RINGER_MODE_SILENT to "Silent"
        )
        ringerDefs.forEachIndexed { rIdx, (rMode, rLabel) ->
            val rBtn = Button(this).apply {
                text = rLabel
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                contentDescription = "Set ringer mode to $rLabel"
                minWidth = 0
                minimumWidth = 0
                minHeight = dpToPx(32)
                minimumHeight = dpToPx(32)
                setPadding(dpToPx(4), dpToPx(4), dpToPx(4), dpToPx(4))
                val active = audioManager.ringerMode == rMode
                background = makeServicePill(if (active) accentFillHex else pillFillHex, if (active) accentStrokeHex else pillStrokeHex, 7f)
                setTextColor(Color.parseColor(if (active) accentTextHex else textSecondaryHex))
                setOnClickListener {
                    setRingerModeSafe(rMode)
                    for (c in 0 until ringerRow.childCount) {
                        val child = ringerRow.getChildAt(c) as? Button ?: continue
                        val sel = c == rIdx && audioManager.ringerMode == rMode
                        child.background = makeServicePill(if (sel) accentFillHex else pillFillHex, if (sel) accentStrokeHex else pillStrokeHex, 7f)
                        child.setTextColor(Color.parseColor(if (sel) accentTextHex else textSecondaryHex))
                    }
                    resetMiniSliderTimeout()
                }
            }
            ringerRow.addView(rBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (rIdx < ringerDefs.size - 1) marginEnd = gap
            })
        }
        volContainer.addView(ringerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpToPx(6)
        })

        btnQuickUndoVol.apply {
            text = "↩ Undo Volume"
            textSize = 10.5f
            isAllCaps = false
            setSingleLine(true)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setTextColor(Color.parseColor("#FCD34D"))
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
            background = makeServicePill("#241908", "#F59E0B", 8f)
            visibility = View.GONE
            setOnClickListener {
                performQuickUndoVolume()
                syncSliderUi()
                resetMiniSliderTimeout()
            }
        }
        volContainer.addView(btnQuickUndoVol, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dpToPx(6)
        })

        val mediaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnPrev = Button(this).apply {
            text = "⏮ Prev"
            textSize = 11f
            isAllCaps = false
            setSingleLine(true)
            contentDescription = "Previous track"
            minWidth = 0
            minimumWidth = 0
            minHeight = dpToPx(44)
            minimumHeight = dpToPx(44)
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
            contentDescription = "Play or pause media"
            minWidth = 0
            minimumWidth = 0
            minHeight = dpToPx(44)
            minimumHeight = dpToPx(44)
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
            contentDescription = "Next track"
            minWidth = 0
            minimumWidth = 0
            minHeight = dpToPx(44)
            minimumHeight = dpToPx(44)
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
                requestTileRefresh()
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
            AudioManager.STREAM_NOTIFICATION to "Notif",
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
                contentDescription = "Toggle mute for $mLabel"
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
                        persistPreMuteVolumes()
                        safeSetStreamVolume(mStream, 0, 0)
                    }
                    syncSliderUi()
                    refreshPercentBadge()
                    handleGlyphView?.invalidate()
                    refreshForegroundNotification()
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

        expandedExtrasGroup.add(streamRow)
        expandedExtrasGroup.add(mediaRow)
        expandedExtrasGroup.add(toolQuickRow)
        expandedExtrasGroup.add(smartShotDivider)
        expandedExtrasGroup.add(smartShotRow)
        if (showBrightness) {
            expandedExtrasGroup.add(brightSeekBar)
        }

        applyPanelLayoutMode = {
            if (compactMode) {
                drawerTab = "vol"
                volContainer.visibility = View.VISIBLE
                eqContainer.visibility = View.GONE
                clipsContainer.visibility = View.GONE
                assistContainer.visibility = View.GONE
                tabStrip.visibility = View.GONE
                btnMixerToggle.visibility = View.GONE
                mixerContainer.visibility = View.GONE
                expandedExtrasGroup.forEach { it.visibility = View.GONE }
                // Hide brightness header & divider cleanly in compact mode
                for (i in 0 until volContainer.childCount) {
                    val child = volContainer.getChildAt(i)
                    if (child != seekBar && child != actionRow && child != btnQuickUndoVol) {
                        child.visibility = View.GONE
                    }
                }
            } else {
                tabStrip.visibility = View.VISIBLE
                btnMixerToggle.visibility = if (drawerTab == "vol") View.VISIBLE else View.GONE
                for (i in 0 until volContainer.childCount) {
                    val child = volContainer.getChildAt(i)
                    if (child != btnQuickUndoVol && child != mixerContainer) {
                        child.visibility = View.VISIBLE
                    }
                }
                mixerContainer.visibility = if (mixerExpanded) View.VISIBLE else View.GONE
            }
            syncSliderUi()
        }
        applyPanelLayoutMode?.invoke()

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

        // 5-Band Lazy Equalizer Tab (hardware Equalizer/BassBoost attached only on demand)
        run {
            val eqSpacer = View(this)
            eqContainer.addView(eqSpacer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(6)))

            val eqPowerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val btnEqPower = Button(this).apply {
                textSize = 11f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
            }
            val tvEqPresetStatus = TextView(this).apply {
                textSize = 10f
                setTextColor(Color.parseColor(textSecondaryHex))
                gravity = Gravity.END
                setSingleLine(true)
            }
            eqPowerRow.addView(btnEqPower, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dpToPx(6) })
            eqPowerRow.addView(tvEqPresetStatus, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            eqContainer.addView(eqPowerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpToPx(6) })

            val eqPresetRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val eqPresetDefs = listOf(
                "flat" to "Flat",
                "bass" to "Bass",
                "vocal" to "Vocal",
                "treble" to "Treble"
            )
            val eqPresetBtns = mutableListOf<Pair<String, Button>>()
            val eqBandFreqs = listOf("60Hz", "230Hz", "910Hz", "3.6k", "14k")
            val eqBandSeekBars = mutableListOf<SeekBar>()
            val eqBandValTvs = mutableListOf<TextView>()
            var isEqScrubbing = false

            val bassSeekBar = SeekBar(this).apply { max = 100 }
            val tvBassVal = TextView(this).apply {
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(accentTextHex))
                gravity = Gravity.END
                setSingleLine(true)
            }

            fun refreshEqControlsUi() {
                val eqOn = prefs.getBoolean(KEY_EQ_ENABLED, DEFAULT_EQ_ENABLED)
                val activePreset = prefs.getString(KEY_EQ_PRESET_ID, DEFAULT_EQ_PRESET_ID) ?: "flat"
                val bandsDb = parseEqBandsDb(prefs.getString(KEY_EQ_BANDS_CSV, DEFAULT_EQ_BANDS_CSV))
                val bassPct = prefs.getInt(KEY_EQ_BASS_BOOST_PCT, DEFAULT_EQ_BASS_BOOST_PCT).coerceIn(0, 100)

                btnEqPower.text = if (eqOn) "EQ: ON (Zero-Drain)" else "EQ: OFF"
                btnEqPower.background = makeServicePill(
                    if (eqOn) accentFillHex else pillFillHex,
                    if (eqOn) accentStrokeHex else pillStrokeHex,
                    8f
                )
                btnEqPower.setTextColor(Color.parseColor(if (eqOn) accentTextHex else textSecondaryHex))
                tvEqPresetStatus.text = if (eqOn) activePreset.uppercase() else "Standby"

                eqPresetBtns.forEach { (pid, pBtn) ->
                    val sel = pid == activePreset
                    pBtn.background = makeServicePill(
                        if (sel) accentFillHex else pillFillHex,
                        if (sel) accentStrokeHex else pillStrokeHex,
                        8f
                    )
                    pBtn.setTextColor(Color.parseColor(if (sel) accentTextHex else textSecondaryHex))
                }

                for (i in 0 until 5) {
                    val db = bandsDb[i]
                    val sb = eqBandSeekBars[i]
                    val tv = eqBandValTvs[i]
                    if (!isEqScrubbing && sb.progress != db + 12) {
                        sb.progress = db + 12
                    }
                    tv.text = if (db > 0) "+${db}dB" else "${db}dB"
                }
                if (!isEqScrubbing && bassSeekBar.progress != bassPct) {
                    bassSeekBar.progress = bassPct
                }
                tvBassVal.text = "$bassPct%"
            }

            syncEqTabCallback = { refreshEqControlsUi() }

            btnEqPower.setOnClickListener {
                val next = !prefs.getBoolean(KEY_EQ_ENABLED, DEFAULT_EQ_ENABLED)
                prefs.edit().putBoolean(KEY_EQ_ENABLED, next).apply()
                if (next) {
                    ensureHardwareEqAttached()
                    applyEqSettingsToHardware()
                } else {
                    activeBtEqHeld = false
                    releaseHardwareEq(force = true)
                }
                refreshEqControlsUi()
                resetMiniSliderTimeout()
            }

            eqPresetDefs.forEachIndexed { idx, (pid, pLabel) ->
                val pBtn = Button(this).apply {
                    text = pLabel
                    textSize = 10f
                    isAllCaps = false
                    setSingleLine(true)
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(dpToPx(4), dpToPx(5), dpToPx(4), dpToPx(5))
                    setOnClickListener {
                        val csv = eqBandsCsvForPreset(pid)
                        prefs.edit()
                            .putBoolean(KEY_EQ_ENABLED, true)
                            .putString(KEY_EQ_PRESET_ID, pid)
                            .putString(KEY_EQ_BANDS_CSV, csv)
                            .apply()
                        ensureHardwareEqAttached()
                        applyEqSettingsToHardware()
                        refreshEqControlsUi()
                        resetMiniSliderTimeout()
                    }
                }
                eqPresetBtns.add(pid to pBtn)
                eqPresetRow.addView(pBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < eqPresetDefs.size - 1) marginEnd = gap
                })
            }
            eqContainer.addView(eqPresetRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpToPx(6) })

            eqBandFreqs.forEachIndexed { bandIdx, freqLabel ->
                val bRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dpToPx(2), 0, dpToPx(2))
                }
                val bNameTv = TextView(this).apply {
                    text = freqLabel
                    textSize = 10f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(textSecondaryHex))
                    setSingleLine(true)
                }
                val bSb = SeekBar(this).apply { max = 24 }
                val bValTv = TextView(this).apply {
                    textSize = 10f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(accentTextHex))
                    gravity = Gravity.END
                    setSingleLine(true)
                }
                bSb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) {
                            val bands = parseEqBandsDb(prefs.getString(KEY_EQ_BANDS_CSV, DEFAULT_EQ_BANDS_CSV))
                            bands[bandIdx] = (progress - 12).coerceIn(-12, 12)
                            prefs.edit()
                                .putBoolean(KEY_EQ_ENABLED, true)
                                .putString(KEY_EQ_PRESET_ID, "custom")
                                .putString(KEY_EQ_BANDS_CSV, bands.joinToString(","))
                                .apply()
                            ensureHardwareEqAttached()
                            applyEqSettingsToHardware()
                            val db = bands[bandIdx]
                            bValTv.text = if (db > 0) "+${db}dB" else "${db}dB"
                            resetMiniSliderTimeout()
                        }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {
                        isEqScrubbing = true
                        resetMiniSliderTimeout()
                    }
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        isEqScrubbing = false
                        refreshEqControlsUi()
                        resetMiniSliderTimeout()
                    }
                })
                eqBandSeekBars.add(bSb)
                eqBandValTvs.add(bValTv)
                bRow.addView(bNameTv, LinearLayout.LayoutParams(dpToPx(40), LinearLayout.LayoutParams.WRAP_CONTENT))
                bRow.addView(bSb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                bRow.addView(bValTv, LinearLayout.LayoutParams(dpToPx(38), LinearLayout.LayoutParams.WRAP_CONTENT))
                eqContainer.addView(bRow)
            }

            val bassRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(6), 0, dpToPx(2))
            }
            val bassLabelTv = TextView(this).apply {
                text = "Bass"
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F59E0B"))
                setSingleLine(true)
            }
            bassSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val p = progress.coerceIn(0, 100)
                        prefs.edit()
                            .putBoolean(KEY_EQ_ENABLED, true)
                            .putInt(KEY_EQ_BASS_BOOST_PCT, p)
                            .apply()
                        ensureHardwareEqAttached()
                        applyEqSettingsToHardware()
                        tvBassVal.text = "$p%"
                        resetMiniSliderTimeout()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isEqScrubbing = true
                    resetMiniSliderTimeout()
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isEqScrubbing = false
                    refreshEqControlsUi()
                    resetMiniSliderTimeout()
                }
            })
            bassRow.addView(bassLabelTv, LinearLayout.LayoutParams(dpToPx(40), LinearLayout.LayoutParams.WRAP_CONTENT))
            bassRow.addView(bassSeekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            bassRow.addView(tvBassVal, LinearLayout.LayoutParams(dpToPx(38), LinearLayout.LayoutParams.WRAP_CONTENT))
            eqContainer.addView(bassRow)

            if (drawerTab == "eq" && prefs.getBoolean(KEY_EQ_ENABLED, DEFAULT_EQ_ENABLED)) {
                ensureHardwareEqAttached()
            }
            refreshEqControlsUi()
            panel.addView(eqContainer)
        }

        // Focus-Safe Clipboard Vault Tab
        if (clipsEnabled) {
            val clipSpacer = View(this)
            clipsContainer.addView(clipSpacer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(6)))

            val clipActionBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvClipCount = TextView(this).apply {
                textSize = 10f
                setTextColor(Color.parseColor(textSecondaryHex))
                setSingleLine(true)
            }
            val btnCaptureClip = Button(this).apply {
                text = "+ Cap"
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
            }
            val btnClearClips = Button(this).apply {
                text = "Clear"
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setTextColor(Color.parseColor("#FCA5A5"))
                setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
                background = makeServicePill("#450A0A", "#EF4444", 8f)
            }
            clipActionBar.addView(tvClipCount, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            clipActionBar.addView(btnCaptureClip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dpToPx(4) })
            clipActionBar.addView(btnClearClips, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            clipsContainer.addView(clipActionBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpToPx(6) })

            val etClipSearch = android.widget.EditText(this).apply {
                hint = "Search clips..."
                textSize = 11f
                setText(lastClipSearchQuery)
                setTextColor(Color.parseColor(textPrimaryHex))
                setHintTextColor(Color.parseColor(textSecondaryHex))
                setSingleLine(true)
                setPadding(dpToPx(8), dpToPx(5), dpToPx(8), dpToPx(5))
                background = makeServicePill(pillFillHex, pillStrokeHex, 8f)
            }
            clipsContainer.addView(etClipSearch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpToPx(6) })

            val clipsListLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            clipsContainer.addView(clipsListLayout)

            fun readPinnedClipIds(): MutableSet<String> {
                return prefs.getStringSet(KEY_CLIPBOARD_PINNED_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()
            }

            fun savePinnedClipIds(ids: Set<String>) {
                prefs.edit().putStringSet(KEY_CLIPBOARD_PINNED_IDS, ids.toSet()).apply()
            }

            fun maskSecretPreview(raw: String): String {
                val otpRegex = Regex("\\b\\d{4,8}\\b")
                return if (otpRegex.containsMatchIn(raw) && (raw.contains("code", true) || raw.contains("otp", true) || raw.contains("pin", true) || raw.length <= 10)) {
                    otpRegex.replace(raw, "••••")
                } else raw
            }

            fun renderClipsList() {
                clipboardIoExecutor.execute {
                    val rawEntries = runCatching { ragStore.listClipboardVaultEntries(25) }.getOrDefault(emptyList())
                    val nowMs = System.currentTimeMillis()
                    val otpRegex = Regex("\\b\\d{4,8}\\b")
                    val otpContextRegex = Regex("\\b(otp|code|verify|verification|pin|passcode|token|2fa|auth)\\b", RegexOption.IGNORE_CASE)
                    val activeEntries = rawEntries.filter { entry ->
                        val trimmed = entry.rawText.trim()
                        val looksOtp = trimmed.length <= 48 &&
                            otpRegex.containsMatchIn(trimmed) &&
                            (trimmed.all { it.isDigit() || it == '-' || it == ' ' } && trimmed.count { it.isDigit() } in 4..8 ||
                                otpContextRegex.containsMatchIn(trimmed))
                        val expired = looksOtp && (nowMs - entry.createdAtMs > 30_000L)
                        if (expired) {
                            runCatching { ragStore.deleteClipboardVaultEntry(entry.id) }
                        }
                        !expired
                    }
                    val pinnedIds = readPinnedClipIds()
                    val q = lastClipSearchQuery.trim()
                    val filtered = if (q.isEmpty()) activeEntries else activeEntries.filter { it.rawText.contains(q, ignoreCase = true) }
                    val sorted = filtered.sortedWith(
                        compareByDescending<ClipboardVaultEntry> { it.id in pinnedIds }
                            .thenByDescending { it.createdAtMs }
                    )
                    mainHandler.post {
                        if (!clipsListLayout.isAttachedToWindow || miniSliderView == null) return@post
                        clipsListLayout.removeAllViews()
                        tvClipCount.text = "${sorted.size} saved · SQLite v4 (30s OTP TTL)"
                        if (sorted.isEmpty()) {
                            clipsListLayout.addView(TextView(this@FloatingVolumeService).apply {
                                text = "Vault empty. Tap + Cap while Clips tab is open to snapshot clipboard."
                                textSize = 10f
                                setTextColor(Color.parseColor(textSecondaryHex))
                                setPadding(0, dpToPx(6), 0, dpToPx(6))
                            })
                            return@post
                        }
                        val shown = sorted.take(10)
                        for (entry in shown) {
                            val cId = entry.id
                            val cText = entry.rawText
                            val cPinned = cId in pinnedIds

                            val rowCard = LinearLayout(this@FloatingVolumeService).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
                                background = makeServicePill(
                                    pillFillHex,
                                    if (cPinned) "#F59E0B" else pillStrokeHex,
                                    8f
                                )
                            }
                            rowCard.addView(TextView(this@FloatingVolumeService).apply {
                                text = maskSecretPreview(cText)
                                textSize = 11f
                                maxLines = 2
                                setTextColor(Color.parseColor(textPrimaryHex))
                            })
                            val rowBtns = LinearLayout(this@FloatingVolumeService).apply {
                                orientation = LinearLayout.HORIZONTAL
                                setPadding(0, dpToPx(4), 0, 0)
                            }
                            fun mkSmallBtn(label: String, bgHex: String, strokeHex: String, fgHex: String, onClick: () -> Unit): Button {
                                return Button(this@FloatingVolumeService).apply {
                                    text = label
                                    textSize = 9f
                                    isAllCaps = false
                                    setSingleLine(true)
                                    minWidth = 0
                                    minimumWidth = 0
                                    minHeight = 0
                                    minimumHeight = 0
                                    setTextColor(Color.parseColor(fgHex))
                                    setPadding(dpToPx(6), dpToPx(3), dpToPx(6), dpToPx(3))
                                    background = makeServicePill(bgHex, strokeHex, 6f)
                                    setOnClickListener {
                                        onClick()
                                        resetMiniSliderTimeout()
                                    }
                                }
                            }
                            val bCopy = mkSmallBtn("Copy", accentFillHex, accentStrokeHex, accentTextHex) {
                                try {
                                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Ferrite Clip", cText))
                                    Toast.makeText(this@FloatingVolumeService, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                                } catch (_: Exception) {}
                            }
                            val bPin = mkSmallBtn(
                                if (cPinned) "Unpin" else "Pin",
                                if (cPinned) "#451A03" else pillFillHex,
                                if (cPinned) "#F59E0B" else pillStrokeHex,
                                if (cPinned) "#FCD34D" else textSecondaryHex
                            ) {
                                val nextPinned = readPinnedClipIds()
                                if (cPinned) nextPinned.remove(cId) else nextPinned.add(cId)
                                savePinnedClipIds(nextPinned)
                                renderClipsList()
                            }
                            val bAskAi = mkSmallBtn("AI", "#2E1065", "#8B5CF6", "#DDD6FE") {
                                val chatIntent = Intent(this@FloatingVolumeService, MainActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    putExtra(EXTRA_OPEN_CHAT_PROMPT, cText)
                                }
                                try {
                                    startActivity(chatIntent)
                                    dismissMiniSlider()
                                } catch (_: Exception) {}
                            }
                            val bDel = mkSmallBtn("✕", "#450A0A", "#EF4444", "#FCA5A5") {
                                clipboardIoExecutor.execute {
                                    runCatching { ragStore.deleteClipboardVaultEntry(cId) }
                                    val nextPinned = readPinnedClipIds()
                                    if (nextPinned.remove(cId)) savePinnedClipIds(nextPinned)
                                    mainHandler.post {
                                        if (clipsListLayout.isAttachedToWindow && miniSliderView != null) {
                                            renderClipsList()
                                            repositionMiniSliderCallback?.invoke()
                                        }
                                    }
                                }
                            }

                            rowBtns.addView(bCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpToPx(3) })
                            rowBtns.addView(bPin, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpToPx(3) })
                            rowBtns.addView(bAskAi, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply { marginEnd = dpToPx(3) })
                            rowBtns.addView(bDel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                            rowCard.addView(rowBtns)

                            clipsListLayout.addView(rowCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                bottomMargin = dpToPx(5)
                            })
                        }
                    }
                }
            }

            syncClipsTabCallback = { renderClipsList() }

            etClipSearch.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    lastClipSearchQuery = s?.toString().orEmpty()
                    renderClipsList()
                    resetMiniSliderTimeout()
                }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })

            btnCaptureClip.setOnClickListener {
                try {
                    val fgNow = queryForegroundAppPackage()?.lowercase().orEmpty()
                    val passwordMgr = fgNow.contains("bitwarden") || fgNow.contains("onepassword") ||
                        fgNow.contains("agilebits") || fgNow.contains("dashlane") ||
                        fgNow.contains("keepass") || fgNow.contains("lastpass") ||
                        fgNow.contains("proton.pass") || fgNow.contains("enpass")
                    if (passwordMgr) {
                        Toast.makeText(this@FloatingVolumeService, "Skipped: Password manager foreground", Toast.LENGTH_SHORT).show()
                        resetMiniSliderTimeout()
                        return@setOnClickListener
                    }
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val primaryClip = cm.primaryClip
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        primaryClip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
                    ) {
                        Toast.makeText(this@FloatingVolumeService, "Sensitive clip skipped (password/OTP)", Toast.LENGTH_SHORT).show()
                        resetMiniSliderTimeout()
                        return@setOnClickListener
                    }
                    val clipText = primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.coerceToText(this@FloatingVolumeService)
                        ?.toString()
                        ?.trim()
                    if (clipText.isNullOrBlank()) {
                        Toast.makeText(this@FloatingVolumeService, "Clipboard empty or OS restricted", Toast.LENGTH_SHORT).show()
                    } else {
                        val safeClip = clipText.take(600)
                        clipboardIoExecutor.execute {
                            runCatching { ragStore.saveClipboardVaultEntry("Volume Panel", safeClip) }
                            mainHandler.post {
                                if (clipsListLayout.isAttachedToWindow && miniSliderView != null) {
                                    renderClipsList()
                                    repositionMiniSliderCallback?.invoke()
                                }
                                Toast.makeText(this@FloatingVolumeService, "Captured to Vault (SQLite v4)", Toast.LENGTH_SHORT).show()
                                FeedMemoryCatcher.offerTextFeed(this@FloatingVolumeService, "Clipboard Vault", safeClip)
                            }
                        }
                    }
                } catch (_: Exception) {
                    Toast.makeText(this@FloatingVolumeService, "Unable to read clipboard", Toast.LENGTH_SHORT).show()
                }
                resetMiniSliderTimeout()
            }

            btnClearClips.setOnClickListener {
                val pinnedIds = readPinnedClipIds()
                clipboardIoExecutor.execute {
                    runCatching { ragStore.clearUnpinnedClipboardVault(pinnedIds) }
                    mainHandler.post {
                        if (clipsListLayout.isAttachedToWindow && miniSliderView != null) {
                            renderClipsList()
                            repositionMiniSliderCallback?.invoke()
                        }
                    }
                }
                resetMiniSliderTimeout()
            }

            renderClipsList()
            panel.addView(clipsContainer)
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
        scrollContainerRef = scrollContainer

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
        val initialFlags = if (drawerTab == "clips") 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val sliderLp = WindowManager.LayoutParams(
            sliderWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            initialFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
        }
        miniSliderLayoutParams = sliderLp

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
            miniSliderLayoutParams = null
            syncMiniSliderCallback = null
            repositionMiniSliderCallback = null
        }
    }

    private fun resetMiniSliderTimeout() {
        mainHandler.removeCallbacks(dismissSliderRunnable)
        val timeoutMs = if (drawerTab == "clips") 12_000L else 4500L
        mainHandler.postDelayed(dismissSliderRunnable, timeoutMs)
    }

    private fun dismissMiniSlider() {
        mainHandler.removeCallbacks(dismissSliderRunnable)
        syncMiniSliderCallback = null
        repositionMiniSliderCallback = null
        miniSliderLayoutParams = null
        safeRemoveView(miniSliderView)
        miniSliderView = null
        if (!activeBtEqHeld) {
            releaseHardwareEq()
        }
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
            STREAM_NOTIFICATION -> "NOTIF"
            STREAM_ALARM -> "ALARM"
            STREAM_VOICE -> "CALL"
            else -> "MEDIA"
        }
    }

    private fun getSelectedAudioStream(): Int {
        return when (prefs.getString(KEY_AUDIO_STREAM, DEFAULT_STREAM)) {
            STREAM_RING -> AudioManager.STREAM_RING
            STREAM_NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
            STREAM_ALARM -> AudioManager.STREAM_ALARM
            STREAM_VOICE -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
    }

    private fun seedObservedStreamVolumes() {
        trackedHistoryStreams.forEach { s ->
            lastObservedVolByStream[s] = audioManager.getStreamVolume(s)
        }
    }

    private fun recordTrackedVolumeHistory(
        stream: Int,
        oldVol: Int,
        newVol: Int,
        source: String,
        detail: String = ""
    ) {
        lastObservedVolByStream[stream] = newVol
        internalVolSuppressUntilMs[stream] = SystemClock.elapsedRealtime() + 500L
        if (oldVol == newVol && source != "Mute" && source != "Unmute") return
        val maxV = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        VolumeHistoryStore.record(
            context = this,
            stream = stream,
            oldVol = oldVol,
            newVol = newVol,
            maxVol = maxV,
            source = source,
            detail = detail
        )
    }

    private fun getMaxAllowedVolume(stream: Int): Int {
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        val limitPct = prefs.getInt(KEY_MAX_VOLUME_LIMIT_PCT, DEFAULT_MAX_VOLUME_LIMIT_PCT).coerceIn(30, 100)
        val presetMax = ((maxVol * limitPct) / 100f).roundToInt().coerceIn(1, maxVol)
        val guardMax = HeadphoneSafetyGuard.getCeilingLevel(prefs, audioManager, stream)
        return min(presetMax, guardMax).coerceIn(1, maxVol)
    }

    private fun recordVolumeUndoSnapshot(stream: Int, previousVol: Int, reason: String) {
        val now = System.currentTimeMillis()
        val lastTs = prefs.getLong(KEY_LAST_UNDO_TS_MS, 0L)
        val lastStream = prefs.getInt(KEY_LAST_UNDO_STREAM, -1)
        val lastReason = prefs.getString(KEY_LAST_UNDO_REASON, "") ?: ""
        // Coalesce rapid repeated +/- taps within 1.5s so undo jumps back to the volume before the burst
        if (reason == "Step" && lastReason == "Step" && lastStream == stream && (now - lastTs) < 1500L) {
            return
        }
        val maxV = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        val pct = ((previousVol.toFloat() / maxV) * 100f).roundToInt().coerceIn(0, 100)
        prefs.edit()
            .putInt(KEY_LAST_UNDO_STREAM, stream)
            .putInt(KEY_LAST_UNDO_VOL, previousVol)
            .putInt(KEY_LAST_UNDO_PCT, pct)
            .putString(KEY_LAST_UNDO_REASON, reason)
            .putLong(KEY_LAST_UNDO_TS_MS, now)
            .apply()
    }

    private fun performQuickUndoVolume() {
        val undoStream = prefs.getInt(KEY_LAST_UNDO_STREAM, -1)
        val undoVol = prefs.getInt(KEY_LAST_UNDO_VOL, -1)
        val undoPct = prefs.getInt(KEY_LAST_UNDO_PCT, -1)
        if (undoStream < 0 || undoVol < 0) return
        val curBeforeUndo = audioManager.getStreamVolume(undoStream)
        val maxAllowed = getMaxAllowedVolume(undoStream)
        safeSetStreamVolume(undoStream, undoVol.coerceIn(0, maxAllowed), AudioManager.FLAG_SHOW_UI)
        val actualUndoVol = audioManager.getStreamVolume(undoStream)
        recordTrackedVolumeHistory(undoStream, curBeforeUndo, actualUndoVol, "Quick Undo")
        prefs.edit()
            .remove(KEY_LAST_UNDO_VOL)
            .remove(KEY_LAST_UNDO_TS_MS)
            .remove(KEY_LAST_UNDO_REASON)
            .apply()
        refreshPercentBadge()
        handleGlyphView?.invalidate()
        syncMiniSliderCallback?.invoke()
        refreshForegroundNotification()
        Toast.makeText(this, "Volume restored to ${undoPct.coerceIn(0, 100)}%", Toast.LENGTH_SHORT).show()
    }

    private fun buildActiveRuleSummaryText(): String {
        val quietActive = isQuietHoursCurrentlyActive()
        val appLabel = if (prefs.getBoolean(KEY_PER_APP_RULES_ENABLED, false)) {
            prefs.getString(KEY_ACTIVE_APP_RULE_LABEL, "") ?: ""
        } else ""
        val btLabel = if (prefs.getBoolean(KEY_BT_DEVICE_RULES_ENABLED, DEFAULT_BT_DEVICE_RULES_ENABLED)) {
            prefs.getString(KEY_ACTIVE_BT_RULE_NAME, "") ?: ""
        } else ""
        val manualOverride = prefs.getBoolean(KEY_MANUAL_OVERRIDE, false)
        val extAudio = isExternalAudioConnected()
        return when {
            manualOverride -> "Manual Override · Tap to see rule priority"
            quietActive -> "Quiet Hours (Top priority · overrides App & BT)"
            appLabel.isNotBlank() -> "App Rule: $appLabel (Wins over Bluetooth)"
            btLabel.isNotBlank() -> "BT Profile: $btLabel (Wins over Speaker)"
            extAudio -> "Headphones Connected · Tap for rule order"
            else -> "Speaker · Manual (Tap for rule priority)"
        }
    }

    private fun adjustVolumeByStep(stepSign: Int) {
        val stepSize = prefs.getInt(KEY_VOLUME_STEP, DEFAULT_VOLUME_STEP).coerceAtLeast(1)
        adjustVolumeByDelta(stepSign * stepSize, recordUndo = true)
    }

    private fun adjustVolumeByDelta(delta: Int, recordUndo: Boolean = true) {
        if (delta == 0) return
        val stream = getSelectedAudioStream()
        val current = audioManager.getStreamVolume(stream)
        if (recordUndo) {
            recordVolumeUndoSnapshot(stream, current, "Step")
        }
        setVolumeClamped(current + delta, source = if (isScrubbing) "Edge Scrub" else "Step")
    }

    private fun enforceActiveStreamMaxCap() {
        val stream = getSelectedAudioStream()
        val maxAllowed = getMaxAllowedVolume(stream)
        val cur = audioManager.getStreamVolume(stream)
        if (cur > maxAllowed) {
            safeSetStreamVolume(stream, maxAllowed, 0)
            val actual = audioManager.getStreamVolume(stream)
            recordTrackedVolumeHistory(stream, cur, actual, "Headphone Guard", "Ceiling cap")
        }
        if (stream != AudioManager.STREAM_MUSIC) {
            val headRes = HeadphoneSafetyGuard.enforceCeilingIfHeadphones(
                context = this,
                prefs = prefs,
                audioManager = audioManager,
                stream = AudioManager.STREAM_MUSIC,
                showToast = false
            )
            if (headRes.clamped) {
                recordTrackedVolumeHistory(
                    AudioManager.STREAM_MUSIC,
                    headRes.oldVol,
                    headRes.newVol,
                    "Headphone Guard",
                    "Ceiling ${HeadphoneSafetyGuard.getCeilingPct(prefs)}%"
                )
            }
        }
    }

    private fun setVolumeClamped(target: Int, source: String = "Step") {
        val stream = getSelectedAudioStream()
        if (audioManager.isVolumeFixed) {
            showFixedVolumeHint()
            return
        }
        if (prefs.getBoolean(KEY_VOLUME_LOCK_ENABLED, false) &&
            (source == "Step" || source == "Edge Scrub" || source == "Slider")
        ) {
            mainHandler.post {
                Toast.makeText(this, "Volume Lock active · long-press pill to unlock", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val prev = audioManager.getStreamVolume(stream)
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        val maxAllowed = getMaxAllowedVolume(stream)
        val clamped = target.coerceIn(0, maxAllowed)
        if (!safeSetStreamVolume(stream, clamped, AudioManager.FLAG_SHOW_UI)) return
        val actual = audioManager.getStreamVolume(stream)
        if (source != "Per-App Rule" && lastForegroundPackage.isNotBlank()) {
            multiAppVolumeRestore.onUserManualChange(lastForegroundPackage, stream, actual)
        }
        val actualPct = CoreVolumeStateHelper.levelToPercent(actual, maxVol)
        val milestone = when {
            actual == maxAllowed && target > maxAllowed -> 999
            actualPct >= 99 -> 100
            actualPct in 48..52 -> 50
            actualPct in 8..12 -> 10
            else -> -1
        }
        if (milestone >= 0 && milestone != lastDetentMilestone) {
            lastDetentMilestone = milestone
            floatingView?.let { v ->
                triggerHapticIfEnabled(v)
                if (milestone == 999) {
                    mainHandler.postDelayed({ triggerHapticIfEnabled(v) }, 75L)
                }
            }
        } else if (milestone < 0) {
            lastDetentMilestone = -1
        }
        recordTrackedVolumeHistory(stream, prev, actual, source)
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
                            safeUpdateViewLayout(root, layoutParams)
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
                            safeUpdateViewLayout(root, layoutParams)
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
                root.visibility = if (isEdgeHandleHidden()) View.GONE else View.VISIBLE
                safeUpdateViewLayout(root, layoutParams)
            }
            if (!isEdgeHandleHidden()) {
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
        if (prefs.getBoolean(KEY_OLED_PIXEL_SHIFT, true)) {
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
                safeUpdateViewLayout(view, layoutParams)
            }
        }
        brightnessFloatingView?.let { bView ->
            if (bView.isAttachedToWindow) {
                val (bx, by) = clampBrightnessCoordinates(brightnessLayoutParams.x, brightnessLayoutParams.y + deltaY)
                brightnessLayoutParams.x = getDockedEdgeX(bx, brightnessHandleW)
                brightnessLayoutParams.y = by
                safeUpdateViewLayout(bView, brightnessLayoutParams)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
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
                        safeUpdateViewLayout(v, brightnessLayoutParams)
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
                        safeUpdateViewLayout(v, brightnessLayoutParams)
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
        val cal = Calendar.getInstance()
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return VolumeRulesAndStateEvaluator.isWithinQuietHours(
            enabled = prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, false),
            startHhMm = prefs.getString(KEY_QUIET_START, DEFAULT_QUIET_START),
            endHhMm = prefs.getString(KEY_QUIET_END, DEFAULT_QUIET_END),
            currentMinuteOfDay = nowMin
        )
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
        val restores = if (lastForegroundPackage.isNotBlank()) {
            listOfNotNull(multiAppVolumeRestore.onLeaveApp(lastForegroundPackage))
        } else {
            multiAppVolumeRestore.clearAll()
        }
        val legacyStream = preAppSavedStream
        val legacyVol = preAppSavedVolume
        val legacyRestore = preAppRestoreOnExit
        preAppSavedStream = null
        preAppSavedVolume = null
        preAppRestoreOnExit = false
        val effective = if (restores.isNotEmpty()) {
            restores
        } else if (legacyRestore && legacyStream != null && legacyVol != null) {
            listOf(legacyStream to legacyVol)
        } else {
            emptyList()
        }
        if (effective.isNotEmpty()) {
            effective.forEach { (savedStream, savedVol) ->
                val maxAllowed = getMaxAllowedVolume(savedStream)
                safeSetStreamVolume(savedStream, savedVol.coerceIn(0, maxAllowed), 0)
            }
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
            val curVolBeforeRule = audioManager.getStreamVolume(s)
            val maxV = audioManager.getStreamMaxVolume(s).coerceAtLeast(1)
            val maxAllowed = getMaxAllowedVolume(s)
            val targetLevel = ((tVol / 100f) * maxV).roundToInt().coerceIn(0, maxAllowed)
            if (lastForegroundPackage.isNotBlank()) {
                multiAppVolumeRestore.onEnterApp(lastForegroundPackage, s, curVolBeforeRule, targetLevel, rExit)
            } else {
                if (preAppSavedStream != null && preAppSavedStream != s) {
                    restorePreAppVolumeIfNeeded()
                }
                if (preAppSavedStream == null) {
                    preAppSavedStream = s
                    preAppSavedVolume = curVolBeforeRule
                    preAppRestoreOnExit = rExit
                } else {
                    preAppRestoreOnExit = preAppRestoreOnExit || rExit
                }
            }
            val appName = ruleObj.optString("appLabel", "App rule").ifBlank { "App rule" }
            if (targetLevel != curVolBeforeRule) {
                recordVolumeUndoSnapshot(s, curVolBeforeRule, appName)
            }
            safeSetStreamVolume(s, targetLevel, 0)
            val actualRuleVol = audioManager.getStreamVolume(s)
            recordTrackedVolumeHistory(s, curVolBeforeRule, actualRuleVol, "Per-App Rule", appName)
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
            val btRulesOn = prefs.getBoolean(KEY_BT_DEVICE_RULES_ENABLED, DEFAULT_BT_DEVICE_RULES_ENABLED)
            val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
            if (btRulesOn || mode == DEVICE_MODE_AUTO) {
                activeBtRuleId = null
                handleAudioDeviceChange(forceApplyOnEnable = true)
                return
            }
            if (restoreId.isNotEmpty() && restoreId != "custom") {
                findPresetById(restoreId)?.let { applyPresetFromService(it, isManualTap = false) }
            }
        }

        if (prefs.getBoolean(KEY_EXTRA_DIM_DUSK_DAWN, false)) {
            val cal = Calendar.getInstance()
            val m = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val shouldDim = m >= 19 * 60 || m < 6 * 60 + 30
            if (shouldDim != prefs.getBoolean(KEY_EXTRA_DIM_ENABLED, false)) {
                prefs.edit().putBoolean(KEY_EXTRA_DIM_ENABLED, shouldDim).apply()
                syncExtraDimOverlay()
            }
        }

        val ovStatus = ScheduleRuleEngine.getTempOverrideStatus(prefs)
        if (!ovStatus.active) {
            val cal = Calendar.getInstance()
            val dow = cal.get(Calendar.DAY_OF_WEEK) - 1
            val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val schedRules = ScheduleRuleEngine.parseSchedulesJson(prefs.getString(ScheduleRuleEngine.PREF_SCHEDULED_RULES, "") ?: "")
            val activeSched = schedRules.firstOrNull { ScheduleRuleEngine.isScheduleActiveAt(it, dow, nowMin) }
            val activeSchedId = activeSched?.id.orEmpty()
            if (activeSchedId != lastAppliedScheduleId) {
                val prevSchedId = lastAppliedScheduleId
                lastAppliedScheduleId = activeSchedId
                if (activeSched != null) {
                    if (prevSchedId.isEmpty()) {
                        preSchedulePresetId = prefs.getString("active_preset_id", "") ?: ""
                    }
                    findPresetById(activeSched.presetId)?.let { applyPresetFromService(it, isManualTap = false) }
                } else if (preSchedulePresetId.isNotEmpty() && preSchedulePresetId != "custom") {
                    val toRestore = preSchedulePresetId
                    preSchedulePresetId = ""
                    findPresetById(toRestore)?.let { applyPresetFromService(it, isManualTap = false) }
                } else {
                    preSchedulePresetId = ""
                }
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
        val wasMatchedApp = lastForegroundMatchedRule
        val nextMatchedPresetId = matchedRuleNow?.optString("presetId")
        lastForegroundPackage = fgPkgNow
        lastForegroundMatchedRule = !nextMatchedPresetId.isNullOrEmpty()
        if (CoreVolumeStateHelper.shouldClearManualOverride(nextMatchedPresetId, wasMatchedApp)) {
            prefs.edit().putBoolean(KEY_MANUAL_OVERRIDE, false).apply()
        }

        if (prefs.getBoolean(KEY_PER_APP_SNAP_MEMORY, false)) {
            val snapKey = "app_y_snap_" + fgPkgNow
            if (prefs.contains(snapKey)) {
                val savedAppY = prefs.getInt(snapKey, layoutParams.y)
                val (cx, cy) = clampCoordinates(layoutParams.x, savedAppY)
                layoutParams.x = cx
                layoutParams.y = cy
                floatingView?.let { safeUpdateViewLayout(it, layoutParams) }
            }
        }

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
                val btRulesOn = prefs.getBoolean(KEY_BT_DEVICE_RULES_ENABLED, DEFAULT_BT_DEVICE_RULES_ENABLED)
                val mode = prefs.getString(KEY_AUDIO_DEVICE_MODE, DEFAULT_AUDIO_DEVICE_MODE) ?: DEVICE_MODE_OFF
                if (btRulesOn || mode == DEVICE_MODE_AUTO) {
                    activeBtRuleId = null
                    handleAudioDeviceChange(forceApplyOnEnable = true)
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
        if (prefs.getBoolean(KEY_PER_APP_SNAP_MEMORY, false) && lastForegroundPackage.isNotBlank()) {
            editor.putInt("app_y_snap_" + lastForegroundPackage, cleanY)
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
        private const val LEGACY_PREFS_NAME = "floating_volume_prefs"
        private const val KEY_LEGACY_PREFS_MIGRATED = "v57_legacy_prefs_migrated"

        @Synchronized
        fun openCanonicalPrefs(context: Context): SharedPreferences {
            val appCtx = context.applicationContext ?: context
            val canonical = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (canonical.getBoolean(KEY_LEGACY_PREFS_MIGRATED, false)) {
                return canonical
            }
            val legacy = appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            val legacyAll = legacy.all
            val editor = canonical.edit()
            if (legacyAll.isNotEmpty()) {
                for ((key, value) in legacyAll) {
                    if (value == null) continue
                    when (key) {
                        SlimeEvolutionManager.KEY_XP_POINTS -> {
                            val legacyXp = (value as? Number)?.toInt() ?: 0
                            val currentXp = canonical.getInt(key, 0)
                            editor.putInt(key, maxOf(currentXp, legacyXp))
                        }
                        SlimeEvolutionManager.KEY_ACTIVE_SECONDS -> {
                            val legacySec = (value as? Number)?.toLong() ?: 0L
                            val currentSec = canonical.getLong(key, 0L)
                            editor.putLong(key, maxOf(currentSec, legacySec))
                        }
                        else -> {
                            if (!canonical.contains(key)) {
                                when (value) {
                                    is Boolean -> editor.putBoolean(key, value)
                                    is Int -> editor.putInt(key, value)
                                    is Long -> editor.putLong(key, value)
                                    is Float -> editor.putFloat(key, value)
                                    is String -> editor.putString(key, value)
                                    is Set<*> -> {
                                        @Suppress("UNCHECKED_CAST")
                                        editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                                    }
                                }
                            }
                        }
                    }
                }
            }
            editor.putBoolean(KEY_LEGACY_PREFS_MIGRATED, true)
            editor.apply()
            seedBackupDefaultsIfMissing(canonical)
            return canonical
        }

        private const val KEY_BACKUP_DEFAULTS_SEEDED = "v79_backup_defaults_seeded"

        /**
         * Seeds the user's attached floating-volume-backup_81d300c9.json settings as idempotent
         * first-run defaults without overwriting any key already customized by the user.
         */
        private fun seedBackupDefaultsIfMissing(prefs: SharedPreferences) {
            if (prefs.getBoolean(KEY_BACKUP_DEFAULTS_SEEDED, false)) return
            val e = prefs.edit()
            fun putIntDef(k: String, v: Int) { if (!prefs.contains(k)) e.putInt(k, v) }
            fun putLongDef(k: String, v: Long) { if (!prefs.contains(k)) e.putLong(k, v) }
            fun putFloatDef(k: String, v: Float) { if (!prefs.contains(k)) e.putFloat(k, v) }
            fun putBoolDef(k: String, v: Boolean) { if (!prefs.contains(k)) e.putBoolean(k, v) }
            fun putStrDef(k: String, v: String) { if (!prefs.contains(k)) e.putString(k, v) }

            putIntDef(KEY_WIDTH_DP, 12)
            putIntDef(KEY_HEIGHT_DP, 130)
            putIntDef(KEY_TRANSPARENCY_PCT, 5)
            putIntDef(KEY_OVERLAY_COLOR, android.graphics.Color.parseColor("#06B6D4"))
            putStrDef(KEY_AUDIO_STREAM, STREAM_MUSIC)
            putBoolDef(KEY_DARK_THEME, true)
            putStrDef(KEY_HAPTIC_STRENGTH, HAPTIC_MEDIUM)
            putBoolDef(KEY_HOLD_TO_REPEAT, true)
            putBoolDef(KEY_AUTO_BOOT, true)
            putBoolDef(KEY_POSITION_LOCKED, false)
            putBoolDef(KEY_ROTATE_TOAST, true)
            putIntDef(KEY_AUTO_DIM_SEC, 3)
            putIntDef(KEY_DIM_OPACITY_PCT, 0)
            putIntDef(KEY_VOLUME_STEP, 1)
            putIntDef(KEY_MAX_VOLUME_LIMIT_PCT, 99)
            putBoolDef(KEY_SWIPE_SCRUB, true)
            putStrDef(KEY_SINGLE_TAP_BEHAVIOR, SINGLE_TAP_OPEN_PANEL)
            putStrDef(KEY_DISPLAY_MODE, DISPLAY_MINIMAL)
            putStrDef(KEY_HANDLE_ICON_STYLE, ICON_STYLE_BARS)
            putBoolDef(KEY_SMOOTH_FADE, true)
            putBoolDef(KEY_HIDE_FULLSCREEN, false)
            putBoolDef(KEY_PAUSE_IN_PROTECTED_APPS, true)
            putBoolDef(KEY_OLED_PIXEL_SHIFT, true)
            putBoolDef(KEY_AVOID_SAFE_ZONES, true)
            putBoolDef(KEY_BRIGHTNESS_HANDLE_ENABLED, false)
            putIntDef(KEY_BRIGHTNESS_COLOR, android.graphics.Color.parseColor("#F59E0B"))
            putIntDef(KEY_BRIGHTNESS_WIDTH_DP, 12)
            putIntDef(KEY_BRIGHTNESS_HEIGHT_DP, 160)
            putBoolDef(KEY_SHOW_BRIGHTNESS_IN_SLIDER, true)
            putStrDef(KEY_PILL_EDGE_ANCHOR, "right")
            putFloatDef(KEY_PILL_POS_X_FRAC_PORTRAIT, 1f)
            putFloatDef(KEY_PILL_POS_X_FRAC_LANDSCAPE, 1f)
            putBoolDef(KEY_UNPLUG_MUTE_GUARD, false)
            putBoolDef(KEY_VOLUME_LOCK_ENABLED, false)
            putIntDef(KEY_POS_Y_PORTRAIT, 333)
            putIntDef(KEY_POS_Y_LANDSCAPE, 260)
            putIntDef(KEY_BRIGHTNESS_POS_X_PORTRAIT, 0)
            putIntDef(KEY_BRIGHTNESS_POS_Y_PORTRAIT, 736)
            putIntDef(KEY_BRIGHTNESS_POS_Y_LANDSCAPE, 158)
            putStrDef(KEY_GESTURE_DOUBLE_TAP, ACTION_ID_MUTE)
            putStrDef(KEY_GESTURE_TRIPLE_TAP, ACTION_ID_NONE)
            putStrDef(KEY_GESTURE_INWARD_FLICK, ACTION_ID_NONE)
            putStrDef(KEY_GESTURE_LOCKED_LONG_PRESS, ACTION_ID_NONE)
            putStrDef(KEY_GESTURE_SWIPE_UP_DIAGONAL, ACTION_ID_FLASHLIGHT)
            putStrDef(KEY_GESTURE_SWIPE_DOWN_DIAGONAL, ACTION_ID_TOGGLE_BRIGHTNESS)
            putBoolDef(KEY_QUIET_HOURS_ENABLED, false)
            putStrDef(KEY_QUIET_START, "22:30")
            putStrDef(KEY_QUIET_END, "07:00")
            putStrDef(KEY_QUIET_PRESET_ID, "bedtime")
            putBoolDef(KEY_PER_APP_RULES_ENABLED, false)
            putStrDef(KEY_AUDIO_DEVICE_MODE, DEVICE_MODE_TOAST)
            putStrDef(KEY_HEADPHONE_PRESET_ID, "default")
            putStrDef(KEY_SPEAKER_PRESET_ID, "default")
            putBoolDef(KEY_BT_DEVICE_RULES_ENABLED, true)
            putStrDef(KEY_VOLUME_PANEL_SKIN, SKIN_ANDROID14)
            putBoolDef(KEY_SHOW_ALL_STREAMS, true)
            putBoolDef(KEY_EXTRA_DIM_ENABLED, false)
            putIntDef(KEY_EXTRA_DIM_OPACITY_PCT, 49)
            putIntDef(KEY_EXTRA_DIM_WARMTH_PCT, 30)
            putBoolDef(KEY_EQ_ENABLED, false)
            putStrDef(KEY_EQ_PRESET_ID, "flat")
            putStrDef(KEY_EQ_BANDS_CSV, "0,0,0,0,0")
            putIntDef(KEY_EQ_BASS_BOOST_PCT, 0)
            putBoolDef(KEY_CLIPBOARD_VAULT_ENABLED, false)
            putBoolDef(KEY_EDGE_GESTURES_ENABLED, true)
            putBoolDef(KEY_ASSISTIVE_MENU_ENABLED, false)
            putStrDef(KEY_ASSISTIVE_ACTIONS, "flashlight,lock_screen,screenshot,back,home,recents,rotate_toggle,mute")
            putIntDef(KEY_SLEEP_TIMER_MINUTES, 15)
            putBoolDef(KEY_SLEEP_TIMER_FADE_AUDIO, true)
            putBoolDef(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, false)
            putBoolDef(SmartScreenshotController.KEY_ORB_AUTO_FADE, true)
            putBoolDef(SmartScreenshotController.KEY_MAGNIFIER_ENABLED, true)
            putIntDef(SmartScreenshotController.KEY_DEFAULT_CORNER_RADIUS_DP, 48)
            putIntDef(SmartScreenshotController.KEY_ORB_SIZE_DP, 48)
            putIntDef(SmartScreenshotController.KEY_ORB_OPACITY, 88)
            putStrDef(SmartScreenshotController.KEY_ORB_COLOR, "#2563EB")
            putStrDef(SmartScreenshotController.KEY_DEFAULT_MODE, "rect")
            putIntDef(SmartScreenshotController.KEY_DEFAULT_BORDER_DP, 13)
            putStrDef(SmartScreenshotController.KEY_SAVE_FORMAT, "png_transparent")
            putBoolDef(LocalAiAgentController.KEY_AI_ORB_ENABLED, false)
            putStrDef(LocalAiAgentController.KEY_AI_ORB_SKIN, "slime")
            putStrDef(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, "rgb")
            putStrDef(LocalAiAgentController.KEY_AI_ORB_COLOR, "#F59E0B")
            putBoolDef(LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE, true)
            putStrDef(LocalAiAgentController.KEY_AI_ORB_REACTIVITY, "balanced")
            putBoolDef(LocalAiAgentController.KEY_AI_ORB_AUTO_FADE, true)
            putIntDef(LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN, 2)
            putIntDef(LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT, 10)
            putStrDef(LocalAiAgentController.KEY_AI_TAP_MODE, "tool_dock")
            putBoolDef(LocalAiAgentController.KEY_AUTO_READ_SCREEN, true)
            putLongDef(SlimeEvolutionManager.KEY_ACTIVE_SECONDS, 755L)
            putIntDef(SlimeEvolutionManager.KEY_XP_POINTS, 3)
            putStrDef(SlimeEvolutionManager.KEY_ACTIVE_FORM, "playful_l1")
            putBoolDef(SlimeEvolutionManager.KEY_UNLOCK_ALL, false)
            putBoolDef(SlimeEvolutionManager.KEY_POKE_QUIPS_ENABLED, true)
            putStrDef(AgentCompanionRegistry.KEY_PERSONALITY_LONG_PRESS, AgentCompanionRegistry.LONG_PRESS_SLIME_POKE)
            putBoolDef(SlimeSalienceSensor.KEY_PROACTIVE_SENSORS_ENABLED, false)
            putBoolDef(SlimeSalienceSensor.KEY_CLIPBOARD_NUDGE_ENABLED, false)
            putBoolDef(AgentVoiceLoopController.KEY_VOICE_AUTO_CONTINUE, false)
            putBoolDef(LocalMcpBridgeClient.KEY_MCP_ENABLED, false)
            putStrDef(LocalMcpBridgeClient.KEY_MCP_ENDPOINT, "http://127.0.0.1:8787/mcp")
            putBoolDef(KEY_EDGE_HANDLE_ENABLED, true)
            putBoolDef(KEY_CUSTOM_PANEL_ENABLED, true)
            putBoolDef(KEY_OEM_AUTOSTART_CONFIRMED, false)
            putBoolDef(HeadphoneSafetyGuard.KEY_GUARD_ENABLED, false)
            putIntDef(HeadphoneSafetyGuard.KEY_CEILING_PCT, 70)
            putIntDef(HeadphoneSafetyGuard.KEY_REMINDER_MINUTES, 90)
            putBoolDef(VolumeHistoryStore.KEY_VOLUME_HISTORY_ENABLED, true)
            putBoolDef(KEY_DND_SYNC_ENABLED, true)
            putStrDef(KEY_DND_PRESET_ID, "bedtime")
            e.putBoolean(KEY_BACKUP_DEFAULTS_SEEDED, true)
            e.apply()
        }

        const val KEY_PRESETS_JSON = "profile_presets_json"
        const val KEY_WIDTH_DP = "width_dp"
        const val KEY_HEIGHT_DP = "height_dp"
        const val KEY_TRANSPARENCY_PCT = "transparency_pct"
        const val KEY_OVERLAY_COLOR = "overlay_color"
        const val KEY_POSITION_LOCKED = "position_locked"
        // Dark-only theme: retained for legacy prefs & v7.x backup compatibility (always treated as true).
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
        const val KEY_USER_WANTED_SERVICE_RUNNING = "user_wanted_service_running"
        const val KEY_USER_WANTED_BOOT_COUNT = "user_wanted_boot_count"
        const val KEY_EDGE_HANDLE_ENABLED = "edge_handle_enabled"
        const val KEY_EDGE_SNAP_ENABLED = "edge_snap_enabled"
        const val KEY_ACCIDENTAL_VOLUME_GUARD = "accidental_volume_guard"
        const val KEY_PANEL_COMPACT_MODE = "panel_compact_mode"
        const val KEY_CUSTOM_PANEL_ENABLED = "custom_panel_enabled"
        const val KEY_OEM_AUTOSTART_CONFIRMED = "oem_autostart_confirmed"
        const val KEY_LAST_UNDO_STREAM = "last_undo_vol_stream"
        const val KEY_LAST_UNDO_VOL = "last_undo_vol_level"
        const val KEY_LAST_UNDO_PCT = "last_undo_vol_pct"
        const val KEY_LAST_UNDO_REASON = "last_undo_vol_reason"
        const val KEY_LAST_UNDO_TS_MS = "last_undo_vol_ts_ms"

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
        const val KEY_EDGE_GESTURES_ENABLED = "edge_gestures_enabled"
        const val KEY_ASSISTIVE_MENU_ENABLED = "assistive_menu_enabled"
        const val KEY_ASSISTIVE_ACTIONS = "assistive_actions_csv"
        const val KEY_SLEEP_TIMER_MINUTES = "sleep_timer_minutes"
        const val KEY_SLEEP_TIMER_END_MS = "sleep_timer_end_ms"
        const val KEY_SLEEP_TIMER_FADE_AUDIO = "sleep_timer_fade_audio"
        const val KEY_FLASHLIGHT_ON = "flashlight_torch_on"

        const val KEY_EQ_ENABLED = "eq_enabled"
        const val KEY_EQ_PRESET_ID = "eq_preset_id"
        const val KEY_EQ_BANDS_CSV = "eq_bands_csv"
        const val KEY_EQ_BASS_BOOST_PCT = "eq_bass_boost_pct"

        const val KEY_BT_DEVICE_RULES_ENABLED = "bt_device_rules_enabled"
        const val KEY_BT_DEVICE_RULES_JSON = "bt_device_rules_json"
        const val KEY_ACTIVE_BT_RULE_NAME = "active_bt_rule_name"

        const val KEY_CLIPBOARD_VAULT_ENABLED = "clipboard_vault_enabled"
        const val KEY_CLIPBOARD_VAULT_JSON = "clipboard_vault_json"
        const val KEY_CLIPBOARD_PINNED_IDS = "clipboard_pinned_ids"

        const val KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled"
        const val KEY_QUIET_START = "quiet_start_time"
        const val KEY_QUIET_END = "quiet_end_time"
        const val KEY_QUIET_PRESET_ID = "quiet_preset_id"
        const val KEY_DND_SYNC_ENABLED = "dnd_sync_enabled"
        const val KEY_DND_PRESET_ID = "dnd_preset_id"
        const val KEY_DND_PREV_PRESET_ID = "dnd_prev_preset_id"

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

        const val KEY_DUAL_HANDLE_ENABLED = "v72_dual_handle_enabled"
        const val KEY_SECONDARY_HANDLE_BINDING = "v72_secondary_handle_binding"
        const val KEY_PER_APP_SNAP_MEMORY = "v72_per_app_snap_memory"
        const val KEY_PANEL_CORNER_RADIUS_DP = "v72_panel_corner_radius_dp"
        const val KEY_PANEL_OPACITY_PCT = "v72_panel_opacity_pct"
        const val KEY_PANEL_ORIENTATION = "v72_panel_orientation"
        const val KEY_PANEL_DB_READOUT = "v72_panel_db_readout"
        const val KEY_EXTRA_DIM_DUSK_DAWN = "v72_extra_dim_dusk_dawn"
        const val KEY_SLEEP_TIMER_FADE_CURVE = "v72_sleep_timer_fade_curve"
        const val KEY_SLEEP_TIMER_END_ACTION = "v72_sleep_timer_end_action"
        const val KEY_SLEEP_TIMER_SHAKE_EXTEND = "v72_sleep_timer_shake_extend"
        const val KEY_WIDGET_OPACITY_PCT = "v72_widget_opacity_pct"
        const val KEY_GESTURE_LOCKSCREEN_SCOPE = "v72_gesture_lockscreen_scope"
        const val KEY_GESTURE_ORIENTATION_SCOPE = "v72_gesture_orientation_scope"

        const val SKIN_ANDROID14 = "android14"
        const val SKIN_IOS = "ios"
        const val SKIN_MIUI = "miui"
        const val SKIN_ONEUI = "oneui"
        const val SKIN_WAVE = "wave"
        const val SKIN_LIQUID_GLASS = "liquid_glass"
        const val SKIN_NOTHING_DOT = "nothing_dot"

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

        const val KEY_PRE_MUTE_VOLUMES = "v81_pre_mute_volumes_csv"
        const val KEY_UNPLUG_MUTE_GUARD = "v81_unplug_mute_guard"
        const val KEY_VOLUME_LOCK_ENABLED = "v81_volume_lock_enabled"
        const val KEY_PILL_EDGE_ANCHOR = "v81_pill_edge_anchor"
        const val KEY_PILL_POS_X_FRAC_PORTRAIT = "v81_pill_pos_x_frac_portrait"
        const val KEY_PILL_POS_X_FRAC_LANDSCAPE = "v81_pill_pos_x_frac_landscape"

        const val STREAM_MUSIC = "music"
        const val STREAM_RING = "ring"
        const val STREAM_NOTIFICATION = "notification"
        const val STREAM_ALARM = "alarm"
        const val STREAM_VOICE = "voice"
        const val DEFAULT_STREAM = "music"
        const val DEFAULT_DISPLAY_MODE = "minimal"
        const val DEFAULT_SINGLE_TAP_BEHAVIOR = "step_volume"
        const val DEFAULT_HANDLE_ICON_STYLE = "bars"
        const val DEFAULT_AVOID_SAFE_ZONES = true
        const val DEFAULT_PAUSE_IN_PROTECTED_APPS = true
        const val DEFAULT_HAPTIC_STRENGTH = "medium"
        const val DEFAULT_AUDIO_DEVICE_MODE = "toast_confirm"
        const val DEFAULT_HEADPHONE_PRESET_ID = "bedtime"
        const val DEFAULT_SPEAKER_PRESET_ID = "gaming"
        const val DEFAULT_VOLUME_PANEL_SKIN = "android14"
        const val DEFAULT_ASSISTIVE_ACTIONS = "flashlight,lock_screen,screenshot,back,home,recents,rotate_toggle,mute"
        const val DEFAULT_EXTRA_DIM_OPACITY_PCT = 49
        const val DEFAULT_EXTRA_DIM_WARMTH_PCT = 30
        const val DEFAULT_SLEEP_TIMER_MINUTES = 15
        const val DEFAULT_SHOW_ALL_STREAMS = true
        const val DEFAULT_ASSISTIVE_MENU_ENABLED = true
        const val DEFAULT_EDGE_GESTURES_ENABLED = true
        const val DEFAULT_SLEEP_TIMER_FADE_AUDIO = true
        const val DEFAULT_EQ_ENABLED = true
        const val DEFAULT_EQ_PRESET_ID = "flat"
        const val DEFAULT_EQ_BANDS_CSV = "0,0,0,0,0"
        const val DEFAULT_EQ_BASS_BOOST_PCT = 20
        const val DEFAULT_BT_DEVICE_RULES_ENABLED = true
        const val DEFAULT_CLIPBOARD_VAULT_ENABLED = true

        const val DEFAULT_WIDTH_DP = 44
        const val DEFAULT_HEIGHT_DP = 96
        const val DEFAULT_TRANSPARENCY_PCT = 55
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
        const val ACTION_UNDO_VOLUME = "com.example.floatingvolume.ACTION_UNDO_VOLUME"
        const val ACTION_OPEN_PANEL = "com.example.floatingvolume.ACTION_OPEN_PANEL"
        const val ACTION_OPEN_ASSISTIVE = "com.example.floatingvolume.ACTION_OPEN_ASSISTIVE"
        const val ACTION_TOGGLE_EXTRA_DIM = "com.example.floatingvolume.ACTION_TOGGLE_EXTRA_DIM"
        const val ACTION_TOGGLE_TORCH = "com.example.floatingvolume.ACTION_TOGGLE_TORCH"
        const val ACTION_START_SLEEP_TIMER = "com.example.floatingvolume.ACTION_START_SLEEP_TIMER"
        const val ACTION_EXTEND_SLEEP_TIMER_15M = "com.example.floatingvolume.ACTION_EXTEND_SLEEP_TIMER_15M"
        const val ACTION_CANCEL_SLEEP_TIMER = "com.example.floatingvolume.ACTION_CANCEL_SLEEP_TIMER"
        const val ACTION_HEADPHONE_LOWER_TO_CEILING = "com.example.floatingvolume.ACTION_HEADPHONE_LOWER_TO_CEILING"
        const val ACTION_HEADPHONE_SNOOZE_REMINDER = "com.example.floatingvolume.ACTION_HEADPHONE_SNOOZE_REMINDER"
        const val ACTION_SMART_SCREENSHOT = "com.example.floatingvolume.ACTION_SMART_SCREENSHOT"
        const val ACTION_MEDIA_PROJECTION_RESULT = "com.example.floatingvolume.ACTION_MEDIA_PROJECTION_RESULT"
        const val ACTION_STOP_CAPTURE_SESSION = "com.example.floatingvolume.ACTION_STOP_CAPTURE_SESSION"
        const val ACTION_OPEN_AI_AGENT = "com.example.floatingvolume.ACTION_OPEN_AI_AGENT"
        const val ACTION_UNLOAD_AI_RAM = "com.example.floatingvolume.ACTION_UNLOAD_AI_RAM"
        const val ACTION_APPLY_AI_TOOL = "com.example.floatingvolume.ACTION_APPLY_AI_TOOL"
        const val ACTION_REVERT_AI_TOOL = "com.example.floatingvolume.ACTION_REVERT_AI_TOOL"
        const val ACTION_HOST_APP_FOREGROUND = "com.example.floatingvolume.ACTION_HOST_APP_FOREGROUND"
        const val ACTION_REFRESH_APPEARANCE = "com.example.floatingvolume.ACTION_REFRESH_APPEARANCE"
        const val ACTION_RESTART_OVERLAY = "com.example.floatingvolume.ACTION_RESTART_OVERLAY"
        const val EXTRA_IN_APP_FOREGROUND = "extra_in_app_foreground"
        const val EXTRA_SMART_SHOT_MODE = "extra_smart_shot_mode"
        const val EXTRA_OPEN_CHAT_PROMPT = "extra_open_chat_prompt"
        const val EXTRA_OPEN_CHAT_SESSION_ID = "extra_open_chat_session_id"
        const val EXTRA_AI_TOOL_NAME = "extra_ai_tool_name"
        const val EXTRA_AI_TOOL_ARG1 = "extra_ai_tool_arg1"
        const val EXTRA_AI_TOOL_ARG2 = "extra_ai_tool_arg2"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        private const val CHANNEL_ID = "floating_volume_channel"
        private const val NOTIFICATION_ID = 1001
        private const val LONG_PRESS_TIMEOUT_MS = 400L
        private const val REPEAT_START_DELAY_MS = 380L
        private const val REPEAT_INTERVAL_MS = 130L
        private const val MULTI_TAP_WINDOW_MS = 295L
        private const val OLED_SHIFT_INTERVAL_MS = 60_000L
        private const val AUTOMATION_TICK_MS = 1_500L

        fun readDeviceBootCount(context: Context): Int {
            return runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            }.getOrDefault(-1)
        }

        /**
         * Distinguishes an unexpected background kill from a normal device reboot when Autostart is OFF.
         */
        fun isStoppedUnexpectedly(context: Context, prefs: SharedPreferences): Boolean {
            if (isInstanceRunning) return false
            if (!prefs.getBoolean(KEY_USER_WANTED_SERVICE_RUNNING, false)) return false
            val savedBoot = prefs.getInt(KEY_USER_WANTED_BOOT_COUNT, -1)
            val currentBoot = readDeviceBootCount(context)
            val autoStartBoot = prefs.getBoolean(KEY_AUTO_BOOT, false)
            if (savedBoot >= 0 && currentBoot >= 0 && savedBoot != currentBoot && !autoStartBoot) {
                return false
            }
            return true
        }
    }
}
