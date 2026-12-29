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
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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

    private data class PlannedAction(
        val type: String,
        val arg: String,
        val summary: String,
        val requiresConfirmation: Boolean
    )

    private val handler = Handler(Looper.getMainLooper())
    private val modelManager = LocalModelManager(context, prefs)
    private val lensClient = GoogleLensSearchClient(context, prefs)
    private val ragStore = AsmChatRagStore(context.applicationContext)
    private val sharedOrchestrator = AsmModelOrchestrator.getInstance(context.applicationContext)
    private val evolutionManager = SlimeEvolutionManager(context.applicationContext, prefs)
    private val orbInferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OrbAsmInference").apply { isDaemon = true }
    }
    private val ragTelemetryExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SlimeRagTelemetry").apply { isDaemon = true }
    }
    @Volatile
    private var isDestroyed: Boolean = false
    private var isScreenInteractive: Boolean = true
    private val ocrFacade by lazy { OfflineOcrFacade(context.applicationContext) }
    private var sharedOrbSessionId: String? = null

    private var orbView: SlimeOrbCanvasView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var toolDockView: LinearLayout? = null
    private var toolDockParams: WindowManager.LayoutParams? = null

    // Single tracked transient poke speech bubble (Android 14+ overlay hygiene)
    private var pokeBubbleView: TextView? = null
    private var pokeBubbleParams: WindowManager.LayoutParams? = null
    private var dismissPokeRunnable: Runnable? = null

    private var cardRoot: BackInterceptCardLayout? = null
    private var cardBackCbRef: Any? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var cardAvatarView: SlimeOrbCanvasView? = null
    private var insideSlimeStripView: LinearLayout? = null
    private var insideSlimeTextView: TextView? = null
    private var btnInsideSlimeRecall: TextView? = null
    private var recallDrawerView: LinearLayout? = null
    private var clipboardNudgeStripView: LinearLayout? = null
    private var reactConfirmBannerView: LinearLayout? = null
    private var reactConfirmTitleView: TextView? = null
    private var reactConfirmCountdownView: TextView? = null
    private var reactConfirmTextView: TextView? = null
    private var reactConfirmAllowBtn: TextView? = null
    private var reactConfirmDenyBtn: TextView? = null
    private var pendingReactConfirmCallback: ((Boolean) -> Unit)? = null
    private val reactConfirmResolved = AtomicBoolean(true)
    private var reactConfirmTimeoutRunnable: Runnable? = null
    private val orbPromptSeq = AtomicLong(0L)
    private val isAutoLoadingOrbModel = AtomicBoolean(false)
    private var hasLoadedFloatingHistory: Boolean = false
    private var isRecallDrawerExpanded: Boolean = false
    private var cachedEnabledMemoryCount: Int = 0
    private var cachedCoreFactCount: Int = 0
    private var cachedVaultClips: List<ClipboardVaultEntry> = emptyList()
    private var cachedRecentMemories: List<AsmRagDocument> = emptyList()
    private var bodyScrollView: MaxHeightScrollView? = null
    private var chatContainer: LinearLayout? = null
    private var statusBadgeView: TextView? = null
    private var unloadBtnView: TextView? = null
    private var contextBarView: LinearLayout? = null
    private var contextThumbView: ImageView? = null
    private var contextLabelView: TextView? = null
    private var undoBannerView: LinearLayout? = null
    private var undoBannerTextView: TextView? = null
    private var undoBannerBtnView: TextView? = null
    private var activeUndoSnapshot: Tier0CommandRouter.ActionUndoSnapshot? = null
    private var undoDismissRunnable: Runnable? = null
    private var safetyBannerView: LinearLayout? = null
    private var safetyTextView: TextView? = null
    private var inputField: EditText? = null
    private var micButton: TextView? = null
    private var sendButton: TextView? = null

    // Visual AI Search Hero Card Views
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
    private var btnToggleWebLensView: TextView? = null
    private var btnVerifyLensView: TextView? = null
    private var btnReparseLensView: TextView? = null
    private var btnOpenLensAppView: TextView? = null
    private var relatedImagesSectionView: LinearLayout? = null
    private var relatedImagesRowView: LinearLayout? = null
    private var isDarkTheme: Boolean = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
    private var isOrbSleeping: Boolean = false
    private var cardTitleView: TextView? = null
    private var btnContinueChatView: TextView? = null
    private var btnCircleAgainView: TextView? = null
    private var btnClearView: TextView? = null
    private var btnMinimizeView: TextView? = null
    private var cardChipRowView: LinearLayout? = null
    private var cardInputRowView: LinearLayout? = null
    private var btnSafetyCancelView: TextView? = null
    private var contextDetachBtnView: TextView? = null
    private var relatedImagesHeadingView: TextView? = null
    private var toolDockTitleView: TextView? = null
    private var toolDockCloseView: TextView? = null
    private val toolDockPills = mutableListOf<Triple<LinearLayout, TextView, String>>()
    private val toolDockPackChips = mutableListOf<TextView>()

    // Wave 3 (#17): Ping-pong-free orb sleep-tuck sync callbacks bridged via FloatingVolumeService
    var onOrbUserInteraction: (() -> Unit)? = null
    var onOrbSleepStateChanged: ((sleeping: Boolean) -> Unit)? = null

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
    private var isWebLensFallbackExpanded: Boolean = false
    private var isLiveLensExpanded: Boolean = false

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var isSpeakingTts: Boolean = false
    private var pendingSpeakText: String? = null

    private var pendingSafetyActions: List<PlannedAction> = emptyList()
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListeningVoice: Boolean = false
    private var isRunningInference: Boolean = false
    private var isTorchOn: Boolean = false
    private var lastForceHidden: Boolean = false
    private var isHostAppForeground: Boolean = FloatingVolumeService.isHostAppInForeground
    private var loadingPulseAnimator: ValueAnimator? = null

    private val slimeFeedListener: (String) -> Unit = { _ ->
        handler.post {
            if (isDestroyed) return@post
            val activeForm = evolutionManager.getActiveForm()
            val cardVisible = cardRoot != null && cardRoot?.visibility == View.VISIBLE
            if (cardVisible) {
                cardAvatarView?.evolutionForm = activeForm
                cardAvatarView?.triggerEatingMemory()
            } else {
                orbView?.evolutionForm = activeForm
                orbView?.triggerEatingMemory()
            }
            refreshInsideSlimeTelemetryAsync()
        }
    }

    private val orchestratorStateListener = object : AsmModelOrchestrator.StateListener {
        override fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot) {
            handler.post {
                if (isDestroyed) return@post
                if (sharedOrchestrator.isDizzyEvictedOrOom()) {
                    orbView?.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
                    cardAvatarView?.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
                } else if (orbView?.isDizzyMood() == true && sharedOrchestrator.isModelLoaded()) {
                    applyContextualIdleMood(orbView)
                    applyContextualIdleMood(cardAvatarView)
                }
                syncSlimeBrainState(orbView)
                syncSlimeBrainState(cardAvatarView)
                refreshHeaderStatus()
            }
        }
    }

    // v6.0 Wave 1 & Wave 2 modular engines (zero new Gradle dependencies)
    private val salienceSensor = SlimeSalienceSensor()
    private val mcpClient = LocalMcpBridgeClient()
    private val agentToolEngine by lazy {
        AgentToolEngine(context, prefs, ragStore, salienceSensor, mcpClient)
    }
    private val voiceLoopController by lazy {
        AgentVoiceLoopController(
            context = context,
            prefs = prefs,
            onStateChanged = { state, label ->
                handler.post {
                    isListeningVoice = (state == AgentVoiceLoopController.VoiceState.LISTENING)
                    updateMicUi()
                    if (label.isNotBlank()) {
                        statusBadgeView?.text = label
                    } else {
                        refreshHeaderStatus()
                    }
                    if (state == AgentVoiceLoopController.VoiceState.SPEAKING) {
                        orbView?.setMood(SlimeOrbCanvasView.SlimeMood.THINKING)
                        cardAvatarView?.setMood(SlimeOrbCanvasView.SlimeMood.THINKING)
                    } else if (state == AgentVoiceLoopController.VoiceState.IDLE && !isRunningInference) {
                        applyContextualIdleMood(orbView)
                        applyContextualIdleMood(cardAvatarView)
                    }
                }
            },
            onFinalTranscript = { spoken ->
                handler.post {
                    inputField?.setText(spoken)
                    submitUserPrompt(spoken)
                }
            },
            onRmsPulse = { rms ->
                if (rms > 0.22f) {
                    val target = if (cardRoot != null && cardRoot?.visibility == View.VISIBLE) cardAvatarView else orbView
                    target?.onTokenPulse()
                }
            }
        )
    }

    init {
        FeedMemoryCatcher.registerSlimeFeedListener(slimeFeedListener)
        sharedOrchestrator.addListener(orchestratorStateListener)
        salienceSensor.registerAudioSensor(context, handler) { connected ->
            if (!isDestroyed) {
                syncHardwareSalience(audioGearOverride = connected)
            }
        }
        refreshInsideSlimeTelemetryAsync()
    }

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
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun isLandscape(): Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    fun onScreenInteractiveChanged(interactive: Boolean) {
        isScreenInteractive = interactive
        val cardVisible = cardRoot != null && cardRoot?.visibility == View.VISIBLE
        orbView?.setScreenInteractive(interactive && !cardVisible)
        cardAvatarView?.setScreenInteractive(interactive && cardVisible)
        if (!interactive) {
            dismissPokeSpeechBubble()
            evolutionManager.onSessionActiveEnd()
        } else {
            if (cardVisible) {
                applyContextualIdleMood(cardAvatarView)
            } else if (orbView != null && !lastForceHidden) {
                applyContextualIdleMood(orbView)
            }
        }
    }

    fun syncVisibility(forceHidden: Boolean = false) {
        lastForceHidden = forceHidden
        val enabled = prefs.getBoolean(KEY_AI_ORB_ENABLED, DEFAULT_ORB_ENABLED)
        val lockHidden = DeviceAppLockOverlay.isShieldOrAudioGuardActive() || AppLockManager.isDuressSessionActive()
        if (!enabled || forceHidden || lockHidden) {
            if (forceHidden || lockHidden) {
                cardAvatarView?.setScreenInteractive(false)
                cardRoot?.visibility = View.GONE
            }
            removeOrbOnly()
            return
        }
        if (cardRoot != null) {
            cardRoot?.visibility = View.VISIBLE
            removeOrbOnly()
            cardAvatarView?.setScreenInteractive(isScreenInteractive)
            refreshHeaderStatus()
            refreshInsideSlimeTelemetryAsync()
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
        if (DeviceAppLockOverlay.isShieldOrAudioGuardActive() || AppLockManager.isDuressSessionActive()) {
            return
        }
        if (cardRoot != null) {
            cardRoot?.visibility = View.VISIBLE
            refreshHeaderStatus()
            return
        }
        openFloatingCard()
    }

    fun refreshLivePreferences() {
        applyThemePalette(prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true))
        updateOrbAppearance()
        refreshHeaderStatus()
        renderVisualHeroUi()
    }

    fun applyThemePalette(isDark: Boolean) {
        isDarkTheme = isDark
        val cardBg = Color.parseColor(if (isDark) "#F5090D16" else "#FAF8F9FB")
        val cardStroke = Color.parseColor(if (isDark) "#668B5CF6" else "#CBD5E1")
        val surfaceBg = Color.parseColor(if (isDark) "#16161D" else "#FFFFFF")
        val drawerBg = Color.parseColor(if (isDark) "#0D0D14" else "#F8F9FB")
        val pillBg = Color.parseColor(if (isDark) "#1E293B" else "#F1F5F9")
        val inputBg = Color.parseColor(if (isDark) "#111827" else "#F1F5F9")
        val borderColor = Color.parseColor(if (isDark) "#2A2A38" else "#CBD5E1")
        val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#121318")
        val textSecondary = Color.parseColor(if (isDark) "#94A3B8" else "#475569")
        val accentCyan = Color.parseColor(if (isDark) "#00E5FF" else "#0284C7")
        val accentViolet = Color.parseColor(if (isDark) "#A78BFA" else "#7C3AED")
        val accentAmber = Color.parseColor(if (isDark) "#FBBF24" else "#B45309")

        cardRoot?.background = GradientDrawable().apply {
            cornerRadius = dpF(20f)
            setColor(cardBg)
            setStroke(dp(1.2f), cardStroke)
        }
        cardTitleView?.setTextColor(textPrimary)
        statusBadgeView?.setTextColor(accentCyan)
        btnContinueChatView?.apply {
            setTextColor(accentCyan)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(if (isDark) "#2200E5FF" else "#E0F2FE"))
                setStroke(dp(1f), Color.parseColor(if (isDark) "#4D00E5FF" else "#7DD3FC"))
            }
        }
        btnCircleAgainView?.apply {
            setTextColor(if (isDark) Color.parseColor("#DDD6FE") else accentViolet)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(if (isDark) "#337C3AED" else "#EDE9FE"))
                if (!isDark) setStroke(dp(1f), Color.parseColor("#C4B5FD"))
            }
        }
        unloadBtnView?.apply {
            setTextColor(accentAmber)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(if (isDark) "#26F59E0B" else "#FEF3C7"))
                if (!isDark) setStroke(dp(1f), Color.parseColor("#FCD34D"))
            }
        }
        btnClearView?.apply {
            setTextColor(textSecondary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(pillBg)
                if (!isDark) setStroke(dp(1f), borderColor)
            }
        }
        btnMinimizeView?.apply {
            setTextColor(if (isDark) Color.WHITE else accentViolet)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(if (isDark) "#338B5CF6" else "#EDE9FE"))
            }
        }

        insideSlimeStripView?.background = GradientDrawable().apply {
            cornerRadius = dpF(11f)
            setColor(surfaceBg)
            setStroke(dp(1f), borderColor)
        }
        insideSlimeTextView?.setTextColor(if (isDark) Color.parseColor("#CBD5E1") else textPrimary)
        btnInsideSlimeRecall?.apply {
            setTextColor(accentCyan)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(if (isDark) "#1E00E5FF" else "#E0F2FE"))
                setStroke(dp(1f), Color.parseColor(if (isDark) "#4400E5FF" else "#7DD3FC"))
            }
        }
        recallDrawerView?.background = GradientDrawable().apply {
            cornerRadius = dpF(11f)
            setColor(drawerBg)
            setStroke(dp(1f), borderColor)
        }
        if (isRecallDrawerExpanded) {
            renderRecallDrawerRows()
        }

        clipboardNudgeStripView?.background = GradientDrawable().apply {
            cornerRadius = dpF(11f)
            setColor(surfaceBg)
            setStroke(dp(1f), if (isDark) Color.parseColor("#5500E5FF") else Color.parseColor("#0284C7"))
        }

        reactConfirmBannerView?.background = GradientDrawable().apply {
            cornerRadius = dpF(11f)
            setColor(Color.parseColor(if (isDark) "#1B140C" else "#FFFBEB"))
            setStroke(dp(1.2f), accentAmber)
        }
        reactConfirmTitleView?.setTextColor(accentAmber)
        reactConfirmCountdownView?.apply {
            setTextColor(accentAmber)
            background = GradientDrawable().apply {
                cornerRadius = dpF(99f)
                setColor(Color.parseColor(if (isDark) "#2A1D0E" else "#FEF3C7"))
                setStroke(dp(1f), accentAmber)
            }
        }
        reactConfirmTextView?.setTextColor(textPrimary)
        reactConfirmAllowBtn?.apply {
            setTextColor(if (isDark) Color.parseColor("#041218") else Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(accentCyan)
            }
        }
        reactConfirmDenyBtn?.apply {
            setTextColor(textPrimary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(pillBg)
                if (!isDark) setStroke(dp(1f), borderColor)
            }
        }

        visualHeroCard?.background = GradientDrawable().apply {
            cornerRadius = dpF(14f)
            setColor(surfaceBg)
            setStroke(dp(1f), if (isDark) Color.parseColor("#4D8B5CF6") else borderColor)
        }
        visualCropThumbView?.background = GradientDrawable().apply {
            cornerRadius = dpF(8f)
            setColor(pillBg)
        }
        visualModeBadgeView?.setTextColor(accentCyan)
        visualPromptLabelView?.setTextColor(accentViolet)
        visualSummaryView?.setTextColor(textPrimary)
        btnExpandInfoView?.apply {
            setTextColor(if (isDark) Color.parseColor("#C4B5FD") else accentViolet)
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor(if (isDark) "#1E1B4B" else "#EDE9FE"))
            }
        }
        visualFullInfoView?.setTextColor(textPrimary)
        btnToggleOcrView?.apply {
            setTextColor(textSecondary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(pillBg)
            }
        }
        visualOcrBoxView?.apply {
            setTextColor(textSecondary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(drawerBg)
                setStroke(dp(1f), borderColor)
            }
        }
        relatedImagesHeadingView?.setTextColor(textSecondary)

        contextBarView?.background = GradientDrawable().apply {
            cornerRadius = dpF(10f)
            setColor(Color.parseColor(if (isDark) "#1A38BDF8" else "#E0F2FE"))
            setStroke(dp(1f), Color.parseColor(if (isDark) "#4D38BDF8" else "#7DD3FC"))
        }
        contextLabelView?.setTextColor(accentCyan)
        contextDetachBtnView?.setTextColor(textSecondary)

        undoBannerView?.background = GradientDrawable().apply {
            cornerRadius = dpF(10f)
            setColor(Color.parseColor(if (isDark) "#1A00E5FF" else "#E0F2FE"))
            setStroke(dp(1f), Color.parseColor(if (isDark) "#6600E5FF" else "#0284C7"))
        }
        undoBannerTextView?.setTextColor(if (isDark) Color.parseColor("#E0F2FE") else textPrimary)
        undoBannerBtnView?.apply {
            setTextColor(if (isDark) Color.BLACK else Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(accentCyan)
            }
        }

        safetyBannerView?.background = GradientDrawable().apply {
            cornerRadius = dpF(10f)
            setColor(Color.parseColor(if (isDark) "#29F59E0B" else "#FEF3C7"))
            setStroke(dp(1f), Color.parseColor(if (isDark) "#80F59E0B" else "#D97706"))
        }
        safetyTextView?.setTextColor(if (isDark) Color.parseColor("#FDE68A") else Color.parseColor("#78350F"))
        btnSafetyCancelView?.apply {
            setTextColor(textPrimary)
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(if (isDark) Color.parseColor("#33FFFFFF") else Color.parseColor("#FFFFFF"))
                if (!isDark) setStroke(dp(1f), borderColor)
            }
        }

        cardChipRowView?.let { row ->
            for (i in 0 until row.childCount) {
                val chip = row.getChildAt(i) as? TextView ?: continue
                chip.setTextColor(textPrimary)
                chip.background = GradientDrawable().apply {
                    cornerRadius = dpF(10f)
                    setColor(if (isDark) Color.parseColor("#131520") else Color.parseColor("#F1F5F9"))
                    setStroke(dp(1f), Color.parseColor(if (isDark) "#4D00E5FF" else "#CBD5E1"))
                }
            }
        }
        cardInputRowView?.background = GradientDrawable().apply {
            cornerRadius = dpF(12f)
            setColor(inputBg)
            setStroke(dp(1f), borderColor)
        }
        micButton?.background = GradientDrawable().apply {
            cornerRadius = dpF(9f)
            setColor(pillBg)
            if (!isDark) setStroke(dp(1f), borderColor)
        }
        inputField?.apply {
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
        }
        sendButton?.background = GradientDrawable().apply {
            cornerRadius = dpF(9f)
            setColor(Color.parseColor("#7C3AED"))
        }

        toolDockView?.background = GradientDrawable().apply {
            cornerRadius = dpF(16f)
            setColor(Color.parseColor(if (isDark) "#F508080D" else "#FAF8F9FB"))
            setStroke(dp(1.2f), if (isDark) Color.parseColor("#558B5CF6") else borderColor)
        }
        toolDockTitleView?.setTextColor(if (isDark) Color.parseColor("#DDD6FE") else accentViolet)
        toolDockCloseView?.setTextColor(textSecondary)
        toolDockPills.forEach { (pill, tvLabel, strokeHex) ->
            tvLabel.setTextColor(textPrimary)
            pill.background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(if (isDark) Color.parseColor("#131520") else Color.parseColor("#FFFFFF"))
                setStroke(dp(1f), Color.parseColor(if (isDark) strokeHex else "#CBD5E1"))
            }
        }
        toolDockPackChips.forEach { chip ->
            chip.setTextColor(accentCyan)
            chip.background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(if (isDark) "#111A24" else "#E0F2FE"))
                setStroke(dp(1f), Color.parseColor(if (isDark) "#4400E5FF" else "#7DD3FC"))
            }
        }

        if (chatContainer != null) {
            renderChatMessages(scrollToBottom = false)
        }
    }

    fun notifyUserInteraction(fromSync: Boolean = false) {
        wakeOrbAndScheduleFade(scheduleFade = toolDockView == null, fromSync = fromSync)
    }

    fun setSharedSleepState(sleeping: Boolean, fromSync: Boolean = false) {
        if (isOrbSleeping == sleeping) return
        if (sleeping) {
            applyOrbSleepState(fromSync = fromSync)
        } else {
            wakeOrbAndScheduleFade(scheduleFade = toolDockView == null, fromSync = fromSync)
        }
    }

    fun unloadModelRam(showFeedback: Boolean = false) {
        val ramBeforeMb = sharedOrchestrator.readAvailableRamMb()
        sharedOrchestrator.unloadModelAsync("Unloaded from AI Search Orb") {
            handler.post {
                if (isDestroyed) return@post
                refreshHeaderStatus()
                if (showFeedback) {
                    handler.postDelayed({
                        if (isDestroyed) return@postDelayed
                        refreshHeaderStatus()
                        val freedMb = (sharedOrchestrator.readAvailableRamMb() - ramBeforeMb).coerceAtLeast(0)
                        val msg = if (freedMb >= 8) {
                            "Unloaded local LLM (freed ~${freedMb} MB RAM)"
                        } else {
                            "Unloaded local LLM from RAM"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }, 220L)
                }
            }
        }
        handler.postDelayed({ refreshHeaderStatus() }, 180L)
    }

    fun onLowMemoryTrim() {
        sharedOrchestrator.onTrimMemory(TrimMemoryCompat.LEVEL_COMPLETE)
        orbView?.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
        cardAvatarView?.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
        refreshHeaderStatus()
    }

    fun repositionForOrientation() {
        removeToolDock()
        dismissPokeSpeechBubble()
        val (sw, sh) = screenSize()
        val v = orbView
        val p = orbParams
        if (v != null && p != null && v.isAttachedToWindow) {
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
        if (c != null && cp != null && c.isAttachedToWindow) {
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
        isDestroyed = true
        // Wave 1 Guard #3: Unregister AudioDeviceCallback cleanly in destroy()
        salienceSensor.unregisterAudioSensor(context)
        cancelActiveOrbInference()
        voiceLoopController.destroy()
        FeedMemoryCatcher.unregisterSlimeFeedListener(slimeFeedListener)
        sharedOrchestrator.removeListener(orchestratorStateListener)
        handler.removeCallbacks(orbAutoFadeRunnable)
        undoDismissRunnable?.let { handler.removeCallbacks(it) }
        undoDismissRunnable = null
        dismissPokeSpeechBubble()
        evolutionManager.onSessionActiveEnd()
        stopVoiceRecognition()
        stopSpeakingTts()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
        try { ocrFacade.close() } catch (_: Exception) {}
        lensClient.destroy()
        closeFloatingCard(restoreOrb = false)
        removeOrbOnly()
        clearAttachedContext()
        runCatching { ragTelemetryExecutor.shutdownNow() }
        runCatching { orbInferenceExecutor.shutdownNow() }
    }

    private fun isDeviceThermallyWarm(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_MODERATE
        } catch (_: Exception) {
            false
        }
    }

    private fun syncSlimeBrainState(target: SlimeOrbCanvasView?) {
        val v = target ?: return
        val loaded = sharedOrchestrator.isModelLoaded()
        val thinking = isRunningInference || sharedOrchestrator.isCurrentlyThinking()
        val warm = isDeviceThermallyWarm()
        val cozyDim = evolutionManager.isSleepyEnvironment() ||
            prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        v.setBrainState(loaded = loaded, thinking = thinking, warm = warm, cozyDim = cozyDim)
        v.setMemoryCount(cachedEnabledMemoryCount)
    }

    private fun syncHardwareSalience(audioGearOverride: Boolean? = null) {
        val hw = salienceSensor.evaluateHardwareState(context, prefs)
        val audioOn = audioGearOverride ?: hw.audioGearConnected
        val sensorsEnabled = SlimeSalienceSensor.isProactiveSensorsEnabled(prefs)
        val warmCue = sensorsEnabled && hw.isThermalWarm
        val lowBatCue = sensorsEnabled && hw.isLowBattery
        val audioCue = sensorsEnabled && audioOn
        orbView?.setHardwareSalience(audioGearConnected = audioCue, isWarm = warmCue, isLowBattery = lowBatCue)
        cardAvatarView?.setHardwareSalience(audioGearConnected = audioCue, isWarm = warmCue, isLowBattery = lowBatCue)
    }

    private fun refreshInsideSlimeTelemetryAsync() {
        if (isDestroyed || ragTelemetryExecutor.isShutdown) return
        try {
            ragTelemetryExecutor.execute {
                if (isDestroyed) return@execute
                val enabledDocs = runCatching {
                    ragStore.listRagDocuments().filter { it.enabled }
                }.getOrDefault(emptyList())
                val factCount = runCatching { ragStore.getCoreFactCount() }.getOrDefault(0)
                val vaultClips = runCatching { ragStore.listClipboardVault(3) }.getOrDefault(emptyList())
                val enabledCount = enabledDocs.size
                val top3 = enabledDocs.take(3)
                handler.post {
                    if (isDestroyed) return@post
                    cachedEnabledMemoryCount = enabledCount
                    cachedCoreFactCount = factCount
                    cachedVaultClips = vaultClips
                    cachedRecentMemories = top3
                    syncHardwareSalience()
                    orbView?.let { v ->
                        if (v.isAttachedToWindow) {
                            v.setMemoryCount(enabledCount)
                            syncSlimeBrainState(v)
                        }
                    }
                    cardAvatarView?.let { av ->
                        if (av.isAttachedToWindow) {
                            av.setMemoryCount(enabledCount)
                            syncSlimeBrainState(av)
                        }
                    }
                    updateInsideSlimeStripUi()
                    if (isRecallDrawerExpanded && recallDrawerView?.isAttachedToWindow == true) {
                        renderRecallDrawerRows()
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun updateInsideSlimeStripUi() {
        val snap = sharedOrchestrator.getSnapshot()
        val brainLabel = if (sharedOrchestrator.isModelLoaded()) {
            snap.activeModelName
                ?.substringBefore(" (")
                ?.trim()
                ?.ifBlank { "Local LLM" }
                ?.take(16)
                ?: "Local LLM"
        } else {
            "Empty"
        }
        insideSlimeTextView?.text = "Brain: $brainLabel · Mem: $cachedEnabledMemoryCount · Facts: $cachedCoreFactCount"
        btnInsideSlimeRecall?.text = if (isRecallDrawerExpanded) "Recall ▴" else "Recall ▾"
    }

    private fun renderRecallDrawerRows() {
        val drawer = recallDrawerView ?: return
        drawer.removeAllViews()
        if (!isRecallDrawerExpanded) {
            drawer.visibility = View.GONE
            return
        }
        drawer.visibility = View.VISIBLE
        if (cachedRecentMemories.isEmpty() && cachedVaultClips.isEmpty()) {
            val emptyTv = TextView(context).apply {
                text = "Belly is empty — share text/screenshots, use Extract & Clip, or say 'remember ...' to store memories."
                textSize = 10.5f
                setTextColor(Color.parseColor(if (isDarkTheme) "#8A8A98" else "#475569"))
                setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            }
            drawer.addView(emptyTv)
            return
        }
        // Latest Clipboard Vault entry quick-copy row (v6.0 Wave 1)
        cachedVaultClips.firstOrNull()?.let { latestClip ->
            val vRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(8f)
                    setColor(Color.parseColor(if (isDarkTheme) "#161B26" else "#FFFBEB"))
                    setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#33F59E0B" else "#FCD34D"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4f) }
                setOnClickListener {
                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cb?.setPrimaryClip(ClipData.newPlainText("Vault Clip", latestClip.rawText))
                    Toast.makeText(context, "Copied Vault clip (${latestClip.summary})", Toast.LENGTH_SHORT).show()
                }
            }
            val tvV = TextView(context).apply {
                text = "📋 Vault (${latestClip.summary}): ${latestClip.rawText.replace("\n", " ").take(42)}"
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(if (isDarkTheme) "#FDE68A" else "#78350F"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvCopy = TextView(context).apply {
                text = "Copy"
                textSize = 9.5f
                setTextColor(Color.parseColor(if (isDarkTheme) "#F59E0B" else "#B45309"))
                setPadding(dp(6f), dp(2f), dp(4f), dp(2f))
            }
            vRow.addView(tvV)
            vRow.addView(tvCopy)
            drawer.addView(vRow)
        }

        cachedRecentMemories.take(3).forEachIndexed { idx, doc ->
            val isVisual = doc.docType.equals("image", ignoreCase = true) ||
                doc.docType.equals("screenshot", ignoreCase = true) ||
                doc.charCount <= 0
            val icon = if (isVisual) "🖼" else "📄"
            val cleanTitle = doc.title.trim().ifBlank {
                if (isVisual) "Saved Screenshot" else "Saved Memory"
            }
            val meta = if (isVisual) "Visual capture" else "${doc.chunkCount} ch"

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(9f)
                    setColor(Color.parseColor(if (isDarkTheme) "#121219" else "#FFFFFF"))
                    setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#242432" else "#CBD5E1"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(4f)
                }
                setOnClickListener {
                    if (isRunningInference || sharedOrchestrator.isCurrentlyThinking()) {
                        Toast.makeText(context, "Wait for current reply to finish", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val prompt = if (isVisual) {
                        "Recall what you saved from my visual capture '$cleanTitle' and summarize the key details."
                    } else {
                        "Recall the key points from my saved memory '$cleanTitle'."
                    }
                    isRecallDrawerExpanded = false
                    renderRecallDrawerRows()
                    updateInsideSlimeStripUi()
                    inputField?.setText(prompt)
                    inputField?.setSelection(prompt.length)
                    submitUserPrompt(prompt)
                }
            }

            val titleTv = TextView(context).apply {
                text = "$icon $cleanTitle"
                textSize = 10.8f
                setTextColor(Color.parseColor(if (isDarkTheme) "#E2E8F0" else "#121318"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val metaTv = TextView(context).apply {
                text = meta
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0284C7"))
                setPadding(dp(6f), 0, 0, 0)
            }
            row.addView(titleTv)
            row.addView(metaTv)
            drawer.addView(row)
        }
    }

    private fun applyContextualIdleMood(target: SlimeOrbCanvasView?) {
        val v = target ?: return
        if (isRunningInference || sharedOrchestrator.isCurrentlyThinking()) {
            v.setMood(SlimeOrbCanvasView.SlimeMood.THINKING)
        } else if (sharedOrchestrator.isDizzyEvictedOrOom()) {
            v.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
        } else if (evolutionManager.isSleepyEnvironment()) {
            v.setMood(SlimeOrbCanvasView.SlimeMood.SLEEPY)
        } else if (v.currentMood == SlimeOrbCanvasView.SlimeMood.SLEEPY || v.currentMood == SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR) {
            v.setMood(SlimeOrbCanvasView.SlimeMood.IDLE_PEEK)
        }
        syncSlimeBrainState(v)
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

        val view = SlimeOrbCanvasView(context).apply {
            skin = prefs.getString(KEY_AI_ORB_SKIN, DEFAULT_ORB_SKIN) ?: DEFAULT_ORB_SKIN
            colorMode = prefs.getString(KEY_AI_ORB_COLOR_MODE, DEFAULT_ORB_COLOR_MODE) ?: DEFAULT_ORB_COLOR_MODE
            animateWhileAwake = prefs.getBoolean(KEY_AI_ORB_ANIM_AWAKE, DEFAULT_ORB_ANIM_AWAKE)
            reactivity = prefs.getString(KEY_AI_ORB_REACTIVITY, DEFAULT_ORB_REACTIVITY) ?: DEFAULT_ORB_REACTIVITY
            evolutionForm = evolutionManager.getActiveForm()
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
        var lastStepDx = 0f
        var moved = false
        var longPressTriggered = false
        val slop = dpF(8f)
        // Wave 1 Guard #4: Orbs ALWAYS long-press -> Agent Chat; Personality uses selectable Agent Chat | Slime Poke
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressTriggered = true
                val lpAction = AgentCompanionRegistry.resolveLongPressAction(view.skin, prefs)
                if (lpAction == AgentCompanionRegistry.LONG_PRESS_CHAT_CARD) {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    removeToolDock()
                    openFloatingCard()
                } else {
                    triggerSlimePokeInteraction(view, params)
                }
            }
        }

        view.setOnTouchListener { _, ev ->
            val locked = prefs.getBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, false)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeOrbAndScheduleFade(scheduleFade = false)
                    view.isPressed = true
                    view.invalidate()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    lastMoveX = ev.rawX
                    lastMoveY = ev.rawY
                    lastStepDx = 0f
                    startX = params.x
                    startY = params.y
                    moved = false
                    longPressTriggered = false
                    handler.postDelayed(longPressRunnable, 420L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    val stepDx = ev.rawX - lastMoveX
                    val stepDy = ev.rawY - lastMoveY
                    lastMoveX = ev.rawX
                    lastMoveY = ev.rawY
                    if (abs(stepDx) > 0.5f) lastStepDx = stepDx
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > slop) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (moved && !locked) {
                        removeToolDock()
                        dismissPokeSpeechBubble()
                        view.setDragVelocity(stepDx, stepDy)
                        val (cw, ch) = screenSize()
                        params.x = (startX + dx).roundToInt().coerceIn(dp(6f), max(dp(6f), cw - params.width - dp(6f)))
                        params.y = (startY + dy).roundToInt().coerceIn(dp(28f), max(dp(28f), ch - params.height - dp(24f)))
                        try { windowManager.updateViewLayout(view, params) } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    view.isPressed = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        if (!moved && !longPressTriggered) {
                            view.clearDragState(evolutionManager.isSleepyEnvironment())
                            // Instant 0ms single-tap dispatch (zero double-tap lag)
                            when {
                                view.isThinkingMood() || sharedOrchestrator.isCurrentlyThinking() -> {
                                    sharedOrchestrator.requestSkipThinking()
                                    view.triggerPokeSquish()
                                    showPokeSpeechBubble("Skipping thinking…", params)
                                }
                                view.isDizzyMood() || sharedOrchestrator.isDizzyEvictedOrOom() -> {
                                    view.setMood(SlimeOrbCanvasView.SlimeMood.THINKING)
                                    showPokeSpeechBubble("Reloading model…", params)
                                    sharedOrchestrator.reloadLastModelAsync { res ->
                                        if (res.isSuccess) {
                                            view.triggerHappyBounce()
                                            showPokeSpeechBubble("Model back online!", params)
                                        } else {
                                            view.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
                                            showPokeSpeechBubble("Open Models tab to load.", params)
                                        }
                                        refreshHeaderStatus()
                                    }
                                }
                                else -> when (resolveEffectiveTapMode()) {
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
                            }
                        } else if (moved && !locked) {
                            val (cw, _) = screenSize()
                            val pxKey = if (isLandscape()) KEY_AI_ORB_LAND_X else KEY_AI_ORB_PORT_X
                            val pyKey = if (isLandscape()) KEY_AI_ORB_LAND_Y else KEY_AI_ORB_PORT_Y
                            prefs.edit().putInt(pxKey, params.x).putInt(pyKey, params.y).apply()
                            val nearEdge = params.x <= dp(22f) || params.x >= cw - params.width - dp(22f)
                            if (nearEdge) {
                                view.triggerEdgeSpringBounce(if (abs(lastStepDx) > 2f) lastStepDx else 14f)
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            } else {
                                view.clearDragState(evolutionManager.isSleepyEnvironment())
                            }
                            wakeOrbAndScheduleFade(scheduleFade = true)
                        } else {
                            view.clearDragState(evolutionManager.isSleepyEnvironment())
                            wakeOrbAndScheduleFade(scheduleFade = true)
                        }
                    } else {
                        view.clearDragState(evolutionManager.isSleepyEnvironment())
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
            view.setScreenInteractive(isScreenInteractive)
            applyContextualIdleMood(view)
            refreshInsideSlimeTelemetryAsync()
            wakeOrbAndScheduleFade(scheduleFade = true)
        } catch (_: Exception) {}
    }

    private fun triggerSlimePokeInteraction(view: SlimeOrbCanvasView, anchorParams: WindowManager.LayoutParams?) {
        view.evolutionForm = evolutionManager.getActiveForm()
        view.triggerPokeSquish()
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val unlocked = evolutionManager.recordInteractionXp(1, rateLimitPoke = true)
        if (unlocked != null) {
            view.evolutionForm = evolutionManager.getActiveForm()
            view.triggerHappyBounce()
            showPokeSpeechBubble("✦ Evolved: ${unlocked.shortLabel}!", anchorParams)
            return
        }
        if (evolutionManager.isPokeQuipsEnabled()) {
            showPokeSpeechBubble(evolutionManager.nextPokeQuip(), anchorParams)
        }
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

    private fun wakeOrbAndScheduleFade(scheduleFade: Boolean = true, fromSync: Boolean = false) {
        handler.removeCallbacks(orbAutoFadeRunnable)
        val wasSleeping = isOrbSleeping
        isOrbSleeping = false
        val v = orbView
        if (v != null) {
            evolutionManager.onSessionActiveStart()
            v.evolutionForm = evolutionManager.getActiveForm()
            v.isSleepingTucked = false
            applyContextualIdleMood(v)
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
        if (!fromSync) {
            onOrbUserInteraction?.invoke()
            if (wasSleeping) {
                onOrbSleepStateChanged?.invoke(false)
            }
        }
    }

    private fun applyOrbSleepState(fromSync: Boolean = false) {
        val v = orbView ?: return
        if (toolDockView != null || !prefs.getBoolean(KEY_AI_ORB_AUTO_FADE, DEFAULT_ORB_AUTO_FADE)) return
        val changed = !isOrbSleeping
        isOrbSleeping = true
        // Zero-drain: pause all orb canvas animations immediately and commit elapsedRealtime() active diff
        evolutionManager.onSessionActiveEnd()
        v.isSleepingTucked = true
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
        if (!fromSync && changed) {
            onOrbSleepStateChanged?.invoke(true)
        }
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
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

        val (sw, sh) = screenSize()
        val dockW = min(dp(224f), sw - dp(28f))
        val activeSkin = prefs.getString(KEY_AI_ORB_SKIN, DEFAULT_ORB_SKIN) ?: DEFAULT_ORB_SKIN
        val companionSpec = AgentCompanionRegistry.resolve(activeSkin)

        val dockRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dpF(16f)
                setColor(Color.parseColor(if (isDarkTheme) "#F508080D" else "#FAF8F9FB"))
                setStroke(dp(1.2f), Color.parseColor(if (isDarkTheme) "#558B5CF6" else "#CBD5E1"))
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
            text = companionSpec.dockTitle
            textSize = 11.5f
            setTextColor(Color.parseColor(if (isDarkTheme) "#DDD6FE" else "#7C3AED"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        toolDockTitleView = tvDockTitle
        val btnDockClose = TextView(context).apply {
            text = "✕"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569"))
            setPadding(dp(6f), dp(2f), dp(4f), dp(2f))
            setOnClickListener {
                removeToolDock()
                wakeOrbAndScheduleFade(scheduleFade = true)
            }
        }
        toolDockCloseView = btnDockClose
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

        toolDockPills.clear()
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
                        setColor(Color.parseColor(if (isDarkTheme) "#131520" else "#FFFFFF"))
                        setStroke(dp(1f), Color.parseColor(if (isDarkTheme) item.strokeHex else "#CBD5E1"))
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
                    setTextColor(Color.parseColor(if (isDarkTheme) "#F1F5F9" else "#121318"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                toolDockPills.add(Triple(pill, tvLabel, item.strokeHex))
                pill.addView(tvIcon)
                pill.addView(tvLabel)
                row.addView(pill)
            }
            dockRoot.addView(row)
        }

        // v6.0 Wave 1: Quick-launch editable offline Skill Packs row in Tool Dock
        toolDockPackChips.clear()
        val quickPacks = SkillPackRepository.loadEnabled(prefs).take(3)
        if (quickPacks.isNotEmpty()) {
            val packRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6f) }
            }
            quickPacks.forEachIndexed { pIdx, pack ->
                val chip = TextView(context).apply {
                    text = "${pack.icon} ${pack.name.take(10)}"
                    textSize = 9.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0284C7"))
                    setPadding(dp(5f), dp(5f), dp(5f), dp(5f))
                    background = GradientDrawable().apply {
                        cornerRadius = dpF(8f)
                        setColor(Color.parseColor(if (isDarkTheme) "#111A24" else "#E0F2FE"))
                        setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#4400E5FF" else "#7DD3FC"))
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (pIdx < quickPacks.size - 1) marginEnd = dp(4f)
                    }
                    setOnClickListener {
                        removeToolDock()
                        runSkillPackFromOverlay(pack)
                    }
                }
                toolDockPackChips.add(chip)
                packRow.addView(chip)
            }
            dockRoot.addView(packRow)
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
        toolDockTitleView = null
        toolDockCloseView = null
        toolDockPills.clear()
        toolDockPackChips.clear()
    }

    private fun runSkillPackFromOverlay(pack: SkillPackRepository.SkillPack) {
        val result = SkillPackRepository.executePack(context, prefs, pack)
        orbView?.triggerHappyBounce()
        cardAvatarView?.triggerHappyBounce()
        if (result.requiresScreenRead || !result.followUpPrompt.isNullOrBlank()) {
            openFloatingCard()
            appendMessage(isUser = false, text = "⚡ ${result.summary}", badge = "Skill Pack")
            result.undoSnapshot?.let { showUndoBanner("Skill: ${pack.name}", it) }
            handler.postDelayed({
                if (result.requiresScreenRead) {
                    triggerReadCurrentScreen(result.followUpPrompt ?: "Summarize this screen concisely.")
                } else if (!result.followUpPrompt.isNullOrBlank()) {
                    submitUserPrompt(result.followUpPrompt)
                }
            }, 160L)
        } else {
            Toast.makeText(context, "${pack.icon} ${result.summary}", Toast.LENGTH_SHORT).show()
            if (cardRoot != null && cardRoot?.visibility == View.VISIBLE) {
                appendMessage(isUser = false, text = "⚡ ${result.summary}", badge = "Skill Pack")
                result.undoSnapshot?.let { showUndoBanner("Skill: ${pack.name}", it) }
            }
            wakeOrbAndScheduleFade(scheduleFade = true)
        }
    }

    private fun triggerClipScreenOcrToVault() {
        onRequestHideAllOverlays(true)
        handler.postDelayed({
            ForegroundContextResolver.collectFilteredScreenTextAsync(context.packageName, 16, 120) { uiNodes ->
                captureScreenWithTurboFallback { bmp ->
                    handler.post {
                        onRequestHideAllOverlays(false)
                        if (bmp == null || bmp.isRecycled) {
                            val fallbackText = uiNodes.joinToString("\n").trim()
                            if (fallbackText.isNotBlank()) {
                                saveExtractedTextToClipboardVault("Screen Extract", fallbackText)
                            } else {
                                Toast.makeText(context, "Unable to capture screen text", Toast.LENGTH_SHORT).show()
                            }
                            wakeOrbAndScheduleFade(scheduleFade = true)
                            return@post
                        }
                        extractTextOffline(bmp) { ocr ->
                            try { if (!bmp.isRecycled) bmp.recycle() } catch (_: Exception) {}
                            val combined = ocr.trim().ifBlank { uiNodes.joinToString("\n").trim() }
                            if (combined.isBlank()) {
                                Toast.makeText(context, "No readable text found on screen", Toast.LENGTH_SHORT).show()
                            } else {
                                saveExtractedTextToClipboardVault("Screen Extract", combined)
                            }
                            wakeOrbAndScheduleFade(scheduleFade = true)
                        }
                    }
                }
            }
        }, 120L)
    }

    // Wave 1 Guard #4: Structured Extract & Clip (links, numbers, emails, text) persisted to Clipboard Vault
    private fun saveExtractedTextToClipboardVault(sourceLabel: String, rawText: String) {
        val structured = AsmChatRagStore.extractStructuredClip(rawText)
        val clipPayload = buildString {
            if (structured.links.isNotEmpty()) appendLine("Links: " + structured.links.joinToString(", "))
            if (structured.emails.isNotEmpty()) appendLine("Emails: " + structured.emails.joinToString(", "))
            if (structured.numbers.isNotEmpty()) appendLine("Numbers: " + structured.numbers.joinToString(", "))
            if (isNotEmpty()) appendLine()
            append(rawText)
        }.trim()
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cb?.setPrimaryClip(ClipData.newPlainText("Ferrite Vault Extract", clipPayload))
        ragTelemetryExecutor.execute {
            runCatching { ragStore.saveClipboardVaultEntry(sourceLabel, rawText) }
            handler.post { refreshInsideSlimeTelemetryAsync() }
        }
        Toast.makeText(context, "Saved to Vault · ${structured.summaryLine}", Toast.LENGTH_SHORT).show()
        FeedMemoryCatcher.offerTextFeed(context, sourceLabel, rawText)
    }

    private fun updateOrbAppearance() {
        val form = evolutionManager.getActiveForm()
        val skinVal = prefs.getString(KEY_AI_ORB_SKIN, DEFAULT_ORB_SKIN) ?: DEFAULT_ORB_SKIN
        val modeVal = prefs.getString(KEY_AI_ORB_COLOR_MODE, DEFAULT_ORB_COLOR_MODE) ?: DEFAULT_ORB_COLOR_MODE
        val animVal = prefs.getBoolean(KEY_AI_ORB_ANIM_AWAKE, DEFAULT_ORB_ANIM_AWAKE)
        val reactVal = prefs.getString(KEY_AI_ORB_REACTIVITY, DEFAULT_ORB_REACTIVITY) ?: DEFAULT_ORB_REACTIVITY
        val accentVal = parseColorSafe(prefs.getString(KEY_AI_ORB_COLOR, DEFAULT_ORB_COLOR), Color.parseColor("#38BDF8"))
        val alphaVal = prefs.getInt(KEY_AI_ORB_OPACITY, DEFAULT_ORB_OPACITY).coerceIn(25, 100) / 100f

        cardAvatarView?.let { av ->
            av.skin = skinVal
            av.colorMode = modeVal
            av.animateWhileAwake = animVal
            av.reactivity = reactVal
            av.evolutionForm = form
            av.accentColor = accentVal
            av.invalidate()
        }

        val v = orbView ?: return
        val p = orbParams ?: return
        val sizePx = dp(prefs.getInt(KEY_AI_ORB_SIZE_DP, DEFAULT_ORB_SIZE_DP).coerceIn(40, 60).toFloat())
        v.skin = skinVal
        v.colorMode = modeVal
        v.animateWhileAwake = animVal
        v.reactivity = reactVal
        v.evolutionForm = form
        v.accentColor = accentVal
        v.alpha = alphaVal
        v.invalidate()
        p.width = sizePx
        p.height = sizePx
        try { windowManager.updateViewLayout(v, p) } catch (_: Exception) {}
        wakeOrbAndScheduleFade(scheduleFade = true)
    }

    private fun removeOrbOnly() {
        handler.removeCallbacks(orbAutoFadeRunnable)
        removeToolDock()
        dismissPokeSpeechBubble()
        orbView?.let {
            try {
                it.isSleepingTucked = true
                it.animate().cancel()
                if (it.isAttachedToWindow) windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        orbView = null
        orbParams = null
    }

    private fun openFloatingCard() {
        removeToolDock()
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        if (cardRoot != null) {
            orbView?.setScreenInteractive(false)
            cardRoot?.visibility = View.VISIBLE
            cardAvatarView?.setScreenInteractive(isScreenInteractive)
            applyThemePalette(isDarkTheme)
            refreshHeaderStatus()
            refreshInsideSlimeTelemetryAsync()
            return
        }
        removeOrbOnly()

        val (sw, sh) = screenSize()
        val cardW = min(dp(324f), sw - dp(20f))
        val maxBodyH = (sh * 0.58f).roundToInt().coerceIn(dp(220f), dp(520f))

        val root = BackInterceptCardLayout(
            ctx = context,
            onBack = { closeFloatingCard(restoreOrb = true) },
            onWindowFocusGained = { handleFloatingCardFocusGained() }
        ).apply {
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
            softInputMode = FerritePlatformCompat.overlaySoftInputModeCompat()
        }

        // 1. Draggable Two-Row Top Header (v6.1: Row 1 = Avatar + Title/Status + Minimize; Row 2 = Horizontal Action Pills)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4f), dp(2f), dp(2f), dp(6f))
        }
        val headerTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Interactive 36dp Slime Avatar in card header (tap = zero-LLM Poke squish; rub = tactile pet reaction)
        val avatarTouchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        var avDownX = 0f
        var avDownY = 0f
        var avPetting = false
        var avLastHapticMs = 0L
        val avatar = SlimeOrbCanvasView(context).apply {
            skin = prefs.getString(KEY_AI_ORB_SKIN, DEFAULT_ORB_SKIN) ?: DEFAULT_ORB_SKIN
            colorMode = prefs.getString(KEY_AI_ORB_COLOR_MODE, DEFAULT_ORB_COLOR_MODE) ?: DEFAULT_ORB_COLOR_MODE
            animateWhileAwake = prefs.getBoolean(KEY_AI_ORB_ANIM_AWAKE, DEFAULT_ORB_ANIM_AWAKE)
            reactivity = prefs.getString(KEY_AI_ORB_REACTIVITY, DEFAULT_ORB_REACTIVITY) ?: DEFAULT_ORB_REACTIVITY
            evolutionForm = evolutionManager.getActiveForm()
            accentColor = parseColorSafe(prefs.getString(KEY_AI_ORB_COLOR, DEFAULT_ORB_COLOR), Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f)).apply { marginEnd = dp(6f) }
            setOnTouchListener { v, ev ->
                val self = v as SlimeOrbCanvasView
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        avDownX = ev.x
                        avDownY = ev.y
                        avPetting = false
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.x - avDownX
                        val dy = ev.y - avDownY
                        if (!avPetting && hypot(dx.toDouble(), dy.toDouble()) > avatarTouchSlop * 0.55) {
                            avPetting = true
                        }
                        if (avPetting && v.width > 0 && v.height > 0) {
                            val nx = (((ev.x / v.width.toFloat()) - 0.5f) * 2f).coerceIn(-1f, 1f)
                            val ny = (((ev.y / v.height.toFloat()) - 0.5f) * 2f).coerceIn(-1f, 1f)
                            self.onPetTouch(nx, ny, true)
                            val now = SystemClock.uptimeMillis()
                            if (now - avLastHapticMs >= 145L) {
                                avLastHapticMs = now
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        if (avPetting) {
                            self.onPetTouch(0f, 0f, false)
                            avPetting = false
                        } else {
                            triggerSlimePokeInteraction(self, cardParams)
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        self.onPetTouch(0f, 0f, false)
                        avPetting = false
                        true
                    }
                    else -> false
                }
            }
        }
        cardAvatarView = avatar
        avatar.setScreenInteractive(isScreenInteractive)
        applyContextualIdleMood(avatar)
        headerTopRow.addView(avatar)

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }
        val tvTitle = TextView(context).apply {
            text = "✦ Ferrite Slime"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        cardTitleView = tvTitle
        val tvStatus = TextView(context).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#38BDF8"))
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusBadgeView = tvStatus
        titleCol.addView(tvTitle)
        titleCol.addView(tvStatus)

        val btnCircleAgain = TextView(context).apply {
            text = "Circle"
            textSize = 10.5f
            setSingleLine(true)
            setTextColor(Color.parseColor("#DDD6FE"))
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#337C3AED"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
            setOnClickListener { startCircleToSearchFlow() }
        }

        val btnUnload = TextView(context).apply {
            text = "Free RAM"
            textSize = 10.5f
            setSingleLine(true)
            setTextColor(Color.parseColor("#FBBF24"))
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#26F59E0B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
            setOnClickListener {
                unloadModelRam(showFeedback = true)
            }
        }
        unloadBtnView = btnUnload

        val btnClear = TextView(context).apply {
            text = "Clear"
            textSize = 10.5f
            setSingleLine(true)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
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
                clearReactConfirmBanner(invokeDeny = true)
                renderVisualHeroUi()
                renderChatMessages()
                // v6.1: Clear ONLY the dedicated Floating Agent session, never touching Full Chat sessions
                ragTelemetryExecutor.execute {
                    runCatching { ragStore.clearSessionMessages(AsmChatRagStore.FLOATING_AGENT_SESSION_ID) }
                }
            }
        }

        val btnContinueChat = TextView(context).apply {
            text = "Full Chat ↗"
            textSize = 10.5f
            setSingleLine(true)
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#2200E5FF"))
                setStroke(dp(1f), Color.parseColor("#4D00E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6f) }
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

        btnCircleAgainView = btnCircleAgain
        btnClearView = btnClear
        btnContinueChatView = btnContinueChat
        btnMinimizeView = btnMinimize
        headerTopRow.addView(titleCol)
        headerTopRow.addView(btnMinimize)

        val headerActionsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f) }
        }
        val headerActionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerActionsRow.addView(btnContinueChat)
        headerActionsRow.addView(btnCircleAgain)
        headerActionsRow.addView(btnUnload)
        headerActionsRow.addView(btnClear)
        headerActionsScroll.addView(headerActionsRow)

        header.addView(headerTopRow)
        header.addView(headerActionsScroll)

        // Drag card by Row 1 header (so horizontal scrolling of Row 2 pills never fights drag)
        var dragDownX = 0f
        var dragDownY = 0f
        var dragOrigX = 0
        var dragOrigY = 0
        headerTopRow.setOnTouchListener { _, ev ->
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

        // 1a. v5.8 "Inside Slime" Compact Status Strip + Inline 3-Memory Recall Drawer
        val insideStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9f), dp(5f), dp(6f), dp(5f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(11f)
                setColor(Color.parseColor("#16161D"))
                setStroke(dp(1f), Color.parseColor("#2A2A38"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5f) }
        }
        val tvInsideSlime = TextView(context).apply {
            text = "Brain: Empty · Mem: 0 · Facts: 0"
            textSize = 9.8f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#CBD5E1"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRecall = TextView(context).apply {
            text = "Recall ▾"
            textSize = 9.8f
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#1E00E5FF"))
                setStroke(dp(1f), Color.parseColor("#4400E5FF"))
            }
            setOnClickListener {
                isRecallDrawerExpanded = !isRecallDrawerExpanded
                renderRecallDrawerRows()
                updateInsideSlimeStripUi()
                if (isRecallDrawerExpanded) {
                    refreshInsideSlimeTelemetryAsync()
                }
            }
        }
        insideSlimeStripView = insideStrip
        insideSlimeTextView = tvInsideSlime
        btnInsideSlimeRecall = btnRecall
        insideStrip.addView(tvInsideSlime)
        insideStrip.addView(btnRecall)
        root.addView(insideStrip)

        val recallDrawer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(6f), dp(5f), dp(6f), dp(5f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(11f)
                setColor(Color.parseColor("#0D0D14"))
                setStroke(dp(1f), Color.parseColor("#242434"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        recallDrawerView = recallDrawer
        root.addView(recallDrawer)

        // Wave 1 Guard #2: Focus-gated zero-toast Clipboard Nudge & Proactive Hardware Suggestion Strip
        val nudgeStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(11f)
                setColor(Color.parseColor("#131722"))
                setStroke(dp(1f), Color.parseColor("#5500E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        clipboardNudgeStripView = nudgeStrip
        root.addView(nudgeStrip)

        // Wave 2 Guard #2 + v6.1 Safety: High-Visibility ReAct Confirmation Card with monotonic 90s countdown pill
        val confirmBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(11f)
                setColor(Color.parseColor("#1B140C"))
                setStroke(dp(1.2f), Color.parseColor("#FBBF24"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val confirmHdrRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5f) }
        }
        val tvConfirmTitle = TextView(context).apply {
            text = "⚠ Action Confirmation"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FBBF24"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvConfirmCountdown = TextView(context).apply {
            text = "Auto-declines in 90s"
            textSize = 9.8f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(Color.parseColor("#FBBF24"))
            setPadding(dp(7f), dp(2f), dp(7f), dp(2f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(99f)
                setColor(Color.parseColor("#2A1D0E"))
                setStroke(dp(1f), Color.parseColor("#FBBF24"))
            }
        }
        confirmHdrRow.addView(tvConfirmTitle)
        confirmHdrRow.addView(tvConfirmCountdown)

        val tvConfirm = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F2F2F5"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7f) }
        }
        val confirmBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnAllow = TextView(context).apply {
            text = "✓ Allow"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#041218"))
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#00E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6f)
            }
        }
        val btnDeny = TextView(context).apply {
            text = "✕ Cancel"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#262635"))
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        confirmBtnRow.addView(btnAllow)
        confirmBtnRow.addView(btnDeny)
        confirmBanner.addView(confirmHdrRow)
        confirmBanner.addView(tvConfirm)
        confirmBanner.addView(confirmBtnRow)
        reactConfirmBannerView = confirmBanner
        reactConfirmTitleView = tvConfirmTitle
        reactConfirmCountdownView = tvConfirmCountdown
        reactConfirmTextView = tvConfirm
        reactConfirmAllowBtn = btnAllow
        reactConfirmDenyBtn = btnDeny
        root.addView(confirmBanner)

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
        val btnToggleWebLens = TextView(context).apply {
            text = "Web Lens ▸"
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(9f)
                setColor(Color.parseColor("#131520"))
                setStroke(dp(1f), Color.parseColor("#2A2E3F"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5f) }
            setOnClickListener {
                isWebLensFallbackExpanded = !isWebLensFallbackExpanded
                renderVisualHeroUi()
            }
        }
        val btnVerifyLens = TextView(context).apply {
            text = "Live Lens"
            textSize = 10f
            visibility = View.GONE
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
            visibility = View.GONE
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
        btnToggleWebLensView = btnToggleWebLens
        heroActionRow.addView(btnExpandInfo)
        heroActionRow.addView(btnToggleWebLens)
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
        relatedImagesHeadingView = relHeading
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
        contextDetachBtnView = btnDetach
        ctxBar.addView(ctxThumb)
        ctxBar.addView(ctxLabel)
        ctxBar.addView(btnDetach)
        contextBarView = ctxBar
        contextThumbView = ctxThumb
        contextLabelView = ctxLabel
        bodyCol.addView(ctxBar)

        // 2b. Tier-0 / Tool Action 5-Second Undo Banner
        val undoBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(9f), dp(6f), dp(9f), dp(6f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(Color.parseColor("#1A00E5FF"))
                setStroke(dp(1f), Color.parseColor("#6600E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6f) }
        }
        val undoText = TextView(context).apply {
            textSize = 10.5f
            setTextColor(Color.parseColor("#E0F2FE"))
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val undoBtn = TextView(context).apply {
            text = "Undo"
            textSize = 10.5f
            setTextColor(Color.parseColor("#000000"))
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
            background = GradientDrawable().apply {
                cornerRadius = dpF(8f)
                setColor(Color.parseColor("#00E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6f) }
        }
        undoBanner.addView(undoText)
        undoBanner.addView(undoBtn)
        undoBannerView = undoBanner
        undoBannerTextView = undoText
        undoBannerBtnView = undoBtn
        bodyCol.addView(undoBanner)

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
        btnSafetyCancelView = btnSafetyCancel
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

        // 5. Context-Aware Dynamic 3 Quick Chips (ForegroundContextResolver)
        val fgCtx = ForegroundContextResolver.resolveForCurrentForeground(context.packageName)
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
        fgCtx.chips.forEach { spec ->
            val chip = TextView(context).apply {
                text = spec.label
                textSize = 10.5f
                setTextColor(Color.parseColor("#E2E8F0"))
                setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(10f)
                    setColor(Color.parseColor("#131520"))
                    setStroke(dp(1f), Color.parseColor("#4D00E5FF"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6f) }
                setOnClickListener {
                    when (spec.actionKind) {
                        "tier0" -> submitUserPrompt(spec.prompt)
                        "screen_prompt" -> triggerReadCurrentScreen(autoPrompt = spec.prompt)
                        "save_rag" -> {
                            ForegroundContextResolver.collectFilteredScreenTextAsync(context.packageName, 16, 120) { lines ->
                                val body = lines.joinToString("\n").trim()
                                if (body.isBlank()) {
                                    Toast.makeText(context, "No readable screen text found", Toast.LENGTH_SHORT).show()
                                } else {
                                    FeedMemoryCatcher.ingestTextAndNotify(context, "Screen Note", body)
                                }
                            }
                        }
                        "circle_search" -> startCircleToSearchFlow()
                        "screen_ocr" -> triggerClipScreenOcrToVault()
                        "focus_input" -> inputField?.requestFocus()
                    }
                }
            }
            chipRow.addView(chip)
        }
        cardChipRowView = chipRow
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
        cardInputRowView = inputRow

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
            registerCardBackApi33(root)
            applyThemePalette(isDarkTheme)
            root.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(190L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            evolutionManager.onSessionActiveStart()
            refreshHeaderStatus()
            refreshInsideSlimeTelemetryAsync()
            renderVisualHeroUi()
            updateContextBarUi()
            if (messages.isEmpty() && !isVisualLoading && latestVisualResult == null) {
                loadPersistedFloatingMessagesIfNeeded(showGreetingIfEmpty = true)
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

    private fun registerCardBackApi33(view: View) {
        unregisterCardBackApi33(view)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val dispatcher = view.findOnBackInvokedDispatcher() ?: return@runCatching
                val cb = android.window.OnBackInvokedCallback { closeFloatingCard(restoreOrb = true) }
                dispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
                cardBackCbRef = cb
            }
        }
    }

    private fun unregisterCardBackApi33(view: View?) {
        val cb = cardBackCbRef ?: return
        cardBackCbRef = null
        if (view != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                (cb as? android.window.OnBackInvokedCallback)?.let {
                    view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(it)
                }
            }
        }
    }

    private fun closeFloatingCard(restoreOrb: Boolean) {
        stopLoadingPulse()
        hideUndoBanner()
        dismissPokeSpeechBubble()
        evolutionManager.onSessionActiveEnd()
        visualSessionSeq++
        lensClient.cancelActiveSearch()
        isLiveLensExpanded = false
        isWebLensFallbackExpanded = false
        isOcrExpanded = false
        isVisualLoading = false
        lensClient.setLiveLensVisible(false)
        stopVoiceRecognition()
        stopSpeakingTts()
        hideKeyboard()
        cardAvatarView?.onPetTouch(0f, 0f, false)
        cardAvatarView?.setScreenInteractive(false)
        cardRoot?.let {
            unregisterCardBackApi33(it)
            try {
                it.animate().cancel()
                if (it.isAttachedToWindow) windowManager.removeView(it)
            } catch (_: Exception) {}
        }
        cardRoot = null
        cardParams = null
        cardAvatarView = null
        cardTitleView = null
        btnContinueChatView = null
        btnCircleAgainView = null
        btnClearView = null
        btnMinimizeView = null
        cardChipRowView = null
        cardInputRowView = null
        btnSafetyCancelView = null
        contextDetachBtnView = null
        relatedImagesHeadingView = null
        insideSlimeStripView = null
        insideSlimeTextView = null
        btnInsideSlimeRecall = null
        recallDrawerView = null
        clipboardNudgeStripView = null
        reactConfirmBannerView = null
        reactConfirmTitleView = null
        reactConfirmCountdownView = null
        reactConfirmTextView = null
        reactConfirmAllowBtn = null
        reactConfirmDenyBtn = null
        cancelActiveOrbInference()
        isRecallDrawerExpanded = false
        bodyScrollView = null
        chatContainer = null
        statusBadgeView = null
        unloadBtnView = null
        contextBarView = null
        contextThumbView = null
        contextLabelView = null
        undoBannerView = null
        undoBannerTextView = null
        undoBannerBtnView = null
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
        btnToggleWebLensView = null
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

    private fun getOrchestratorStatusBadge(): String {
        val snap = sharedOrchestrator.getSnapshot()
        val engTag = when (snap.activeEngineRoute) {
            EngineRoute.LITERT_CHAT -> "LiteRT"
            EngineRoute.LLAMACPP_GGUF -> "GGUF"
            else -> "Offline"
        }
        return when {
            sharedOrchestrator.isModelLoaded() && snap.hasNativeAudio -> "$engTag · Vision+Audio · ${snap.activeModelName ?: "Model"}"
            sharedOrchestrator.isModelLoaded() && snap.hasVision -> "$engTag · Vision · ${snap.activeModelName ?: "Model"}"
            sharedOrchestrator.isModelLoaded() -> "$engTag · ${snap.activeModelName ?: "Model"}"
            modelManager.hasActiveModelFile() -> "Local Ready (Idle)"
            else -> "Tier-0 Fast-Path"
        }
    }

    private fun refreshHeaderStatus() {
        val formLabel = evolutionManager.getActiveForm().shortLabel
        val badge = getOrchestratorStatusBadge()
        statusBadgeView?.text = "$formLabel · $badge"
        unloadBtnView?.visibility = if (sharedOrchestrator.isModelLoaded()) View.VISIBLE else View.GONE
        syncSlimeBrainState(orbView)
        syncSlimeBrainState(cardAvatarView)
        updateInsideSlimeStripUi()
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
        // v6.1: Avoid duplicating the cropped thumbnail/word strip while Visual Hero Card is active
        if ((isVisualLoading || latestVisualResult != null) && hasCrop) {
            bar.visibility = View.GONE
            return
        }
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

    private fun showSafetyBanner(actions: List<PlannedAction>) {
        pendingSafetyActions = actions
        val desc = actions.joinToString(" → ") { it.summary }
        safetyTextView?.text = "Safety check: Confirm sensitive action?\n$desc"
        safetyBannerView?.visibility = View.VISIBLE
    }

    private fun appendMessage(isUser: Boolean, text: String, badge: String? = null): ChatEntry {
        val entry = ChatEntry(isUser = isUser, text = text, badge = badge)
        messages.add(entry)
        if (messages.size > 40) {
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
                        setColor(Color.parseColor(if (isDarkTheme) "#3B2473" else "#EDE9FE"))
                        setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#668B5CF6" else "#C4B5FD"))
                    } else {
                        setColor(Color.parseColor(if (isDarkTheme) "#131B2E" else "#FFFFFF"))
                        setStroke(dp(1f), Color.parseColor(if (isDarkTheme) "#2638BDF8" else "#CBD5E1"))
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
                    setTextColor(Color.parseColor(if (isDarkTheme) "#38BDF8" else "#0284C7"))
                }
                bubble.addView(tvBadge)
            }
            val tvBody = TextView(context).apply {
                text = msg.text
                textSize = 11.5f
                setTextColor(Color.parseColor(if (isDarkTheme) "#F1F5F9" else "#121318"))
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

    // Wave 1 Guard #2: Called ONLY after BackInterceptCardLayout gains window focus (onWindowFocusChanged(true))
    private fun handleFloatingCardFocusGained() {
        val strip = clipboardNudgeStripView ?: return
        val nudge = salienceSensor.inspectClipboardOnWindowFocus(context, prefs)
        if (nudge != null) {
            strip.removeAllViews()
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6f)
                }
            }
            val tvBadge = TextView(context).apply {
                text = nudge.badge
                textSize = 9.5f
                setTextColor(Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0284C7"))
            }
            val tvPrev = TextView(context).apply {
                text = nudge.preview
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(if (isDarkTheme) "#F1F5F9" else "#121318"))
            }
            textCol.addView(tvBadge)
            textCol.addView(tvPrev)

            val btnAct = TextView(context).apply {
                text = nudge.primaryActionLabel
                textSize = 9.8f
                setTextColor(Color.parseColor(if (isDarkTheme) "#041218" else "#FFFFFF"))
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(8f)
                    setColor(Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0284C7"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4f) }
                setOnClickListener {
                    strip.visibility = View.GONE
                    when (nudge.kind) {
                        SlimeSalienceSensor.ClipboardNudgeKind.MATH -> {
                            val ans = nudge.mathAnswer.orEmpty()
                            if (ans.isNotBlank()) {
                                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cb?.setPrimaryClip(ClipData.newPlainText("Math Answer", ans))
                                Toast.makeText(context, "Copied $ans", Toast.LENGTH_SHORT).show()
                            }
                        }
                        SlimeSalienceSensor.ClipboardNudgeKind.URL,
                        SlimeSalienceSensor.ClipboardNudgeKind.STRUCTURED -> {
                            saveExtractedTextToClipboardVault("Clipboard Nudge", nudge.rawText)
                        }
                        SlimeSalienceSensor.ClipboardNudgeKind.LONG_TEXT -> {
                            submitUserPrompt(nudge.suggestedPrompt)
                        }
                    }
                }
            }
            val btnDismiss = TextView(context).apply {
                text = "✕"
                textSize = 10.5f
                setTextColor(Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569"))
                setPadding(dp(5f), dp(3f), dp(4f), dp(3f))
                setOnClickListener { strip.visibility = View.GONE }
            }
            strip.addView(textCol)
            strip.addView(btnAct)
            strip.addView(btnDismiss)
            strip.visibility = View.VISIBLE
            return
        }

        // Proactive Hardware Suggestion (low battery / warm phone -> dismissible Extra Dim chip)
        val hw = salienceSensor.evaluateHardwareState(context, prefs)
        val suggestion = hw.suggestionText
        if (suggestion != null && !prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)) {
            strip.removeAllViews()
            val tvHint = TextView(context).apply {
                text = suggestion
                textSize = 10f
                setTextColor(Color.parseColor("#FDE68A"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6f)
                }
            }
            val btnDim = TextView(context).apply {
                text = "Extra Dim"
                textSize = 9.8f
                setTextColor(Color.parseColor("#041218"))
                setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
                background = GradientDrawable().apply {
                    cornerRadius = dpF(8f)
                    setColor(Color.parseColor("#F59E0B"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4f) }
                setOnClickListener {
                    strip.visibility = View.GONE
                    prefs.edit().putBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, true).apply()
                    Toast.makeText(context, "Extra Dim enabled", Toast.LENGTH_SHORT).show()
                }
            }
            val btnDismiss = TextView(context).apply {
                text = "✕"
                textSize = 10.5f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(5f), dp(3f), dp(4f), dp(3f))
                setOnClickListener { strip.visibility = View.GONE }
            }
            strip.addView(tvHint)
            strip.addView(btnDim)
            strip.addView(btnDismiss)
            strip.visibility = View.VISIBLE
        }
    }

    private fun clearReactConfirmBanner(invokeDeny: Boolean = false) {
        reactConfirmTimeoutRunnable?.let { handler.removeCallbacks(it) }
        reactConfirmTimeoutRunnable = null
        reactConfirmBannerView?.visibility = View.GONE
        val cb = pendingReactConfirmCallback
        pendingReactConfirmCallback = null
        if (reactConfirmResolved.compareAndSet(false, true) && invokeDeny) {
            runCatching { cb?.invoke(false) }
        }
    }

    private fun cancelActiveOrbInference() {
        orbPromptSeq.incrementAndGet()
        isAutoLoadingOrbModel.set(false)
        agentToolEngine.cancel()
        clearReactConfirmBanner(invokeDeny = true)
        voiceLoopController.stopAll()
        sharedOrchestrator.cancelGeneration()
        isRunningInference = false
    }

    private fun showReactConfirmCard(call: AgentToolCall, onRespond: (Boolean) -> Unit) {
        val banner = reactConfirmBannerView ?: run {
            onRespond(false)
            return
        }
        clearReactConfirmBanner(invokeDeny = true)
        reactConfirmResolved.set(false)
        pendingReactConfirmCallback = onRespond
        reactConfirmTextView?.text = call.summary
        reactConfirmAllowBtn?.apply {
            isEnabled = true
            alpha = 1f
        }
        reactConfirmDenyBtn?.apply {
            isEnabled = true
            alpha = 1f
        }

        fun resolveCard(approved: Boolean, isCancel: Boolean = false, isTimeout: Boolean = false) {
            // Immediately disable buttons on first tap to prevent double-triggers
            reactConfirmAllowBtn?.apply { isEnabled = false; alpha = 0.45f }
            reactConfirmDenyBtn?.apply { isEnabled = false; alpha = 0.45f }
            if (!reactConfirmResolved.compareAndSet(false, true)) return
            reactConfirmTimeoutRunnable?.let { handler.removeCallbacks(it) }
            reactConfirmTimeoutRunnable = null
            val cb = pendingReactConfirmCallback
            pendingReactConfirmCallback = null
            banner.visibility = View.GONE
            runCatching { cb?.invoke(approved) }
            if (isCancel) {
                statusBadgeView?.text = "Cancelled by user"
                appendMessage(isUser = false, text = "Cancelled by user.", badge = "Safety")
                val sid = ensureSharedOrbSession()
                ragTelemetryExecutor.execute {
                    runCatching { ragStore.appendMessage(sid, "assistant", "Cancelled by user.", "Safety") }
                }
            } else if (isTimeout) {
                val msg = "⏱ Confirmation timed out after 90s (auto-declined)"
                statusBadgeView?.text = msg
                appendMessage(isUser = false, text = msg, badge = "Timeout")
                val sid = ensureSharedOrbSession()
                ragTelemetryExecutor.execute {
                    runCatching { ragStore.appendMessage(sid, "assistant", msg, "Timeout") }
                }
            }
        }

        reactConfirmAllowBtn?.setOnClickListener { resolveCard(approved = true) }
        reactConfirmDenyBtn?.setOnClickListener { resolveCard(approved = false, isCancel = true) }
        banner.visibility = View.VISIBLE

        val deadlineElapsedMs = SystemClock.elapsedRealtime() + AgentToolEngine.CONFIRM_TIMEOUT_MS
        val ticker = object : Runnable {
            override fun run() {
                if (isDestroyed || reactConfirmResolved.get()) return
                val remainingMs = deadlineElapsedMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) {
                    resolveCard(approved = false, isTimeout = true)
                    return
                }
                val sec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
                reactConfirmCountdownView?.text = "Auto-declines in ${sec}s"
                if (sec <= 15L) {
                    val urgentColor = Color.parseColor(if (isDarkTheme) "#EF4444" else "#DC2626")
                    reactConfirmCountdownView?.setTextColor(urgentColor)
                    reactConfirmCountdownView?.background = GradientDrawable().apply {
                        cornerRadius = dpF(99f)
                        setColor(Color.parseColor(if (isDarkTheme) "#2B1114" else "#FEE2E2"))
                        setStroke(dp(1f), urgentColor)
                    }
                }
                handler.postDelayed(this, 500L)
            }
        }
        reactConfirmTimeoutRunnable = ticker
        handler.post(ticker)
    }

    /**
     * Wave 2 Guard #1: Temporarily hides the floating card (~150ms) before dispatching taps/text
     * so our own floating window never intercepts its own Accessibility gesture, then restores it cleanly.
     * Executes actionAfterHide() strictly OFF the main UI thread so Accessibility traversal never triggers ANR.
     */
    private fun hideOverlayBrieflyForGesture(actionAfterHide: () -> Boolean): Boolean {
        val wasVisibleRef = AtomicBoolean(false)
        val hideLatch = CountDownLatch(1)
        handler.post {
            val root = cardRoot
            val vis = root != null && root.visibility == View.VISIBLE
            wasVisibleRef.set(vis)
            if (vis) {
                root?.visibility = View.INVISIBLE
            }
            hideLatch.countDown()
        }
        runCatching { hideLatch.await(1L, TimeUnit.SECONDS) }
        val pauseLatch = CountDownLatch(1)
        handler.postDelayed({ pauseLatch.countDown() }, 150L)
        runCatching { pauseLatch.await(300L, TimeUnit.MILLISECONDS) }

        val ok = runCatching { actionAfterHide() }.getOrDefault(false)

        val restoreLatch = CountDownLatch(1)
        handler.postDelayed({
            if (wasVisibleRef.get() && !isDestroyed) {
                cardRoot?.visibility = View.VISIBLE
            }
            restoreLatch.countDown()
        }, 140L)
        runCatching { restoreLatch.await(1L, TimeUnit.SECONDS) }
        return ok
    }

    private fun handleSendOrStopClick() {
        if (isRunningInference || isAutoLoadingOrbModel.get() || pendingReactConfirmCallback != null) {
            // Wave 2 Guard #2 + v6.1: Immediate [Stop Agent] cancellation including pending confirmation latch
            val hadConfirm = pendingReactConfirmCallback != null
            cancelActiveOrbInference()
            applyContextualIdleMood(orbView)
            applyContextualIdleMood(cardAvatarView)
            updateSendButtonState()
            if (hadConfirm) {
                statusBadgeView?.text = "Cancelled by user"
                appendMessage(isUser = false, text = "Cancelled by user.", badge = "Safety")
            } else {
                refreshHeaderStatus()
            }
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
        sendButton?.contentDescription = if (isRunningInference) "Stop Agent" else "Send"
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
            val fgPkg = FloatingAccessibilityService.getForegroundPackageName()
            ForegroundContextResolver.collectFilteredScreenTextAsync(context.packageName, 16, 120) { uiNodes ->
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
                        isWebLensFallbackExpanded = false
                        isLiveLensExpanded = false
                        messages.removeAll { it.badge == "AI Search Orb" }

                        openFloatingCard()
                        renderVisualHeroUi()
                        renderChatMessages()

                        extractTextOffline(croppedBmp) { ocr ->
                            if (reqSeq != visualSessionSeq) return@extractTextOffline
                            attachedOcrText = ocr
                            updateContextBarUi()
                            renderVisualHeroUi()

                            val provider = prefs.getString(KEY_SEARCH_PROVIDER, DEFAULT_SEARCH_PROVIDER) ?: DEFAULT_SEARCH_PROVIDER
                            if (provider == PROVIDER_GOOGLE_LENS) {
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
                            } else {
                                val offlinePrompt = optionalPrompt.ifBlank { "Explain what is in this cropped area clearly and concisely." }
                                val visualRunSeq = orbPromptSeq.incrementAndGet()
                                generateViaOrchestrator(
                                    expectedSeq = visualRunSeq,
                                    userPrompt = offlinePrompt,
                                    screenOcrText = ocr,
                                    uiNodes = uiNodes,
                                    foregroundPkg = fgPkg,
                                    attachedBitmap = croppedBmp,
                                    enableTools = false,
                                    enableThinking = false,
                                    onTokenChunk = {},
                                    onComplete = { finalText ->
                                        if (isDestroyed || reqSeq != visualSessionSeq || orbPromptSeq.get() != visualRunSeq) return@generateViaOrchestrator
                                        isVisualLoading = false
                                        val cleanFull = AgentToolParser.sanitizeDisplayOutput(finalText)
                                        val resolvedFull = when {
                                            cleanFull.isNotBlank() -> cleanFull
                                            ocr.isNotBlank() -> "Detected text: ${ocr.take(220)}"
                                            else -> "Could not generate an offline explanation. Tap Web Lens ▸ to search online."
                                        }
                                        val shortText = resolvedFull
                                            .lineSequence()
                                            .map { it.trim() }
                                            .filter { it.isNotBlank() }
                                            .take(3)
                                            .joinToString(" ")
                                            .take(220)
                                        latestVisualResult = GoogleLensSearchClient.VisualSearchResult(
                                            shortSummary = shortText,
                                            fullInfo = resolvedFull,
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
            updateContextBarUi()
            return
        }
        hero.visibility = View.VISIBLE
        updateContextBarUi()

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
            val provider = prefs.getString(KEY_SEARCH_PROVIDER, DEFAULT_SEARCH_PROVIDER) ?: DEFAULT_SEARCH_PROVIDER
            visualModeBadgeView?.text = if (provider == PROVIDER_GOOGLE_LENS) {
                "Searching Web Lens Fallback…"
            } else {
                "Analyzing Offline with Local Vision/OCR…"
            }
            visualSummaryView?.text = "Generating concise summary…"
            startLoadingPulse()
            btnSpeakSummaryView?.visibility = View.GONE
            btnExpandInfoView?.visibility = View.GONE
            btnToggleWebLensView?.visibility = View.GONE
            btnVerifyLensView?.visibility = View.GONE
            btnReparseLensView?.visibility = View.GONE
            btnOpenLensAppView?.visibility = View.GONE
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

            // Optional Web Lens fallback controls stay collapsed behind a subtle toggle unless opened
            val hasLiveUrl = res.liveLensUrl.startsWith("http")
            btnToggleWebLensView?.visibility = View.VISIBLE
            btnToggleWebLensView?.text = if (isWebLensFallbackExpanded) "Web Lens ▾" else "Web Lens ▸"
            btnOpenLensAppView?.visibility = if (isWebLensFallbackExpanded) View.VISIBLE else View.GONE
            btnVerifyLensView?.visibility = if (isWebLensFallbackExpanded && hasLiveUrl) View.VISIBLE else View.GONE
            btnVerifyLensView?.text = when {
                isLiveLensExpanded -> "Hide Lens"
                res.needsVerification -> "Verify Once"
                else -> "Live Lens"
            }
            btnReparseLensView?.visibility = if (isWebLensFallbackExpanded && isLiveLensExpanded && hasLiveUrl) View.VISIBLE else View.GONE
            updateWebViewHostLayout(expanded = isWebLensFallbackExpanded && isLiveLensExpanded && hasLiveUrl, liveUrl = res.liveLensUrl)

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
        val clean = AgentToolParser.sanitizeDisplayOutput(text)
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
            val fgPkg = resolveForegroundPkgWithTurbo()
            ForegroundContextResolver.collectFilteredScreenTextAsync(context.packageName, 16, 120) { uiNodes ->
                captureScreenWithTurboFallback { bmp ->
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
                        extractTextOffline(storedBmp) { ocr ->
                            attachedOcrText = ocr
                            updateContextBarUi()
                            if (autoPrompt != null) {
                                submitUserPrompt(autoPrompt)
                            }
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
            val fgPkg = FloatingAccessibilityService.getForegroundPackageName()
            ForegroundContextResolver.collectFilteredScreenTextAsync(context.packageName, 16, 120) { uiNodes ->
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
                        isWebLensFallbackExpanded = false
                        isLiveLensExpanded = false
                        messages.removeAll { it.badge == "AI Search Orb" }
                        renderChatMessages()
                        updateContextBarUi()
                        extractTextOffline(croppedBmp) { ocr ->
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
            }
        }, 120L)
    }

    private fun submitUserPrompt(prompt: String) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isBlank() || isRunningInference || isAutoLoadingOrbModel.get()) return
        if (isVisualLoading && cleanPrompt.equals(lastVisualPrompt, ignoreCase = true)) return

        messages.removeAll { it.badge == "AI Search Orb" }
        val lastMsg = messages.lastOrNull()
        if (lastMsg == null || !lastMsg.isUser || !lastMsg.text.equals(cleanPrompt, ignoreCase = true)) {
            appendMessage(isUser = true, text = cleanPrompt)
        } else {
            renderChatMessages(scrollToBottom = true)
        }

        // 0. v6.0 Wave 1: Editable Skill Packs slash/keyword command fast-path (/skill <name>)
        val matchedPack = SkillPackRepository.findByCommand(prefs, cleanPrompt)
        if (matchedPack != null) {
            evolutionManager.recordInteractionXp(1)
            runSkillPackFromOverlay(matchedPack)
            return
        }

        // 0b. v6.0 Wave 1: Zero-LLM Mem0 Core Fact auto-extractor ("remember ...", "my name is ...")
        ragTelemetryExecutor.execute {
            val savedFact = runCatching { ragStore.tryAutoExtractCoreFact(cleanPrompt) }.getOrNull()
            if (savedFact != null) {
                handler.post {
                    if (!isDestroyed) {
                        orbView?.triggerEatingMemory()
                        cardAvatarView?.triggerEatingMemory()
                        Toast.makeText(context, "✦ Pinned to Core Brain", Toast.LENGTH_SHORT).show()
                        refreshInsideSlimeTelemetryAsync()
                    }
                }
            }
        }

        // 1. Tier-0 Deterministic Command Fast-Path (<5 ms, <40 chars, bypassed if any image/audio/RAG attachment active)
        val hasActiveAttachment = attachedCropBitmap != null ||
            attachedOcrText.isNotBlank() ||
            isListeningVoice ||
            runCatching { ragStore.hasEnabledRagDocuments() }.getOrDefault(false)
        val tier0 = Tier0CommandRouter.executeIfMatched(
            context = context,
            prefs = prefs,
            rawInput = cleanPrompt,
            hasAttachment = hasActiveAttachment
        )
        if (tier0.matched) {
            evolutionManager.recordInteractionXp(1)
            if (tier0.needsWriteSettingsPermission) {
                appendMessage(isUser = false, text = tier0.summary, badge = "Permission Needed")
                showPermissionBanner(tier0.summary) {
                    Tier0CommandRouter.openWriteSettingsPermission(context)
                }
            } else {
                orbView?.triggerHappyBounce()
                cardAvatarView?.triggerHappyBounce()
                appendMessage(isUser = false, text = "⚡ ${tier0.summary}", badge = "Tier-0 (<5 ms)")
                tier0.snapshot?.let { snap ->
                    showUndoBanner("Applied: ${tier0.summary}", snap)
                }
            }
            return
        }

        // 2. Direct UI automation fast-path (Open App / Scroll / Back / Home / Torch)
        val allowAutomation = prefs.getBoolean(KEY_ALLOW_AUTOMATION, DEFAULT_ALLOW_AUTOMATION)
        val planned = parseAutomationActions(cleanPrompt, allowAutomation)
        if (planned.isNotEmpty()) {
            evolutionManager.recordInteractionXp(1)
            executePlannedActions(planned, bypassSafety = false)
            return
        }

        // 3. Optional Google AI Mode follow-up ONLY when user explicitly chose Google Lens provider
        val provider = prefs.getString(KEY_SEARCH_PROVIDER, DEFAULT_SEARCH_PROVIDER) ?: DEFAULT_SEARCH_PROVIDER
        val activeVisual = latestVisualResult
        if (provider == PROVIDER_GOOGLE_LENS && activeVisual != null && activeVisual.liveLensUrl.startsWith("http") && lensClient.isNetworkConnected()) {
            val reqSeq = ++visualSessionSeq
            lastVisualPrompt = cleanPrompt
            isVisualLoading = true
            isOcrExpanded = false
            renderVisualHeroUi()
            val replyEntry = appendMessage(isUser = false, text = "Asking Web Lens Follow-Up…", badge = "Web Lens Fallback")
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

        // 4. Unified 100% AsmModelOrchestrator inference path with sequence/busy cancellation guard
        val runSeq = orbPromptSeq.incrementAndGet()
        val initialBubbleText = if (sharedOrchestrator.isModelLoaded()) "Thinking locally…" else "Checking eligible local model…"
        val replyEntry = appendMessage(isUser = false, text = initialBubbleText, badge = getOrchestratorStatusBadge())
        isRunningInference = true
        orbView?.setMood(SlimeOrbCanvasView.SlimeMood.THINKING)
        cardAvatarView?.setMood(SlimeOrbCanvasView.SlimeMood.THINKING)
        syncSlimeBrainState(orbView)
        syncSlimeBrainState(cardAvatarView)
        updateSendButtonState()

        val fgPkg = attachedForegroundPkg.ifBlank {
            resolveForegroundPkgWithTurbo()
        }
        val nodes = attachedUiNodes
        val sessionId = ensureSharedOrbSession(cleanPrompt)
        runCatching { ragStore.appendMessage(sessionId, "user", cleanPrompt) }

        generateViaOrchestrator(
            expectedSeq = runSeq,
            userPrompt = cleanPrompt,
            screenOcrText = attachedOcrText,
            uiNodes = nodes,
            foregroundPkg = fgPkg,
            attachedBitmap = attachedCropBitmap,
            onTokenChunk = { partial ->
                if (isDestroyed || orbPromptSeq.get() != runSeq) return@generateViaOrchestrator
                replyEntry.text = partial
                renderChatMessages()
            },
            onComplete = { finalText ->
                if (isDestroyed || orbPromptSeq.get() != runSeq) return@generateViaOrchestrator
                isRunningInference = false
                isAutoLoadingOrbModel.set(false)
                updateSendButtonState()
                replyEntry.text = finalText
                runCatching { ragStore.appendMessage(sessionId, "assistant", finalText) }
                renderChatMessages()
                refreshHeaderStatus()
                val unlocked = evolutionManager.recordInteractionXp(1)
                if (sharedOrchestrator.isDizzyEvictedOrOom()) {
                    orbView?.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
                    cardAvatarView?.setMood(SlimeOrbCanvasView.SlimeMood.DIZZY_ERROR)
                } else {
                    orbView?.triggerHappyBounce()
                    cardAvatarView?.triggerHappyBounce()
                    if (unlocked != null) {
                        Toast.makeText(context, "✦ Slime Evolved: ${unlocked.shortLabel}!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    private fun ensureSharedOrbSession(firstTitleHint: String = ""): String {
        val session = ragStore.ensureFloatingAgentSession()
        sharedOrbSessionId = session.id
        sharedOrchestrator.setSharedSessionId(session.id)
        return session.id
    }

    private fun loadPersistedFloatingMessagesIfNeeded(showGreetingIfEmpty: Boolean = false) {
        if (hasLoadedFloatingHistory) {
            if (showGreetingIfEmpty && messages.isEmpty() && !isVisualLoading && latestVisualResult == null) {
                appendMessage(
                    isUser = false,
                    text = "Offline AI ready (${evolutionManager.getActiveForm().shortLabel}). Type instant commands like 'volume 40', 'extra dim on', or 'sleep timer 20m', or tap the Slime avatar to poke!",
                    badge = "AI Search Orb"
                )
            }
            return
        }
        hasLoadedFloatingHistory = true
        ragTelemetryExecutor.execute {
            val sid = runCatching { ragStore.ensureFloatingAgentSession().id }.getOrNull()
            val loaded = if (sid != null) {
                sharedOrbSessionId = sid
                runCatching { ragStore.getLatestMessages(sid, 40) }.getOrDefault(emptyList())
            } else emptyList()
            handler.post {
                if (isDestroyed) return@post
                if (loaded.isNotEmpty() && messages.isEmpty()) {
                    loaded.forEach { rec ->
                        messages.add(
                            ChatEntry(
                                isUser = rec.role == "user",
                                text = rec.content,
                                badge = rec.modelLabel
                            )
                        )
                    }
                    while (messages.size > 40) messages.removeAt(0)
                    renderChatMessages(scrollToBottom = true)
                } else if (showGreetingIfEmpty && messages.isEmpty() && !isVisualLoading && latestVisualResult == null) {
                    appendMessage(
                        isUser = false,
                        text = "Offline AI ready (${evolutionManager.getActiveForm().shortLabel}). Type instant commands like 'volume 40', 'extra dim on', or 'sleep timer 20m', or tap the Slime avatar to poke!",
                        badge = "AI Search Orb"
                    )
                }
            }
        }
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
        actions: List<PlannedAction>,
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

        val undoSnap = if (actions.any { it.type == "VOLUME" }) {
            Tier0CommandRouter.captureSnapshot(
                context,
                prefs,
                setOf(Tier0CommandRouter.FIELD_VOLUME_MUSIC)
            )
        } else null

        val hadVisibleCard = cardRoot?.visibility == View.VISIBLE
        if (hadVisibleCard) {
            cardRoot?.visibility = View.GONE
        }

        val batchGuard = AgentGroundingCore.DispatchStateGuard()
        val initialSeq = FloatingAccessibilityService.getSnapshotSequenceToken()

        fun runStep(index: Int, logs: MutableList<String>) {
            if (index >= actions.size) {
                handler.postDelayed({
                    if (hadVisibleCard) cardRoot?.visibility = View.VISIBLE
                    appendMessage(
                        isUser = false,
                        text = logs.joinToString("\n"),
                        badge = "Automation"
                    )
                    if (undoSnap != null) {
                        showUndoBanner("Device state updated", undoSnap)
                    }
                }, 260L)
                return
            }
            val act = actions[index]
            val actionId = "plan_${index}_${act.type}"
            val safeSummary = if (act.type == "TYPE") {
                "Type " + LogScrubber.formatTypedSummary(act.arg.length, "input")
            } else {
                act.summary
            }
            val isUiMutating = act.type in setOf("TAP_TEXT", "TYPE")
            if (isUiMutating && index > 0 &&
                FloatingAccessibilityService.getSnapshotSequenceToken() != initialSeq
            ) {
                logs.add("Stopped remaining steps (stale screen state)")
                runStep(actions.size, logs)
                return
            }
            if (!batchGuard.markDispatched(actionId)) {
                logs.add("Skipped duplicate dispatch: $safeSummary")
                runStep(actions.size, logs)
                return
            }
            val ok = performSingleAction(act)
            if (ok) batchGuard.markConfirmed(actionId) else batchGuard.markFailed(actionId)
            logs.add((if (ok) "OK " else "ERR ") + safeSummary)
            if (!ok && isUiMutating) {
                // Drop remaining batch tail cleanly on stale or failed UI action (no automatic retry)
                runStep(actions.size, logs)
                return
            }
            handler.postDelayed({ runStep(index + 1, logs) }, 420L)
        }

        handler.postDelayed({
            runStep(0, mutableListOf())
        }, 180L)
    }

    private fun performSingleAction(act: PlannedAction): Boolean {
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
            val resolved = FerritePlatformCompat.queryIntentActivitiesCompat(pm, mainIntent, 0L)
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

    // Wave 2 Guard #4: Echo-Free Sentence-Chunked Voice Loop toggle
    private fun toggleOfflineVoiceInput() {
        if (voiceLoopController.isVoiceLoopActive() || isListeningVoice) {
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
        stopSpeakingTts()
        voiceLoopController.startVoiceTurn()
    }

    private fun stopVoiceRecognition() {
        isListeningVoice = false
        voiceLoopController.stopAll()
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
        private val onBack: () -> Unit,
        private val onWindowFocusGained: () -> Unit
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

        // Wave 1 Guard #2: Trigger clipboard metadata check ONLY after floating card gains window focus
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) {
                onWindowFocusGained()
            }
        }
    }

    private fun extractTextOffline(bitmap: Bitmap, onResult: (String) -> Unit) {
        if (bitmap.isRecycled) {
            handler.post { onResult("") }
            return
        }
        ocrFacade.recognizeBitmap(
            bitmap = bitmap,
            onSuccess = { text -> handler.post { onResult(text) } },
            onFailure = { handler.post { onResult("") } }
        )
    }

    private fun generateViaOrchestrator(
        expectedSeq: Long,
        userPrompt: String,
        screenOcrText: String,
        uiNodes: List<String>,
        foregroundPkg: String,
        attachedBitmap: Bitmap?,
        enableTools: Boolean = true,
        enableThinking: Boolean = true,
        onTokenChunk: (String) -> Unit,
        onComplete: (String) -> Unit
    ) {
        orbInferenceExecutor.execute {
            try {
                if (isDestroyed || orbPromptSeq.get() != expectedSeq) return@execute
                if (!sharedOrchestrator.isModelLoaded()) {
                    if (!isAutoLoadingOrbModel.compareAndSet(false, true)) {
                        return@execute
                    }
                    try {
                        val (preset, errorReason) = sharedOrchestrator.selectEligibleAutoLoadModel()
                        if (preset == null) {
                            val fallback = if (screenOcrText.isNotBlank()) {
                                "${errorReason ?: "No eligible local LLM found."}\n\nExtracted screen OCR:\n${screenOcrText.take(600)}"
                            } else {
                                errorReason ?: "No local LLM downloaded yet. Open the Models tab to download Qwen3.5-0.8B or Gemma 4 E2B, or use instant Tier-0 commands like 'volume 40'."
                            }
                            voiceLoopController.onStreamComplete(fallback)
                            handler.post { onComplete(fallback) }
                            return@execute
                        }
                        val candidateFile = modelManager.getModelFile(preset)
                        if (!candidateFile.exists()) {
                            val errMsg = "Model file missing on disk: ${preset.fileName}"
                            voiceLoopController.onStreamComplete(errMsg)
                            handler.post { onComplete(errMsg) }
                            return@execute
                        }
                        val mmprojFile = modelManager.getMmprojFile(preset)
                        handler.post {
                            if (!isDestroyed && orbPromptSeq.get() == expectedSeq) {
                                statusBadgeView?.text = "Loading ${preset.title}…"
                                onTokenChunk("Loading ${preset.title}…")
                            }
                        }
                        val loadRes = sharedOrchestrator.loadModelBlocking(preset, candidateFile, mmprojFile)
                        if (isDestroyed || orbPromptSeq.get() != expectedSeq) {
                            return@execute
                        }
                        if (loadRes.isFailure) {
                            val err = loadRes.exceptionOrNull()?.message ?: "Failed to load model"
                            val errMsg = "Unable to load local model: $err"
                            voiceLoopController.onStreamComplete(errMsg)
                            handler.post { onComplete(errMsg) }
                            return@execute
                        }
                        prefs.edit().putString("asm_last_loaded_model_file", preset.fileName).apply()
                    } finally {
                        isAutoLoadingOrbModel.set(false)
                    }
                }
                if (isDestroyed || orbPromptSeq.get() != expectedSeq) return@execute

                val ctxParts = mutableListOf<String>()
                if (enableTools) {
                    // Wave 1: Inject Mem0 Core Facts + Hybrid FTS+RRF RAG memories for full agent chat
                    val workingMem = runCatching { ragStore.buildWorkingMemoryBlock(userPrompt) }.getOrDefault("")
                    val ragChunks = runCatching { ragStore.searchTopChunks(userPrompt, 3) }.getOrDefault(emptyList())
                    if (workingMem.isNotBlank()) ctxParts.add(workingMem)
                    if (ragChunks.isNotEmpty()) {
                        ctxParts.add(
                            "Relevant Local Memories:\n" + ragChunks.joinToString("\n") { c ->
                                "- [${c.docTitle}] ${c.chunkText.take(260)}"
                            }
                        )
                    }
                }
                if (foregroundPkg.isNotBlank()) ctxParts.add("Foreground app: $foregroundPkg")
                if (screenOcrText.isNotBlank()) ctxParts.add("Screen OCR:\n${screenOcrText.take(1400)}")
                if (uiNodes.isNotEmpty()) ctxParts.add("Visible UI:\n${uiNodes.take(28).joinToString("\n")}")
                val fullUserMsg = if (ctxParts.isNotEmpty()) {
                    "${ctxParts.joinToString("\n\n")}\n\nUser request: $userPrompt"
                } else userPrompt

                val thinkOverride = if (enableThinking) null else ThinkingBudgetMode.OFF
                if (!enableTools) {
                    // v6.1: Direct-answer fast path for Circle & Explain — no 12-tool ReAct loop, thinking disabled at engine level
                    val directSysPrompt = "You are Ferrite, a concise offline Android assistant. Answer directly in 1 to 3 plain sentences describing what is shown in the cropped area or OCR text. Do not output <think> tags or tool calls."
                    val directSb = StringBuilder()
                    val res = sharedOrchestrator.generateChatBlocking(
                        systemPrompt = directSysPrompt,
                        history = listOf("user" to fullUserMsg),
                        maxTokens = 256,
                        imageBitmap = attachedBitmap,
                        thinkingModeOverride = thinkOverride,
                        onToken = { chunk, _ ->
                            directSb.append(chunk)
                            val activeSlime = if (cardRoot != null && cardRoot?.visibility == View.VISIBLE) {
                                cardAvatarView
                            } else {
                                orbView
                            }
                            activeSlime?.onTokenPulse()
                            val visibleSoFar = AgentToolParser.sanitizeDisplayOutput(directSb.toString())
                            if (visibleSoFar.isNotBlank()) {
                                handler.post { onTokenChunk(visibleSoFar) }
                            }
                        }
                    )
                    val rawDirect = res.getOrNull()?.first?.trim()?.ifBlank { directSb.toString().trim() }
                        ?: ("Local inference error: " + (res.exceptionOrNull()?.message ?: "unknown"))
                    val cleanDirect = AgentToolParser.sanitizeDisplayOutput(rawDirect)
                    voiceLoopController.onStreamComplete(cleanDirect)
                    handler.post { onComplete(cleanDirect) }
                    return@execute
                }

                val modelIdOrName = sharedOrchestrator.getSnapshot().activeModelName.orEmpty()
                val sysPrompt = "You are Ferrite, a fast offline Android floating AI assistant. Be accurate and concise."

                // Wave 2 Guard #2: Bounded 4-Step ReAct Tool Engine using model-native tool syntax
                val finalOutput = agentToolEngine.runBoundedReActLoop(
                    initialPrompt = fullUserMsg,
                    modelIdOrName = modelIdOrName,
                    generateStep = { stepPrompt, stepIndex, onDelta ->
                        val stepSb = StringBuilder()
                        val res = sharedOrchestrator.generateChatBlocking(
                            systemPrompt = sysPrompt,
                            history = listOf("user" to stepPrompt),
                            maxTokens = 384,
                            imageBitmap = if (stepIndex == 1) attachedBitmap else null,
                            thinkingModeOverride = thinkOverride,
                            onToken = { chunk, _ ->
                                stepSb.append(chunk)
                                val activeSlime = if (cardRoot != null && cardRoot?.visibility == View.VISIBLE) {
                                    cardAvatarView
                                } else {
                                    orbView
                                }
                                activeSlime?.onTokenPulse()
                                onDelta(chunk)
                                val visibleSoFar = AgentToolParser.sanitizeDisplayOutput(stepSb.toString())
                                if (visibleSoFar.isNotBlank()) {
                                    handler.post { onTokenChunk(visibleSoFar) }
                                }
                            }
                        )
                        res.getOrNull()?.first?.trim()?.ifBlank { stepSb.toString().trim() }
                            ?: ("Local inference error: " + (res.exceptionOrNull()?.message ?: "unknown"))
                    },
                    onStepStatus = { badgeText ->
                        statusBadgeView?.text = badgeText
                    },
                    onStreamChunk = { chunk ->
                        voiceLoopController.onStreamToken(chunk)
                    },
                    onRequestConfirm = { call, respond ->
                        showReactConfirmCard(call, respond)
                    },
                    hideOverlayBeforeGesture = { actionAfterHide ->
                        hideOverlayBrieflyForGesture(actionAfterHide)
                    }
                )
                val cleanFinal = AgentToolParser.sanitizeDisplayOutput(finalOutput).ifBlank { finalOutput.trim() }
                voiceLoopController.onStreamComplete(cleanFinal)
                handler.post { onComplete(cleanFinal) }
            } catch (e: Exception) {
                val errMsg = "Inference error: ${e.message ?: "unknown"}"
                voiceLoopController.onStreamComplete(errMsg)
                handler.post { onComplete(errMsg) }
            }
        }
    }

    private fun parseAutomationActions(prompt: String, allowAutomation: Boolean): List<PlannedAction> {
        if (!allowAutomation) return emptyList()
        val clean = prompt.trim()
        val lower = clean.lowercase(Locale.US)
        val out = mutableListOf<PlannedAction>()
        when {
            lower.startsWith("open ") || lower.startsWith("launch ") -> {
                val target = clean.substringAfter(' ').trim()
                if (target.isNotBlank() && target.length <= 32) {
                    out.add(PlannedAction("OPEN_APP", target, "Open $target", requiresConfirmation = false))
                }
            }
            lower == "scroll down" -> out.add(PlannedAction("SCROLL", "down", "Scroll down", false))
            lower == "scroll up" -> out.add(PlannedAction("SCROLL", "up", "Scroll up", false))
            lower == "go back" || lower == "press back" -> out.add(PlannedAction("BACK", "", "Navigate back", false))
            lower == "go home" -> out.add(PlannedAction("HOME", "", "Go to Home screen", false))
            lower == "toggle flashlight" || lower == "flashlight" || lower == "torch" ->
                out.add(PlannedAction("TORCH", "", "Toggle flashlight", false))
        }
        return out
    }

    private fun showUndoBanner(label: String, snapshot: Tier0CommandRouter.ActionUndoSnapshot) {
        val banner = undoBannerView ?: return
        activeUndoSnapshot = snapshot
        undoDismissRunnable?.let { handler.removeCallbacks(it) }
        undoBannerTextView?.text = label
        undoBannerBtnView?.text = "Undo"
        undoBannerBtnView?.setOnClickListener {
            val snap = activeUndoSnapshot ?: return@setOnClickListener
            Tier0CommandRouter.revertSnapshot(context, prefs, snap)
            hideUndoBanner()
            appendMessage(isUser = false, text = "Reverted previous device settings.", badge = "Undo")
            Toast.makeText(context, "Reverted", Toast.LENGTH_SHORT).show()
        }
        banner.visibility = View.VISIBLE
        val dismiss = Runnable { hideUndoBanner() }
        undoDismissRunnable = dismiss
        handler.postDelayed(dismiss, 5_000L)
    }

    private fun showPermissionBanner(label: String, onGrant: () -> Unit) {
        val banner = undoBannerView ?: return
        undoDismissRunnable?.let { handler.removeCallbacks(it) }
        undoBannerTextView?.text = label
        undoBannerBtnView?.text = "Grant"
        undoBannerBtnView?.setOnClickListener {
            hideUndoBanner()
            onGrant()
        }
        banner.visibility = View.VISIBLE
        val dismiss = Runnable { hideUndoBanner() }
        undoDismissRunnable = dismiss
        handler.postDelayed(dismiss, 6_000L)
    }

    private fun hideUndoBanner() {
        undoDismissRunnable?.let { handler.removeCallbacks(it) }
        undoDismissRunnable = null
        activeUndoSnapshot = null
        undoBannerView?.visibility = View.GONE
    }

    /**
     * Single tracked transient 2-second speech bubble that auto-flips left/right
     * of the Orb based on screen center and cleans up cleanly on orientation change / destroy.
     */
    private fun showPokeSpeechBubble(text: String, anchorParams: WindowManager.LayoutParams?) {
        dismissPokeSpeechBubble()
        val (sw, sh) = screenSize()
        val bubbleW = min(dp(186f), sw - dp(40f))
        val tv = TextView(context).apply {
            this.text = text
            textSize = 11f
            setTextColor(Color.parseColor("#F2F2F5"))
            setPadding(dp(11f), dp(7f), dp(11f), dp(7f))
            maxLines = 2
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(Color.parseColor("#F00A0A0D"))
                setStroke(dp(1f), Color.parseColor("#8800E5FF"))
            }
            elevation = dpF(10f)
            setOnClickListener { dismissPokeSpeechBubble() }
        }

        val anchorX = anchorParams?.x ?: (sw / 2)
        val anchorY = anchorParams?.y ?: (sh / 2)
        val anchorW = anchorParams?.width?.takeIf { it > 0 } ?: dp(50f)
        val isOnRight = (anchorX + anchorW / 2) > (sw / 2)
        val targetX = if (isOnRight) {
            (anchorX - bubbleW - dp(8f)).coerceAtLeast(dp(8f))
        } else {
            (anchorX + anchorW + dp(8f)).coerceAtMost(max(dp(8f), sw - bubbleW - dp(8f)))
        }
        val targetY = (anchorY - dp(6f)).coerceIn(dp(28f), max(dp(28f), sh - dp(80f)))

        val lp = WindowManager.LayoutParams(
            bubbleW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
        }

        try {
            windowManager.addView(tv, lp)
            pokeBubbleView = tv
            pokeBubbleParams = lp
            val r = Runnable { dismissPokeSpeechBubble() }
            dismissPokeRunnable = r
            handler.postDelayed(r, 2_200L)
        } catch (_: Exception) {
            dismissPokeSpeechBubble()
        }
    }

    private fun dismissPokeSpeechBubble() {
        dismissPokeRunnable?.let { handler.removeCallbacks(it) }
        dismissPokeRunnable = null
        pokeBubbleView?.let { v ->
            try {
                if (v.isAttachedToWindow) windowManager.removeView(v)
            } catch (_: Exception) {}
        }
        pokeBubbleView = null
        pokeBubbleParams = null
    }

    private fun isAgentTurboEnabled(): Boolean =
        prefs.getBoolean(AgentTurboBackend.KEY_AGENT_TURBO_ENABLED, false)

    private fun resolveForegroundPkgWithTurbo(): String {
        val a11yPkg = FloatingAccessibilityService.getForegroundPackageName(context.packageName)
        if (!isAgentTurboEnabled() || Looper.myLooper() == Looper.getMainLooper()) {
            return a11yPkg
        }
        val client = DaemonTransportClient(context.applicationContext, prefs) { null }
        return try {
            client.probeSessionBlocking()
            if (client.isDaemonAlive()) {
                AgentTurboBackend.getForegroundPackage(client).ifBlank { a11yPkg }
            } else {
                a11yPkg
            }
        } finally {
            client.detach()
        }
    }

    private fun captureScreenWithTurboFallback(onResult: (Bitmap?) -> Unit) {
        if (!isAgentTurboEnabled()) {
            screenshotController.captureScreenForAgent(onResult)
            return
        }
        Thread({
            val client = DaemonTransportClient(context.applicationContext, prefs) { null }
            val turboBmp = try {
                client.probeSessionBlocking()
                if (client.isDaemonAlive()) AgentTurboBackend.captureScreenshotBitmap(client) else null
            } finally {
                client.detach()
            }
            if (turboBmp != null && !turboBmp.isRecycled) {
                if (PrivacyFrameAndroidHelper.isBitmapLikelyFlagSecure(turboBmp)) {
                    runCatching { turboBmp.recycle() }
                    onResult(null)
                } else {
                    onResult(turboBmp)
                }
            } else {
                handler.post {
                    screenshotController.captureScreenForAgent { fallbackBmp ->
                        if (fallbackBmp != null && !fallbackBmp.isRecycled &&
                            PrivacyFrameAndroidHelper.isBitmapLikelyFlagSecure(fallbackBmp)
                        ) {
                            runCatching { fallbackBmp.recycle() }
                            onResult(null)
                        } else {
                            onResult(fallbackBmp)
                        }
                    }
                }
            }
        }, "FerriteAgentTurboCap").apply { isDaemon = true }.start()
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
        const val KEY_AGENT_TURBO_ENABLED = AgentTurboBackend.KEY_AGENT_TURBO_ENABLED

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
        const val DEFAULT_ORB_OPACITY = 85
        const val DEFAULT_ORB_COLOR = "#F59E0B"
        const val DEFAULT_ORB_SKIN = "slime"
        const val DEFAULT_ORB_COLOR_MODE = "rgb"
        const val DEFAULT_ORB_ANIM_AWAKE = true
        const val DEFAULT_ORB_REACTIVITY = "balanced"
        const val DEFAULT_ORB_AUTO_FADE = true
        const val DEFAULT_ORB_FADE_DELAY_MIN = 2
        const val DEFAULT_ORB_SHRINK_PCT = 10
        const val DEFAULT_TAP_MODE = "tool_dock"
        const val DEFAULT_AUTO_READ_SCREEN = true
        const val DEFAULT_ALLOW_AUTOMATION = true
        const val DEFAULT_CIRCLE_TO_SEARCH = false
        const val DEFAULT_SEARCH_PROVIDER = "offline_only"
        const val DEFAULT_AUTO_SPEAK_SUMMARY = true
    }
}
