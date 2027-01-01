package com.example.floatingvolume

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Dedicated controller for Ferrite v6.0.1 Home Command Center (4-card layout).
 * Zero background polling timers; all refreshes are event-driven via strong pref/orchestrator listeners.
 */
class HomeDashboardController(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val slimeEvolutionManager: SlimeEvolutionManager,
    private val isAccessibilityEnabled: () -> Boolean,
    private val onEnsureServiceStarted: () -> Unit,
    private val onRequestOverlayPermission: () -> Unit,
    private val onOpenAccessibilitySettings: () -> Unit,
    private val onOpenCustomizeOrbs: () -> Unit,
    private val onOpenChatTab: () -> Unit,
    private val onOpenModelsTab: () -> Unit,
    private val onOpenEqSheet: () -> Unit,
    private val onOpenAppExclusionsSheet: () -> Unit,
    private val onPresetOrSettingsChanged: () -> Unit,
    private val onOpenGuidedSetup: () -> Unit = {},
    private val onTestFloatingControl: () -> Unit = {},
    private val onFixBatteryOpt: () -> Unit = {},
    private val onFixNotifications: () -> Unit = {},
    private val onUndoVolumeChange: () -> Unit = {}
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HomeDashboardIo").apply { isDaemon = true }
    }
    private val orchestrator: AsmModelOrchestrator by lazy {
        AsmModelOrchestrator.getInstance(activity.applicationContext)
    }
    private val localModelManager: LocalModelManager by lazy {
        LocalModelManager(activity.applicationContext)
    }

    @Volatile
    private var isDetached = false
    private var isDarkTheme = true

    // Guard #3: preserve original pre-routine snapshot across double-taps within 5s Undo window
    private var activeNightStudySnapshot: Tier0CommandRouter.ActionUndoSnapshot? = null
    private var undoDismissRunnable: Runnable? = null

    // Guard #4: track thumb-zone bottom sheet & all dialogs and dismiss cleanly in detach()
    private var sleepTimerSheetDialog: Dialog? = null
    private val activeDialogs = java.util.concurrent.CopyOnWriteArrayList<Dialog>()

    private fun showTrackedDialog(dialog: Dialog) {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    private fun trackExternalDialog(dialog: Dialog) {
        if (isDetached || activity.isFinishing || activity.isDestroyed) {
            runCatching { dialog.dismiss() }
            return
        }
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
    }

    // Guard #1: strong field reference so Android's WeakHashMap cannot GC listener
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!isDetached) {
            mainHandler.post {
                if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                    refresh()
                }
            }
        }
    }

    private val orchestratorListener = object : AsmModelOrchestrator.StateListener {
        override fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot) {
            if (!isDetached) {
                mainHandler.post {
                    if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                        bindAiPulse(snapshot)
                        bindSlimeCompanion(snapshot)
                    }
                }
            }
        }
    }

    // Card 1: Service, Setup, Recovery & Slime Status views
    private var viewHomeServiceDot: View? = null
    private var tvHomeServiceStatusTitle: TextView? = null
    private var tvHomeServiceStatusSubtitle: TextView? = null
    private var tvHomeServiceStateBadge: TextView? = null
    private var btnHomeGuidedSetup: TextView? = null
    private var btnHomeRestartService: TextView? = null
    private var btnHomeTestPanel: TextView? = null
    private var pillHomeOverlay: TextView? = null
    private var pillHomeBattery: TextView? = null
    private var pillHomeA11y: TextView? = null
    private var pillHomeThermal: TextView? = null
    private var cardHomeRecoveryAttention: View? = null
    private var tvHomeRecoveryTitle: TextView? = null
    private var tvHomeRecoveryBody: TextView? = null
    private var btnHomeRecoveryFix: TextView? = null
    private var tvHomeServiceHint: TextView? = null
    private var cardHomeCoreHealth: LinearLayout? = null
    private var tvHomeCoreHealthBody: TextView? = null
    private var btnHomeHealthDnd: TextView? = null
    private var btnHomeHealthSysVol: TextView? = null
    private var btnHomeHealthOem: TextView? = null
    private var swHomeUnplugGuard: Switch? = null
    private var swHomeVolumeLock: Switch? = null
    private var btnHomeSafeDefaults: TextView? = null
    private var cardHomeAccessibilityTip: View? = null
    private var rowHomeSlimeCompanion: View? = null
    private var homeSlimeAvatarHost: FrameLayout? = null
    private var homeSlimeCanvasView: SlimeOrbCanvasView? = null
    private var isHomeSlimeVisible: Boolean = true
    private var tvHomeSlimeForm: TextView? = null
    private var tvHomeSlimeXp: TextView? = null
    private var progressHomeSlimeXp: ProgressBar? = null
    private var tvHomeSlimeMoodBadge: TextView? = null

    // Card 2: 2x2 Quick-Toggle Tiles
    private var tileHomeEdgeHandle: LinearLayout? = null
    private var tvTileEdgeHandleTitle: TextView? = null
    private var tvTileEdgeHandleValue: TextView? = null
    private var tileHomeAiOrb: LinearLayout? = null
    private var tvTileAiOrbTitle: TextView? = null
    private var tvTileAiOrbValue: TextView? = null
    private var tileHomeExtraDim: LinearLayout? = null
    private var tvTileExtraDimTitle: TextView? = null
    private var tvTileExtraDimValue: TextView? = null
    private var tileHomeSleepTimer: LinearLayout? = null
    private var tvTileSleepTimerTitle: TextView? = null
    private var tvTileSleepTimerValue: TextView? = null

    // Card 3: Optional Offline AI & Memory Pulse
    private var tvHomeAiModelName: TextView? = null
    private var tvHomeAiBackend: TextView? = null
    private var btnHomeAiStatePill: TextView? = null
    private var tvHomeAiRamBadge: TextView? = null
    private var tvHomeAiRagCount: TextView? = null
    private var btnHomeChipOpenChat: TextView? = null
    private var btnHomeChipModels: TextView? = null
    private var btnHomeChipNightStudy: TextView? = null
    private var layoutHomeNightStudyUndo: View? = null
    private var tvHomeNightStudyUndoLabel: TextView? = null
    private var btnHomeNightStudyUndo: TextView? = null

    // Card 4: Drill-Down rows & Volume Undo strip
    private var layoutHomeVolumeUndo: View? = null
    private var tvHomeVolumeUndoLabel: TextView? = null
    private var btnHomeVolumeUndo: TextView? = null
    private var rowHomeSheetEq: View? = null
    private var tvHomeScentEq: TextView? = null
    private var rowHomeSheetAppExclusions: View? = null
    private var tvHomeScentAppExclusions: TextView? = null
    private var rowHomeSheetHeadphoneGuard: View? = null
    private var tvHomeScentHeadphoneGuard: TextView? = null
    private var rowHomeSheetVolumeHistory: View? = null
    private var tvHomeScentVolumeHistory: TextView? = null

    fun attach() {
        isDetached = false
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

        viewHomeServiceDot = activity.findViewById(R.id.viewHomeServiceDot)
        tvHomeServiceStatusTitle = activity.findViewById(R.id.tvHomeServiceStatusTitle)
        tvHomeServiceStatusSubtitle = activity.findViewById(R.id.tvHomeServiceStatusSubtitle)
        tvHomeServiceStateBadge = activity.findViewById(R.id.tvHomeServiceStateBadge)
        btnHomeGuidedSetup = activity.findViewById(R.id.btnHomeGuidedSetup)
        btnHomeRestartService = activity.findViewById(R.id.btnHomeRestartService)
        btnHomeTestPanel = activity.findViewById(R.id.btnHomeTestPanel)
        pillHomeOverlay = activity.findViewById(R.id.pillHomeOverlay)
        pillHomeBattery = activity.findViewById(R.id.pillHomeBattery)
        pillHomeA11y = activity.findViewById(R.id.pillHomeA11y)
        pillHomeThermal = activity.findViewById(R.id.pillHomeThermal)
        cardHomeRecoveryAttention = activity.findViewById(R.id.cardHomeRecoveryAttention)
        tvHomeRecoveryTitle = activity.findViewById(R.id.tvHomeRecoveryTitle)
        tvHomeRecoveryBody = activity.findViewById(R.id.tvHomeRecoveryBody)
        btnHomeRecoveryFix = activity.findViewById(R.id.btnHomeRecoveryFix)
        tvHomeServiceHint = activity.findViewById(R.id.tvHomeServiceHint)
        ensureCoreHealthCardInjected()
        cardHomeAccessibilityTip = activity.findViewById(R.id.cardHomeAccessibilityTip)
        rowHomeSlimeCompanion = activity.findViewById(R.id.rowHomeSlimeCompanion)
        homeSlimeAvatarHost = activity.findViewById(R.id.homeSlimeAvatarHost)
        tvHomeSlimeForm = activity.findViewById(R.id.tvHomeSlimeForm)
        tvHomeSlimeXp = activity.findViewById(R.id.tvHomeSlimeXp)
        progressHomeSlimeXp = activity.findViewById(R.id.progressHomeSlimeXp)
        tvHomeSlimeMoodBadge = activity.findViewById(R.id.tvHomeSlimeMoodBadge)
        setupHomeSlimeCanvas()

        tileHomeEdgeHandle = activity.findViewById(R.id.tileHomeEdgeHandle)
        tvTileEdgeHandleTitle = activity.findViewById(R.id.tvTileEdgeHandleTitle)
        tvTileEdgeHandleValue = activity.findViewById(R.id.tvTileEdgeHandleValue)
        tileHomeAiOrb = activity.findViewById(R.id.tileHomeAiOrb)
        tvTileAiOrbTitle = activity.findViewById(R.id.tvTileAiOrbTitle)
        tvTileAiOrbValue = activity.findViewById(R.id.tvTileAiOrbValue)
        tileHomeExtraDim = activity.findViewById(R.id.tileHomeExtraDim)
        tvTileExtraDimTitle = activity.findViewById(R.id.tvTileExtraDimTitle)
        tvTileExtraDimValue = activity.findViewById(R.id.tvTileExtraDimValue)
        tileHomeSleepTimer = activity.findViewById(R.id.tileHomeSleepTimer)
        tvTileSleepTimerTitle = activity.findViewById(R.id.tvTileSleepTimerTitle)
        tvTileSleepTimerValue = activity.findViewById(R.id.tvTileSleepTimerValue)

        tvHomeAiModelName = activity.findViewById(R.id.tvHomeAiModelName)
        tvHomeAiBackend = activity.findViewById(R.id.tvHomeAiBackend)
        btnHomeAiStatePill = activity.findViewById(R.id.btnHomeAiStatePill)
        tvHomeAiRamBadge = activity.findViewById(R.id.tvHomeAiRamBadge)
        tvHomeAiRagCount = activity.findViewById(R.id.tvHomeAiRagCount)
        btnHomeChipOpenChat = activity.findViewById(R.id.btnHomeChipOpenChat)
        btnHomeChipModels = activity.findViewById(R.id.btnHomeChipModels)
        btnHomeChipNightStudy = activity.findViewById(R.id.btnHomeChipNightStudy)
        layoutHomeNightStudyUndo = activity.findViewById(R.id.layoutHomeNightStudyUndo)
        tvHomeNightStudyUndoLabel = activity.findViewById(R.id.tvHomeNightStudyUndoLabel)
        btnHomeNightStudyUndo = activity.findViewById(R.id.btnHomeNightStudyUndo)

        layoutHomeVolumeUndo = activity.findViewById(R.id.layoutHomeVolumeUndo)
        tvHomeVolumeUndoLabel = activity.findViewById(R.id.tvHomeVolumeUndoLabel)
        btnHomeVolumeUndo = activity.findViewById(R.id.btnHomeVolumeUndo)
        rowHomeSheetEq = activity.findViewById(R.id.rowHomeSheetEq)
        tvHomeScentEq = activity.findViewById(R.id.tvHomeScentEq)
        rowHomeSheetAppExclusions = activity.findViewById(R.id.rowHomeSheetAppExclusions)
        tvHomeScentAppExclusions = activity.findViewById(R.id.tvHomeScentAppExclusions)
        rowHomeSheetHeadphoneGuard = activity.findViewById(R.id.rowHomeSheetHeadphoneGuard)
        tvHomeScentHeadphoneGuard = activity.findViewById(R.id.tvHomeScentHeadphoneGuard)
        rowHomeSheetVolumeHistory = activity.findViewById(R.id.rowHomeSheetVolumeHistory)
        tvHomeScentVolumeHistory = activity.findViewById(R.id.tvHomeScentVolumeHistory)

        initV72ContextHeroCard()
        wireListeners()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        orchestrator.addListener(orchestratorListener)
        refresh()
    }

    private var tvV72Attribution: TextView? = null
    private var tvV72HealthBadge: TextView? = null
    private var tvV72Telemetry: TextView? = null
    private var btnV72Override: Button? = null
    private var btnV72Schedules: Button? = null
    private var btnV72DryRun: Button? = null

    private fun initV72ContextHeroCard() {
        val scroll = activity.findViewById<android.widget.ScrollView>(R.id.slideHome) ?: return
        val container = scroll.getChildAt(0) as? LinearLayout ?: return
        if (container.findViewWithTag<View>("v72_home_hero") != null) return

        val card = LinearLayout(activity).apply {
            tag = "v72_home_hero"
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isDarkTheme) "#12121A" else "#FFFFFF"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor(if (isDarkTheme) "#242434" else "#CBD5E1"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvAttr = TextView(activity).apply {
            text = "Manual Profile"
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val tvHealth = TextView(activity).apply {
            text = "Health 100%"
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            minHeight = dp(28)
        }
        topRow.addView(tvAttr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        topRow.addView(tvHealth)
        card.addView(topRow)

        val tvTel = TextView(activity).apply {
            text = "Overlays · Sleep · Rules"
            textSize = 11f
            setTextColor(Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569"))
            setPadding(0, dp(4), 0, dp(8))
        }
        card.addView(tvTel)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun mkActionBtn(label: String): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setTextColor(Color.parseColor(if (isDarkTheme) "#E2E8F0" else "#0F172A"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isDarkTheme) "#1A1A24" else "#F1F5F9"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor(if (isDarkTheme) "#2A2A3B" else "#CBD5E1"))
            }
        }
        val bOverride = mkActionBtn("Override")
        val bSchedules = mkActionBtn("Schedules")
        val bDryRun = mkActionBtn("Dry-Run")
        btnRow.addView(bOverride, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        btnRow.addView(bSchedules, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        btnRow.addView(bDryRun, LinearLayout.LayoutParams(0, dp(48), 1f))
        card.addView(btnRow)

        container.addView(card, 0)
        tvV72Attribution = tvAttr
        tvV72HealthBadge = tvHealth
        tvV72Telemetry = tvTel
        btnV72Override = bOverride
        btnV72Schedules = bSchedules
        btnV72DryRun = bDryRun

        bOverride.setOnClickListener { showTempOverrideDialog() }
        bSchedules.setOnClickListener { showSchedulesManagerDialog() }
        bDryRun.setOnClickListener { showConflictDryRunDialog() }
    }

    private fun refreshV72HeroCard() {
        val tvAttr = tvV72Attribution ?: return
        val ovStatus = ScheduleRuleEngine.getTempOverrideStatus(prefs)
        val cal = java.util.Calendar.getInstance()
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK) - 1
        val minOfDay = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val scheds = ScheduleRuleEngine.parseSchedulesJson(prefs.getString(ScheduleRuleEngine.PREF_SCHEDULED_RULES, "") ?: "")
        val activeSched = scheds.firstOrNull { ScheduleRuleEngine.isScheduleActiveAt(it, dow, minOfDay) }
        val quietOn = prefs.getBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, false)
        val btLabel = prefs.getString(FloatingVolumeService.KEY_ACTIVE_BT_RULE_NAME, "")?.trim().orEmpty()
        val appLabel = prefs.getString(FloatingVolumeService.KEY_ACTIVE_APP_RULE_LABEL, "")?.trim().orEmpty()
        val fallbackId = prefs.getString("active_preset_id", "custom")?.ifBlank { "custom" } ?: "custom"
        val report = ScheduleRuleEngine.resolveDryRun(
            tempOverridePresetId = if (ovStatus.active) ovStatus.presetId else null,
            btRulePresetId = if (btLabel.isNotBlank()) "bt:$btLabel" else null,
            btDeviceName = btLabel.ifBlank { null },
            perAppPresetId = if (appLabel.isNotBlank()) "app:$appLabel" else null,
            perAppLabel = appLabel.ifBlank { null },
            scheduledRule = activeSched,
            quietHoursPresetId = if (quietOn) (prefs.getString(FloatingVolumeService.KEY_QUIET_PRESET_ID, "quiet") ?: "quiet") else null,
            fallbackPresetId = fallbackId
        )
        tvAttr.text = if (ovStatus.active) {
            val howLong = if (ovStatus.untilBtDisconnect) "Until BT Disconnect" else "${ovStatus.remainingMinutes}m left"
            "Override: ${ovStatus.presetId} · $howLong"
        } else {
            "${report.attributionSummary} · ${report.winningPresetId}"
        }

        val hasOverlay = Settings.canDrawOverlays(activity)
        val hasA11y = isAccessibilityEnabled()
        val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(activity.packageName) == true
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val score = listOf(hasOverlay, batteryOk, notifOk, hasA11y, FloatingVolumeService.isInstanceRunning).count { it } * 20
        styleReadinessPill(tvV72HealthBadge, "Setup $score%", score >= 80)

        val ramMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L)
        val overlaysCount = listOf(
            prefs.getBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true),
            prefs.getBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, false),
            prefs.getBoolean(FloatingVolumeService.KEY_DUAL_HANDLE_ENABLED, false),
            prefs.getBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, LocalAiAgentController.DEFAULT_ORB_ENABLED),
            prefs.getBoolean(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, SmartScreenshotController.DEFAULT_ENABLED)
        ).count { it }
        val sleepEnd = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        val sleepTxt = if (sleepEnd > System.currentTimeMillis()) {
            val m = (((sleepEnd - System.currentTimeMillis()) + 59_999L) / 60_000L).coerceAtLeast(1L)
            "${m}m sleep"
        } else "Sleep off"
        tvV72Telemetry?.text = "${ramMb}MB JVM · $overlaysCount overlays · $sleepTxt · ${scheds.count { it.enabled }} schedules"
        btnV72Override?.text = if (ovStatus.active) "Override ✓" else "Override"
    }

    private fun showTempOverrideDialog() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        val choices = arrayOf<CharSequence>(
            "Override Quiet / 60% for 1 hour",
            "Override Night / 45% Until BT Disconnect",
            "Clear Temporary Override"
        )
        FerriteDialogCompat.showDialog(
            context = activity,
            title = "Temporary Preset Override",
            items = choices,
            onItemClick = { idx ->
                when (idx) {
                    0 -> {
                        ScheduleRuleEngine.setTempOverrideForMinutes(prefs, "Override 1h", 60)
                        FerriteBannerHost.show(activity, "Temporary Override active for 1 hour", "Undo", FerriteBannerHost.Tone.INFO, isDarkTheme) {
                            ScheduleRuleEngine.clearTempOverride(prefs)
                            refresh()
                        }
                    }
                    1 -> {
                        ScheduleRuleEngine.setTempOverrideUntilBtDisconnect(prefs, "Until BT Disconnect")
                        FerriteBannerHost.show(activity, "Override pinned until BT disconnects", "Clear", FerriteBannerHost.Tone.INFO, isDarkTheme) {
                            ScheduleRuleEngine.clearTempOverride(prefs)
                            refresh()
                        }
                    }
                    2 -> {
                        ScheduleRuleEngine.clearTempOverride(prefs)
                        FerriteBannerHost.show(activity, "Temporary Override cleared", null, FerriteBannerHost.Tone.SUCCESS, isDarkTheme)
                    }
                }
                onPresetOrSettingsChanged()
                refresh()
            },
            negativeText = "Close",
            isDark = isDarkTheme,
            onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
        )?.let { trackExternalDialog(it) }
    }

    private fun showSchedulesManagerDialog() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        val existing = ScheduleRuleEngine.parseSchedulesJson(prefs.getString(ScheduleRuleEngine.PREF_SCHEDULED_RULES, "") ?: "").toMutableList()
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        val tvList = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor(if (isDarkTheme) "#CBD5E1" else "#334155"))
            text = if (existing.isEmpty()) {
                "No scheduled windows yet. Add one below (uses inexact AlarmManager window; 0 new permissions)."
            } else {
                existing.joinToString("\n") { r ->
                    val state = if (r.enabled) "ON" else "OFF"
                    "• ${r.label}: ${ScheduleRuleEngine.formatMinutes(r.startMinutes)}–${ScheduleRuleEngine.formatMinutes(r.endMinutes)} -> ${r.presetId} [$state]"
                }
            }
            setPadding(0, 0, 0, dp(8))
        }
        val etLabel = android.widget.EditText(activity).apply {
            hint = "Label (e.g. Work Focus)"
            setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
            setHintTextColor(Color.parseColor("#64748B"))
            minHeight = dp(48)
        }
        val etWindow = android.widget.EditText(activity).apply {
            hint = "Window HH:MM-HH:MM (default 09:00-17:00)"
            setText("09:00-17:00")
            setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
            setHintTextColor(Color.parseColor("#64748B"))
            minHeight = dp(48)
        }
        val etPreset = android.widget.EditText(activity).apply {
            hint = "Preset ID or Name (e.g. quiet, media)"
            setText("quiet")
            setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
            setHintTextColor(Color.parseColor("#64748B"))
            minHeight = dp(48)
        }
        form.addView(tvList)
        form.addView(etLabel)
        form.addView(etWindow)
        form.addView(etPreset)

        FerriteDialogCompat.showDialog(
            context = activity,
            title = "Scheduled Preset Windows",
            customView = form,
            positiveText = "Add Schedule",
            onPositive = {
                val lbl = etLabel.text.toString().trim().ifBlank { "Schedule ${existing.size + 1}" }
                val win = etWindow.text.toString().trim()
                val parts = win.split("-")
                fun parseHm(s: String, fallback: Int): Int {
                    val seg = s.trim().split(":")
                    val h = seg.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: return fallback
                    val m = seg.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: return fallback
                    return h * 60 + m
                }
                val startM = parseHm(parts.getOrNull(0) ?: "", 540)
                val endM = parseHm(parts.getOrNull(1) ?: "", 1020)
                val pid = etPreset.text.toString().trim().ifBlank { "quiet" }
                existing.add(
                    ScheduleRuleEngine.ScheduledPresetRule(
                        id = "sch_${System.currentTimeMillis()}",
                        label = lbl,
                        startMinutes = startM,
                        endMinutes = endM,
                        daysMask = 0x7F,
                        presetId = pid,
                        enabled = true
                    )
                )
                prefs.edit().putString(ScheduleRuleEngine.PREF_SCHEDULED_RULES, ScheduleRuleEngine.serializeSchedulesJson(existing)).apply()
                ScheduleRuleEngine.scheduleNextInexactWindow(activity, prefs)
                FerriteBannerHost.show(activity, "Schedule saved: $lbl", null, FerriteBannerHost.Tone.SUCCESS, isDarkTheme)
                refresh()
            },
            neutralText = if (existing.isNotEmpty()) "Clear All" else null,
            onNeutral = {
                prefs.edit().putString(ScheduleRuleEngine.PREF_SCHEDULED_RULES, "[]").apply()
                ScheduleRuleEngine.scheduleNextInexactWindow(activity, prefs)
                FerriteBannerHost.show(activity, "All schedules cleared", null, FerriteBannerHost.Tone.WARNING, isDarkTheme)
                refresh()
            },
            negativeText = "Close",
            isDark = isDarkTheme,
            onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
        )?.let { trackExternalDialog(it) }
    }

    private fun showConflictDryRunDialog() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        val ov = ScheduleRuleEngine.getTempOverrideStatus(prefs)
        val cal = java.util.Calendar.getInstance()
        val sched = ScheduleRuleEngine.parseSchedulesJson(prefs.getString(ScheduleRuleEngine.PREF_SCHEDULED_RULES, "") ?: "")
            .firstOrNull { ScheduleRuleEngine.isScheduleActiveAt(it, cal.get(java.util.Calendar.DAY_OF_WEEK) - 1, cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)) }
        val report = ScheduleRuleEngine.resolveDryRun(
            tempOverridePresetId = if (ov.active) ov.presetId else null,
            btRulePresetId = prefs.getString(FloatingVolumeService.KEY_ACTIVE_BT_RULE_NAME, "")?.takeIf { it.isNotBlank() },
            btDeviceName = prefs.getString(FloatingVolumeService.KEY_ACTIVE_BT_RULE_NAME, "")?.takeIf { it.isNotBlank() },
            perAppPresetId = prefs.getString(FloatingVolumeService.KEY_ACTIVE_APP_RULE_LABEL, "")?.takeIf { it.isNotBlank() },
            perAppLabel = prefs.getString(FloatingVolumeService.KEY_ACTIVE_APP_RULE_LABEL, "")?.takeIf { it.isNotBlank() },
            scheduledRule = sched,
            quietHoursPresetId = if (prefs.getBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, false)) (prefs.getString(FloatingVolumeService.KEY_QUIET_PRESET_ID, "quiet") ?: "quiet") else null,
            fallbackPresetId = prefs.getString("active_preset_id", "custom")?.ifBlank { "custom" } ?: "custom"
        )
        val body = buildString {
            appendLine("Winning Source: ${report.winningSource}")
            appendLine("Winning Preset: ${report.winningPresetId}")
            appendLine("")
            appendLine("Priority Resolution Chain:")
            report.candidates.forEachIndexed { idx, row ->
                appendLine("${idx + 1}. $row")
            }
        }
        FerriteDialogCompat.showDialog(
            context = activity,
            title = "Rule Conflict Dry-Run",
            message = body,
            positiveText = "Done",
            isDark = isDarkTheme,
            onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
        )?.let { trackExternalDialog(it) }
    }

    private fun wireListeners() {
        btnHomeGuidedSetup?.setOnClickListener { onOpenGuidedSetup() }
        btnHomeRestartService?.setOnClickListener {
            onEnsureServiceStarted()
            refresh()
        }
        btnHomeTestPanel?.setOnClickListener { onTestFloatingControl() }
        btnHomeVolumeUndo?.setOnClickListener {
            onUndoVolumeChange()
            refresh()
        }
        pillHomeOverlay?.setOnClickListener {
            if (!Settings.canDrawOverlays(activity)) {
                onRequestOverlayPermission()
            } else {
                Toast.makeText(activity, "Overlay permission granted", Toast.LENGTH_SHORT).show()
            }
        }
        pillHomeBattery?.setOnClickListener {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val batteryOk = pm?.isIgnoringBatteryOptimizations(activity.packageName) == true
            if (!batteryOk) {
                onFixBatteryOpt()
            } else {
                Toast.makeText(activity, "Battery optimization is unrestricted", Toast.LENGTH_SHORT).show()
            }
        }
        pillHomeA11y?.setOnClickListener {
            if (!isAccessibilityEnabled()) {
                onOpenAccessibilitySettings()
            } else {
                Toast.makeText(activity, "Accessibility service connected", Toast.LENGTH_SHORT).show()
            }
        }
        pillHomeThermal?.setOnClickListener {
            val status = readThermalLabel()
            Toast.makeText(activity, "Device thermal state: $status", Toast.LENGTH_SHORT).show()
        }
        rowHomeSlimeCompanion?.setOnClickListener {
            onOpenCustomizeOrbs()
        }

        // Guard #2: Edge Handle tile verifies overlay permission + auto-starts service if stopped
        tileHomeEdgeHandle?.setOnClickListener {
            val currentlyEnabled = prefs.getBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)
            val serviceRunning = FloatingVolumeService.isInstanceRunning
            val targetEnable = if (!serviceRunning) true else !currentlyEnabled
            if (targetEnable) {
                if (!Settings.canDrawOverlays(activity)) {
                    Toast.makeText(activity, "Grant Overlay permission first to enable Edge Handle.", Toast.LENGTH_SHORT).show()
                    onRequestOverlayPermission()
                    return@setOnClickListener
                }
                prefs.edit().putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true).apply()
                if (!serviceRunning) {
                    onEnsureServiceStarted()
                }
            } else {
                prefs.edit().putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, false).apply()
            }
            refresh()
        }

        // Guard #2: AI Slime Orb tile verifies overlay permission + auto-starts service if stopped
        tileHomeAiOrb?.setOnClickListener {
            val currentlyEnabled = prefs.getBoolean(
                LocalAiAgentController.KEY_AI_ORB_ENABLED,
                LocalAiAgentController.DEFAULT_ORB_ENABLED
            )
            val serviceRunning = FloatingVolumeService.isInstanceRunning
            val targetEnable = if (!serviceRunning) true else !currentlyEnabled
            if (targetEnable) {
                if (!Settings.canDrawOverlays(activity)) {
                    Toast.makeText(activity, "Grant Overlay permission first to enable AI Slime Orb.", Toast.LENGTH_SHORT).show()
                    onRequestOverlayPermission()
                    return@setOnClickListener
                }
                prefs.edit().putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, true).apply()
                if (!serviceRunning) {
                    onEnsureServiceStarted()
                }
            } else {
                prefs.edit().putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, false).apply()
            }
            refresh()
        }

        // Guard #2: Extra Dim tile routes through ExtraDimActions for surface sync
        tileHomeExtraDim?.setOnClickListener {
            val currentlyEnabled = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
            val serviceRunning = FloatingVolumeService.isInstanceRunning
            val targetEnable = if (!serviceRunning) true else !currentlyEnabled
            if (targetEnable && !Settings.canDrawOverlays(activity)) {
                Toast.makeText(activity, "Grant Overlay permission first to enable Extra Dim.", Toast.LENGTH_SHORT).show()
                onRequestOverlayPermission()
                return@setOnClickListener
            }
            ExtraDimActions.setEnabled(activity, targetEnable)
            if (targetEnable && !serviceRunning) {
                onEnsureServiceStarted()
            }
            refresh()
        }

        // Guard #4: Thumb-zone bottom sheet for Sleep Timer
        tileHomeSleepTimer?.setOnClickListener {
            showSleepTimerBottomSheet()
        }

        btnHomeAiStatePill?.setOnClickListener {
            val snap = orchestrator.getSnapshot()
            when {
                orchestrator.isDizzyEvictedOrOom() || snap.status == AsmRuntimeStatus.ERROR -> {
                    Toast.makeText(activity, "Reloading last offline model…", Toast.LENGTH_SHORT).show()
                    orchestrator.reloadLastModelAsync { result ->
                        if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                            mainHandler.post {
                                if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                                    val msg = if (result.isSuccess) {
                                        "Offline model reloaded"
                                    } else {
                                        result.exceptionOrNull()?.message ?: "Reload failed"
                                    }
                                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                                    refresh()
                                }
                            }
                        }
                    }
                }
                snap.status == AsmRuntimeStatus.IDLE -> {
                    onOpenModelsTab()
                }
                else -> {
                    onOpenChatTab()
                }
            }
        }

        btnHomeChipOpenChat?.setOnClickListener { onOpenChatTab() }
        btnHomeChipModels?.setOnClickListener { onOpenModelsTab() }
        btnHomeChipNightStudy?.setOnClickListener { triggerNightStudyRoutine() }
        btnHomeNightStudyUndo?.setOnClickListener { revertNightStudyRoutine() }

        rowHomeSheetEq?.setOnClickListener { onOpenEqSheet() }
        rowHomeSheetAppExclusions?.setOnClickListener { onOpenAppExclusionsSheet() }
        rowHomeSheetHeadphoneGuard?.setOnClickListener {
            HeadphoneSafetyGuard.showSafetySheet(activity, prefs, isDarkTheme) {
                FloatingVolumeWidgetProvider.requestRefresh(activity)
                if (FloatingVolumeService.isInstanceRunning) {
                    runCatching {
                        activity.startService(
                            Intent(activity, FloatingVolumeService::class.java).apply {
                                action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                            }
                        )
                    }
                }
                refresh()
            }?.let { trackExternalDialog(it) }
        }
        rowHomeSheetVolumeHistory?.setOnClickListener {
            val undoTs = prefs.getLong(FloatingVolumeService.KEY_LAST_UNDO_TS_MS, 0L)
            val undoVol = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_VOL, -1)
            val canUndo = undoVol >= 0 && (System.currentTimeMillis() - undoTs) <= 5 * 60_000L
            VolumeHistoryStore.showHistorySheet(
                activity = activity,
                prefs = prefs,
                isDark = isDarkTheme,
                canUndoLatest = canUndo,
                onUndoLatest = {
                    onUndoVolumeChange()
                    refresh()
                },
                onChanged = { refresh() }
            )?.let { trackExternalDialog(it) }
        }
    }

    private fun triggerNightStudyRoutine() {
        // Guard #2: ensure overlay permission if Extra Dim overlay is needed
        if (!Settings.canDrawOverlays(activity)) {
            Toast.makeText(activity, "Grant Overlay permission for Extra Dim in Night Study.", Toast.LENGTH_SHORT).show()
            onRequestOverlayPermission()
            return
        }
        // Guard #3: pass activeNightStudySnapshot so double-tap inside 5s never overwrites original snapshot
        val res = Tier0CommandRouter.executeNightStudyRoutine(
            context = activity,
            prefs = prefs,
            existingSnapshot = activeNightStudySnapshot
        )
        if (activeNightStudySnapshot == null && res.snapshot != null) {
            activeNightStudySnapshot = res.snapshot
        }
        if (!FloatingVolumeService.isInstanceRunning) {
            onEnsureServiceStarted()
        }
        tvHomeNightStudyUndoLabel?.text = res.summary
        layoutHomeNightStudyUndo?.visibility = View.VISIBLE

        undoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        val dismissTask = Runnable {
            if (!isDetached) {
                activeNightStudySnapshot = null
                layoutHomeNightStudyUndo?.visibility = View.GONE
            }
        }
        undoDismissRunnable = dismissTask
        mainHandler.postDelayed(dismissTask, 5000L)

        onPresetOrSettingsChanged()
        refresh()
        FerriteBannerHost.show(activity, "Night Study applied", "Undo", FerriteBannerHost.Tone.INFO, isDarkTheme) {
            revertNightStudyRoutine()
        }
    }

    private fun revertNightStudyRoutine() {
        val snap = activeNightStudySnapshot ?: return
        undoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        undoDismissRunnable = null
        activeNightStudySnapshot = null
        layoutHomeNightStudyUndo?.visibility = View.GONE
        Tier0CommandRouter.revertSnapshot(activity, prefs, snap)
        FerriteBannerHost.show(activity, "Night Study reverted", null, FerriteBannerHost.Tone.SUCCESS, isDarkTheme)
        onPresetOrSettingsChanged()
        refresh()
    }

    private fun showSleepTimerBottomSheet() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        sleepTimerSheetDialog?.dismiss()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dark = isDarkTheme

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(20)
            val padTop = dp(18)
            val padBot = dp(20)
            setPadding(padH, padTop, padH, padBot)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#0E0E12" else "#FFFFFF"))
                cornerRadii = floatArrayOf(
                    dp(20).toFloat(), dp(20).toFloat(),
                    dp(20).toFloat(), dp(20).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), Color.parseColor(if (dark) "#1F1F29" else "#E2E8F0"))
            }
        }

        // Guard #4: apply non-compounding nav bar insets cleanly
        val baseBottom = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val navBar = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(dp(20), dp(18), dp(20), baseBottom + navBar)
            insets
        }

        val handleBar = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#2E2E3A" else "#CBD5E1"))
                cornerRadius = dp(2).toFloat()
            }
        }
        root.addView(handleBar)

        val title = TextView(activity).apply {
            text = "Sleep Timer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor(if (dark) "#F5F7FA" else "#0F172A"))
        }
        root.addView(title)

        val subtitle = TextView(activity).apply {
            text = "Fade audio and pause media automatically"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor(if (dark) "#8A8A98" else "#64748B"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3)
                bottomMargin = dp(14)
            }
        }
        root.addView(subtitle)

        val pillRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val durations = listOf(15, 30, 45, 60)
        durations.forEachIndexed { idx, mins ->
            val pill = Button(activity).apply {
                text = "${mins}m"
                isAllCaps = false
                minHeight = dp(48)
                minimumHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor(if (dark) "#F5F7FA" else "#0F172A"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (dark) "#16161D" else "#F1F5F9"))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor(if (dark) "#252532" else "#CBD5E1"))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                setOnClickListener {
                    SleepTimerActions.start(activity, mins)
                    Toast.makeText(activity, "Sleep Timer set for ${mins}m", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                    refresh()
                }
            }
            pillRow.addView(pill)
        }
        root.addView(pillRow)

        val activeEnd = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        if (activeEnd > System.currentTimeMillis()) {
            val cancelBtn = Button(activity).apply {
                text = "Cancel Active Timer"
                isAllCaps = false
                minHeight = dp(48)
                minimumHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#FF5A5F"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (dark) "#1E1216" else "#FEF2F2"))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#FF5A5F"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(48)
                ).apply { topMargin = dp(10) }
                setOnClickListener {
                    SleepTimerActions.cancel(activity)
                    Toast.makeText(activity, "Sleep Timer cancelled", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                    refresh()
                }
            }
            root.addView(cancelBtn)
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        sleepTimerSheetDialog = dialog
        dialog.show()
    }

    fun refresh() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        val snap = orchestrator.getSnapshot()
        bindServiceAndReadiness()
        bindSlimeCompanion(snap)
        bindQuickTiles()
        bindAiPulse(snap)
        bindVolumeUndoStrip()
        bindDrillDownScents()
        refreshV72HeroCard()
        styleHomeSubcards()
        refreshRagCountAsync()
    }

    fun applyTheme(dark: Boolean) {
        isDarkTheme = dark
        if (!isDetached) {
            refresh()
        }
    }

    private fun styleHomeSubcards() {
        val subBg = Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9")
        val subStroke = Color.parseColor(if (isDarkTheme) "#242430" else "#CBD5E1")
        val primaryText = Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A")
        val secondaryText = Color.parseColor(if (isDarkTheme) "#8A8A98" else "#475569")
        val accentText = Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0E7490")

        fun applySubcardBg(v: View?, radiusDp: Int = 14) {
            if (v == null) return
            v.background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(radiusDp).toFloat()
                setStroke(dp(1), subStroke)
            }
        }

        applySubcardBg(btnHomeGuidedSetup, 12)
        applySubcardBg(btnHomeRestartService, 12)
        applySubcardBg(btnHomeTestPanel, 12)
        applySubcardBg(cardHomeAccessibilityTip, 14)
        applySubcardBg(rowHomeSlimeCompanion, 14)
        applySubcardBg(btnHomeChipOpenChat, 12)
        applySubcardBg(btnHomeChipModels, 12)
        applySubcardBg(btnHomeChipNightStudy, 12)
        applySubcardBg(layoutHomeNightStudyUndo, 12)
        applySubcardBg(layoutHomeVolumeUndo, 12)

        btnHomeGuidedSetup?.setTextColor(primaryText)
        btnHomeRestartService?.setTextColor(primaryText)
        btnHomeTestPanel?.setTextColor(accentText)
        tvHomeSlimeForm?.setTextColor(primaryText)
        tvHomeSlimeXp?.setTextColor(secondaryText)
        tvHomeAiRagCount?.setTextColor(accentText)
        btnHomeChipOpenChat?.setTextColor(primaryText)
        btnHomeChipModels?.setTextColor(primaryText)
        btnHomeChipNightStudy?.setTextColor(accentText)
        tvHomeNightStudyUndoLabel?.setTextColor(primaryText)
        btnHomeNightStudyUndo?.setTextColor(accentText)
        tvHomeVolumeUndoLabel?.setTextColor(primaryText)
        btnHomeVolumeUndo?.setTextColor(accentText)
    }

    private fun bindServiceAndReadiness() {
        val running = FloatingVolumeService.isInstanceRunning
        val hasOverlay = Settings.canDrawOverlays(activity)
        val hasA11y = isAccessibilityEnabled()
        val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(activity.packageName) == true
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val thermalLabel = readThermalLabel()
        val stoppedUnexpectedly = FloatingVolumeService.isStoppedUnexpectedly(activity, prefs)

        tvHomeServiceStatusTitle?.text = when {
            running -> "Floating Service Active"
            stoppedUnexpectedly -> "Floating Service Stopped Unexpectedly"
            else -> "Floating Service Stopped"
        }
        tvHomeServiceStatusSubtitle?.text = when {
            running && batteryOk -> "Core volume, brightness & presets running smoothly"
            running -> "Active now · Set Battery to Unrestricted to prevent Android from closing it"
            stoppedUnexpectedly && !hasOverlay -> "Overlay permission was turned off. Re-enable it to restart."
            stoppedUnexpectedly && !batteryOk -> "Android likely paused Ferrite in the background. Restart or unrestrict battery."
            stoppedUnexpectedly -> "Android stopped the background overlay. Tap Restart below to recover."
            else -> "Works 100% without AI downloads · Tap Start or Setup Guide below"
        }

        val (badgeLabel, badgeFill, badgeStroke, badgeText) = when {
            running -> arrayOf(
                "RUNNING",
                if (isDarkTheme) "#064E3B" else "#ECFDF5",
                "#10B981",
                if (isDarkTheme) "#6EE7B7" else "#047857"
            )
            stoppedUnexpectedly -> arrayOf(
                "STOPPED",
                if (isDarkTheme) "#451A03" else "#FFFBEB",
                "#F59E0B",
                if (isDarkTheme) "#FBBF24" else "#B45309"
            )
            else -> arrayOf(
                "STOPPED",
                if (isDarkTheme) "#1E293B" else "#F1F5F9",
                if (isDarkTheme) "#334155" else "#CBD5E1",
                if (isDarkTheme) "#94A3B8" else "#475569"
            )
        }
        tvHomeServiceStateBadge?.apply {
            text = badgeLabel
            setTextColor(Color.parseColor(badgeText))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(badgeFill))
                cornerRadius = dp(99).toFloat()
                setStroke(dp(1), Color.parseColor(badgeStroke))
            }
        }

        val dotHex = when {
            running -> "#10B981"
            stoppedUnexpectedly -> "#F59E0B"
            else -> "#64748B"
        }
        viewHomeServiceDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(dotHex))
        }

        styleReadinessPill(
            pillHomeOverlay,
            label = if (hasOverlay) "✓ Overlay" else "! Overlay",
            ok = hasOverlay
        )
        styleReadinessPill(
            pillHomeBattery,
            label = if (batteryOk) "✓ Battery" else "! Battery",
            ok = batteryOk
        )
        styleReadinessPill(
            pillHomeA11y,
            label = if (hasA11y) "✓ A11y" else "! A11y",
            ok = hasA11y
        )
        val thermalOk = thermalLabel == "Cool" || thermalLabel == "Normal"
        styleReadinessPill(
            pillHomeThermal,
            label = if (thermalOk) "✓ $thermalLabel" else "! $thermalLabel",
            ok = thermalOk
        )

        // Recovery & troubleshooting attention banner: surfaces the exact setting or 1-tap restart needed
        val warnBg = Color.parseColor(if (isDarkTheme) "#241910" else "#FFFBEB")
        val warnStroke = Color.parseColor(if (isDarkTheme) "#78350F" else "#FCD34D")
        val warnTitleHex = Color.parseColor(if (isDarkTheme) "#FBBF24" else "#92400E")
        val warnBodyHex = Color.parseColor(if (isDarkTheme) "#FDE68A" else "#78350F")
        val errBg = Color.parseColor(if (isDarkTheme) "#241518" else "#FEF2F2")
        val errStroke = Color.parseColor(if (isDarkTheme) "#7F1D1D" else "#FECACA")
        val errTitleHex = Color.parseColor(if (isDarkTheme) "#FCA5A5" else "#B91C1C")
        val errBodyHex = Color.parseColor(if (isDarkTheme) "#FECACA" else "#7F1D1D")

        when {
            !hasOverlay -> {
                cardHomeRecoveryAttention?.visibility = View.VISIBLE
                cardHomeRecoveryAttention?.background = GradientDrawable().apply {
                    setColor(errBg); cornerRadius = dp(12).toFloat(); setStroke(dp(1), errStroke)
                }
                tvHomeRecoveryTitle?.text = "Overlay Permission Required"
                tvHomeRecoveryTitle?.setTextColor(errTitleHex)
                tvHomeRecoveryBody?.text = "Ferrite needs Display Over Other Apps to show the floating volume handle and slider panel."
                tvHomeRecoveryBody?.setTextColor(errBodyHex)
                btnHomeRecoveryFix?.text = "Grant Overlay Permission"
                btnHomeRecoveryFix?.setTextColor(errTitleHex)
                btnHomeRecoveryFix?.setOnClickListener { onRequestOverlayPermission() }
            }
            stoppedUnexpectedly -> {
                cardHomeRecoveryAttention?.visibility = View.VISIBLE
                cardHomeRecoveryAttention?.background = GradientDrawable().apply {
                    setColor(warnBg); cornerRadius = dp(12).toFloat(); setStroke(dp(1), warnStroke)
                }
                tvHomeRecoveryTitle?.text = "Floating Service Stopped"
                tvHomeRecoveryTitle?.setTextColor(warnTitleHex)
                tvHomeRecoveryBody?.text = if (!batteryOk) {
                    "Battery optimization is still restricted, which lets Android stop floating controls in the background."
                } else {
                    "The floating service was closed by the system. Tap below to restore your edge handle immediately."
                }
                tvHomeRecoveryBody?.setTextColor(warnBodyHex)
                btnHomeRecoveryFix?.text = if (!batteryOk) "Restart & Fix Battery" else "↻ Restart Floating Service"
                btnHomeRecoveryFix?.setTextColor(warnTitleHex)
                btnHomeRecoveryFix?.setOnClickListener {
                    onEnsureServiceStarted()
                    if (!batteryOk) onFixBatteryOpt()
                }
            }
            !notifOk -> {
                cardHomeRecoveryAttention?.visibility = View.VISIBLE
                cardHomeRecoveryAttention?.background = GradientDrawable().apply {
                    setColor(warnBg); cornerRadius = dp(12).toFloat(); setStroke(dp(1), warnStroke)
                }
                tvHomeRecoveryTitle?.text = "Notification Permission Needed"
                tvHomeRecoveryTitle?.setTextColor(warnTitleHex)
                tvHomeRecoveryBody?.text = "Android requires a quiet foreground notification so the floating control stays alive reliably."
                tvHomeRecoveryBody?.setTextColor(warnBodyHex)
                btnHomeRecoveryFix?.text = "Allow Notifications"
                btnHomeRecoveryFix?.setTextColor(warnTitleHex)
                btnHomeRecoveryFix?.setOnClickListener { onFixNotifications() }
            }
            running && !batteryOk -> {
                cardHomeRecoveryAttention?.visibility = View.VISIBLE
                cardHomeRecoveryAttention?.background = GradientDrawable().apply {
                    setColor(warnBg); cornerRadius = dp(12).toFloat(); setStroke(dp(1), warnStroke)
                }
                tvHomeRecoveryTitle?.text = "Battery Setting Needs Attention"
                tvHomeRecoveryTitle?.setTextColor(warnTitleHex)
                tvHomeRecoveryBody?.text = "Set Ferrite to Unrestricted battery so Android won't kill the floating handle when your screen locks."
                tvHomeRecoveryBody?.setTextColor(warnBodyHex)
                btnHomeRecoveryFix?.text = "Set Unrestricted Battery"
                btnHomeRecoveryFix?.setTextColor(warnTitleHex)
                btnHomeRecoveryFix?.setOnClickListener { onFixBatteryOpt() }
            }
            else -> {
                cardHomeRecoveryAttention?.visibility = View.GONE
            }
        }

        // Auto-collapse verbose warning banners once permissions are healthy
        val bootWarn = BootRecoveryState.warningBannerText(prefs)
            ?: ProcessHealthReporter.latestUnexpectedExitBanner(activity)
        if (bootWarn != null) {
            tvHomeServiceHint?.text = bootWarn
            tvHomeServiceHint?.visibility = View.VISIBLE
        } else {
            tvHomeServiceHint?.visibility = if (hasOverlay && running) View.GONE else View.VISIBLE
        }
        cardHomeAccessibilityTip?.visibility = if (hasA11y) View.GONE else View.VISIBLE
        refreshCoreHealthCard(hasOverlay, running)
    }

    private fun ensureCoreHealthCardInjected() {
        val anchor = tvHomeServiceHint ?: return
        val parent = anchor.parent as? LinearLayout ?: return
        if (cardHomeCoreHealth != null) return
        val idx = parent.indexOfChild(anchor)
        if (idx < 0) return
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D1322"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#1E3A5F"))
            }
            contentDescription = "Core Health Self-Check card"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }
        val title = TextView(activity).apply {
            text = "Core Health Self-Check"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            contentDescription = "Core Health Self-Check"
        }
        val body = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(6), 0, dp(8))
        }
        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        fun makeHealthBtn(label: String, cd: String, strokeHex: String, onClick: () -> Unit): TextView {
            return TextView(activity).apply {
                text = label
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setTextColor(Color.parseColor("#E2E8F0"))
                contentDescription = cd
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#111C33"))
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), Color.parseColor(strokeHex))
                }
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setOnClickListener { onClick() }
            }
        }
        val btnDnd = makeHealthBtn("DND Access", "Open Do Not Disturb Policy Access settings", "#0EA5E9") {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            }
        }
        val btnSysVol = makeHealthBtn("System Vol", "Open Android system volume panel", "#22D3EE") {
            runCatching {
                val am = activity.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_SAME, android.media.AudioManager.FLAG_SHOW_UI)
            }
        }
        val btnOem = makeHealthBtn("OEM Autostart", "Open OEM background autostart settings", "#F59E0B") {
            val target = OemAutostartHelper.resolveFirstSupportedIntent(activity)
            if (target != null) {
                runCatching { activity.startActivity(target) }
            }
        }
        btnRow.addView(btnDnd, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        btnRow.addView(btnSysVol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        btnRow.addView(btnOem, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val swUnplug = Switch(activity).apply {
            text = "Unplug Mute Guard (mute media on disconnect)"
            textSize = 12f
            minHeight = dp(48)
            setTextColor(Color.parseColor("#CBD5E1"))
            contentDescription = "Toggle unplug mute guard"
            isChecked = prefs.getBoolean(FloatingVolumeService.KEY_UNPLUG_MUTE_GUARD, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(FloatingVolumeService.KEY_UNPLUG_MUTE_GUARD, checked).apply()
            }
        }
        val swVolLock = Switch(activity).apply {
            text = "Volume Lock / Pocket Guard"
            textSize = 12f
            minHeight = dp(48)
            setTextColor(Color.parseColor("#CBD5E1"))
            contentDescription = "Toggle volume lock pocket guard"
            isChecked = prefs.getBoolean(FloatingVolumeService.KEY_VOLUME_LOCK_ENABLED, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(FloatingVolumeService.KEY_VOLUME_LOCK_ENABLED, checked).apply()
            }
        }
        val btnResetSafe = makeHealthBtn("Restore Safe Defaults", "Restore neutral privacy-safe default settings", "#334155") {
            prefs.edit()
                .putBoolean(FloatingVolumeService.KEY_EQ_ENABLED, false)
                .putString(FloatingVolumeService.KEY_EQ_PRESET_ID, "flat")
                .putString(FloatingVolumeService.KEY_EQ_BANDS_CSV, "0,0,0,0,0")
                .putBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, false)
                .putBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, false)
                .putString(FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP, FloatingVolumeService.ACTION_ID_MUTE)
                .putBoolean(FloatingVolumeService.KEY_VOLUME_LOCK_ENABLED, false)
                .putString(FloatingVolumeService.KEY_PILL_EDGE_ANCHOR, "right")
                .putFloat(FloatingVolumeService.KEY_PILL_POS_X_FRAC_PORTRAIT, 1f)
                .putFloat(FloatingVolumeService.KEY_PILL_POS_X_FRAC_LANDSCAPE, 1f)
                .apply()
            swVolLock.isChecked = false
            Toast.makeText(activity, "Safe defaults restored", Toast.LENGTH_SHORT).show()
        }

        card.addView(title)
        card.addView(body)
        card.addView(btnRow)
        card.addView(swUnplug)
        card.addView(swVolLock)
        card.addView(btnResetSafe, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        parent.addView(card, idx + 1)
        cardHomeCoreHealth = card
        tvHomeCoreHealthBody = body
        btnHomeHealthDnd = btnDnd
        btnHomeHealthSysVol = btnSysVol
        btnHomeHealthOem = btnOem
        swHomeUnplugGuard = swUnplug
        swHomeVolumeLock = swVolLock
        btnHomeSafeDefaults = btnResetSafe
    }

    private fun refreshCoreHealthCard(hasOverlay: Boolean, running: Boolean) {
        val body = tvHomeCoreHealthBody ?: return
        val nm = activity.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val am = activity.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            androidx.core.content.ContextCompat.checkSelfPermission(activity, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else true
        val dndOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            nm?.isNotificationPolicyAccessGranted == true
        } else true
        val battOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm?.isIgnoringBatteryOptimizations(activity.packageName) == true
        } else true
        val isFixed = am?.isVolumeFixed == true
        val oem = OemAutostartHelper.detectFamily().displayName
        val bootReason = prefs.getString(BootRecoveryState.KEY_LAST_BOOT_BLOCK_REASON, BootRecoveryState.REASON_NONE).orEmpty()
        val bootText = if (bootReason.isBlank()) "OK" else BootRecoveryState.formatReasonLabel(bootReason)
        body.text = buildString {
            append("Overlay: "); append(if (hasOverlay) "OK" else "MISSING")
            append("  ·  Service: "); append(if (running) "ACTIVE" else "PAUSED")
            append("\nNotifications: "); append(if (notifOk) "OK" else "NEEDED")
            append("  ·  DND Policy: "); append(if (dndOk) "OK" else "RESTRICTED")
            append("\nBattery: "); append(if (battOk) "UNRESTRICTED" else "OPTIMIZED")
            append("\nOutput: "); append(CoreVolumeStateHelper.isVolumeFixedLabel(isFixed))
            append("\nOEM: "); append(oem)
            append("\nLast Boot: "); append(bootText)
        }
        swHomeUnplugGuard?.isChecked = prefs.getBoolean(FloatingVolumeService.KEY_UNPLUG_MUTE_GUARD, false)
        swHomeVolumeLock?.isChecked = prefs.getBoolean(FloatingVolumeService.KEY_VOLUME_LOCK_ENABLED, false)
    }

    private fun bindVolumeUndoStrip() {
        val undoTs = prefs.getLong(FloatingVolumeService.KEY_LAST_UNDO_TS_MS, 0L)
        val undoVol = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_VOL, -1)
        val undoPct = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_PCT, -1)
        val undoReason = prefs.getString(FloatingVolumeService.KEY_LAST_UNDO_REASON, "") ?: ""
        val valid = undoVol >= 0 && undoPct >= 0 && (System.currentTimeMillis() - undoTs) <= 5 * 60_000L
        if (valid) {
            layoutHomeVolumeUndo?.visibility = View.VISIBLE
            tvHomeVolumeUndoLabel?.text = if (undoReason.isNotBlank()) {
                "Changed by $undoReason · was ${undoPct}%"
            } else {
                "Previous volume: ${undoPct}%"
            }
            btnHomeVolumeUndo?.text = "↩ Undo to ${undoPct}%"
        } else {
            layoutHomeVolumeUndo?.visibility = View.GONE
        }
    }

    private fun setupHomeSlimeCanvas() {
        val host = homeSlimeAvatarHost ?: return
        host.removeAllViews()
        val slime = SlimeOrbCanvasView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER)
            isClickable = false
            isFocusable = false
        }
        host.addView(slime)
        homeSlimeCanvasView = slime
        rowHomeSlimeCompanion?.setOnClickListener {
            homeSlimeCanvasView?.triggerPokeSquish()
        }
    }

    fun setHomeSlimeVisible(visible: Boolean) {
        isHomeSlimeVisible = visible
        bindSlimeCompanion(orchestrator.getSnapshot())
    }

    private fun bindSlimeCompanion(snap: AsmRuntimeSnapshot) {
        val form = slimeEvolutionManager.getActiveForm()
        val xp = slimeEvolutionManager.getXpPoints()
        val mins = slimeEvolutionManager.getActiveMinutes()
        val pct = slimeEvolutionManager.getProgressPercent()
        val targetXp = when (form) {
            SlimeEvolutionManager.SlimeForm.PLAYFUL_L1 -> 15
            SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> 45
            SlimeEvolutionManager.SlimeForm.ANIME_L3 -> 45
        }
        tvHomeSlimeForm?.text = "Lv.${form.level} ${form.fullTitle}"
        tvHomeSlimeXp?.text = if (form == SlimeEvolutionManager.SlimeForm.ANIME_L3 || slimeEvolutionManager.isUnlockAllEnabled()) {
            "$xp XP · ${mins}m · Max Form"
        } else {
            "$xp / $targetXp XP · ${mins}m"
        }
        progressHomeSlimeXp?.progress = pct

        val orbEnabled = prefs.getBoolean(
            LocalAiAgentController.KEY_AI_ORB_ENABLED,
            LocalAiAgentController.DEFAULT_ORB_ENABLED
        )
        val moodText = when {
            !FloatingVolumeService.isInstanceRunning || !orbEnabled -> "Resting"
            snap.status == AsmRuntimeStatus.GENERATING -> "Thinking"
            snap.status == AsmRuntimeStatus.LOADING -> "Waking"
            orchestrator.isDizzyEvictedOrOom() -> "Dizzy"
            else -> "Awake"
        }
        tvHomeSlimeMoodBadge?.text = moodText
        styleReadinessPill(
            tvHomeSlimeMoodBadge,
            label = moodText,
            ok = moodText == "Awake" || moodText == "Thinking"
        )

        homeSlimeCanvasView?.let { slime ->
            val skin = prefs.getString(LocalAiAgentController.KEY_AI_ORB_SKIN, LocalAiAgentController.DEFAULT_ORB_SKIN)
                ?: LocalAiAgentController.DEFAULT_ORB_SKIN
            val colorMode = prefs.getString(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, LocalAiAgentController.DEFAULT_ORB_COLOR_MODE)
                ?: LocalAiAgentController.DEFAULT_ORB_COLOR_MODE
            val colorHex = prefs.getString(LocalAiAgentController.KEY_AI_ORB_COLOR, LocalAiAgentController.DEFAULT_ORB_COLOR)
                ?: LocalAiAgentController.DEFAULT_ORB_COLOR
            val activeVisible = !isDetached && isHomeSlimeVisible && orbEnabled
            slime.skin = skin
            slime.colorMode = colorMode
            slime.accentColor = runCatching { Color.parseColor(colorHex) }.getOrDefault(Color.parseColor("#00E5FF"))
            slime.animateWhileAwake = prefs.getBoolean(
                LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE,
                LocalAiAgentController.DEFAULT_ORB_ANIM_AWAKE
            )
            slime.evolutionForm = form
            slime.isSleepingTucked = !activeVisible || !FloatingVolumeService.isInstanceRunning
            slime.setScreenInteractive(activeVisible)
            slime.setBrainState(
                loaded = orchestrator.isModelLoaded(),
                thinking = snap.status == AsmRuntimeStatus.GENERATING,
                warm = false,
                cozyDim = slimeEvolutionManager.isSleepyEnvironment() ||
                    prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
            )
            val canvasMood = when (moodText) {
                "Thinking", "Waking" -> SlimeOrbCanvasView.SlimeMood.THINKING
                "Dizzy" -> SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR
                "Resting" -> SlimeOrbCanvasView.SlimeMood.SLEEPY
                else -> SlimeOrbCanvasView.SlimeMood.IDLE_PEEK
            }
            slime.setMood(canvasMood)
            slime.invalidate()
        }
    }

    private fun bindQuickTiles() {
        val serviceRunning = FloatingVolumeService.isInstanceRunning
        val edgeEnabled = prefs.getBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)
        val sideLabel = if (prefs.getInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, 9999) < 300) "Left" else "Right"
        val edgeActive = serviceRunning && edgeEnabled
        tvTileEdgeHandleValue?.text = when {
            !serviceRunning -> "Service Off"
            edgeEnabled -> "$sideLabel · Active"
            else -> "Hidden"
        }
        styleTile(tileHomeEdgeHandle, tvTileEdgeHandleTitle, tvTileEdgeHandleValue, edgeActive, "#00E5FF")

        val orbEnabled = prefs.getBoolean(
            LocalAiAgentController.KEY_AI_ORB_ENABLED,
            LocalAiAgentController.DEFAULT_ORB_ENABLED
        )
        val orbActive = serviceRunning && orbEnabled
        tvTileAiOrbValue?.text = when {
            !serviceRunning -> "Service Off"
            orbEnabled -> "Active"
            else -> "Off"
        }
        styleTile(tileHomeAiOrb, tvTileAiOrbTitle, tvTileAiOrbValue, orbActive, "#A78BFA")

        val dimEnabled = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        val dimPct = prefs.getInt(FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT, 35)
        val dimActive = serviceRunning && dimEnabled
        tvTileExtraDimValue?.text = when {
            !serviceRunning -> "Service Off"
            dimEnabled -> "${dimPct}% Dim"
            else -> "Off"
        }
        styleTile(tileHomeExtraDim, tvTileExtraDimTitle, tvTileExtraDimValue, dimActive, "#38BDF8")

        val sleepEnd = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        val remainingMs = sleepEnd - System.currentTimeMillis()
        val sleepActive = remainingMs > 0L
        tvTileSleepTimerValue?.text = if (sleepActive) {
            val minsLeft = ((remainingMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
            "${minsLeft}m left"
        } else {
            "Off · Set"
        }
        styleTile(tileHomeSleepTimer, tvTileSleepTimerTitle, tvTileSleepTimerValue, sleepActive, "#F59E0B")
    }

    private fun bindAiPulse(snap: AsmRuntimeSnapshot) {
        if (!BuildConfig.IS_FULL_EDITION) {
            tvHomeAiModelName?.text = "Core Lite Edition (AI Excluded)"
            tvHomeAiBackend?.text = "Volume, presets, EQ, timers & widgets active · Install Full AI APK for local LLMs & OCR"
            styleReadinessPill(btnHomeAiStatePill, "Core APK", true)
            tvHomeAiRamBadge?.text = "0 MB AI used · Compact build"
            tvHomeAiRamBadge?.setTextColor(Color.parseColor(if (isDarkTheme) "#10B981" else "#059669"))
            return
        }
        val installed = runCatching { localModelManager.listInstalledModels() }.getOrDefault(emptyList())
        val totalInstalledBytes = installed.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val storageLabel = formatBytesCompact(totalInstalledBytes)
        val pinnedId = runCatching { localModelManager.getPinnedModelId() }.getOrDefault("")
        val modelTitle = when {
            !snap.activeModelName.isNullOrBlank() -> snap.activeModelName
            pinnedId.isNotBlank() && installed.isNotEmpty() -> pinnedId
            installed.isNotEmpty() -> installed.first().name
            else -> "Core Controls Ready (No AI Required)"
        }
        tvHomeAiModelName?.text = modelTitle

        val backendShort = if (installed.isEmpty()) {
            "Volume, brightness & presets work 100% offline with zero downloads"
        } else {
            when (snap.activeEngineRoute) {
                EngineRoute.LITERT_CHAT -> "LiteRT · ${snap.delegateMode.uppercase(Locale.US)} · $storageLabel on disk"
                EngineRoute.LLAMACPP_GGUF -> "llama.cpp NEON · $storageLabel on disk"
                else -> "${snap.backendLabel} · $storageLabel on disk"
            }
        }
        tvHomeAiBackend?.text = backendShort

        val (pillLabel, pillOk) = when {
            orchestrator.isDizzyEvictedOrOom() -> "Evicted · Reload" to false
            snap.status == AsmRuntimeStatus.READY -> "Ready" to true
            snap.status == AsmRuntimeStatus.GENERATING -> "Thinking…" to true
            snap.status == AsmRuntimeStatus.LOADING -> "Loading…" to true
            snap.status == AsmRuntimeStatus.ERROR -> "Error · Retry" to false
            installed.isEmpty() -> "Optional · Browse" to true
            else -> "Standby · Open" to true
        }
        styleReadinessPill(btnHomeAiStatePill, pillLabel, pillOk)

        val targetModel = installed.firstOrNull {
            (!snap.activeModelName.isNullOrBlank() && (it.name == snap.activeModelName || it.path.endsWith(snap.activeModelName))) ||
                (pinnedId.isNotBlank() && (it.name.contains(pinnedId, ignoreCase = true) || it.path.contains(pinnedId, ignoreCase = true))) ||
                it.isActive
        } ?: installed.firstOrNull()
        val estModelRamMb = when {
            snap.ramUsedMb > 128 -> snap.ramUsedMb
            targetModel != null && targetModel.sizeBytes > 0L ->
                (((targetModel.sizeBytes / (1024L * 1024L)) * 1.35).toInt() + 280).coerceAtLeast(512)
            else -> 900
        }
        val freeRam = snap.freeOsRamMb
        val (ramLabel, ramHex) = when {
            installed.isEmpty() -> "0 MB AI used · Optional" to (if (isDarkTheme) "#10B981" else "#059669")
            freeRam <= 0 -> "$storageLabel AI · RAM Auto" to (if (isDarkTheme) "#94A3B8" else "#475569")
            freeRam >= estModelRamMb + 400 -> "Fits RAM · ${freeRam}MB free" to (if (isDarkTheme) "#10B981" else "#059669")
            freeRam >= estModelRamMb -> "Tight · ${freeRam}MB free" to "#F59E0B"
            else -> "Exceeds RAM · ${freeRam}MB free" to "#EF4444"
        }
        tvHomeAiRamBadge?.text = ramLabel
        tvHomeAiRamBadge?.setTextColor(Color.parseColor(ramHex))
    }

    private fun formatBytesCompact(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format(Locale.US, "%.2f GB", mb / 1024.0)
        else String.format(Locale.US, "%.0f MB", mb)
    }

    // Guard #5: Off-main RAG count with strict activity lifecycle check
    fun refreshRagCountAsync() {
        if (isDetached) return
        bgExecutor.execute {
            val count = runCatching {
                AsmChatRagStore(activity.applicationContext).getDocumentCount()
            }.getOrDefault(0)
            mainHandler.post {
                if (isDetached || activity.isFinishing || activity.isDestroyed) return@post
                tvHomeAiRagCount?.text = "$count / ${AsmChatRagStore.MAX_RAG_DOCUMENTS} memories"
            }
        }
    }

    private fun bindDrillDownScents() {
        val eqOn = prefs.getBoolean(FloatingVolumeService.KEY_EQ_ENABLED, false)
        val eqPreset = prefs.getString(FloatingVolumeService.KEY_EQ_PRESET_ID, "flat") ?: "flat"
        tvHomeScentEq?.text = if (eqOn) "Active · ${eqPreset.replaceFirstChar { it.uppercase() }}" else "Off"

        val perAppOn = prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false)
        val rulesJson = prefs.getString(FloatingVolumeService.KEY_PER_APP_RULES_JSON, "[]") ?: "[]"
        val count = runCatching { JSONArray(rulesJson).length() }.getOrDefault(0)
        tvHomeScentAppExclusions?.text = if (perAppOn && count > 0) "$count app rules" else "None active"

        val guardOn = HeadphoneSafetyGuard.isEnabled(prefs)
        val guardRem = HeadphoneSafetyGuard.getReminderMinutes(prefs)
        tvHomeScentHeadphoneGuard?.text = if (guardOn) {
            val remPart = if (guardRem > 0) "${guardRem}m" else "No break"
            "${HeadphoneSafetyGuard.getCeilingPct(prefs)}% cap · $remPart"
        } else {
            "Off"
        }

        val histOn = VolumeHistoryStore.isEnabled(prefs)
        val histCount = VolumeHistoryStore.getCount(activity)
        tvHomeScentVolumeHistory?.text = if (histOn) "$histCount events" else "Paused · $histCount"
    }

    private fun readThermalLabel(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
            return when (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) {
                PowerManager.THERMAL_STATUS_NONE -> "Cool"
                PowerManager.THERMAL_STATUS_LIGHT -> "Normal"
                PowerManager.THERMAL_STATUS_MODERATE -> "Warm"
                else -> "Hot"
            }
        }
        return "Cool"
    }

    private fun styleReadinessPill(tv: TextView?, label: String, ok: Boolean) {
        if (tv == null) return
        tv.text = label
        val bgHex = when {
            ok && isDarkTheme -> "#132229"
            ok -> "#ECFEFF"
            isDarkTheme -> "#24171A"
            else -> "#FEF2F2"
        }
        val strokeHex = if (ok) (if (isDarkTheme) "#1E3A47" else "#A5F3FC") else (if (isDarkTheme) "#4C1D24" else "#FECACA")
        val textHex = if (ok) (if (isDarkTheme) "#00E5FF" else "#0E7490") else (if (isDarkTheme) "#FCA5A5" else "#B91C1C")
        tv.setTextColor(Color.parseColor(textHex))
        tv.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dp(99).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun styleTile(
        tile: LinearLayout?,
        title: TextView?,
        value: TextView?,
        active: Boolean,
        accentHex: String
    ) {
        if (tile == null) return
        val bgColor = when {
            active && isDarkTheme -> "#122129"
            active -> "#ECFEFF"
            isDarkTheme -> "#16161D"
            else -> "#F1F5F9"
        }
        val strokeColor = if (active) accentHex else (if (isDarkTheme) "#242430" else "#CBD5E1")
        tile.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgColor))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.parseColor(strokeColor))
        }
        title?.setTextColor(Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A"))
        value?.setTextColor(
            Color.parseColor(
                if (active) (if (isDarkTheme) accentHex else "#0E7490")
                else (if (isDarkTheme) "#8A8A98" else "#64748B")
            )
        )
    }

    fun detach() {
        isDetached = true
        homeSlimeCanvasView?.setScreenInteractive(false)
        homeSlimeCanvasView = null
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
        runCatching { orchestrator.removeListener(orchestratorListener) }
        undoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        undoDismissRunnable = null
        activeNightStudySnapshot = null
        runCatching { sleepTimerSheetDialog?.dismiss() }
        sleepTimerSheetDialog = null
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { bgExecutor.shutdownNow() }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), activity.resources.displayMetrics).toInt()
}
