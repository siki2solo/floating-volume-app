package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Dedicated controller for Ferrite v6.0.1 Customize tab (Handle | Orbs | Panel):
 * - 88dp live mini-preview strips (including slop-gated pet/rub, zero-XP SlimeOrbCanvasView)
 * - Master switches that collapse dependent cards when OFF
 * - Confirmation-gated scoped "Reset This Tab" buttons with full post-reset resync
 */
class CustomizeTabController(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val slimeEvolutionManager: SlimeEvolutionManager,
    private val onFullResync: () -> Unit,
    private val onReloadSavedSettings: () -> Unit = onFullResync
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CustomizeOrbsPreview").apply { isDaemon = true }
    }

    @Volatile
    private var isDetached = false
    private var isDarkTheme = true
    private var isUpdatingSwitches = false
    private var isOrbsPreviewCurrentlyVisible = false
    private var previewEnabledMemoryCount = 0
    private val activeDialogs = java.util.concurrent.CopyOnWriteArrayList<android.app.Dialog>()

    private fun showTrackedDialog(dialog: android.app.Dialog) {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    private fun trackExternalDialog(dialog: android.app.Dialog) {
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

    // Handle sub-tab views
    private var switchMasterHandle: Switch? = null
    private var tvMasterHandleHint: TextView? = null
    private var layoutCustomizeHandleBody: View? = null
    private var previewHandleCanvas: FrameLayout? = null
    private var viewPreviewHandlePill: TextView? = null
    private var tvPreviewHandleMeta: TextView? = null
    private var btnOpenPlacementPreview: TextView? = null
    private var btnResetCustomizeHandle: View? = null

    // Agent sub-tab views
    private var switchMasterOrbs: Switch? = null
    private var tvMasterOrbsHint: TextView? = null
    private var layoutCustomizeOrbsBody: View? = null
    private var previewOrbsStrip: View? = null
    private var previewOrbsHost: FrameLayout? = null
    private var previewSlimeView: SlimeOrbCanvasView? = null
    private var tvPreviewOrbsMeta: TextView? = null
    private var btnResetCustomizeOrbs: View? = null
    private var btnSlimeInlineL1: TextView? = null
    private var btnSlimeInlineL2: TextView? = null
    private var btnSlimeInlineL3: TextView? = null
    private var btnSlimeInlineUnlock: TextView? = null
    private var btnSlimeTestIdle: TextView? = null
    private var btnSlimeTestThink: TextView? = null
    private var btnSlimeTestFeed: TextView? = null
    private var btnSlimeTestHappy: TextView? = null
    private var btnSlimeTestSleep: TextView? = null
    private var btnSlimeTestDizzy: TextView? = null
    private var btnSlimeTestEvolve: TextView? = null
    private var switchSmartShotTabEnabled: Switch? = null
    // v6.0 Agent Intelligence & Bridge views (kept out of MainActivity.kt)
    private var btnPersonalityLongPressChat: TextView? = null
    private var btnPersonalityLongPressPoke: TextView? = null
    private var switchProactiveSensors: Switch? = null
    private var switchClipboardNudge: Switch? = null
    private var switchVoiceAutoContinue: Switch? = null
    private var btnManageSkillPacks: View? = null
    private var btnOpenClipboardVault: View? = null
    private var switchMcpBridgeEnabled: Switch? = null
    private var btnConfigureMcpBridge: View? = null

    // Panel sub-tab views
    private var switchMasterPanel: Switch? = null
    private var tvMasterPanelHint: TextView? = null
    private var layoutCustomizePanelBody: View? = null
    private var previewPanelStrip: View? = null
    private var previewPanelCard: LinearLayout? = null
    private var previewPanelFill: View? = null
    private var previewPanelStreamsRow: View? = null
    private var previewPanelWarmthTint: View? = null
    private var tvPreviewPanelMeta: TextView? = null
    private var btnResetCustomizePanel: View? = null

    fun attach() {
        isDetached = false
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

        switchMasterHandle = activity.findViewById(R.id.switchMasterHandle)
        tvMasterHandleHint = activity.findViewById(R.id.tvMasterHandleHint)
        layoutCustomizeHandleBody = activity.findViewById(R.id.layoutCustomizeHandleBody)
        previewHandleCanvas = activity.findViewById(R.id.previewHandleCanvas)
        viewPreviewHandlePill = activity.findViewById(R.id.viewPreviewHandlePill)
        tvPreviewHandleMeta = activity.findViewById(R.id.tvPreviewHandleMeta)
        btnOpenPlacementPreview = activity.findViewById(R.id.btnOpenPlacementPreview)
        btnResetCustomizeHandle = activity.findViewById(R.id.btnResetCustomizeHandle)

        switchMasterOrbs = activity.findViewById(R.id.switchMasterOrbs)
        tvMasterOrbsHint = activity.findViewById(R.id.tvMasterOrbsHint)
        layoutCustomizeOrbsBody = activity.findViewById(R.id.layoutCustomizeOrbsBody)
        previewOrbsStrip = activity.findViewById(R.id.previewOrbsStrip)
        previewOrbsHost = activity.findViewById(R.id.previewOrbsHost)
        tvPreviewOrbsMeta = activity.findViewById(R.id.tvPreviewOrbsMeta)
        btnResetCustomizeOrbs = activity.findViewById(R.id.btnResetCustomizeOrbs)
        btnSlimeInlineL1 = activity.findViewById(R.id.btnSlimeInlineL1)
        btnSlimeInlineL2 = activity.findViewById(R.id.btnSlimeInlineL2)
        btnSlimeInlineL3 = activity.findViewById(R.id.btnSlimeInlineL3)
        btnSlimeInlineUnlock = activity.findViewById(R.id.btnSlimeInlineUnlock)
        btnSlimeTestIdle = activity.findViewById(R.id.btnSlimeTestIdle)
        btnSlimeTestThink = activity.findViewById(R.id.btnSlimeTestThink)
        btnSlimeTestFeed = activity.findViewById(R.id.btnSlimeTestFeed)
        btnSlimeTestHappy = activity.findViewById(R.id.btnSlimeTestHappy)
        btnSlimeTestSleep = activity.findViewById(R.id.btnSlimeTestSleep)
        btnSlimeTestDizzy = activity.findViewById(R.id.btnSlimeTestDizzy)
        btnSlimeTestEvolve = activity.findViewById(R.id.btnSlimeTestEvolve)
        switchSmartShotTabEnabled = activity.findViewById(R.id.switchSmartShotTabEnabled)
        btnPersonalityLongPressChat = activity.findViewById(R.id.btnPersonalityLongPressChat)
        btnPersonalityLongPressPoke = activity.findViewById(R.id.btnPersonalityLongPressPoke)
        switchProactiveSensors = activity.findViewById(R.id.switchProactiveSensors)
        switchClipboardNudge = activity.findViewById(R.id.switchClipboardNudge)
        switchVoiceAutoContinue = activity.findViewById(R.id.switchVoiceAutoContinue)
        btnManageSkillPacks = activity.findViewById(R.id.btnManageSkillPacks)
        btnOpenClipboardVault = activity.findViewById(R.id.btnOpenClipboardVault)
        switchMcpBridgeEnabled = activity.findViewById(R.id.switchMcpBridgeEnabled)
        btnConfigureMcpBridge = activity.findViewById(R.id.btnConfigureMcpBridge)

        switchMasterPanel = activity.findViewById(R.id.switchMasterPanel)
        tvMasterPanelHint = activity.findViewById(R.id.tvMasterPanelHint)
        layoutCustomizePanelBody = activity.findViewById(R.id.layoutCustomizePanelBody)
        previewPanelStrip = activity.findViewById(R.id.previewPanelStrip)
        previewPanelCard = activity.findViewById(R.id.previewPanelCard)
        previewPanelFill = activity.findViewById(R.id.previewPanelFill)
        previewPanelStreamsRow = activity.findViewById(R.id.previewPanelStreamsRow)
        previewPanelWarmthTint = activity.findViewById(R.id.previewPanelWarmthTint)
        tvPreviewPanelMeta = activity.findViewById(R.id.tvPreviewPanelMeta)
        btnResetCustomizePanel = activity.findViewById(R.id.btnResetCustomizePanel)

        setupPreviewSlimeOrb()
        wireMasterSwitches()
        wireV60AgentControls()
        wireScopedResets()

        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        refresh()
        refreshPreviewTelemetryAsync()
    }

    private fun wireV60AgentControls() {
        btnPersonalityLongPressChat?.setOnClickListener {
            prefs.edit().putString(
                AgentCompanionRegistry.KEY_PERSONALITY_LONG_PRESS,
                AgentCompanionRegistry.LONG_PRESS_CHAT_CARD
            ).apply()
            refreshV60AgentUi()
        }
        btnPersonalityLongPressPoke?.setOnClickListener {
            prefs.edit().putString(
                AgentCompanionRegistry.KEY_PERSONALITY_LONG_PRESS,
                AgentCompanionRegistry.LONG_PRESS_SLIME_POKE
            ).apply()
            refreshV60AgentUi()
        }
        switchProactiveSensors?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(SlimeSalienceSensor.KEY_PROACTIVE_SENSORS_ENABLED, isChecked).apply()
        }
        switchClipboardNudge?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(SlimeSalienceSensor.KEY_CLIPBOARD_NUDGE_ENABLED, isChecked).apply()
        }
        switchVoiceAutoContinue?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(AgentVoiceLoopController.KEY_VOICE_AUTO_CONTINUE, isChecked).apply()
        }
        btnManageSkillPacks?.setOnClickListener {
            SkillPackRepository.showEditorDialog(activity, prefs, isDarkTheme) {
                refresh()
            }
        }
        btnOpenClipboardVault?.setOnClickListener {
            showClipboardVaultDialog()
        }
        switchMcpBridgeEnabled?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(LocalMcpBridgeClient.KEY_MCP_ENABLED, isChecked).apply()
        }
        btnConfigureMcpBridge?.setOnClickListener {
            showMcpBridgeConfigDialog()
        }

        switchSmartShotTabEnabled?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, isChecked).apply()
            onFullResync()
            refresh()
        }

        listOf(
            btnSlimeInlineL1 to SlimeEvolutionManager.SlimeForm.PLAYFUL_L1,
            btnSlimeInlineL2 to SlimeEvolutionManager.SlimeForm.UTILITY_L2,
            btnSlimeInlineL3 to SlimeEvolutionManager.SlimeForm.ANIME_L3
        ).forEach { (pill, form) ->
            pill?.setOnClickListener {
                if (slimeEvolutionManager.setActiveForm(form)) {
                    if (prefs.getString(LocalAiAgentController.KEY_AI_ORB_SKIN, LocalAiAgentController.DEFAULT_ORB_SKIN) != LocalAiAgentController.SKIN_SLIME) {
                        prefs.edit().putString(LocalAiAgentController.KEY_AI_ORB_SKIN, LocalAiAgentController.SKIN_SLIME).apply()
                    }
                    onFullResync()
                    refresh()
                    playPreviewEvolutionCelebration()
                } else {
                    Toast.makeText(activity, slimeEvolutionManager.getLockedHint(form), Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnSlimeInlineUnlock?.setOnClickListener {
            val next = !slimeEvolutionManager.isUnlockAllEnabled()
            slimeEvolutionManager.setUnlockAllEnabled(next)
            onFullResync()
            refresh()
            if (next) {
                playPreviewEvolutionCelebration()
            }
        }

        // Visual Mood & Animation tester buttons — NEVER award XP
        fun ensureInteractivePreview(fn: (SlimeOrbCanvasView) -> Unit) {
            val slime = previewSlimeView ?: return
            slime.isSleepingTucked = false
            slime.setScreenInteractive(true)
            fn(slime)
        }
        btnSlimeTestIdle?.setOnClickListener {
            ensureInteractivePreview { it.setMood(SlimeOrbCanvasView.SlimeMood.IDLE_PEEK) }
        }
        btnSlimeTestThink?.setOnClickListener {
            ensureInteractivePreview { it.setMood(SlimeOrbCanvasView.SlimeMood.THINKING) }
        }
        btnSlimeTestFeed?.setOnClickListener {
            ensureInteractivePreview { it.triggerEatingMemory() }
        }
        btnSlimeTestHappy?.setOnClickListener {
            ensureInteractivePreview {
                it.setMood(SlimeOrbCanvasView.SlimeMood.HAPPY)
                it.triggerPokeSquish()
            }
        }
        btnSlimeTestSleep?.setOnClickListener {
            ensureInteractivePreview { it.setMood(SlimeOrbCanvasView.SlimeMood.SLEEPY) }
        }
        btnSlimeTestDizzy?.setOnClickListener {
            ensureInteractivePreview { it.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR) }
        }
        btnSlimeTestEvolve?.setOnClickListener {
            ensureInteractivePreview { it.triggerEvolutionCelebration() }
        }
    }

    fun playPreviewEvolutionCelebration() {
        previewSlimeView?.apply {
            isSleepingTucked = false
            setScreenInteractive(true)
            triggerEvolutionCelebration()
        }
    }

    private fun refreshV60AgentUi() {
        val lp = prefs.getString(
            AgentCompanionRegistry.KEY_PERSONALITY_LONG_PRESS,
            AgentCompanionRegistry.LONG_PRESS_SLIME_POKE
        ) ?: AgentCompanionRegistry.LONG_PRESS_SLIME_POKE
        styleSimplePill(btnPersonalityLongPressChat, lp == AgentCompanionRegistry.LONG_PRESS_CHAT_CARD)
        styleSimplePill(btnPersonalityLongPressPoke, lp != AgentCompanionRegistry.LONG_PRESS_CHAT_CARD)
        switchProactiveSensors?.isChecked = SlimeSalienceSensor.isProactiveSensorsEnabled(prefs)
        switchClipboardNudge?.isChecked = SlimeSalienceSensor.isClipboardNudgeEnabled(prefs)
        switchVoiceAutoContinue?.isChecked = AgentVoiceLoopController.isAutoContinueEnabled(prefs)
        switchMcpBridgeEnabled?.isChecked = LocalMcpBridgeClient.isEnabled(prefs)
        switchSmartShotTabEnabled?.isChecked = prefs.getBoolean(
            SmartScreenshotController.KEY_SMART_SHOT_ENABLED,
            SmartScreenshotController.DEFAULT_ENABLED
        )

        val activeForm = slimeEvolutionManager.getActiveForm()
        val l2Open = slimeEvolutionManager.isUnlocked(SlimeEvolutionManager.SlimeForm.UTILITY_L2)
        val l3Open = slimeEvolutionManager.isUnlocked(SlimeEvolutionManager.SlimeForm.ANIME_L3)
        val unlockAll = slimeEvolutionManager.isUnlockAllEnabled()
        btnSlimeInlineL1?.text = "Lv.1"
        btnSlimeInlineL2?.text = if (l2Open) "Lv.2" else "🔒 Lv.2"
        btnSlimeInlineL3?.text = if (l3Open) "Lv.3" else "🔒 Lv.3"
        btnSlimeInlineUnlock?.text = if (unlockAll) "All Open ✓" else "Unlock"
        styleSimplePill(btnSlimeInlineL1, activeForm == SlimeEvolutionManager.SlimeForm.PLAYFUL_L1)
        styleSimplePill(btnSlimeInlineL2, activeForm == SlimeEvolutionManager.SlimeForm.UTILITY_L2)
        styleSimplePill(btnSlimeInlineL3, activeForm == SlimeEvolutionManager.SlimeForm.ANIME_L3)
        styleSimplePill(btnSlimeInlineUnlock, unlockAll)
        btnSlimeInlineL2?.alpha = if (l2Open) 1f else 0.6f
        btnSlimeInlineL3?.alpha = if (l3Open) 1f else 0.6f
        listOf(
            btnSlimeTestIdle,
            btnSlimeTestThink,
            btnSlimeTestFeed,
            btnSlimeTestHappy,
            btnSlimeTestSleep,
            btnSlimeTestDizzy,
            btnSlimeTestEvolve
        ).forEach { styleSimplePill(it, false) }
    }

    private fun styleSimplePill(tv: TextView?, active: Boolean) {
        if (tv == null) return
        val bg = if (active) Color.parseColor("#00E5FF") else Color.parseColor(if (isDarkTheme) "#121217" else "#E2E8F0")
        val txt = if (active) Color.parseColor("#041218") else Color.parseColor(if (isDarkTheme) "#CBD5E1" else "#334155")
        val stroke = if (active) Color.parseColor("#00E5FF") else Color.parseColor(if (isDarkTheme) "#1E1E26" else "#CBD5E1")
        tv.setTextColor(txt)
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(bg)
            setStroke(dp(1), stroke)
        }
    }

    private fun showClipboardVaultDialog() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        bgExecutor.execute {
            val store = AsmChatRagStore(activity.applicationContext)
            val clips = runCatching { store.listClipboardVault(25) }.getOrDefault(emptyList())
            mainHandler.post {
                if (isDetached || activity.isFinishing || activity.isDestroyed) return@post
                if (clips.isEmpty()) {
                    FerriteDialogCompat.showDialog(
                        context = activity,
                        title = "Clipboard Vault (0)",
                        message = "No clips saved yet. Use Extract & Clip from the Floating Tool Dock or tap Save Vault on a Clipboard Nudge.",
                        positiveText = "Close",
                        isDark = isDarkTheme,
                        onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
                    )?.let { activeDialogs.add(it) }
                    return@post
                }
                val labels = clips.map { c ->
                    "[${c.summary}] ${c.rawText.replace("\n", " ").take(68)}"
                }.toTypedArray<CharSequence>()
                FerriteDialogCompat.showDialog(
                    context = activity,
                    title = "Clipboard Vault (${clips.size})",
                    items = labels,
                    onItemClick = { which ->
                        val picked = clips.getOrNull(which) ?: return@showDialog
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Vault Clip", picked.rawText))
                        Toast.makeText(activity, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                    },
                    neutralText = "Clear Vault",
                    onNeutral = {
                        bgExecutor.execute {
                            runCatching { AsmChatRagStore(activity.applicationContext).clearClipboardVault() }
                            mainHandler.post {
                                if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                                    Toast.makeText(activity, "Clipboard Vault cleared", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                    positiveText = "Close",
                    isDark = isDarkTheme,
                    onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
                )?.let { activeDialogs.add(it) }
            }
        }
    }

    private fun showMcpBridgeConfigDialog() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        val textPrimary = Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A")
        val hintColor = Color.parseColor(if (isDarkTheme) "#64748B" else "#94A3B8")

        val tvNote = TextView(activity).apply {
            text = "Cleartext HTTP is permitted only on localhost / 127.0.0.1. Use https:// for LAN hosts or 'adb reverse tcp:8787 tcp:8787'. Bearer token is redacted from Backups & Diagnostics."
            textSize = 11.5f
            setTextColor(hintColor)
            setPadding(0, 0, 0, dp(8))
        }
        val etEndpoint = android.widget.EditText(activity).apply {
            hint = "http://127.0.0.1:8787/mcp"
            setText(prefs.getString(LocalMcpBridgeClient.KEY_MCP_ENDPOINT, LocalMcpBridgeClient.DEFAULT_MCP_ENDPOINT))
            setTextColor(textPrimary)
            setHintTextColor(hintColor)
            textSize = 13f
            minHeight = dp(48)
        }
        val etToken = android.widget.EditText(activity).apply {
            hint = "Optional Bearer Token (stored locally only)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString(LocalMcpBridgeClient.KEY_MCP_BEARER_TOKEN, ""))
            setTextColor(textPrimary)
            setHintTextColor(hintColor)
            textSize = 13f
            minHeight = dp(48)
        }
        form.addView(tvNote)
        form.addView(etEndpoint)
        form.addView(etToken)

        FerriteDialogCompat.showDialog(
            context = activity,
            title = "Local MCP Bridge",
            customView = form,
            positiveText = "Save",
            onPositive = {
                val ep = etEndpoint.text.toString().trim().ifBlank { LocalMcpBridgeClient.DEFAULT_MCP_ENDPOINT }
                val tok = etToken.text.toString().trim()
                prefs.edit()
                    .putString(LocalMcpBridgeClient.KEY_MCP_ENDPOINT, ep)
                    .putString(LocalMcpBridgeClient.KEY_MCP_BEARER_TOKEN, tok)
                    .apply()
                Toast.makeText(activity, "MCP settings saved", Toast.LENGTH_SHORT).show()
            },
            neutralText = "Test MCP",
            onNeutral = {
                val ep = etEndpoint.text.toString().trim().ifBlank { LocalMcpBridgeClient.DEFAULT_MCP_ENDPOINT }
                val tok = etToken.text.toString().trim()
                prefs.edit()
                    .putString(LocalMcpBridgeClient.KEY_MCP_ENDPOINT, ep)
                    .putString(LocalMcpBridgeClient.KEY_MCP_BEARER_TOKEN, tok)
                    .apply()
                Toast.makeText(activity, "Testing MCP server…", Toast.LENGTH_SHORT).show()
                LocalMcpBridgeClient().testConnectionAsync(prefs) { res ->
                    mainHandler.post {
                        if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                            FerriteDialogCompat.showDialog(
                                context = activity,
                                title = if (res.ok) "MCP Connected" else "MCP Connection Failed",
                                message = res.summary,
                                positiveText = "OK",
                                isDark = isDarkTheme,
                                onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
                            )?.let { activeDialogs.add(it) }
                        }
                    }
                }
            },
            negativeText = "Cancel",
            isDark = isDarkTheme,
            onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
        )?.let { activeDialogs.add(it) }
    }

    // Guard #3 & #10: preview-only SlimeOrbCanvasView — slop-gated horizontal rub (vertical ScrollView safe), zero XP awarded
    private fun setupPreviewSlimeOrb() {
        val host = previewOrbsHost ?: return
        host.removeAllViews()
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
        var downX = 0f
        var downY = 0f
        var rubLocked = false
        var scrollRejected = false
        var lastHapticMs = 0L

        val slime = SlimeOrbCanvasView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER)
            isClickable = true
            isFocusable = true
            setScreenInteractive(false)
            isSleepingTucked = true
            setOnTouchListener { v, ev ->
                val self = v as SlimeOrbCanvasView
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        downY = ev.y
                        rubLocked = false
                        scrollRejected = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (!rubLocked && !scrollRejected) {
                            if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                                if (abs(dx) > abs(dy)) {
                                    rubLocked = true
                                    v.parent?.requestDisallowInterceptTouchEvent(true)
                                } else {
                                    scrollRejected = true
                                    v.parent?.requestDisallowInterceptTouchEvent(false)
                                    self.onPetTouch(0f, 0f, false)
                                    return@setOnTouchListener false
                                }
                            }
                        }
                        if (rubLocked && v.width > 0 && v.height > 0) {
                            val nx = (((ev.x / v.width.toFloat()) - 0.5f) * 2f).coerceIn(-1f, 1f)
                            val ny = (((ev.y / v.height.toFloat()) - 0.5f) * 2f).coerceIn(-1f, 1f)
                            self.onPetTouch(nx, ny, true)
                            val now = SystemClock.uptimeMillis()
                            if (now - lastHapticMs >= 140L) {
                                lastHapticMs = now
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            return@setOnTouchListener true
                        }
                        !scrollRejected
                    }
                    MotionEvent.ACTION_UP -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        if (rubLocked) {
                            self.onPetTouch(0f, 0f, false)
                        } else if (!scrollRejected) {
                            // Visual squish feedback only — NEVER calls slimeEvolutionManager.recordInteractionXp()
                            self.triggerPokeSquish()
                        }
                        rubLocked = false
                        scrollRejected = false
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        self.onPetTouch(0f, 0f, false)
                        rubLocked = false
                        scrollRejected = false
                        true
                    }
                    else -> false
                }
            }
        }
        host.addView(slime)
        previewSlimeView = slime
    }

    /**
     * Guard #10: called from MainActivity on selectSlide, selectCustomizeSubTab, onResume, and onPause
     * so the preview animator never ticks off-screen.
     */
    fun setOrbsPreviewVisible(visible: Boolean) {
        isOrbsPreviewCurrentlyVisible = visible
        val active = visible && !isDetached && (
            prefs.getBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, LocalAiAgentController.DEFAULT_ORB_ENABLED) ||
            prefs.getBoolean(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, SmartScreenshotController.DEFAULT_ENABLED)
        )
        previewSlimeView?.apply {
            if (!active) {
                onPetTouch(0f, 0f, false)
            }
            isSleepingTucked = !active
            setScreenInteractive(active)
        }
        if (active) {
            refreshPreviewTelemetryAsync()
        }
    }

    private fun refreshPreviewTelemetryAsync() {
        if (isDetached || bgExecutor.isShutdown) return
        try {
            bgExecutor.execute {
                if (isDetached) return@execute
                val enabledCount = runCatching {
                    AsmChatRagStore(activity.applicationContext).listRagDocuments().count { it.enabled }
                }.getOrDefault(0)
                mainHandler.post {
                    if (isDetached || activity.isFinishing || activity.isDestroyed) return@post
                    previewEnabledMemoryCount = enabledCount
                    previewSlimeView?.let { slime ->
                        if (slime.isAttachedToWindow) {
                            syncPreviewBrainState(slime)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun syncPreviewBrainState(slime: SlimeOrbCanvasView) {
        val orchestrator = AsmModelOrchestrator.getInstance(activity.applicationContext)
        val loaded = orchestrator.isModelLoaded()
        val thinking = orchestrator.isCurrentlyThinking()
        val warm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_MODERATE
            }.getOrDefault(false)
        } else {
            false
        }
        val cozyDim = slimeEvolutionManager.isSleepyEnvironment() ||
            prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        slime.setBrainState(loaded = loaded, thinking = thinking, warm = warm, cozyDim = cozyDim)
        slime.setMemoryCount(previewEnabledMemoryCount)
    }

    private fun wireMasterSwitches() {
        switchMasterHandle?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, isChecked).apply()
            refresh()
        }

        switchMasterOrbs?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            if (isChecked) {
                prefs.edit().putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, true).apply()
            } else {
                prefs.edit()
                    .putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, false)
                    .putBoolean(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, false)
                    .apply()
            }
            onFullResync()
            refresh()
        }

        switchMasterPanel?.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_CUSTOM_PANEL_ENABLED, isChecked).apply()
            refresh()
        }
    }

    private fun wireScopedResets() {
        btnOpenPlacementPreview?.setOnClickListener {
            val rootInsets = androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
            val safeTopPx = rootInsets?.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.statusBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )?.top ?: 0
            val safeBottomPx = rootInsets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            PlacementPreviewSheet.showPlacementPreview(
                activity = activity,
                prefs = prefs,
                isDark = isDarkTheme,
                safeTopPx = safeTopPx,
                safeBottomPx = safeBottomPx
            ) {
                onFullResync()
                refresh()
            }?.let { trackExternalDialog(it) }
        }

        btnResetCustomizeHandle?.setOnClickListener {
            confirmReset("Reset Handle Tab?", "Resets Handle size, opacity, color, icon, display mode, and brightness handle defaults.") {
                prefs.edit()
                    .putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)
                    .remove(FloatingVolumeService.KEY_WIDTH_DP)
                    .remove(FloatingVolumeService.KEY_HEIGHT_DP)
                    .remove(FloatingVolumeService.KEY_TRANSPARENCY_PCT)
                    .remove(FloatingVolumeService.KEY_OVERLAY_COLOR)
                    .remove(FloatingVolumeService.KEY_DISPLAY_MODE)
                    .remove(FloatingVolumeService.KEY_HANDLE_ICON_STYLE)
                    .remove(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR)
                    .remove(FloatingVolumeService.KEY_POSITION_LOCKED)
                    .remove(FloatingVolumeService.KEY_EDGE_SNAP_ENABLED)
                    .remove(FloatingVolumeService.KEY_ACCIDENTAL_VOLUME_GUARD)
                    .remove(FloatingVolumeService.KEY_SWIPE_SCRUB)
                    .remove(FloatingVolumeService.KEY_SMOOTH_FADE)
                    .remove(FloatingVolumeService.KEY_HIDE_FULLSCREEN)
                    .remove(FloatingVolumeService.KEY_AUTO_DIM_SEC)
                    .remove(FloatingVolumeService.KEY_DIM_OPACITY_PCT)
                    .remove(FloatingVolumeService.KEY_OLED_PIXEL_SHIFT)
                    .remove(FloatingVolumeService.KEY_AVOID_SAFE_ZONES)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_COLOR)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_WIDTH_DP)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_HEIGHT_DP)
                    .remove(FloatingVolumeService.KEY_SHOW_BRIGHTNESS_IN_SLIDER)
                    .apply()
                Toast.makeText(activity, "Handle settings reset to defaults", Toast.LENGTH_SHORT).show()
                // Wave 3 (#16): full loop-free post-reset UI & service resync
                onReloadSavedSettings()
                refresh()
            }
        }

        btnResetCustomizeOrbs?.setOnClickListener {
            confirmReset("Reset Agent Tab?", "Resets Floating AI Agent, Slime Companion, Smart Screenshot Orb, and v6.0 sensor defaults.") {
                prefs.edit()
                    .putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, LocalAiAgentController.DEFAULT_ORB_ENABLED)
                    .putString(LocalAiAgentController.KEY_AI_ORB_SKIN, LocalAiAgentController.DEFAULT_ORB_SKIN)
                    .putString(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, LocalAiAgentController.DEFAULT_ORB_COLOR_MODE)
                    .putString(LocalAiAgentController.KEY_AI_ORB_COLOR, LocalAiAgentController.DEFAULT_ORB_COLOR)
                    .putInt(LocalAiAgentController.KEY_AI_ORB_SIZE_DP, LocalAiAgentController.DEFAULT_ORB_SIZE_DP)
                    .putInt(LocalAiAgentController.KEY_AI_ORB_OPACITY, LocalAiAgentController.DEFAULT_ORB_OPACITY)
                    .putBoolean(LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE, LocalAiAgentController.DEFAULT_ORB_ANIM_AWAKE)
                    .putString(LocalAiAgentController.KEY_AI_ORB_REACTIVITY, LocalAiAgentController.DEFAULT_ORB_REACTIVITY)
                    .putBoolean(LocalAiAgentController.KEY_AI_ORB_AUTO_FADE, LocalAiAgentController.DEFAULT_ORB_AUTO_FADE)
                    .putInt(LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN, LocalAiAgentController.DEFAULT_ORB_FADE_DELAY_MIN)
                    .putInt(LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT, LocalAiAgentController.DEFAULT_ORB_SHRINK_PCT)
                    .putString(LocalAiAgentController.KEY_AI_TAP_MODE, LocalAiAgentController.DEFAULT_TAP_MODE)
                    .putString(AgentCompanionRegistry.KEY_PERSONALITY_LONG_PRESS, AgentCompanionRegistry.LONG_PRESS_SLIME_POKE)
                    .putBoolean(SlimeSalienceSensor.KEY_PROACTIVE_SENSORS_ENABLED, SlimeSalienceSensor.DEFAULT_PROACTIVE_SENSORS)
                    .putBoolean(SlimeSalienceSensor.KEY_CLIPBOARD_NUDGE_ENABLED, SlimeSalienceSensor.DEFAULT_CLIPBOARD_NUDGE)
                    .putBoolean(AgentVoiceLoopController.KEY_VOICE_AUTO_CONTINUE, AgentVoiceLoopController.DEFAULT_VOICE_AUTO_CONTINUE)
                    .putBoolean(LocalMcpBridgeClient.KEY_MCP_ENABLED, false)
                    .putBoolean(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, SmartScreenshotController.DEFAULT_ENABLED)
                    .putInt(SmartScreenshotController.KEY_ORB_SIZE_DP, SmartScreenshotController.DEFAULT_ORB_SIZE_DP)
                    .putInt(SmartScreenshotController.KEY_ORB_OPACITY, SmartScreenshotController.DEFAULT_ORB_OPACITY)
                    .putString(SmartScreenshotController.KEY_ORB_COLOR, SmartScreenshotController.DEFAULT_ORB_COLOR)
                    .putBoolean(SmartScreenshotController.KEY_ORB_AUTO_FADE, SmartScreenshotController.DEFAULT_ORB_AUTO_FADE)
                    .putBoolean(SmartScreenshotController.KEY_MAGNIFIER_ENABLED, SmartScreenshotController.DEFAULT_MAGNIFIER_ENABLED)
                    .apply()
                Toast.makeText(activity, "Agent settings reset to defaults", Toast.LENGTH_SHORT).show()
                onReloadSavedSettings()
                refresh()
            }
        }

        btnResetCustomizePanel?.setOnClickListener {
            confirmReset("Reset Panel Tab?", "Resets Volume Panel skin, 4-stream mixer, Extra Dim, and Sleep Timer defaults.") {
                prefs.edit()
                    .putBoolean(FloatingVolumeService.KEY_CUSTOM_PANEL_ENABLED, true)
                    .remove(FloatingVolumeService.KEY_VOLUME_PANEL_SKIN)
                    .remove(FloatingVolumeService.KEY_PANEL_COMPACT_MODE)
                    .remove(FloatingVolumeService.KEY_SHOW_ALL_STREAMS)
                    .remove(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED)
                    .remove(FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT)
                    .remove(FloatingVolumeService.KEY_EXTRA_DIM_WARMTH_PCT)
                    .remove(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES)
                    .remove(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS)
                    .remove(FloatingVolumeService.KEY_SLEEP_TIMER_FADE_AUDIO)
                    .apply()
                Toast.makeText(activity, "Panel settings reset to defaults", Toast.LENGTH_SHORT).show()
                onReloadSavedSettings()
                refresh()
            }
        }
    }

    private fun confirmReset(title: String, message: String, onConfirmed: () -> Unit) {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        FerriteDialogCompat.showDialog(
            context = activity,
            title = title,
            message = message,
            positiveText = "Reset",
            positiveDestructive = true,
            onPositive = { onConfirmed() },
            negativeText = "Cancel",
            isDark = isDarkTheme,
            onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
        )?.let { activeDialogs.add(it) }
    }

    fun refresh() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        isUpdatingSwitches = true
        try {
            val handleOn = prefs.getBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)
            switchMasterHandle?.isChecked = handleOn
            layoutCustomizeHandleBody?.visibility = if (handleOn) View.VISIBLE else View.GONE
            tvMasterHandleHint?.visibility = if (handleOn) View.GONE else View.VISIBLE

            val aiOrbOn = prefs.getBoolean(
                LocalAiAgentController.KEY_AI_ORB_ENABLED,
                LocalAiAgentController.DEFAULT_ORB_ENABLED
            )
            val smartShotOn = prefs.getBoolean(
                SmartScreenshotController.KEY_SMART_SHOT_ENABLED,
                SmartScreenshotController.DEFAULT_ENABLED
            )
            val orbsOn = aiOrbOn || smartShotOn
            switchMasterOrbs?.isChecked = orbsOn
            layoutCustomizeOrbsBody?.visibility = if (orbsOn) View.VISIBLE else View.GONE
            tvMasterOrbsHint?.visibility = if (orbsOn) View.GONE else View.VISIBLE

            val panelOn = prefs.getBoolean(FloatingVolumeService.KEY_CUSTOM_PANEL_ENABLED, true)
            switchMasterPanel?.isChecked = panelOn
            layoutCustomizePanelBody?.visibility = if (panelOn) View.VISIBLE else View.GONE
            tvMasterPanelHint?.visibility = if (panelOn) View.GONE else View.VISIBLE
            refreshV60AgentUi()
        } finally {
            isUpdatingSwitches = false
        }

        stylePreviewStrips()
        updateHandlePreview()
        updateOrbsPreview()
        updatePanelPreview()
        setOrbsPreviewVisible(isOrbsPreviewCurrentlyVisible)
    }

    fun applyTheme(dark: Boolean) {
        isDarkTheme = dark
        if (!isDetached) refresh()
    }

    private fun stylePreviewStrips() {
        val stripBg = Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9")
        val stripStroke = Color.parseColor(if (isDarkTheme) "#242430" else "#CBD5E1")
        val metaColor = Color.parseColor(if (isDarkTheme) "#8A8A98" else "#475569")

        listOf(previewHandleCanvas, previewOrbsStrip, previewPanelStrip).forEach { strip ->
            strip?.background = GradientDrawable().apply {
                setColor(stripBg)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), stripStroke)
            }
        }
        tvPreviewHandleMeta?.setTextColor(metaColor)
        tvPreviewOrbsMeta?.setTextColor(metaColor)
        tvPreviewPanelMeta?.setTextColor(metaColor)
        btnOpenPlacementPreview?.apply {
            setTextColor(Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0284C7"))
            background = GradientDrawable().apply {
                setColor(stripBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), stripStroke)
            }
        }
    }

    private fun updateHandlePreview() {
        val pill = viewPreviewHandlePill ?: return
        val widthDp = prefs.getInt(FloatingVolumeService.KEY_WIDTH_DP, 28).coerceIn(10, 64)
        val heightDp = prefs.getInt(FloatingVolumeService.KEY_HEIGHT_DP, 96).coerceIn(48, 180)
        val opacityPct = prefs.getInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, 82).coerceIn(15, 100)
        val parsedColor = runCatching {
            prefs.getInt(FloatingVolumeService.KEY_OVERLAY_COLOR, Color.parseColor("#00E5FF"))
        }.getOrDefault(Color.parseColor("#00E5FF"))
        val isLeft = prefs.getInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, 9999) < 300
        val mode = prefs.getString(FloatingVolumeService.KEY_DISPLAY_MODE, "floating") ?: "floating"
        val iconStyle = prefs.getString(
            FloatingVolumeService.KEY_HANDLE_ICON_STYLE,
            FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE
        ) ?: FloatingVolumeService.ICON_STYLE_ARROWS

        val scaledW = dp((widthDp * 0.48f).toInt().coerceIn(10, 24))
        val scaledH = dp((heightDp * 0.48f).toInt().coerceIn(30, 68))
        val lp = (pill.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(scaledW, scaledH)
        lp.width = scaledW
        lp.height = scaledH
        lp.gravity = (if (isLeft) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
        lp.marginStart = if (isLeft) dp(8) else 0
        lp.marginEnd = if (isLeft) 0 else dp(8)
        pill.layoutParams = lp
        pill.alpha = opacityPct / 100f

        val (glyph, iconLabel) = when (iconStyle) {
            FloatingVolumeService.ICON_STYLE_SPEAKER -> "♪" to "Speaker"
            FloatingVolumeService.ICON_STYLE_BARS -> "≡" to "Bars"
            FloatingVolumeService.ICON_STYLE_DOT -> "•" to "Dot"
            FloatingVolumeService.ICON_STYLE_NONE -> "" to "None"
            else -> "▲\n▼" to "Arrows"
        }
        pill.text = glyph
        pill.gravity = Gravity.CENTER
        pill.setTextColor(Color.WHITE)
        pill.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (iconStyle == FloatingVolumeService.ICON_STYLE_ARROWS) 7.5f else 10f
        )
        pill.setLineSpacing(0f, 0.85f)
        pill.includeFontPadding = false

        pill.background = GradientDrawable().apply {
            setColor(parsedColor)
            cornerRadius = dp(10).toFloat()
        }

        tvPreviewHandleMeta?.text = "${if (isLeft) "Left" else "Right"} · ${widthDp}×${heightDp}dp · ${opacityPct}% · $iconLabel · ${mode.replaceFirstChar { it.uppercase() }}"
    }

    private fun updateOrbsPreview() {
        val slime = previewSlimeView ?: return
        val skin = prefs.getString(LocalAiAgentController.KEY_AI_ORB_SKIN, LocalAiAgentController.DEFAULT_ORB_SKIN)
            ?: LocalAiAgentController.DEFAULT_ORB_SKIN
        val colorMode = prefs.getString(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, LocalAiAgentController.DEFAULT_ORB_COLOR_MODE)
            ?: LocalAiAgentController.DEFAULT_ORB_COLOR_MODE
        val colorHex = prefs.getString(LocalAiAgentController.KEY_AI_ORB_COLOR, LocalAiAgentController.DEFAULT_ORB_COLOR)
            ?: LocalAiAgentController.DEFAULT_ORB_COLOR
        val sizeDp = prefs.getInt(LocalAiAgentController.KEY_AI_ORB_SIZE_DP, LocalAiAgentController.DEFAULT_ORB_SIZE_DP)
        val opacity = prefs.getInt(LocalAiAgentController.KEY_AI_ORB_OPACITY, LocalAiAgentController.DEFAULT_ORB_OPACITY)
        val reactivity = prefs.getString(LocalAiAgentController.KEY_AI_ORB_REACTIVITY, LocalAiAgentController.DEFAULT_ORB_REACTIVITY)
            ?: LocalAiAgentController.DEFAULT_ORB_REACTIVITY
        val form = slimeEvolutionManager.getActiveForm()

        slime.skin = skin
        slime.colorMode = colorMode
        slime.accentColor = runCatching { Color.parseColor(colorHex) }.getOrDefault(Color.parseColor("#00E5FF"))
        slime.animateWhileAwake = prefs.getBoolean(
            LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE,
            LocalAiAgentController.DEFAULT_ORB_ANIM_AWAKE
        )
        slime.reactivity = reactivity
        slime.evolutionForm = form
        slime.alpha = (opacity.coerceIn(25, 100)) / 100f
        val previewPx = dp(((sizeDp * 0.92f).toInt()).coerceIn(40, 66))
        slime.layoutParams = FrameLayout.LayoutParams(previewPx, previewPx, Gravity.CENTER)
        syncPreviewBrainState(slime)
        slime.invalidate()

        tvPreviewOrbsMeta?.text = "Tap or rub · ${form.shortLabel} · ${sizeDp}dp · ${skin.replaceFirstChar { it.uppercase() }}"
    }

    private fun updatePanelPreview() {
        val skin = prefs.getString(FloatingVolumeService.KEY_VOLUME_PANEL_SKIN, "a14") ?: "a14"
        val showAll = prefs.getBoolean(FloatingVolumeService.KEY_SHOW_ALL_STREAMS, true)
        val dimOn = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        val warmth = prefs.getInt(FloatingVolumeService.KEY_EXTRA_DIM_WARMTH_PCT, 0)
        val accent = runCatching {
            prefs.getInt(FloatingVolumeService.KEY_OVERLAY_COLOR, Color.parseColor("#00E5FF"))
        }.getOrDefault(Color.parseColor("#00E5FF"))

        val radiusDp = when (skin.lowercase()) {
            "ios", "liquid_glass" -> 18
            "nothing", "nothing_dot" -> 8
            else -> 14
        }
        val bgHex = when (skin.lowercase()) {
            "liquid_glass" -> if (isDarkTheme) "#1A222B" else "#E2F1F8"
            "nothing", "nothing_dot" -> if (isDarkTheme) "#0B0B0E" else "#F8FAFC"
            else -> if (isDarkTheme) "#14141C" else "#FFFFFF"
        }
        previewPanelCard?.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), if (skin.lowercase().contains("nothing")) Color.parseColor("#FF3B30") else accent)
        }
        previewPanelFill?.background = GradientDrawable().apply {
            setColor(accent)
            cornerRadius = dp(6).toFloat()
        }
        previewPanelStreamsRow?.visibility = if (showAll) View.VISIBLE else View.GONE

        previewPanelWarmthTint?.apply {
            visibility = if (dimOn && warmth > 0) View.VISIBLE else View.GONE
            alpha = (warmth.coerceIn(0, 100) / 100f) * 0.45f
        }

        val skinLabel = when (skin.lowercase()) {
            "ios" -> "iOS"
            "miui" -> "MIUI"
            "oneui" -> "OneUI"
            "wave" -> "Wave"
            "liquid_glass" -> "Liquid Glass"
            "nothing", "nothing_dot" -> "Nothing Dot"
            else -> "Android 14"
        }
        val mixerText = if (showAll) "4-Stream Mixer" else "Single Stream"
        tvPreviewPanelMeta?.text = "$skinLabel · $mixerText" + if (dimOn) " · Dim On" else ""
    }

    fun detach() {
        isDetached = true
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        mainHandler.removeCallbacksAndMessages(null)
        previewSlimeView?.apply {
            onPetTouch(0f, 0f, false)
            isSleepingTucked = true
            setScreenInteractive(false)
        }
        runCatching { bgExecutor.shutdownNow() }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), activity.resources.displayMetrics).toInt()
}
