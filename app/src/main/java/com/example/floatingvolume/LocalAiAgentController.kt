package com.example.floatingvolume

import android.Manifest
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class LocalAiAgentController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val prefs: SharedPreferences,
    private val screenshotController: SmartScreenshotController,
    private val onRequestHideAllOverlays: (Boolean) -> Unit
) {
    private data class ChatEntry(
        val isUser: Boolean,
        var text: String,
        val badge: String? = null
    )

    private val handler = Handler(Looper.getMainLooper())
    private val modelManager = LocalModelManager(context, prefs)
    private val aiEngine = LocalAiEngine(context, prefs, modelManager)
    private val lensClient = GoogleLensSearchClient(context, prefs)
    private val ragStore = AsmChatRagStore(context.applicationContext)
    private val sharedOrchestrator = AsmModelOrchestrator.getInstance(context.applicationContext)
    private var sharedOrbSessionId: String? = null

    private var orbView: AiAgentOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var toolDockView: LinearLayout? = null
    private var toolDockParams: WindowManager.LayoutParams? = null

    private var cardRoot: BackInterceptCardLayout? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var bodyScrollView: MaxHeightScrollView? = null
    private var chatContainer: LinearLayout? = null
    private var statusBadgeView: TextView? = null
    private var unloadBtnView: TextView? = null
    private var contextBarView: LinearLayout? = null
    private var contextThumbView: ImageView? = null
    private var contextLabelView: TextView? = null
    private var safetyBannerView: LinearLayout? = null
    private var safetyTextView: TextView? = null
    private var inputField: EditText? = null
    private var micButton: TextView? = null
    private var sendButton: TextView? = null

    // v3.4 Circle-to-Search Orb Speech Card Views
    private var visualHeroCard: LinearLayout? = null
    private var visualCropThumbView: ImageView? = null
    private var visualModeBadgeView: TextView? = null
    private var visualPromptLabelView: TextView? = null
    private var visualSummaryView: TextView? = null
    private var btnSpeakSummaryView: TextView? = null
    private var btnExpandInfoView: TextView? = null
    private var visualFullInfoView: TextView? = null
    private var btnToggleOcrView: TextView? = null
    private var visualOcrBoxView: TextView? = null
    private var btnVerifyLensView: TextView? = null
    private var btnReparseLensView: TextView? = null
    private var btnOpenLensAppView: TextView? = null
    private var relatedImagesSectionView: LinearLayout? = null
    private var relatedImagesRowView: LinearLayout? = null
    private var webViewHostContainer: FrameLayout? = null

    private val messages = mutableListOf<ChatEntry>()
    private var attachedOcrText: String = ""
    private var attachedUiNodes: List<String> = emptyList()
    private var attachedForegroundPkg: String = ""
    private var attachedCropBitmap: Bitmap? = null

    private var latestVisualResult: GoogleLensSearchClient.VisualSearchResult? = null
    private var lastVisualPrompt: String = ""
    private var visualSessionSeq: Int = 0
    private var isVisualLoading: Boolean = false
    private var isFullInfoExpanded: Boolean = false
    private var isOcrExpanded: Boolean = false
    private var isLiveLensExpanded: Boolean = false

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var isSpeakingTts: Boolean = false
    private var pendingSpeakText: String? = null

    private var pendingSafetyActions: List<LocalAiEngine.PlannedAction> = emptyList()
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListeningVoice: Boolean = false
    private var isRunningInference: Boolean = false
    private var isTorchOn: Boolean = false
    private var lastForceHidden: Boolean = false
    private var isHostAppForeground: Boolean = FloatingVolumeService.isHostAppInForeground
    private var loadingPulseAnimator: ValueAnimator? = null

    private val orbAutoFadeRunnable = Runnable {
        applyOrbSleepState()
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

    private fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    private fun isLandscape(): Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    fun syncVisibility(forceHidden: Boolean = false) {
        lastForceHidden = forceHidden
        val enabled = prefs.getBoolean(KEY_AI_ORB_ENABLED, DEFAULT_ORB_ENABLED)
        if (!enabled || forceHidden) {
            if (forceHidden) {
                cardRoot?.visibility = View.GONE
            }
            removeOrbOnly()
            return
        }
        if (cardRoot != null) {
            cardRoot?.visibility = View.VISIBLE
            removeOrbOnly()
            refreshHeaderStatus()
            return
        }
        if (orbView == null) {
            createOrbWindow()
        } else {
            updateOrbAppearance()
        }
    }

    fun setHostAppForeground(inForeground: Boolean) {
        isHostAppForeground = inForeground
        if (cardRoot != null || orbView == null) return
        if (!prefs.getBoolean(KEY_AI_ORB_AUTO_FADE, DEFAULT_ORB_AUTO_FADE)) {
            wakeOrbAndScheduleFade(scheduleFade = false)
        }
    }

    fun openAgentCardFromExternalTrigger() {
        if (cardRoot != null) {
            cardRoot?.visibility = View.VISIBLE
            refreshHeaderStatus()
            return
        }
        openFloatingCard()
    }

    fun refreshLivePreferences() {
        updateOrbAppearance()
        refreshHeaderStatus()
        renderVisualHeroUi()
    }

    fun unloadModelRam() {
        aiEngine.unloadModel()
        handler.postDelayed({ refreshHeaderStatus() }, 180L)
    }

    fun onLowMemoryTrim() {
        aiEngine.unloadModel()
        refreshHeaderStatus()
    }

    fun repositionForOrientation() {
        removeToolDock()
        val (sw, sh) = screenSize()
        val v = orbView
        val p = orbParams
        if (v != null && p != null) {
            val sizePx = dp(prefs.getInt(KEY_AI_ORB_SIZE_DP, DEFAULT_ORB_SIZE_DP).coerceIn(40, 60).toFloat())
            val xKey = if (isLandscape()) KEY_AI_ORB_LAND_X else KEY_AI_ORB_PORT_X
            val yKey = if (isLandscape()) KEY_AI_ORB_LAND_Y else KEY_AI_ORB_PORT_Y
            val defaultX = sw - sizePx - dp(18f)
            val defaultY = (sh * 0.60f).roundToInt()
            p.width = sizePx
            p.height = sizePx
            p.x = prefs.getInt(xKey, defaultX).coerceIn(dp(6f), max(dp(6f), sw - sizePx - dp(6f)))
            p.y = prefs.getInt(yKey, defaultY).coerceIn(dp(28f), max(dp(28f), sh - sizePx - dp(24f)))
            try { windowManager.updateViewLayout(v, p) } catch (_: Exception) {}
            wakeOrbAndScheduleFade(scheduleFade = true)
        }

        val c = cardRoot
        val cp = cardParams
        if (c != null && cp != null) {
            val cardW = min(dp(324f), sw - dp(20f))
            val maxBodyH = (sh * 0.58f).roundToInt().coerceIn(dp(180f), dp(520f))
            bodyScrollView?.maxHeightPx = maxBodyH
            bodyScrollView?.requestLayout()
            cp.width = cardW
            cp.x = cp.x.coerceIn(dp(8f), max(dp(8f), sw - cardW - dp(8f)))
            cp.y = cp.y.coerceIn(dp(26f), max(dp(26f), sh - dp(320f)))
            try { windowManager.updateViewLayout(c, cp) } catch (_: Exception) {}
        }
    }

    fun destroy() {
        handler.removeCallbacks(orbAutoFadeRunnable)
        stopVoiceRecognition()
        stopSpeakingTts()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
        lensClient.destroy()
        aiEngine.destroy()
        closeFloatingCard(restoreOrb = false)
        removeOrbOnly()
        clearAttachedContext()
    }

    private fun createOrbWindow() {
        val (sw, sh) = screenSize()
        val sizePx = dp(prefs.getInt(KEY_AI_ORB_SIZE_DP, DEFAULT_ORB_SIZE_DP).coerceIn(40, 60).toFloat())
        val xKey = if (isLandscape()) KEY_AI_ORB_LAND_X else KEY_AI_ORB_PORT_X
        val yKey = if (isLandscape()) KEY_AI_ORB_LAND_Y else KEY_AI_ORB_PORT_Y
        val defaultX = sw - sizePx - dp(18f)
        val defaultY = (sh * 0.58f).roundToInt()
        val initX = prefs.getInt(xKey, defaultX).coerceIn(dp(6f), max(dp(6f), sw - sizePx - dp(6f)))
        val initY = prefs.getInt(yKey, defaultY).coerceIn(dp(28f), max(dp(28f), sh - sizePx - dp(24f)))

        val view = AiAgentOrbView(context).apply {
            skin = prefs.getString(KEY_AI_ORB_SKIN, DEFAULT_ORB_SKIN) ?: DEFAULT_ORB_SKIN
            colorMode = prefs.getString(KEY_AI_ORB_COLOR_MODE, DEFAULT_ORB_COLOR_MODE) ?: DEFAULT_ORB_COLOR_MODE
            animWhileAwake = prefs.getBoolean(KEY_AI_ORB_ANIM_AWAKE, DEFAULT_ORB_ANIM_AWAKE)
            reactivity = prefs.getString(KEY_AI_ORB_REACTIVITY, DEFAULT_ORB_REACTIVITY) ?: DEFAULT_ORB_REACTIVITY
            accentColor = parseColorSafe(prefs.getString(KEY_AI_ORB_COLOR, DEFAULT_ORB_COLOR), Color.parseColor("#38BDF8"))
            alpha = prefs.getInt(KEY_AI_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f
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
        var lastMoveX = 0f
        var lastMoveY = 0f
        var moved = false
        var longPressTriggered = false
        val slop = dpF(8f)
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressTriggered = true
                openFloatingCard()
            }
        }

        view.setOnTouchListener { _, ev ->
            val locked = prefs.getBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, false)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeOrbAndScheduleFade(scheduleFade = false)
                    view.setDraggingState(true, 0f, 0f)
                    view.triggerBounceTap(pressed = true)
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    lastMoveX = ev.rawX
                    lastMoveY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    longPressTriggered = false
                    handler.postDelayed(longPressRunnable, 460L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    val stepDx = ev.rawX - lastMoveX
                    val stepDy = ev.rawY - lastMoveY
                    lastMoveX = ev.rawX
                    lastMoveY = ev.rawY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > slop) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (moved && !locked) {
                        removeToolDock()
                        view.setDraggingState(true, stepDx, stepDy)
                        val (cw, ch) = screenSize()
                        params.x = (startX + dx).roundToInt().coerceIn(dp(6f), max(dp(6f), cw - params.width - dp(6f)))
                        params.y = (startY + dy).roundToInt().coerceIn(dp(28f), max(dp(28f), ch - params.height - dp(24f)))
                        try { windowManager.updateViewLayout(view, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    view.setDraggingState(false, 0f, 0f)
                    view.triggerBounceTap(pressed = false)
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        if (!moved && !longPressTriggered) {
                            when (resolveEffectiveTapMode()) {
                                TAP_MODE_CIRCLE_SEARCH -> {
                                    removeToolDock()
                                    startCircleToSearchFlow()
                                }
                                TAP_MODE_CHAT_CARD -> {
                                    removeToolDock()
                                    openFloatingCard()
                                }
                                else -> toggleToolDock()
                            }
                        } else if (moved && !locked) {
                            val pxKey = if (isLandscape()) KEY_AI_ORB_LAND_X else KEY_AI_ORB_PORT_X
                            val pyKey = if (isLandscape()) KEY_AI_ORB_LAND_Y else KEY_AI_ORB_PORT_Y
                            prefs.edit().putInt(pxKey, params.x).putInt(pyKey, params.y).apply()
                            wakeOrbAndScheduleFade(scheduleFade = true)
                        } else {
                            wakeOrbAndScheduleFade(scheduleFade = true)
                        }
                    } else {
                        wakeOrbAndScheduleFade(scheduleFade = true)
                    }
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

    private fun resolveEffectiveTapMode(): String {
        val explicit = prefs.getString(KEY_AI_TAP_MODE, "") ?: ""
        if (explicit == TAP_MODE_TOOL_DOCK || explicit == TAP_MODE_CIRCLE_SEARCH || explicit == TAP_MODE_CHAT_CARD) {
            return explicit
        }
        return if (prefs.getBoolean(KEY_CIRCLE_TO_SEARCH_DEFAULT, DEFAULT_CIRCLE_TO_SEARCH)) {
            TAP_MODE_CIRCLE_SEARCH
        } else {
            DEFAULT_TAP_MODE
        }
    }

    private fun wakeOrbAndScheduleFade(scheduleFade: Boolean = true) {
        handler.removeCallbacks(orbAutoFadeRunnable)
        val v = orbView ?: return
        v.setSleepTucked(false)
        v.setAwakeState(true)
        val fullAlpha = prefs.getInt(KEY_AI_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f
        v.animate().cancel()
        v.animate()
            .alpha(fullAlpha)
            .translationX(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .start()
        if (scheduleFade && toolDockView == null && prefs.getBoolean(KEY_AI_ORB_AUTO_FADE, DEFAULT_ORB_AUTO_FADE)) {
            val delayMin = prefs.getInt(KEY_AI_ORB_FADE_DELAY_MIN, DEFAULT_ORB_FADE_DELAY_MIN)
                .let { if (it in listOf(2, 5, 10)) it else DEFAULT_ORB_FADE_DELAY_MIN }
            handler.postDelayed(orbAutoFadeRunnable, delayMin * 60_000L)
        }
    }

    private fun applyOrbSleepState() {
        val v = orbView ?: return
        if (toolDockView != null || !prefs.getBoolean(KEY_AI_ORB_AUTO_FADE, DEFAULT_ORB_AUTO_FADE)) return
        // Zero-drain: pause all orb canvas animations immediately and gently sleep-shrink in place
        v.setAwakeState(false)
        v.setSleepTucked(true)
        val fullAlpha = prefs.getInt(KEY_AI_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f
        val targetAlpha = min(fullAlpha, max(0.28f, fullAlpha * 0.45f))
        val shrinkPct = prefs.getInt(KEY_AI_ORB_SHRINK_PCT, DEFAULT_ORB_SHRINK_PCT).coerceIn(5, 15)
        val targetScale = (100f - shrinkPct.toFloat()) / 100f
        v.animate().cancel()
        v.animate()
            .alpha(targetAlpha)
            .scaleX(targetScale)
            .scaleY(targetScale)
            .translationX(0f)
            .setDuration(750L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun toggleToolDock() {
        if (toolDockView != null) {
            removeToolDock()
            wakeOrbAndScheduleFade(scheduleFade = true)
        } else {
            openToolDock()
        }
    }

    private fun openToolDock() {
        val op = orbParams ?: return
        removeToolDock()
        wakeOrbAndScheduleFade(scheduleFade = false)

        val (sw, sh) = screenSize()
        val dockW = min(dp(224f), sw - dp(28f))
        val activeSkin = prefs.getString(KEY_AI_ORB_SKIN, DEFAULT_ORB_SKIN) ?: DEFAULT_ORB_SKIN
        val isPersonality = activeSkin == SKIN_SLIME

        val dockRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor("#F508080D"))
                setStroke(dp(1.2f), Color.parseColor("#558B5CF6"))
            }
            elevation = dpF(14f)
            setPadding(dp(9f), dp(8f), dp(9f), dp(9f))
        }

        val dockHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val tvDockTitle = TextView(context).apply {
            text = if (isPersonality) "✦ Slime Tools" else "✦ Agent Tools"
            textSize = 11.5f
            setTextColor(Color.parseColor("#DDD6FE"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnDockClose = TextView(context).apply {
            text = "✕"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(6f), dp(2f), dp(4f), dp(2f))
            setOnClickListener {
                removeToolDock()
                wakeOrbAndScheduleFade(scheduleFade = true)
            }
        }
        dockHeader.addView(tvDockTitle)
        dockHeader.addView(btnDockClose)
        dockRoot.addView(dockHeader)

        data class DockToolItem(
            val icon: String,
            val label: String,
            val strokeHex: String,
            val onClick: () -> Unit
        )

        val tools = listOf(
            DockToolItem("✏️", "Circle Search", "#7C3AED") {
                removeToolDock()
                startCircleToSearchFlow()
            },
            DockToolItem("📄", "Read Screen", "#0284C7") {
                removeToolDock()
                openFloatingCard()
                handler.postDelayed({ triggerReadCurrentScreen("Summarize this screen") }, 140L)
            },
            DockToolItem("🌐", "Box Translate", "#0EA5E9") {
                removeToolDock()
                triggerCropForAgent(
                    "Translate the selected text to English",
                    SmartScreenshotController.MODE_RECT
                )
            },
            DockToolItem("💬", "Agent Chat", "#8B5CF6") {
                removeToolDock()
                openFloatingCard()
            },
            DockToolItem("🎤", "Voice Ask", "#10B981") {
                removeToolDock()
                openFloatingCard()
                handler.postDelayed({ toggleOfflineVoiceInput() }, 180L)
            },
            DockToolItem("📋", "Extract & Clip", "#F59E0B") {
                removeToolDock()
                triggerClipScreenOcrToVault()
            }
        )

        for (rowIdx in tools.indices step 2) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIdx + 2 < tools.size) bottomMargin = dp(5f)
                }
            }
            for (colIdx in 0..1) {
                val item = tools.getOrNull(rowIdx + colIdx) ?: continue
                val pill = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(7f), dp(7f), dp(6f), dp(7f))
                    background = GradientDrawable().apply {
                        cornerRadius = dpF(10f)
                        setColor(Color.parseColor("#131520"))
                        setStroke(dp(1f), Color.parseColor(item.strokeHex))
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIdx == 0) marginEnd = dp(5f)
                    }
                    setOnClickListener { item.onClick() }
                }
                val tvIcon = TextView(context).apply {
                    text = item.icon
                    textSize = 11.5f
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(4f) }
                }
                val tvLabel = TextView(context).apply {
                    text = item.label
                    textSize = 10.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.parseColor("#F1F5F9"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                pill.addView(tvIcon)
                pill.addView(tvLabel)
                row.addView(pill)
            }
            dockRoot.addView(row)
        }

        val orbCenterX = op.x + op.width / 2
        val targetX = if (orbCenterX > sw / 2) {
            (op.x - dockW - dp(8f)).coerceAtLeast(dp(8f))
        } else {
            (op.x + op.width + dp(8f)).coerceAtMost(max(dp(8f), sw - dockW - dp(8f)))
        }
        val targetY = (op.y - dp(54f)).coerceIn(dp(28f), max(dp(28f), sh - dp(200f)))

        val dockParams = WindowManager.LayoutParams(
            dockW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
        }

        dockRoot.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                removeToolDock()
                wakeOrbAndScheduleFade(scheduleFade = true)
                true
            } else {
                false
            }
        }

        try {
            dockRoot.alpha = 0f
            dockRoot.scaleX = 0.92f
            dockRoot.scaleY = 0.92f
            windowManager.addView(dockRoot, dockParams)
            toolDockView = dockRoot
            toolDockParams = dockParams
            dockRoot.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } catch (_: Exception) {
            removeToolDock()
        }
    }

    private fun removeToolDock() {
        toolDockView?.let {
            try {
                it.animate().cancel()
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        toolDockView = null
        toolDockParams = null
    }

    private fun triggerClipScreenOcrToVault() {
        onRequestHideAllOverlays(true)
        handler.postDelayed({
            val uiNodes = FloatingAccessibilityService.collectScreenUiSummary(36)
            screenshotController.captureScreenForAgent { bmp ->
                handler.post {
                    onRequestHideAllOverlays(false)
                    if (bmp == null || bmp.isRecycled) {
                        val fallbackText = uiNodes.joinToString("\n").trim()
                        if (fallbackText.isNotBlank()) {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cb?.setPrimaryClip(ClipData.newPlainText("Screen Text", fallbackText))
                            Toast.makeText(context, "Copied screen labels to clipboard", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Unable to capture screen text", Toast.LENGTH_SHORT).show()
                        }
                        wakeOrbAndScheduleFade(scheduleFade = true)
                        return@post
                    }
                    aiEngine.extractTextOffline(bmp) { ocr ->
                        try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Exception) {}
                        val combined = ocr.trim().ifBlank { uiNodes.joinToString("\n").trim() }
                        if (combined.isBlank()) {
                            Toast.makeText(context, "No readable text found on screen", Toast.LENGTH_SHORT).show()
                        } else {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cb?.setPrimaryClip(ClipData.newPlainText("Ferrite Screen Extract", combined))
                            val words = combined.split(Regex("\\s+")).count { it.isNotBlank() }
                            Toast.makeText(context, "Copied $words words from screen", Toast.LENGTH_SHORT).show()
                        }
                        wakeOrbAndScheduleFade(scheduleFade = true)
                    }
                }
            }
        }, 120L)
    }

    private fun updateOrbAppearance() {
        val v = orbView ?: return
        val p = orbParams ?: return
        val sizePx = dp(prefs.getInt(KEY_AI_ORB_SIZE_DP, DEFAULT_ORB_SIZE_DP).coerceIn(40, 60).toFloat())
        v.skin = prefs.getString(KEY_AI_ORB_SKIN, DEFAULT_ORB_SKIN) ?: DEFAULT_ORB_SKIN
        v.colorMode = prefs.getString(KEY_AI_ORB_COLOR_MODE, DEFAULT_ORB_COLOR_MODE) ?: DEFAULT_ORB_COLOR_MODE
        v.animWhileAwake = prefs.getBoolean(KEY_AI_ORB_ANIM_AWAKE, DEFAULT_ORB_ANIM_AWAKE)
        v.reactivity = prefs.getString(KEY_AI_ORB_REACTIVITY, DEFAULT_ORB_REACTIVITY) ?: DEFAULT_ORB_REACTIVITY
        v.accentColor = parseColorSafe(prefs.getString(KEY_AI_ORB_COLOR, DEFAULT_ORB_COLOR), Color.parseColor("#38BDF8"))
        v.alpha = prefs.getInt(KEY_AI_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f
        v.invalidate()
        p.width = sizePx
        p.height = sizePx
        try { windowManager.updateViewLayout(v, p) } catch (_: Exception) {}
        wakeOrbAndScheduleFade(scheduleFade = true)
    }

    private fun removeOrbOnly() {
        handler.removeCallbacks(orbAutoFadeRunnable)
        removeToolDock()
        orbView?.let {
            try {
                it.setSleepTucked(true)
                it.animate().cancel()
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        orbView = null
        orbParams = null
    }

    private fun openFloatingCard() {
        removeToolDock()
        if (cardRoot != null) {
            cardRoot?.visibility = View.VISIBLE
            refreshHeaderStatus()
            return
        }
        removeOrbOnly()

        val (sw, sh) = screenSize()
        val cardW = min(dp(324f), sw - dp(20f))
        val maxBodyH = (sh * 0.58f).roundToInt().coerceIn(dp(220f), dp(520f))

        val root = BackInterceptCardLayout(context) {
            closeFloatingCard(restoreOrb = true)
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dpF(20f)
                setColor(Color.parseColor("#F5090D16"))
                setStroke(dp(1.2f), Color.parseColor("#668B5CF6"))
            }
            elevation = dpF(16f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(10f))
        }

        val params = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((sw - cardW) / 2).coerceAtLeast(dp(10f))
            y = (sh * 0.08f).roundToInt().coerceIn(dp(26f), max(dp(26f), sh - dp(380f)))
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        // 1. Draggable Top Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(2f), dp(2f), dp(6f))
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(context).apply {
            text = "✦ AI Search Orb"
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        val tvStatus = TextView(context).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#38BDF8"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusBadgeView = tvStatus
        titleCol.addView(tvTitle)
        titleCol.addView(tvStatus)

        val btnCircleAgain = TextView(context).apply {
            text = "Circle"
            textSize = 10f
            setTextColor(Color.parseColor("#DDD6FE"))
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#337C3AED"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4f) }
            setOnClickListener { startCircleToSearchFlow() }
        }

        val btnUnload = TextView(context).apply {
            text = "Free RAM"
            textSize = 10f
            setTextColor(Color.parseColor("#FBBF24"))
            setPadding(dp(7f), dp(4f), dp(7f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#26F59E0B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4f) }
            setOnClickListener {
                unloadModelRam()
                Toast.makeText(context, "Unloaded local LLM from RAM", Toast.LENGTH_SHORT).show()
            }
        }
        unloadBtnView = btnUnload

        val btnClear = TextView(context).apply {
            text = "Clear"
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(7f), dp(4f), dp(7f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4f) }
            setOnClickListener {
                visualSessionSeq++
                lensClient.cancelActiveSearch()
                lensClient.setLiveLensVisible(false)
                stopSpeakingTts()
                messages.clear()
                latestVisualResult = null
                lastVisualPrompt = ""
                isVisualLoading = false
                isFullInfoExpanded = false
                isOcrExpanded = false
                isLiveLensExpanded = false
                clearAttachedContext()
                hideSafetyBanner()
                renderVisualHeroUi()
                renderChatMessages()
            }
        }

        val btnContinueChat = TextView(context).apply {
            text = "Full Chat ↗"
            textSize = 10f
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#2200E5FF"))
                setStroke(dp(1f), Color.parseColor("#4D00E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4f) }
            setOnClickListener { openContinueInFullChat() }
        }

        val btnMinimize = TextView(context).apply {
            text = "—"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(28f), dp(26f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#338B5CF6"))
            }
            setOnClickListener { closeFloatingCard(restoreOrb = true) }
        }

        header.addView(titleCol)
        header.addView(btnContinueChat)
        header.addView(btnCircleAgain)
        header.addView(btnUnload)
        header.addView(btnClear)
        header.addView(btnMinimize)

        // Drag card by header
        var dragDownX = 0f
        var dragDownY = 0f
        var dragOrigX = 0
        var dragOrigY = 0
        header.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragDownX = ev.rawX
                    dragDownY = ev.rawY
                    dragOrigX = params.x
                    dragOrigY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (cw, ch) = screenSize()
                    params.x = (dragOrigX + (ev.rawX - dragDownX)).roundToInt()
                        .coerceIn(dp(6f), max(dp(6f), cw - params.width - dp(6f)))
                    params.y = (dragOrigY + (ev.rawY - dragDownY)).roundToInt()
                        .coerceIn(dp(24f), max(dp(24f), ch - dp(120f)))
                    try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }
        root.addView(header)

        // Bounded scrollable middle body so Header + Quick Actions + Input Bar stay pinned on screen
        val bodyScroll = MaxHeightScrollView(context, maxBodyH).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val bodyCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        bodyScroll.addView(bodyCol)
        bodyScrollView = bodyScroll
        root.addView(bodyScroll)

        // 1b. v3.4 Visual AI Search Hero Card (Short Summary + TTS + Full Info + Separate OCR Toggle + Related Images)
        val heroCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(9f), dp(8f), dp(9f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(14f)
                setColor(Color.parseColor("#111827"))
                setStroke(dp(1f), Color.parseColor("#4D8B5CF6"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }

        val heroTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val heroCropThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(50f), dp(50f)).apply {
                marginEnd = dp(8f)
            }
        }
        val heroTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val heroModeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvHeroMode = TextView(context).apply {
            textSize = 9.5f
            setTextColor(Color.parseColor("#38BDF8"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnSpeak = TextView(context).apply {
            text = "🔊 Speak"
            textSize = 10f
            setTextColor(Color.WHITE)
            setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#3B2473"))
            }
            setOnClickListener {
                if (isSpeakingTts) {
                    stopSpeakingTts()
                } else {
                    val toRead = latestVisualResult?.shortSummary.orEmpty()
                    if (toRead.isNotBlank()) speakSummaryText(toRead)
                }
            }
        }
        heroModeRow.addView(tvHeroMode)
        heroModeRow.addView(btnSpeak)

        val tvHeroPrompt = TextView(context).apply {
            visibility = View.GONE
            textSize = 10f
            setTextColor(Color.parseColor("#C4B5FD"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2f), 0, 0)
        }

        val tvHeroSummary = TextView(context).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(0, dp(3f), 0, 0)
        }
        heroTextCol.addView(heroModeRow)
        heroTextCol.addView(tvHeroPrompt)
        heroTextCol.addView(tvHeroSummary)
        heroTopRow.addView(heroCropThumb)
        heroTopRow.addView(heroTextCol)
        heroCard.addView(heroTopRow)

        val heroActionScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7f) }
        }
        val heroActionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnExpandInfo = TextView(context).apply {
            text = "▾ Full Info"
            textSize = 10f
            setTextColor(Color.parseColor("#C4B5FD"))
            setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#1E1B4B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5f) }
            setOnClickListener {
                isFullInfoExpanded = !isFullInfoExpanded
                if (!isFullInfoExpanded) isOcrExpanded = false
                renderVisualHeroUi()
            }
        }
        val btnVerifyLens = TextView(context).apply {
            text = "Live Lens"
            textSize = 10f
            setTextColor(Color.parseColor("#FDE68A"))
            setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#29F59E0B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5f) }
            setOnClickListener {
                isLiveLensExpanded = !isLiveLensExpanded
                renderVisualHeroUi()
            }
        }
        val btnReparseLens = TextView(context).apply {
            text = "Re-Parse"
            textSize = 10f
            visibility = View.GONE
            setTextColor(Color.parseColor("#CCFBF1"))
            setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#0F766E"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5f) }
            setOnClickListener {
                val reqSeq = ++visualSessionSeq
                visualModeBadgeView?.text = "Re-parsing Live Lens DOM…"
                lensClient.reparseCurrentPage(attachedOcrText, lastVisualPrompt) { result ->
                    if (reqSeq != visualSessionSeq) return@reparseCurrentPage
                    isVisualLoading = false
                    latestVisualResult = result
                    if (!result.needsVerification) {
                        isLiveLensExpanded = false
                    }
                    renderVisualHeroUi()
                    if (prefs.getBoolean(KEY_AUTO_SPEAK_SUMMARY, DEFAULT_AUTO_SPEAK_SUMMARY) && !result.needsVerification) {
                        speakSummaryText(result.shortSummary)
                    }
                }
            }
        }
        val btnOpenLensApp = TextView(context).apply {
            text = "Lens ↗"
            textSize = 10f
            setTextColor(Color.parseColor("#7DD3FC"))
            setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#1E293B"))
            }
            setOnClickListener {
                val bmp = attachedCropBitmap
                if (bmp != null && !bmp.isRecycled) {
                    lensClient.openInExternalGoogleLensApp(bmp)
                }
            }
        }
        heroActionRow.addView(btnExpandInfo)
        heroActionRow.addView(btnVerifyLens)
        heroActionRow.addView(btnReparseLens)
        heroActionRow.addView(btnOpenLensApp)
        heroActionScroll.addView(heroActionRow)
        heroCard.addView(heroActionScroll)

        val tvFullInfo = TextView(context).apply {
            visibility = View.GONE
            textSize = 10.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(8f), dp(7f), dp(8f), dp(7f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(Color.parseColor("#0B1120"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
            setOnClickListener {
                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cb?.setPrimaryClip(ClipData.newPlainText("Full AI Info", text))
                Toast.makeText(context, "Copied full info", Toast.LENGTH_SHORT).show()
            }
        }
        heroCard.addView(tvFullInfo)

        // Separate collapsible On-Device OCR toggle (keeps Full Info focused on clean AI Mode text)
        val btnToggleOcr = TextView(context).apply {
            visibility = View.GONE
            textSize = 10f
            setTextColor(Color.parseColor("#7DD3FC"))
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#0F172A"))
                setStroke(dp(1f), Color.parseColor("#3338BDF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
            setOnClickListener {
                isOcrExpanded = !isOcrExpanded
                renderVisualHeroUi()
            }
        }
        heroCard.addView(btnToggleOcr)

        val tvOcrBox = TextView(context).apply {
            visibility = View.GONE
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#070C18"))
                setStroke(dp(1f), Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4f) }
            setOnClickListener {
                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cb?.setPrimaryClip(ClipData.newPlainText("On-Device OCR", text))
                Toast.makeText(context, "Copied OCR text", Toast.LENGTH_SHORT).show()
            }
        }
        heroCard.addView(tvOcrBox)

        // Horizontal Swipeable Related Images Carousel (auto-hidden when 0 genuine external matches)
        val relSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7f) }
        }
        val relHeading = TextView(context).apply {
            text = "Related Images (Swipe →)"
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(4f))
        }
        val relScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val relRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        relScroll.addView(relRow)
        relSection.addView(relHeading)
        relSection.addView(relScroll)
        heroCard.addView(relSection)

        // Inline Live Lens WebView host (shown at 235dp when Live Lens is toggled on; silent scraping uses 360x640 offscreen host)
        val wvHost = FrameLayout(context).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(235f)
            ).apply { topMargin = dp(6f) }
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(Color.WHITE)
            }
        }
        lensClient.attachHostContainer(wvHost)
        heroCard.addView(wvHost)

        visualHeroCard = heroCard
        visualCropThumbView = heroCropThumb
        visualModeBadgeView = tvHeroMode
        visualPromptLabelView = tvHeroPrompt
        visualSummaryView = tvHeroSummary
        btnSpeakSummaryView = btnSpeak
        btnExpandInfoView = btnExpandInfo
        visualFullInfoView = tvFullInfo
        btnToggleOcrView = btnToggleOcr
        visualOcrBoxView = tvOcrBox
        btnVerifyLensView = btnVerifyLens
        btnReparseLensView = btnReparseLens
        btnOpenLensAppView = btnOpenLensApp
        relatedImagesSectionView = relSection
        relatedImagesRowView = relRow
        webViewHostContainer = wvHost
        bodyCol.addView(heroCard)

        // 2. Context Attachment Bar (Screen / Cropped Region preview + detach)
        val ctxBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(Color.parseColor("#1A38BDF8"))
                setStroke(dp(1f), Color.parseColor("#4D38BDF8"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val ctxThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(26f)).apply { marginEnd = dp(6f) }
        }
        val ctxLabel = TextView(context).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor("#7DD3FC"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnDetach = TextView(context).apply {
            text = "✕"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(6f), dp(2f), dp(4f), dp(2f))
            setOnClickListener { clearAttachedContext() }
        }
        ctxBar.addView(ctxThumb)
        ctxBar.addView(ctxLabel)
        ctxBar.addView(btnDetach)
        contextBarView = ctxBar
        contextThumbView = ctxThumb
        contextLabelView = ctxLabel
        bodyCol.addView(ctxBar)

        // 3. Safety Confirmation Banner (for destructive / sensitive actions)
        val safetyBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(Color.parseColor("#29F59E0B"))
                setStroke(dp(1f), Color.parseColor("#80F59E0B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val safetyText = TextView(context).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#FDE68A"))
        }
        val safetyBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5f) }
        }
        val btnSafetyCancel = TextView(context).apply {
            text = "Cancel"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#33FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
            setOnClickListener {
                pendingSafetyActions = emptyList()
                hideSafetyBanner()
                appendMessage(isUser = false, text = "Sensitive action cancelled.", badge = "Safety")
            }
        }
        val btnSafetyConfirm = TextView(context).apply {
            text = "Confirm Action"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#D97706"))
            }
            setOnClickListener {
                val actions = pendingSafetyActions
                pendingSafetyActions = emptyList()
                hideSafetyBanner()
                executePlannedActions(actions, bypassSafety = true)
            }
        }
        safetyBtnRow.addView(btnSafetyCancel)
        safetyBtnRow.addView(btnSafetyConfirm)
        safetyBanner.addView(safetyText)
        safetyBanner.addView(safetyBtnRow)
        safetyBannerView = safetyBanner
        safetyTextView = safetyText
        bodyCol.addView(safetyBanner)

        // 4. Follow-Up Chat Thread inside unified bounded bodyScroll
        val chatCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        }
        chatContainer = chatCol
        bodyCol.addView(chatCol)

        // 5. Horizontal Quick Prompt Chips
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7f) }
        }
        val chipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val chips = listOf(
            "Circle Search" to { startCircleToSearchFlow() },
            "Read Screen" to { triggerReadCurrentScreen(autoPrompt = "Summarize this screen") },
            "Box Translate" to { triggerCropForAgent("Translate the selected text to English", SmartScreenshotController.MODE_RECT) },
            "Extract Info" to { submitUserPrompt("Extract key links, emails, and numbers from the screen") },
            "Scroll Down" to { submitUserPrompt("Scroll down") }
        )
        chips.forEach { (label, action) ->
            val chip = TextView(context).apply {
                text = label
                textSize = 10.5f
                setTextColor(Color.parseColor("#E2E8F0"))
                setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(10f)
                    setColor(Color.parseColor("#1E293B"))
                    setStroke(dp(1f), Color.parseColor("#338B5CF6"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(5f) }
                setOnClickListener { action() }
            }
            chipRow.addView(chip)
        }
        chipScroll.addView(chipRow)
        root.addView(chipScroll)

        // 6. Compact Input Bar (Offline Mic + Keyboard-Focusable EditText + Send/Stop)
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(Color.parseColor("#111827"))
                setStroke(dp(1f), Color.parseColor("#334155"))
            }
        }

        val btnMic = TextView(context).apply {
            text = "🎤"
            textSize = 14f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginEnd = dp(4f) }
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#1E293B"))
            }
            setOnClickListener { toggleOfflineVoiceInput() }
        }
        micButton = btnMic

        val edit = EditText(context).apply {
            hint = "Ask follow-up or command phone…"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 12f
            background = null
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    handleSendOrStopClick()
                    true
                } else {
                    false
                }
            }
        }
        inputField = edit

        val btnSend = TextView(context).apply {
            text = "↑"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginStart = dp(4f) }
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#7C3AED"))
            }
            setOnClickListener { handleSendOrStopClick() }
        }
        sendButton = btnSend

        inputRow.addView(btnMic)
        inputRow.addView(edit)
        inputRow.addView(btnSend)
        root.addView(inputRow)

        try {
            root.alpha = 0f
            root.scaleX = 0.94f
            root.scaleY = 0.94f
            windowManager.addView(root, params)
            cardRoot = root
            cardParams = params
            root.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(190L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            refreshHeaderStatus()
            renderVisualHeroUi()
            updateContextBarUi()
            if (messages.isEmpty() && !isVisualLoading && latestVisualResult == null) {
                appendMessage(
                    isUser = false,
                    text = "Tap the Orb anytime to Circle-to-Search with Google AI Mode, or long-press the Orb for chat, voice & phone automation.",
                    badge = "AI Search Orb"
                )
            } else {
                renderChatMessages()
            }
            if (prefs.getBoolean(KEY_AUTO_READ_SCREEN, DEFAULT_AUTO_READ_SCREEN) && latestVisualResult == null && !isVisualLoading) {
                handler.postDelayed({ triggerReadCurrentScreen(autoPrompt = null) }, 160L)
            }
        } catch (_: Exception) {
            closeFloatingCard(restoreOrb = true)
        }
    }

    private fun stopLoadingPulse() {
        loadingPulseAnimator?.cancel()
        loadingPulseAnimator = null
        visualModeBadgeView?.alpha = 1f
        visualSummaryView?.alpha = 1f
    }

    private fun startLoadingPulse() {
        stopLoadingPulse()
        loadingPulseAnimator = ValueAnimator.ofFloat(0.52f, 1f).apply {
            duration = 820L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { anim ->
                val a = (anim.animatedValue as? Float) ?: 1f
                visualModeBadgeView?.alpha = a
                visualSummaryView?.alpha = (0.72f + (a - 0.52f) * 0.55f).coerceIn(0.65f, 1f)
            }
            start()
        }
    }

    private fun closeFloatingCard(restoreOrb: Boolean) {
        stopLoadingPulse()
        visualSessionSeq++
        lensClient.cancelActiveSearch()
        isLiveLensExpanded = false
        isOcrExpanded = false
        isVisualLoading = false
        lensClient.setLiveLensVisible(false)
        stopVoiceRecognition()
        stopSpeakingTts()
        hideKeyboard()
        cardRoot?.let {
            try {
                it.animate().cancel()
                windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        cardRoot = null
        cardParams = null
        bodyScrollView = null
        chatContainer = null
        statusBadgeView = null
        unloadBtnView = null
        contextBarView = null
        contextThumbView = null
        contextLabelView = null
        safetyBannerView = null
        safetyTextView = null
        inputField = null
        micButton = null
        sendButton = null
        visualHeroCard = null
        visualCropThumbView = null
        visualModeBadgeView = null
        visualPromptLabelView = null
        visualSummaryView = null
        btnSpeakSummaryView = null
        btnExpandInfoView = null
        visualFullInfoView = null
        btnToggleOcrView = null
        visualOcrBoxView = null
        btnVerifyLensView = null
        btnReparseLensView = null
        btnOpenLensAppView = null
        relatedImagesSectionView = null
        relatedImagesRowView = null
        webViewHostContainer = null
        if (restoreOrb && !lastForceHidden && prefs.getBoolean(KEY_AI_ORB_ENABLED, DEFAULT_ORB_ENABLED)) {
            createOrbWindow()
        }
    }

    private fun hideKeyboard() {
        val edit = inputField ?: return
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(edit.windowToken, 0)
        } catch (_: Exception) {}
    }

    private fun refreshHeaderStatus() {
        val provider = prefs.getString(KEY_SEARCH_PROVIDER, DEFAULT_SEARCH_PROVIDER) ?: DEFAULT_SEARCH_PROVIDER
        val providerLabel = if (provider == PROVIDER_GOOGLE_LENS) "Google AI Mode" else "Offline Mode"
        val badge = aiEngine.getStatusBadgeText()
        statusBadgeView?.text = "$providerLabel · $badge"
        unloadBtnView?.visibility = if (aiEngine.isModelLoadedInRam()) View.VISIBLE else View.GONE
    }

    private fun clearAttachedContext() {
        attachedOcrText = ""
        attachedUiNodes = emptyList()
        attachedForegroundPkg = ""
        val oldBmp = attachedCropBitmap
        attachedCropBitmap = null
        contextThumbView?.setImageDrawable(null)
        visualCropThumbView?.setImageDrawable(null)
        if (oldBmp != null && !oldBmp.isRecycled) {
            handler.post {
                try { if (!oldBmp.isRecycled) oldBmp.recycle() } catch (_: Exception) {}
            }
        }
        updateContextBarUi()
    }

    private fun updateContextBarUi() {
        val bar = contextBarView ?: return
        val hasCrop = attachedCropBitmap != null && attachedCropBitmap?.isRecycled == false
        val hasText = attachedOcrText.isNotBlank() || attachedUiNodes.isNotEmpty()
        if (!hasCrop && !hasText) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        if (hasCrop) {
            contextThumbView?.visibility = View.VISIBLE
            contextThumbView?.setImageBitmap(attachedCropBitmap)
        } else {
            contextThumbView?.visibility = View.GONE
        }
        val words = attachedOcrText.split(Regex("\\s+")).count { it.isNotBlank() }
        val kind = if (hasCrop) "Cropped Area" else "Screen Attached"
        val nodeTag = if (attachedUiNodes.isNotEmpty()) " · ${attachedUiNodes.size} controls" else ""
        contextLabelView?.text = "$kind · $words words$nodeTag"
    }

    private fun hideSafetyBanner() {
        safetyBannerView?.visibility = View.GONE
    }

    private fun showSafetyBanner(actions: List<LocalAiEngine.PlannedAction>) {
        pendingSafetyActions = actions
        val desc = actions.joinToString(" → ") { it.summary }
        safetyTextView?.text = "Safety check: Confirm sensitive action?\n$desc"
        safetyBannerView?.visibility = View.VISIBLE
    }

    private fun appendMessage(isUser: Boolean, text: String, badge: String? = null): ChatEntry {
        val entry = ChatEntry(isUser = isUser, text = text, badge = badge)
        messages.add(entry)
        if (messages.size > 30) {
            messages.removeAt(0)
        }
        renderChatMessages(scrollToBottom = true)
        return entry
    }

    private fun renderChatMessages(scrollToBottom: Boolean = false) {
        val container = chatContainer ?: return
        container.removeAllViews()
        messages.forEach { msg ->
            val wrapper = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (msg.isUser) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6f) }
            }
            val bubble = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(12f)
                    if (msg.isUser) {
                        setColor(Color.parseColor("#3B2473"))
                        setStroke(dp(1f), Color.parseColor("#668B5CF6"))
                    } else {
                        setColor(Color.parseColor("#131B2E"))
                        setStroke(dp(1f), Color.parseColor("#2638BDF8"))
                    }
                }
                setOnClickListener {
                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cb?.setPrimaryClip(ClipData.newPlainText("Offline AI Reply", msg.text))
                    Toast.makeText(context, "Copied message", Toast.LENGTH_SHORT).show()
                }
            }
            if (!msg.badge.isNullOrBlank()) {
                val tvBadge = TextView(context).apply {
                    text = msg.badge
                    textSize = 9f
                    setTextColor(Color.parseColor("#38BDF8"))
                }
                bubble.addView(tvBadge)
            }
            val tvBody = TextView(context).apply {
                text = msg.text
                textSize = 11.5f
                setTextColor(Color.parseColor("#F1F5F9"))
            }
            bubble.addView(tvBody)
            wrapper.addView(bubble)
            container.addView(wrapper)
        }
        if (scrollToBottom && messages.isNotEmpty()) {
            bodyScrollView?.post {
                bodyScrollView?.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun handleSendOrStopClick() {
        if (isRunningInference) {
            aiEngine.cancelGeneration()
            isRunningInference = false
            updateSendButtonState()
            return
        }
        val text = inputField?.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        inputField?.setText("")
        hideKeyboard()
        submitUserPrompt(text)
    }

    private fun updateSendButtonState() {
        sendButton?.text = if (isRunningInference) "■" else "↑"
        sendButton?.background = GradientDrawable().apply {
            cornerRadius = dpF(9f)
            setColor(if (isRunningInference) Color.parseColor("#DC2626") else Color.parseColor("#7C3AED"))
        }
    }

    private fun startCircleToSearchFlow() {
        visualSessionSeq++
        lensClient.cancelActiveSearch()
        lensClient.setLiveLensVisible(false)
        hideKeyboard()
        stopSpeakingTts()
        cardRoot?.visibility = View.GONE
        removeOrbOnly()
        onRequestHideAllOverlays(true)
        handler.postDelayed({
            val uiNodes = FloatingAccessibilityService.collectScreenUiSummary(24)
            val fgPkg = FloatingAccessibilityService.getForegroundPackageName()
            screenshotController.startVisualSearchCropForAgent(
                mode = SmartScreenshotController.MODE_LASSO,
                hintText = "Circle or box anything to AI Search"
            ) { croppedBmp, optionalPrompt ->
                handler.post {
                    onRequestHideAllOverlays(false)
                    if (croppedBmp == null || croppedBmp.isRecycled) {
                        if (cardRoot != null) {
                            cardRoot?.visibility = View.VISIBLE
                        } else {
                            syncVisibility(lastForceHidden)
                        }
                        return@post
                    }

                    val reqSeq = ++visualSessionSeq
                    clearAttachedContext()
                    attachedCropBitmap = croppedBmp
                    attachedUiNodes = uiNodes
                    attachedForegroundPkg = fgPkg
                    latestVisualResult = null
                    lastVisualPrompt = optionalPrompt.trim()
                    isVisualLoading = true
                    isFullInfoExpanded = false
                    isOcrExpanded = false
                    isLiveLensExpanded = false
                    messages.removeAll { it.badge == "AI Search Orb" }

                    openFloatingCard()
                    renderVisualHeroUi()
                    renderChatMessages()

                    aiEngine.extractTextOffline(croppedBmp) { ocr ->
                        if (reqSeq != visualSessionSeq) return@extractTextOffline
                        attachedOcrText = ocr
                        updateContextBarUi()
                        renderVisualHeroUi()

                        val provider = prefs.getString(KEY_SEARCH_PROVIDER, DEFAULT_SEARCH_PROVIDER) ?: DEFAULT_SEARCH_PROVIDER
                        if (provider == PROVIDER_OFFLINE_ONLY) {
                            val offlinePrompt = optionalPrompt.ifBlank { "Explain what is in this cropped area" }
                            aiEngine.generateResponse(
                                userPrompt = offlinePrompt,
                                screenOcrText = ocr,
                                uiNodes = uiNodes,
                                foregroundPkg = fgPkg,
                                allowAutomation = false,
                                attachedBitmap = croppedBmp,
                                onTokenChunk = {},
                                onComplete = { finalText, _ ->
                                    if (reqSeq != visualSessionSeq) return@generateResponse
                                    isVisualLoading = false
                                    val shortText = finalText.lineSequence().take(3).joinToString(" ").take(220)
                                    latestVisualResult = GoogleLensSearchClient.VisualSearchResult(
                                        shortSummary = shortText,
                                        fullInfo = finalText,
                                        relatedImages = emptyList(),
                                        sourceMode = "100% Offline Engine",
                                        liveLensUrl = "",
                                        needsVerification = false
                                    )
                                    renderVisualHeroUi()
                                    if (prefs.getBoolean(KEY_AUTO_SPEAK_SUMMARY, DEFAULT_AUTO_SPEAK_SUMMARY)) {
                                        speakSummaryText(shortText)
                                    }
                                }
                            )
                        } else {
                            lensClient.searchVisualCrop(
                                cropBitmap = croppedBmp,
                                optionalPrompt = optionalPrompt,
                                ocrFallbackText = ocr
                            ) { result ->
                                if (reqSeq != visualSessionSeq) return@searchVisualCrop
                                isVisualLoading = false
                                latestVisualResult = result
                                renderVisualHeroUi()
                                if (prefs.getBoolean(KEY_AUTO_SPEAK_SUMMARY, DEFAULT_AUTO_SPEAK_SUMMARY) && !result.needsVerification) {
                                    speakSummaryText(result.shortSummary)
                                }
                            }
                        }
                    }
                }
            }
        }, 120L)
    }

    private fun renderVisualHeroUi() {
        val hero = visualHeroCard ?: return
        val res = latestVisualResult
        if (!isVisualLoading && res == null) {
            stopLoadingPulse()
            hero.visibility = View.GONE
            btnReparseLensView?.visibility = View.GONE
            updateWebViewHostLayout(expanded = false, liveUrl = "")
            return
        }
        hero.visibility = View.VISIBLE

        val cropBmp = attachedCropBitmap
        if (cropBmp != null && !cropBmp.isRecycled) {
            visualCropThumbView?.visibility = View.VISIBLE
            visualCropThumbView?.setImageBitmap(cropBmp)
        } else {
            visualCropThumbView?.visibility = View.GONE
        }

        if (lastVisualPrompt.isNotBlank()) {
            visualPromptLabelView?.visibility = View.VISIBLE
            visualPromptLabelView?.text = "Prompt: \"$lastVisualPrompt\""
        } else {
            visualPromptLabelView?.visibility = View.GONE
        }

        if (isVisualLoading) {
            visualModeBadgeView?.text = "Searching Google Lens & AI Mode…"
            visualSummaryView?.text = "Analyzing visual match and generating short summary…"
            startLoadingPulse()
            btnSpeakSummaryView?.visibility = View.GONE
            btnExpandInfoView?.visibility = View.GONE
            btnVerifyLensView?.visibility = View.GONE
            btnReparseLensView?.visibility = View.GONE
            visualFullInfoView?.visibility = View.GONE
            btnToggleOcrView?.visibility = View.GONE
            visualOcrBoxView?.visibility = View.GONE
            relatedImagesSectionView?.visibility = View.GONE
            updateWebViewHostLayout(expanded = false, liveUrl = "")
            return
        }

        stopLoadingPulse()
        if (res != null) {
            visualModeBadgeView?.text = res.sourceMode
            visualSummaryView?.text = res.shortSummary
            btnSpeakSummaryView?.visibility = if (res.shortSummary.isNotBlank()) View.VISIBLE else View.GONE
            updateSpeakButtonUi()

            val hasFull = res.fullInfo.isNotBlank()
            val hasOcr = attachedOcrText.isNotBlank()
            btnExpandInfoView?.visibility = if (hasFull || hasOcr) View.VISIBLE else View.GONE
            btnExpandInfoView?.text = if (isFullInfoExpanded) "▴ Hide Info" else "▾ Full Info"
            visualFullInfoView?.visibility = if (hasFull && isFullInfoExpanded) View.VISIBLE else View.GONE
            visualFullInfoView?.text = res.fullInfo

            val ocrWordCount = if (hasOcr) attachedOcrText.split(Regex("\\s+")).count { it.isNotBlank() } else 0
            btnToggleOcrView?.visibility = if (hasOcr && isFullInfoExpanded) View.VISIBLE else View.GONE
            btnToggleOcrView?.text = if (isOcrExpanded) {
                "▾ Hide On-Device OCR ($ocrWordCount words)"
            } else {
                "▸ Show On-Device OCR ($ocrWordCount words)"
            }
            visualOcrBoxView?.visibility = if (hasOcr && isFullInfoExpanded && isOcrExpanded) View.VISIBLE else View.GONE
            visualOcrBoxView?.text = attachedOcrText

            val hasLiveUrl = res.liveLensUrl.startsWith("http")
            btnVerifyLensView?.visibility = if (hasLiveUrl) View.VISIBLE else View.GONE
            btnVerifyLensView?.text = when {
                isLiveLensExpanded -> "Hide Lens"
                res.needsVerification -> "Verify Once"
                else -> "Live Lens"
            }
            btnReparseLensView?.visibility = if (isLiveLensExpanded && hasLiveUrl) View.VISIBLE else View.GONE
            updateWebViewHostLayout(expanded = isLiveLensExpanded && hasLiveUrl, liveUrl = res.liveLensUrl)

            val relRow = relatedImagesRowView
            val relSection = relatedImagesSectionView
            if (relRow != null && relSection != null) {
                relRow.removeAllViews()
                if (res.relatedImages.isEmpty()) {
                    relSection.visibility = View.GONE
                } else {
                    relSection.visibility = View.VISIBLE
                    res.relatedImages.forEach { item ->
                        val card = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(5f), dp(5f), dp(5f), dp(6f))
                            background = GradientDrawable().apply {
                                cornerRadius = dpF(10f)
                                setColor(Color.parseColor("#0F172A"))
                                setStroke(dp(1f), Color.parseColor("#334155"))
                            }
                            layoutParams = LinearLayout.LayoutParams(dp(106f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = dp(6f)
                            }
                            setOnClickListener {
                                try {
                                    val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(item.targetUrl)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(openIntent)
                                } catch (_: Exception) {
                                    Toast.makeText(context, item.title, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        val ivThumb = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            background = GradientDrawable().apply {
                                cornerRadius = dpF(7f)
                                setColor(Color.parseColor("#1E293B"))
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                dp(64f)
                            ).apply { bottomMargin = dp(4f) }
                        }
                        lensClient.loadThumbnail(item.thumbnailUrl) { bmp ->
                            if (bmp != null && !bmp.isRecycled) {
                                ivThumb.setImageBitmap(bmp)
                            }
                        }
                        val tvCardTitle = TextView(context).apply {
                            text = item.title
                            textSize = 10f
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setTextColor(Color.parseColor("#F1F5F9"))
                        }
                        val tvCardMeta = TextView(context).apply {
                            text = if (item.badge.isNotBlank()) "${item.badge} · ${item.sourceDomain}" else item.sourceDomain
                            textSize = 9f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setTextColor(Color.parseColor("#38BDF8"))
                        }
                        card.addView(ivThumb)
                        card.addView(tvCardTitle)
                        card.addView(tvCardMeta)
                        relRow.addView(card)
                    }
                }
            }
        }
    }

    private fun updateWebViewHostLayout(expanded: Boolean, liveUrl: String) {
        val host = webViewHostContainer ?: return
        if (expanded && liveUrl.startsWith("http")) {
            host.visibility = View.VISIBLE
            lensClient.setLiveLensVisible(visible = true, liveUrl = liveUrl)
        } else {
            host.visibility = View.GONE
            lensClient.setLiveLensVisible(visible = false)
        }
    }

    private fun ensureTtsInitialized(onReady: (() -> Unit)? = null) {
        if (tts != null && ttsReady) {
            onReady?.invoke()
            return
        }
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                handler.post {
                    ttsReady = (status == TextToSpeech.SUCCESS)
                    if (ttsReady) {
                        try { tts?.language = Locale.getDefault() } catch (_: Exception) {}
                        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                handler.post {
                                    isSpeakingTts = true
                                    updateSpeakButtonUi()
                                }
                            }
                            override fun onDone(utteranceId: String?) {
                                handler.post {
                                    isSpeakingTts = false
                                    updateSpeakButtonUi()
                                }
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                handler.post {
                                    isSpeakingTts = false
                                    updateSpeakButtonUi()
                                }
                            }
                        })
                        val pending = pendingSpeakText
                        pendingSpeakText = null
                        if (!pending.isNullOrBlank()) {
                            speakSummaryText(pending)
                        } else {
                            onReady?.invoke()
                        }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun speakSummaryText(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        if (!ttsReady) {
            pendingSpeakText = clean
            ensureTtsInitialized()
            return
        }
        try {
            val params = Bundle()
            isSpeakingTts = true
            updateSpeakButtonUi()
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "ferrite_orb_tts")
        } catch (_: Exception) {
            isSpeakingTts = false
            updateSpeakButtonUi()
        }
    }

    private fun stopSpeakingTts() {
        pendingSpeakText = null
        isSpeakingTts = false
        try { tts?.stop() } catch (_: Exception) {}
        updateSpeakButtonUi()
    }

    private fun updateSpeakButtonUi() {
        btnSpeakSummaryView?.text = if (isSpeakingTts) "⏹ Stop" else "🔊 Speak"
    }

    private fun triggerReadCurrentScreen(autoPrompt: String?) {
        hideKeyboard()
        cardRoot?.visibility = View.GONE
        onRequestHideAllOverlays(true)
        handler.postDelayed({
            val uiNodes = FloatingAccessibilityService.collectScreenUiSummary(36)
            val fgPkg = FloatingAccessibilityService.getForegroundPackageName()
            screenshotController.captureScreenForAgent { bmp ->
                handler.post {
                    onRequestHideAllOverlays(false)
                    cardRoot?.visibility = View.VISIBLE
                    attachedUiNodes = uiNodes
                    attachedForegroundPkg = fgPkg
                    if (bmp == null || bmp.isRecycled) {
                        updateContextBarUi()
                        if (uiNodes.isNotEmpty() && autoPrompt != null) {
                            submitUserPrompt(autoPrompt)
                        } else {
                            Toast.makeText(context, "Unable to capture screen", Toast.LENGTH_SHORT).show()
                        }
                        return@post
                    }
                    // Retain scaled bitmap so Vision models (Qwen3.5 / InternVL3.5) can read pixels directly
                    val longest = max(bmp.width, bmp.height)
                    val storedBmp = if (longest > 896) {
                        val s = 896f / longest.toFloat()
                        val scaled = Bitmap.createScaledBitmap(
                            bmp,
                            (bmp.width * s).roundToInt().coerceAtLeast(32),
                            (bmp.height * s).roundToInt().coerceAtLeast(32),
                            true
                        )
                        try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Exception) {}
                        scaled
                    } else {
                        bmp
                    }
                    clearAttachedContext()
                    attachedCropBitmap = storedBmp
                    attachedUiNodes = uiNodes
                    attachedForegroundPkg = fgPkg
                    aiEngine.extractTextOffline(storedBmp) { ocr ->
                        attachedOcrText = ocr
                        updateContextBarUi()
                        if (autoPrompt != null) {
                            submitUserPrompt(autoPrompt)
                        }
                    }
                }
            }
        }, 120L)
    }

    private fun triggerCropForAgent(followUpPrompt: String, mode: String) {
        visualSessionSeq++
        lensClient.cancelActiveSearch()
        lensClient.setLiveLensVisible(false)
        hideKeyboard()
        cardRoot?.visibility = View.GONE
        onRequestHideAllOverlays(true)
        handler.postDelayed({
            val uiNodes = FloatingAccessibilityService.collectScreenUiSummary(24)
            val fgPkg = FloatingAccessibilityService.getForegroundPackageName()
            screenshotController.startRegionCropForAgent(
                mode = mode,
                hintText = "Circle or drag region -> AI Agent"
            ) { croppedBmp ->
                handler.post {
                    onRequestHideAllOverlays(false)
                    cardRoot?.visibility = View.VISIBLE
                    if (croppedBmp == null || croppedBmp.isRecycled) {
                        return@post
                    }
                    val reqSeq = ++visualSessionSeq
                    clearAttachedContext()
                    attachedCropBitmap = croppedBmp
                    attachedUiNodes = uiNodes
                    attachedForegroundPkg = fgPkg
                    lastVisualPrompt = followUpPrompt.trim()
                    isFullInfoExpanded = false
                    isOcrExpanded = false
                    isLiveLensExpanded = false
                    messages.removeAll { it.badge == "AI Search Orb" }
                    renderChatMessages()
                    updateContextBarUi()
                    aiEngine.extractTextOffline(croppedBmp) { ocr ->
                        if (reqSeq != visualSessionSeq) return@extractTextOffline
                        attachedOcrText = ocr
                        updateContextBarUi()
                        renderVisualHeroUi()
                        val provider = prefs.getString(KEY_SEARCH_PROVIDER, DEFAULT_SEARCH_PROVIDER) ?: DEFAULT_SEARCH_PROVIDER
                        if (provider == PROVIDER_GOOGLE_LENS) {
                            latestVisualResult = null
                            isVisualLoading = true
                            renderVisualHeroUi()
                            lensClient.searchVisualCrop(croppedBmp, followUpPrompt, ocr) { res ->
                                if (reqSeq != visualSessionSeq) return@searchVisualCrop
                                isVisualLoading = false
                                latestVisualResult = res
                                renderVisualHeroUi()
                                if (prefs.getBoolean(KEY_AUTO_SPEAK_SUMMARY, DEFAULT_AUTO_SPEAK_SUMMARY) && !res.needsVerification) {
                                    speakSummaryText(res.shortSummary)
                                }
                            }
                        } else {
                            submitUserPrompt(followUpPrompt)
                        }
                    }
                }
            }
        }, 120L)
    }

    private fun submitUserPrompt(prompt: String) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isBlank() || isRunningInference) return
        if (isVisualLoading && cleanPrompt.equals(lastVisualPrompt, ignoreCase = true)) return

        messages.removeAll { it.badge == "AI Search Orb" }
        val lastMsg = messages.lastOrNull()
        if (lastMsg == null || !lastMsg.isUser || !lastMsg.text.equals(cleanPrompt, ignoreCase = true)) {
            appendMessage(isUser = true, text = cleanPrompt)
        } else {
            renderChatMessages(scrollToBottom = true)
        }

        val provider = prefs.getString(KEY_SEARCH_PROVIDER, DEFAULT_SEARCH_PROVIDER) ?: DEFAULT_SEARCH_PROVIDER
        val lower = cleanPrompt.lowercase(Locale.US)
        val looksLikeAutomation = listOf("open ", "launch ", "scroll ", "tap ", "click ", "volume", "mute", "flashlight", "torch", "back", "home").any {
            lower.startsWith(it) || lower.contains(it)
        }
        val activeVisual = latestVisualResult
        if (provider == PROVIDER_GOOGLE_LENS && activeVisual != null && !looksLikeAutomation && lensClient.isNetworkConnected()) {
            val reqSeq = ++visualSessionSeq
            lastVisualPrompt = cleanPrompt
            isVisualLoading = true
            isOcrExpanded = false
            renderVisualHeroUi()
            val replyEntry = appendMessage(isUser = false, text = "Asking Google AI Mode…", badge = "AI Mode Follow-Up")
            lensClient.askFollowUp(cleanPrompt, activeVisual.liveLensUrl, attachedOcrText) { res ->
                if (reqSeq != visualSessionSeq) return@askFollowUp
                isVisualLoading = false
                latestVisualResult = res
                renderVisualHeroUi()
                replyEntry.text = res.shortSummary
                renderChatMessages(scrollToBottom = true)
                if (prefs.getBoolean(KEY_AUTO_SPEAK_SUMMARY, DEFAULT_AUTO_SPEAK_SUMMARY) && !res.needsVerification) {
                    speakSummaryText(res.shortSummary)
                }
            }
            return
        }

        val replyEntry = appendMessage(isUser = false, text = "Thinking locally…", badge = aiEngine.getStatusBadgeText())

        isRunningInference = true
        orbView?.setThinkingState(true)
        updateSendButtonState()

        val allowAutomation = prefs.getBoolean(KEY_ALLOW_AUTOMATION, DEFAULT_ALLOW_AUTOMATION)
        val fgPkg = attachedForegroundPkg.ifBlank { FloatingAccessibilityService.getForegroundPackageName() }
        val nodes = if (attachedUiNodes.isNotEmpty()) attachedUiNodes else FloatingAccessibilityService.collectScreenUiSummary(28)

        val sessionId = ensureSharedOrbSession(cleanPrompt)
        runCatching { ragStore.appendMessage(sessionId, "user", cleanPrompt) }

        aiEngine.generateResponse(
            userPrompt = prompt,
            screenOcrText = attachedOcrText,
            uiNodes = nodes,
            foregroundPkg = fgPkg,
            allowAutomation = allowAutomation,
            attachedBitmap = attachedCropBitmap,
            onTokenChunk = { partial ->
                replyEntry.text = partial
                renderChatMessages()
            },
            onComplete = { finalText, actions ->
                isRunningInference = false
                orbView?.setThinkingState(false)
                updateSendButtonState()
                replyEntry.text = finalText
                runCatching { ragStore.appendMessage(sessionId, "assistant", finalText) }
                renderChatMessages()
                refreshHeaderStatus()
                if (actions.isNotEmpty()) {
                    executePlannedActions(actions, bypassSafety = false)
                }
            }
        )
    }

    private fun ensureSharedOrbSession(firstTitleHint: String): String {
        val existing = sharedOrbSessionId ?: sharedOrchestrator.getSharedSessionId()
        if (!existing.isNullOrBlank()) {
            sharedOrbSessionId = existing
            return existing
        }
        val title = ("Orb: " + firstTitleHint.trim()).take(44)
        val created = ragStore.createSession(title)
        sharedOrbSessionId = created.id
        sharedOrchestrator.setSharedSessionId(created.id)
        return created.id
    }

    private fun openContinueInFullChat() {
        val sid = ensureSharedOrbSession(
            messages.firstOrNull { it.isUser }?.text ?: "AI Orb Thread"
        )
        closeFloatingCard(restoreOrb = true)
        try {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(FloatingVolumeService.EXTRA_OPEN_CHAT_SESSION_ID, sid)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to open full Chat tab", Toast.LENGTH_SHORT).show()
        }
    }

    private fun executePlannedActions(
        actions: List<LocalAiEngine.PlannedAction>,
        bypassSafety: Boolean
    ) {
        if (actions.isEmpty()) return
        if (!bypassSafety && actions.any { it.requiresConfirmation }) {
            showSafetyBanner(actions)
            return
        }

        val needsAccessibility = actions.any {
            it.type in setOf("TAP_TEXT", "SCROLL", "TYPE", "BACK", "HOME", "RECENTS")
        }
        if (needsAccessibility && !FloatingAccessibilityService.isRunning()) {
            appendMessage(
                isUser = false,
                text = "Enable Floating Accessibility Service in Permissions tab to run UI taps/scrolls.",
                badge = "Accessibility Required"
            )
            return
        }

        // Briefly hide floating card while dispatching gestures so taps reach the underlying app
        val hadVisibleCard = cardRoot?.visibility == View.VISIBLE
        if (hadVisibleCard) {
            cardRoot?.visibility = View.GONE
        }

        fun runStep(index: Int, logs: MutableList<String>) {
            if (index >= actions.size) {
                handler.postDelayed({
                    if (hadVisibleCard) cardRoot?.visibility = View.VISIBLE
                    appendMessage(
                        isUser = false,
                        text = logs.joinToString("\n"),
                        badge = "Automation"
                    )
                }, 260L)
                return
            }
            val act = actions[index]
            val ok = performSingleAction(act)
            logs.add((if (ok) "✓ " else "✕ ") + act.summary)
            handler.postDelayed({ runStep(index + 1, logs) }, 420L)
        }

        handler.postDelayed({
            runStep(0, mutableListOf())
        }, 180L)
    }

    private fun performSingleAction(act: LocalAiEngine.PlannedAction): Boolean {
        return when (act.type) {
            "OPEN_APP" -> openInstalledAppByName(act.arg)
            "TAP_TEXT" -> FloatingAccessibilityService.tapNodeByText(act.arg)
            "SCROLL" -> FloatingAccessibilityService.scrollScreen(act.arg.ifBlank { "down" })
            "TYPE" -> FloatingAccessibilityService.typeTextIntoFocused(act.arg)
            "BACK" -> FloatingAccessibilityService.performGlobalActionSafe(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            "HOME" -> FloatingAccessibilityService.performGlobalActionSafe(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            "RECENTS" -> FloatingAccessibilityService.performGlobalActionSafe(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
            "VOLUME" -> {
                val pct = act.arg.toIntOrNull()?.coerceIn(0, 100) ?: return false
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = ((pct / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                true
            }
            "TORCH" -> toggleFlashlight()
            else -> false
        }
    }

    private fun openInstalledAppByName(query: String): Boolean {
        val target = query.trim().lowercase(Locale.US)
        if (target.isBlank()) return false
        return try {
            val pm = context.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(mainIntent, 0)
            val match = resolved.firstOrNull { info ->
                info.loadLabel(pm).toString().lowercase(Locale.US) == target
            } ?: resolved.firstOrNull { info ->
                info.loadLabel(pm).toString().lowercase(Locale.US).contains(target) ||
                    info.activityInfo.packageName.lowercase(Locale.US).contains(target)
            } ?: return false
            val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun toggleFlashlight(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            isTorchOn = !isTorchOn
            cm.setTorchMode(camId, isTorchOn)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun toggleOfflineVoiceInput() {
        if (isListeningVoice) {
            stopVoiceRecognition()
            return
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(context, "Grant Microphone permission in App Info or Permissions tab", Toast.LENGTH_LONG).show()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Toast.makeText(context, "Offline SpeechRecognizer unavailable on this device", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            stopVoiceRecognition()
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListeningVoice = true
                    updateMicUi()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    isListeningVoice = false
                    updateMicUi()
                }
                override fun onError(error: Int) {
                    isListeningVoice = false
                    updateMicUi()
                    Toast.makeText(context, "Voice input stopped (code $error)", Toast.LENGTH_SHORT).show()
                }
                override fun onResults(results: Bundle?) {
                    isListeningVoice = false
                    updateMicUi()
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                    if (!spoken.isNullOrBlank()) {
                        inputField?.setText(spoken)
                        submitUserPrompt(spoken)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!partial.isNullOrBlank()) {
                        inputField?.setText(partial)
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
            speechRecognizer = sr
            isListeningVoice = true
            updateMicUi()
            sr.startListening(intent)
        } catch (_: Exception) {
            isListeningVoice = false
            updateMicUi()
        }
    }

    private fun stopVoiceRecognition() {
        isListeningVoice = false
        try { speechRecognizer?.stopListening() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        updateMicUi()
    }

    private fun updateMicUi() {
        micButton?.background = GradientDrawable().apply {
            cornerRadius = dpF(9f)
            setColor(if (isListeningVoice) Color.parseColor("#DC2626") else Color.parseColor("#1E293B"))
        }
    }

    private fun parseColorSafe(hex: String?, fallback: Int): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }

    private inner class MaxHeightScrollView(
        ctx: Context,
        var maxHeightPx: Int
    ) : ScrollView(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val boundedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, boundedSpec)
        }
    }

    private inner class BackInterceptCardLayout(
        ctx: Context,
        private val onBack: () -> Unit
    ) : LinearLayout(ctx) {
        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            if (event?.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    onBack()
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private inner class AiAgentOrbView(ctx: Context) : View(ctx) {
        var accentColor: Int = Color.parseColor("#38BDF8")
        var skin: String = DEFAULT_ORB_SKIN
        var colorMode: String = DEFAULT_ORB_COLOR_MODE
        var animWhileAwake: Boolean = DEFAULT_ORB_ANIM_AWAKE
        var reactivity: String = DEFAULT_ORB_REACTIVITY

        private var isAwake: Boolean = true
        private var isSleepingTucked: Boolean = false
        private var isDragging: Boolean = false
        private var isThinking: Boolean = false
        private var isPressed: Boolean = false
        private var dragTiltX: Float = 0f
        private var dragTiltY: Float = 0f
        private var happyBounceUntilMs: Long = 0L
        private var awakeAnimator: ValueAnimator? = null
        private var animTickMs: Long = SystemClock.uptimeMillis()

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0F172A")
        }
        private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#66FB7185")
        }
        private val rectTmp = RectF()
        private val slimePath = Path()
        private val starPath = Path()

        private fun speedMultiplier(): Float = when (reactivity) {
            REACTIVITY_CALM -> 0.65f
            REACTIVITY_LIVELY -> 1.48f
            else -> 1.0f
        }

        private fun amplitudeMultiplier(): Float = when (reactivity) {
            REACTIVITY_CALM -> 0.55f
            REACTIVITY_LIVELY -> 1.45f
            else -> 1.0f
        }

        private fun blinkCycleMs(): Long = when (reactivity) {
            REACTIVITY_CALM -> 4800L
            REACTIVITY_LIVELY -> 2200L
            else -> 3400L
        }

        fun setAwakeState(awake: Boolean) {
            isAwake = awake
            refreshAnimationLoop()
            invalidate()
        }

        fun setSleepTucked(tucked: Boolean) {
            isSleepingTucked = tucked
            if (tucked) {
                isDragging = false
                isPressed = false
                dragTiltX = 0f
                dragTiltY = 0f
            }
            refreshAnimationLoop()
            invalidate()
        }

        fun setThinkingState(thinking: Boolean) {
            isThinking = thinking
            refreshAnimationLoop()
            invalidate()
        }

        fun setDraggingState(dragging: Boolean, stepDx: Float, stepDy: Float) {
            isDragging = dragging
            if (dragging) {
                dragTiltX = (dragTiltX * 0.6f + stepDx * 0.4f).coerceIn(-16f, 16f)
                dragTiltY = (dragTiltY * 0.6f + stepDy * 0.4f).coerceIn(-16f, 16f)
            } else {
                dragTiltX = 0f
                dragTiltY = 0f
            }
            refreshAnimationLoop()
            invalidate()
        }

        fun triggerBounceTap(pressed: Boolean) {
            isPressed = pressed
            if (!pressed && animWhileAwake && !isSleepingTucked) {
                happyBounceUntilMs = SystemClock.uptimeMillis() + 620L
            }
            refreshAnimationLoop()
            invalidate()
        }

        private fun shouldRunAnimator(): Boolean {
            if (!isAttachedToWindow || isSleepingTucked || !animWhileAwake) return false
            val bouncing = SystemClock.uptimeMillis() < happyBounceUntilMs
            return isAwake || isDragging || isThinking || isPressed || bouncing
        }

        private fun refreshAnimationLoop() {
            if (shouldRunAnimator()) {
                if (awakeAnimator == null) {
                    animTickMs = SystemClock.uptimeMillis()
                    awakeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 1200L
                        repeatCount = ValueAnimator.INFINITE
                        addUpdateListener {
                            if (!shouldRunAnimator()) {
                                cancel()
                                awakeAnimator = null
                                invalidate()
                                return@addUpdateListener
                            }
                            animTickMs = SystemClock.uptimeMillis()
                            invalidate()
                        }
                        start()
                    }
                }
            } else {
                awakeAnimator?.cancel()
                awakeAnimator = null
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            refreshAnimationLoop()
        }

        override fun onDetachedFromWindow() {
            awakeAnimator?.cancel()
            awakeAnimator = null
            super.onDetachedFromWindow()
        }

        private fun resolvePrimaryAndSecondaryColors(nowMs: Long): Pair<Int, Int> {
            val animating = shouldRunAnimator()
            if (colorMode == COLOR_MODE_RGB) {
                val hue = if (animating) ((nowMs * 0.065f * speedMultiplier()) % 360f) else 200f
                val c1 = Color.HSVToColor(floatArrayOf(hue, 0.80f, 0.98f))
                val c2 = Color.HSVToColor(floatArrayOf((hue + 52f) % 360f, 0.85f, 0.82f))
                return c1 to c2
            }
            val hsv = FloatArray(3)
            Color.colorToHSV(accentColor, hsv)
            val secondary = Color.HSVToColor(floatArrayOf((hsv[0] + 18f) % 360f, min(1f, hsv[1] * 1.15f), max(0.32f, hsv[2] * 0.65f)))
            return accentColor to secondary
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val nowMs = if (shouldRunAnimator()) animTickMs else 0L
            val (c1, c2) = resolvePrimaryAndSecondaryColors(nowMs)
            val cx = width / 2f
            val cy = height / 2f
            val radius = min(width, height) / 2f - dpF(3f)
            if (radius <= 2f) return

            when (skin) {
                SKIN_SLIME -> drawBouncySlime(canvas, cx, cy, radius, c1, c2, nowMs)
                SKIN_CYBER_RING -> drawCyberRing(canvas, cx, cy, radius, c1, c2, nowMs)
                SKIN_PLASMA -> drawPlasmaBlob(canvas, cx, cy, radius, c1, c2, nowMs)
                else -> drawClassicOrb(canvas, cx, cy, radius, c1, c2, nowMs)
            }
        }

        private fun drawBouncySlime(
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
            val periodMs = (1500f / spd).roundToInt().coerceAtLeast(600)
            val phase = if (animating) (nowMs % periodMs) / periodMs.toFloat() * (2f * PI.toFloat()) else 0f
            val bounceRemaining = if (animating) (happyBounceUntilMs - nowMs).coerceAtLeast(0L) else 0L
            val bounceProgress = if (bounceRemaining > 0L) 1f - (bounceRemaining / 620f) else 0f
            val dampedBounce = if (bounceRemaining > 0L) {
                (sin(bounceProgress * PI * 3.0) * (1f - bounceProgress)).toFloat()
            } else 0f

            // Squish & bounce factors scaled by Motion Reactivity (zero-motion when sleeping/paused)
            val idleBreath = if (animating) sin(phase) * 0.045f * amp else 0f
            val pressFactor = if (isPressed) -0.14f else 0f
            val sx = 1f + idleBreath - pressFactor * 0.9f - dampedBounce * 0.14f * amp
            val sy = 1f - idleBreath + pressFactor + dampedBounce * 0.16f * amp
            val hopOffsetY = if (bounceRemaining > 0L) {
                -abs(sin(bounceProgress * PI * 2.0)).toFloat() * radius * 0.14f * amp * (1f - bounceProgress)
            } else if (animating) {
                -abs(sin(phase)) * radius * 0.05f * amp
            } else 0f

            val baseY = cy + radius * 0.88f + hopOffsetY
            val tiltSkew = (dragTiltX / 16f) * 0.12f * amp

            // Outer translucent aura
            fillPaint.shader = RadialGradient(
                cx, cy + hopOffsetY, radius * 1.06f,
                intArrayOf((c1 and 0x00FFFFFF) or 0x55000000, Color.TRANSPARENT),
                floatArrayOf(0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy + hopOffsetY, radius * 1.04f, fillPaint)
            fillPaint.shader = null

            canvas.save()
            canvas.translate(cx, baseY)
            canvas.scale(sx, sy)
            canvas.skew(tiltSkew, 0f)
            canvas.translate(-cx, -baseY)

            // Classic plump anime slime dome silhouette
            val topY = cy - radius * 0.80f
            val bottomY = cy + radius * 0.82f
            val wHalf = radius * 0.94f
            slimePath.reset()
            slimePath.moveTo(cx, topY)
            slimePath.cubicTo(
                cx + wHalf * 0.62f, topY,
                cx + wHalf, cy - radius * 0.05f,
                cx + wHalf * 0.96f, cy + radius * 0.44f
            )
            slimePath.cubicTo(
                cx + wHalf * 0.92f, bottomY + radius * 0.06f,
                cx + wHalf * 0.44f, bottomY,
                cx, bottomY
            )
            slimePath.cubicTo(
                cx - wHalf * 0.44f, bottomY,
                cx - wHalf * 0.92f, bottomY + radius * 0.06f,
                cx - wHalf * 0.96f, cy + radius * 0.44f
            )
            slimePath.cubicTo(
                cx - wHalf, cy - radius * 0.05f,
                cx - wHalf * 0.62f, topY,
                cx, topY
            )
            slimePath.close()

            // Glossy jelly radial gradient body
            fillPaint.shader = RadialGradient(
                cx - radius * 0.24f, cy - radius * 0.30f, radius * 1.25f,
                intArrayOf(
                    (c1 and 0x00FFFFFF) or 0xEB000000.toInt(),
                    (c1 and 0x00FFFFFF) or 0xD8000000.toInt(),
                    (c2 and 0x00FFFFFF) or 0xEE000000.toInt()
                ),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(slimePath, fillPaint)
            fillPaint.shader = null

            // Rim jelly specular border
            strokePaint.shader = null
            strokePaint.color = Color.parseColor("#B8FFFFFF")
            strokePaint.strokeWidth = dpF(1.4f)
            canvas.drawPath(slimePath, strokePaint)

            // Soft curved top-left jelly highlight crescent + droplet dot
            strokePaint.color = Color.parseColor("#CCFFFFFF")
            strokePaint.strokeWidth = max(dpF(2.1f), radius * 0.11f)
            strokePaint.strokeCap = Paint.Cap.ROUND
            rectTmp.set(cx - wHalf * 0.60f, topY + radius * 0.16f, cx + wHalf * 0.45f, cy + radius * 0.35f)
            canvas.drawArc(rectTmp, 206f, 58f, false, strokePaint)
            strokePaint.strokeCap = Paint.Cap.BUTT

            whitePaint.alpha = 215
            canvas.drawCircle(cx - wHalf * 0.48f, cy - radius * 0.04f, max(dpF(1.4f), radius * 0.065f), whitePaint)
            whitePaint.alpha = 255

            // Cute rosy cheek blush
            canvas.drawCircle(cx - radius * 0.40f, cy + radius * 0.24f, radius * 0.11f, blushPaint)
            canvas.drawCircle(cx + radius * 0.40f, cy + radius * 0.24f, radius * 0.11f, blushPaint)

            // Anime slime eyes: happy ^ ^ on tap bounce, periodic blink when awake, closed calm eyes when sleeping
            val blinkCycle = if (animating) (nowMs % blinkCycleMs()) else 9999L
            val isBlinking = animating && blinkCycle in 0L..150L
            val eyeY = cy + radius * 0.06f
            val eyeSep = radius * 0.28f
            val eyeW = radius * 0.11f
            val eyeH = radius * 0.19f
            val isHappy = bounceRemaining > 0L

            if (isHappy) {
                strokePaint.color = Color.parseColor("#0F172A")
                strokePaint.strokeWidth = max(dpF(1.7f), radius * 0.085f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                rectTmp.set(cx - eyeSep - eyeW, eyeY - eyeW * 0.5f, cx - eyeSep + eyeW, eyeY + eyeW * 1.1f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                rectTmp.set(cx + eyeSep - eyeW, eyeY - eyeW * 0.5f, cx + eyeSep + eyeW, eyeY + eyeW * 1.1f)
                canvas.drawArc(rectTmp, 200f, 140f, false, strokePaint)
                rectTmp.set(cx - radius * 0.11f, cy + radius * 0.20f, cx + radius * 0.11f, cy + radius * 0.34f)
                canvas.drawArc(rectTmp, 20f, 140f, false, strokePaint)
                strokePaint.strokeCap = Paint.Cap.BUTT
            } else if (isBlinking || isSleepingTucked) {
                strokePaint.color = Color.parseColor("#0F172A")
                strokePaint.strokeWidth = max(dpF(1.6f), radius * 0.075f)
                strokePaint.strokeCap = Paint.Cap.ROUND
                canvas.drawLine(cx - eyeSep - eyeW, eyeY, cx - eyeSep + eyeW, eyeY, strokePaint)
                canvas.drawLine(cx + eyeSep - eyeW, eyeY, cx + eyeSep + eyeW, eyeY, strokePaint)
                strokePaint.strokeCap = Paint.Cap.BUTT
            } else {
                val glanceX = if (isThinking && animating) cos(phase * 1.8f) * radius * 0.04f else 0f
                val glanceY = if (isThinking && animating) -radius * 0.03f else 0f
                rectTmp.set(cx - eyeSep - eyeW + glanceX, eyeY - eyeH + glanceY, cx - eyeSep + eyeW + glanceX, eyeY + eyeH + glanceY)
                canvas.drawOval(rectTmp, eyePaint)
                rectTmp.set(cx + eyeSep - eyeW + glanceX, eyeY - eyeH + glanceY, cx + eyeSep + eyeW + glanceX, eyeY + eyeH + glanceY)
                canvas.drawOval(rectTmp, eyePaint)
                val sparkleR = max(dpF(1.3f), radius * 0.045f)
                canvas.drawCircle(cx - eyeSep - eyeW * 0.25f + glanceX, eyeY - eyeH * 0.35f + glanceY, sparkleR, whitePaint)
                canvas.drawCircle(cx + eyeSep - eyeW * 0.25f + glanceX, eyeY - eyeH * 0.35f + glanceY, sparkleR, whitePaint)
            }

            canvas.restore()
        }

        private fun drawCyberRing(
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
            val angle = if (animating) (nowMs * 0.14f * spd) % 360f else 0f
            val corePulse = if (animating) 1f + sin((nowMs % 1600L) / 1600f * 2f * PI.toFloat()) * 0.08f * amp else 1f
            fillPaint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(Color.parseColor("#111827"), Color.parseColor("#05080F")),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, radius * 0.92f, fillPaint)
            fillPaint.shader = null

            strokePaint.strokeCap = Paint.Cap.ROUND
            strokePaint.strokeWidth = dpF(2.4f)
            strokePaint.color = c1
            rectTmp.set(cx - radius * 0.92f, cy - radius * 0.92f, cx + radius * 0.92f, cy + radius * 0.92f)
            canvas.drawArc(rectTmp, angle, 110f, false, strokePaint)
            canvas.drawArc(rectTmp, angle + 180f, 110f, false, strokePaint)

            strokePaint.strokeWidth = dpF(1.6f)
            strokePaint.color = c2
            rectTmp.set(cx - radius * 0.64f, cy - radius * 0.64f, cx + radius * 0.64f, cy + radius * 0.64f)
            canvas.drawArc(rectTmp, -angle * 1.4f, 140f, false, strokePaint)
            canvas.drawArc(rectTmp, -angle * 1.4f + 200f, 80f, false, strokePaint)
            strokePaint.strokeCap = Paint.Cap.BUTT

            fillPaint.color = c1
            canvas.drawCircle(cx, cy, radius * 0.24f * corePulse, fillPaint)
            canvas.drawCircle(cx, cy, radius * 0.11f * corePulse, whitePaint)
        }

        private fun drawPlasmaBlob(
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
            val periodMs = (2000f / spd).roundToInt().coerceAtLeast(800)
            val phase = if (animating) (nowMs % periodMs) / periodMs.toFloat() * (2f * PI.toFloat()) else 0f
            fillPaint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(Color.WHITE, c1, c2, Color.TRANSPARENT),
                floatArrayOf(0f, 0.35f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(
                cx + (if (animating) cos(phase) * radius * 0.08f * amp else 0f),
                cy + (if (animating) sin(phase * 1.3f) * radius * 0.08f * amp else 0f),
                radius * (0.94f + if (animating) sin(phase * 2f) * 0.05f * amp else 0f),
                fillPaint
            )
            fillPaint.shader = null
            strokePaint.color = Color.parseColor("#88FFFFFF")
            strokePaint.strokeWidth = dpF(1.2f)
            canvas.drawCircle(cx, cy, radius * 0.86f, strokePaint)
        }

        private fun drawClassicOrb(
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
            val periodMs = (1400f / spd).roundToInt().coerceAtLeast(600)
            val pulse = if (animating) 1f + sin((nowMs % periodMs) / periodMs.toFloat() * 2f * PI.toFloat()) * 0.035f * amp else 1f
            val r = radius * pulse
            fillPaint.shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                intArrayOf(c1, c2),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, r, fillPaint)
            fillPaint.shader = null

            strokePaint.color = Color.parseColor("#B3FFFFFF")
            strokePaint.strokeWidth = dpF(1.6f)
            canvas.drawCircle(cx, cy, r - dpF(1f), strokePaint)

            val rOuter = r * 0.44f
            val rInner = r * 0.16f
            starPath.reset()
            starPath.moveTo(cx, cy - rOuter)
            starPath.lineTo(cx + rInner, cy - rInner)
            starPath.lineTo(cx + rOuter, cy)
            starPath.lineTo(cx + rInner, cy + rInner)
            starPath.lineTo(cx, cy + rOuter)
            starPath.lineTo(cx - rInner, cy + rInner)
            starPath.lineTo(cx - rOuter, cy)
            starPath.lineTo(cx - rInner, cy - rInner)
            starPath.close()
            canvas.drawPath(starPath, whitePaint)
        }
    }

    companion object {
        const val KEY_AI_ORB_ENABLED = "ai_agent_orb_enabled"
        const val KEY_AI_ORB_SIZE_DP = "ai_agent_orb_size_dp"
        const val KEY_AI_ORB_OPACITY = "ai_agent_orb_opacity_pct"
        const val KEY_AI_ORB_COLOR = "ai_agent_orb_color_hex"
        const val KEY_AI_ORB_SKIN = "ai_agent_orb_skin"
        const val KEY_AI_ORB_COLOR_MODE = "ai_agent_orb_color_mode"
        const val KEY_AI_ORB_ANIM_AWAKE = "ai_agent_orb_anim_awake"
        const val KEY_AI_ORB_REACTIVITY = "ai_agent_orb_reactivity"
        const val KEY_AI_ORB_AUTO_FADE = "ai_agent_orb_auto_fade"
        const val KEY_AI_ORB_FADE_DELAY_MIN = "ai_agent_orb_fade_delay_min"
        const val KEY_AI_ORB_SHRINK_PCT = "ai_agent_orb_shrink_pct"
        const val KEY_AI_TAP_MODE = "ai_agent_tap_mode"
        const val KEY_AI_ORB_PORT_X = "ai_agent_orb_port_x"
        const val KEY_AI_ORB_PORT_Y = "ai_agent_orb_port_y"
        const val KEY_AI_ORB_LAND_X = "ai_agent_orb_land_x"
        const val KEY_AI_ORB_LAND_Y = "ai_agent_orb_land_y"
        const val KEY_AUTO_READ_SCREEN = "ai_agent_auto_read_screen"
        const val KEY_ALLOW_AUTOMATION = "ai_agent_allow_automation"
        const val KEY_CIRCLE_TO_SEARCH_DEFAULT = "ai_agent_circle_to_search_default"
        const val KEY_SEARCH_PROVIDER = "ai_agent_search_provider"
        const val KEY_AUTO_SPEAK_SUMMARY = "ai_agent_auto_speak_summary"

        const val SKIN_CLASSIC = "classic"
        const val SKIN_SLIME = "slime"
        const val SKIN_CYBER_RING = "cyber_ring"
        const val SKIN_PLASMA = "plasma"

        const val COLOR_MODE_SINGLE = "single"
        const val COLOR_MODE_RGB = "rgb"

        const val REACTIVITY_CALM = "calm"
        const val REACTIVITY_BALANCED = "balanced"
        const val REACTIVITY_LIVELY = "lively"

        const val TAP_MODE_TOOL_DOCK = "tool_dock"
        const val TAP_MODE_CIRCLE_SEARCH = "circle_search"
        const val TAP_MODE_CHAT_CARD = "chat_card"

        const val PROVIDER_GOOGLE_LENS = "google_lens_web"
        const val PROVIDER_OFFLINE_ONLY = "offline_only"

        const val DEFAULT_ORB_ENABLED = true
        const val DEFAULT_ORB_SIZE_DP = 60
        const val DEFAULT_ORB_OPACITY = 100
        const val DEFAULT_ORB_COLOR = "#F59E0B"
        const val DEFAULT_ORB_SKIN = "slime"
        const val DEFAULT_ORB_COLOR_MODE = "rgb"
        const val DEFAULT_ORB_ANIM_AWAKE = true
        const val DEFAULT_ORB_REACTIVITY = "balanced"
        const val DEFAULT_ORB_AUTO_FADE = true
        const val DEFAULT_ORB_FADE_DELAY_MIN = 2
        const val DEFAULT_ORB_SHRINK_PCT = 10
        const val DEFAULT_TAP_MODE = "chat_card"
        const val DEFAULT_AUTO_READ_SCREEN = true
        const val DEFAULT_ALLOW_AUTOMATION = true
        const val DEFAULT_CIRCLE_TO_SEARCH = false
        const val DEFAULT_SEARCH_PROVIDER = "offline_only"
        const val DEFAULT_AUTO_SPEAK_SUMMARY = true
    }
}
