package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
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
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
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
    private val onPresetOrSettingsChanged: () -> Unit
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

    // Card 1: Service & Slime Status views
    private var viewHomeServiceDot: View? = null
    private var tvHomeServiceStatusTitle: TextView? = null
    private var tvHomeServiceStatusSubtitle: TextView? = null
    private var pillHomeOverlay: TextView? = null
    private var pillHomeA11y: TextView? = null
    private var pillHomeThermal: TextView? = null
    private var tvHomeServiceHint: TextView? = null
    private var cardHomeAccessibilityTip: View? = null
    private var rowHomeSlimeCompanion: View? = null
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

    // Card 3: Offline AI & Memory Pulse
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

    // Card 4: Drill-Down rows
    private var rowHomeSheetEq: View? = null
    private var tvHomeScentEq: TextView? = null
    private var rowHomeSheetAppExclusions: View? = null
    private var tvHomeScentAppExclusions: TextView? = null

    fun attach() {
        isDetached = false
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

        viewHomeServiceDot = activity.findViewById(R.id.viewHomeServiceDot)
        tvHomeServiceStatusTitle = activity.findViewById(R.id.tvHomeServiceStatusTitle)
        tvHomeServiceStatusSubtitle = activity.findViewById(R.id.tvHomeServiceStatusSubtitle)
        pillHomeOverlay = activity.findViewById(R.id.pillHomeOverlay)
        pillHomeA11y = activity.findViewById(R.id.pillHomeA11y)
        pillHomeThermal = activity.findViewById(R.id.pillHomeThermal)
        tvHomeServiceHint = activity.findViewById(R.id.tvHomeServiceHint)
        cardHomeAccessibilityTip = activity.findViewById(R.id.cardHomeAccessibilityTip)
        rowHomeSlimeCompanion = activity.findViewById(R.id.rowHomeSlimeCompanion)
        tvHomeSlimeForm = activity.findViewById(R.id.tvHomeSlimeForm)
        tvHomeSlimeXp = activity.findViewById(R.id.tvHomeSlimeXp)
        progressHomeSlimeXp = activity.findViewById(R.id.progressHomeSlimeXp)
        tvHomeSlimeMoodBadge = activity.findViewById(R.id.tvHomeSlimeMoodBadge)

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

        rowHomeSheetEq = activity.findViewById(R.id.rowHomeSheetEq)
        tvHomeScentEq = activity.findViewById(R.id.tvHomeScentEq)
        rowHomeSheetAppExclusions = activity.findViewById(R.id.rowHomeSheetAppExclusions)
        tvHomeScentAppExclusions = activity.findViewById(R.id.tvHomeScentAppExclusions)

        wireListeners()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        orchestrator.addListener(orchestratorListener)
        refresh()
    }

    private fun wireListeners() {
        pillHomeOverlay?.setOnClickListener {
            if (!Settings.canDrawOverlays(activity)) {
                onRequestOverlayPermission()
            } else {
                Toast.makeText(activity, "Overlay permission granted", Toast.LENGTH_SHORT).show()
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

        // Guard #2: Extra Dim tile verifies overlay permission + auto-starts service if stopped
        tileHomeExtraDim?.setOnClickListener {
            val currentlyEnabled = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
            val serviceRunning = FloatingVolumeService.isInstanceRunning
            val targetEnable = if (!serviceRunning) true else !currentlyEnabled
            if (targetEnable) {
                if (!Settings.canDrawOverlays(activity)) {
                    Toast.makeText(activity, "Grant Overlay permission first to enable Extra Dim.", Toast.LENGTH_SHORT).show()
                    onRequestOverlayPermission()
                    return@setOnClickListener
                }
                prefs.edit().putBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, true).apply()
                if (!serviceRunning) {
                    onEnsureServiceStarted()
                }
            } else {
                prefs.edit().putBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false).apply()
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
    }

    private fun revertNightStudyRoutine() {
        val snap = activeNightStudySnapshot ?: return
        undoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        undoDismissRunnable = null
        activeNightStudySnapshot = null
        layoutHomeNightStudyUndo?.visibility = View.GONE
        Tier0CommandRouter.revertSnapshot(activity, prefs, snap)
        Toast.makeText(activity, "Night Study reverted", Toast.LENGTH_SHORT).show()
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
                    val endMs = System.currentTimeMillis() + mins * 60_000L
                    prefs.edit()
                        .putInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, mins)
                        .putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, endMs)
                        .apply()
                    if (FloatingVolumeService.isInstanceRunning) {
                        Tier0CommandRouter.executeToolWithSnapshot(
                            activity,
                            prefs,
                            "set_sleep_timer",
                            mapOf("minutes" to mins.toString()),
                            "Sleep Timer: ${mins}m"
                        )
                    }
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
                    prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L).apply()
                    if (FloatingVolumeService.isInstanceRunning) {
                        Tier0CommandRouter.executeToolWithSnapshot(
                            activity,
                            prefs,
                            "set_sleep_timer",
                            mapOf("minutes" to "0"),
                            "Sleep Timer cancelled"
                        )
                    }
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
        bindDrillDownScents()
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

        applySubcardBg(cardHomeAccessibilityTip, 14)
        applySubcardBg(rowHomeSlimeCompanion, 14)
        applySubcardBg(btnHomeChipOpenChat, 12)
        applySubcardBg(btnHomeChipModels, 12)
        applySubcardBg(btnHomeChipNightStudy, 12)
        applySubcardBg(layoutHomeNightStudyUndo, 12)

        tvHomeSlimeForm?.setTextColor(primaryText)
        tvHomeSlimeXp?.setTextColor(secondaryText)
        tvHomeAiRagCount?.setTextColor(accentText)
        btnHomeChipOpenChat?.setTextColor(primaryText)
        btnHomeChipModels?.setTextColor(primaryText)
        btnHomeChipNightStudy?.setTextColor(accentText)
        tvHomeNightStudyUndoLabel?.setTextColor(primaryText)
        btnHomeNightStudyUndo?.setTextColor(accentText)
    }

    private fun bindServiceAndReadiness() {
        val running = FloatingVolumeService.isInstanceRunning
        val hasOverlay = Settings.canDrawOverlays(activity)
        val hasA11y = isAccessibilityEnabled()
        val thermalLabel = readThermalLabel()

        tvHomeServiceStatusTitle?.text = if (running) "Floating Service Active" else "Floating Service Stopped"
        tvHomeServiceStatusSubtitle?.text = if (running) {
            "Edge handle, overlays & Tier-0 quick routines ready"
        } else {
            "Tap Start Service or any quick tile below to activate"
        }

        viewHomeServiceDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (running) "#10B981" else "#64748B"))
        }

        styleReadinessPill(
            pillHomeOverlay,
            label = if (hasOverlay) "✓ Overlay" else "! Overlay",
            ok = hasOverlay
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

        // Auto-collapse verbose warning banners once permissions are healthy
        tvHomeServiceHint?.visibility = if (hasOverlay && running) View.GONE else View.VISIBLE
        cardHomeAccessibilityTip?.visibility = if (hasA11y) View.GONE else View.VISIBLE
    }

    private fun bindSlimeCompanion(snap: AsmRuntimeSnapshot) {
        val form = slimeEvolutionManager.getActiveForm()
        val xp = slimeEvolutionManager.getXpPoints()
        val pct = slimeEvolutionManager.getProgressPercent()
        val targetXp = when (form) {
            SlimeEvolutionManager.SlimeForm.PLAYFUL_L1 -> 15
            SlimeEvolutionManager.SlimeForm.UTILITY_L2 -> 45
            SlimeEvolutionManager.SlimeForm.ANIME_L3 -> 45
        }
        tvHomeSlimeForm?.text = "Lv.${form.level} ${form.fullTitle}"
        tvHomeSlimeXp?.text = if (form == SlimeEvolutionManager.SlimeForm.ANIME_L3 || slimeEvolutionManager.isUnlockAllEnabled()) {
            "$xp XP · Max Form"
        } else {
            "$xp / $targetXp XP"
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
        val installed = runCatching { localModelManager.listInstalledModels() }.getOrDefault(emptyList())
        val pinnedId = runCatching { localModelManager.getPinnedModelId() }.getOrDefault("")
        val modelTitle = when {
            !snap.activeModelName.isNullOrBlank() -> snap.activeModelName
            pinnedId.isNotBlank() -> pinnedId
            installed.isNotEmpty() -> installed.first().name
            else -> "No Offline Model Installed"
        }
        tvHomeAiModelName?.text = modelTitle

        val backendShort = when (snap.activeEngineRoute) {
            EngineRoute.LITERT_CHAT -> "LiteRT · ${snap.delegateMode.uppercase(Locale.US)}"
            EngineRoute.LLAMACPP_GGUF -> "llama.cpp NEON"
            else -> snap.backendLabel
        }
        tvHomeAiBackend?.text = backendShort

        val (pillLabel, pillOk) = when {
            orchestrator.isDizzyEvictedOrOom() -> "Evicted · Reload" to false
            snap.status == AsmRuntimeStatus.READY -> "Ready" to true
            snap.status == AsmRuntimeStatus.GENERATING -> "Thinking…" to true
            snap.status == AsmRuntimeStatus.LOADING -> "Loading…" to true
            snap.status == AsmRuntimeStatus.ERROR -> "Error · Retry" to false
            installed.isEmpty() -> "Install Model" to false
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
            freeRam <= 0 -> "RAM Auto" to (if (isDarkTheme) "#94A3B8" else "#475569")
            freeRam >= estModelRamMb + 400 -> "Fits RAM · ${freeRam}MB free" to (if (isDarkTheme) "#10B981" else "#059669")
            freeRam >= estModelRamMb -> "Tight · ${freeRam}MB free" to "#F59E0B"
            else -> "Exceeds RAM · ${freeRam}MB free" to "#EF4444"
        }
        tvHomeAiRamBadge?.text = ramLabel
        tvHomeAiRamBadge?.setTextColor(Color.parseColor(ramHex))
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
