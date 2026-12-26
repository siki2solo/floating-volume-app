package com.example.floatingvolume

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Ferrite v6.0.1 AMOLED / Light Chat & Triple-Engine Models Controller.
 * Connects Gemma 4 E2B/E4B (LiteRT-LM 0.19.1), Liquid LFM3-1.7B, FunctionGemma 270M,
 * EmbeddingGemma 2 (MediaPipe UniversalEmbedder), and Qwen3.5 (llama.cpp + mmproj-F16)
 * with FloatingVolume's Smart Screenshot, Clipboard Vault, App Actions, and Agent Orb.
 */
class AsmChatPanelController(
    private val context: Context,
    private val chatHost: LinearLayout,
    private val modelsHost: LinearLayout,
    private val onPickByomGguf: () -> Unit,
    private val onPickRagTxt: () -> Unit,
    private val onPickGalleryImage: () -> Unit,
    private val onCaptureCameraImage: () -> Unit,
    sharedModelManager: LocalModelManager? = null,
    private val storageManagerController: AppStorageManagerController? = null,
    private val onExportSingleChat: (AsmChatSession, DataExportHubController.SingleChatFormat) -> Unit = { _, _ -> }
) : AsmModelOrchestrator.StateListener {

    private data class HfRepoSummary(
        val id: String,
        val downloads: Long,
        val likes: Int
    )

    private data class HfModelBlob(
        val rfilename: String,
        val sizeBytes: Long,
        val quantLabel: String
    )

    private val prefs = FloatingVolumeService.openCanonicalPrefs(context)
    private val orchestrator = AsmModelOrchestrator.getInstance(context)
    private val modelManager = sharedModelManager ?: LocalModelManager(context, prefs)
    private val store = AsmChatRagStore(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var isDetached = false
    private val activeDialogs = java.util.concurrent.CopyOnWriteArrayList<Dialog>()
    private val netExecutor = Executors.newSingleThreadExecutor()
    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val ragIoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ChatRagIo").apply { isDaemon = true }
    }
    private val ocrFacade by lazy { OfflineOcrFacade(context.applicationContext) }

    private fun isUiAlive(): Boolean {
        if (isDetached) return false
        val act = context as? Activity ?: return true
        return !act.isFinishing && !act.isDestroyed
    }

    private fun postUiSafe(block: () -> Unit) {
        if (isDetached) return
        mainHandler.post {
            if (isUiAlive()) {
                runCatching(block)
            }
        }
    }

    private fun showTrackedDialog(dialog: Dialog) {
        if (!isUiAlive()) return
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    fun openActiveModelStudio() {
        val activeName = orchestrator.getRuntimeCapabilitiesReadout().substringBefore(" |").ifBlank { "Active Model" }
        val installed = modelManager.listInstalledModels()
        val target = installed.firstOrNull { it.isActive } ?: installed.firstOrNull()
        val meta = target?.let { LocalModelManager.inspectModelFile(File(it.path)) }
            ?: ModelMetadataReport(ModelContainerFormat.LITERT_LM, validHeader = true)
        ModelStudioSheet.show(
            context = context,
            modelTitle = target?.name ?: activeName,
            modelKey = target?.name ?: "default_studio",
            format = meta.format,
            capabilities = meta.capabilities,
            isDark = isDarkTheme,
            orchestrator = orchestrator
        )
    }

    fun openModelCompareSheet() {
        ModelCompareSheet.show(
            context = context,
            installedModels = modelManager.listInstalledModels(),
            isDark = isDarkTheme,
            orchestrator = orchestrator
        )
    }

    private val mcpBridgeClient = LocalMcpBridgeClient()
    private val agentToolEngine = AgentToolEngine(
        context = context,
        prefs = prefs,
        ragStore = store,
        salienceSensor = SlimeSalienceSensor(),
        mcpClient = mcpBridgeClient
    )
    private val reactUiHelper = ChatReActUiHelper(context) { isDarkTheme }
    private val historySheetController by lazy {
        ChatHistorySheetController(
            context = context,
            store = store,
            isDarkThemeProvider = { isDarkTheme },
            getActiveSessionId = { activeSession.id },
            onSelectSession = { session -> switchSession(session) },
            onCreateNewSession = { startNewSession() },
            onSessionRenamed = { sid, newTitle ->
                if (activeSession.id == sid) {
                    activeSession = activeSession.copy(title = newTitle)
                    if (::tvSessionTitle.isInitialized) tvSessionTitle.text = "$newTitle ▾"
                }
            },
            onDeleteSession = { sid -> handleDeleteSession(sid) },
            onExportSession = { session, format -> onExportSingleChat(session, format) }
        )
    }
    private val toolsSheetsController by lazy {
        ChatToolsSheetsController(
            context = context,
            prefs = prefs,
            store = store,
            orchestrator = orchestrator,
            isDarkThemeProvider = { isDarkTheme },
            isRagEnabledProvider = { ragEnabled },
            onToggleRagEnabled = {
                ragEnabled = !ragEnabled
                updateToggleLabels()
            },
            onPickRagTxt = onPickRagTxt,
            onInsertPromptText = { txt -> insertTextIntoComposer(txt) },
            onExecuteSkillPack = { pack -> executeSkillPackInChat(pack) },
            onRefreshChatHeader = { updateToggleLabels() }
        )
    }
    private val voiceLoopController by lazy {
        AgentVoiceLoopController(
            context = context,
            prefs = prefs,
            onStateChanged = { state, _ ->
                postUiSafe { updateVoiceChipUi(state) }
            },
            onFinalTranscript = { spoken ->
                postUiSafe {
                    if (spoken.isNotBlank()) {
                        prefillPrompt(spoken)
                        handleSendOrStop()
                    }
                }
            },
            onRmsPulse = { _ -> }
        )
    }

    private fun restoreLastActiveSession(): AsmChatSession {
        val savedId = prefs.getString("last_active_chat_session_id", null)
        val restored = if (!savedId.isNullOrBlank()) store.getSessionById(savedId) else null
        val resolved = restored ?: store.ensureDefaultSession()
        prefs.edit().putString("last_active_chat_session_id", resolved.id).apply()
        return resolved
    }

    private var activeSession: AsmChatSession = restoreLastActiveSession()
    private var messages: MutableList<AsmChatMessageRecord> = store.getMessages(activeSession.id).toMutableList()
    private val sessionDrafts = HashMap<String, String>()
    private val messageToolTraces = HashMap<String, List<ChatToolTraceItem>>()
    private val activeGenerationSeq = AtomicLong(0L)
    private val isAutoLoading = AtomicBoolean(false)
    @Volatile
    private var activeStreamSessionId: String? = null
    private var isImeVisible: Boolean = false
    private var isPinnedNearBottom: Boolean = true
    private var pendingOcrAttachment: Pair<String, String>? = null
    private var pendingOcrBitmap: Bitmap? = null
    private var inFlightImageBitmap: Bitmap? = null
    private var pendingAudioWav: ByteArray? = null
    private var pendingAudioDurationSec: Float = 0f

    private var ragEnabled: Boolean = true
    private var ttsAutoRead: Boolean = false
    private var isGenerating: Boolean = false
    private var isListeningMic: Boolean = false
    private val isRecordingAudioFlag = AtomicBoolean(false)
    private var lastTtftMs: Long = 0L
    private var currentCtx: Int = 2048
    private var currentThreads: Int = 3

    // v6.0 Sampling, Thinking & Vision Budget state
    private var autoApplyModelPreset: Boolean = prefs.getBoolean(ModelProfileRegistry.PREF_AUTO_APPLY_PRESET, true)
    private var thinkingMode: ThinkingBudgetMode = ThinkingBudgetMode.fromId(
        prefs.getString(ModelProfileRegistry.PREF_THINKING_BUDGET, ThinkingBudgetMode.SHORT_256.id)
    )
    private var visionBudget: VisionTokenBudget = VisionTokenBudget.fromTokens(
        prefs.getInt(ModelProfileRegistry.PREF_VISION_BUDGET, VisionTokenBudget.BALANCED_280.tokens)
    )
    private var tuningPreset: String = prefs.getString("asm_tuning_preset", "balanced") ?: "balanced"
    private var temperature: Float = prefs.getFloat("asm_temperature", 0.45f).coerceIn(0.05f, 1.50f)
    private var topP: Float = prefs.getFloat("asm_top_p", 0.90f).coerceIn(0.40f, 1.00f)
    private var topK: Int = prefs.getInt(ModelProfileRegistry.PREF_TOP_K, 64).coerceIn(1, 128)
    private var presencePenalty: Float = prefs.getFloat(ModelProfileRegistry.PREF_PRESENCE_PENALTY, 0.0f).coerceIn(0.0f, 2.0f)
    private var repeatPenalty: Float = prefs.getFloat(ModelProfileRegistry.PREF_REPEAT_PENALTY, 1.05f).coerceIn(0.85f, 1.40f)
    private var maxTokens: Int = prefs.getInt("asm_max_tokens", 512).coerceIn(128, 2048)
    private var systemPromptPreset: String = prefs.getString("asm_system_prompt_preset", "assistant") ?: "assistant"
    private var systemPromptCustom: String = prefs.getString("asm_system_prompt_custom", "You are Ferrite ASM, a concise offline assistant.") ?: "You are Ferrite ASM, a concise offline assistant."

    // Track confirmed / dismissed tool call statuses in memory per session
    private val toolActionStates = mutableMapOf<String, String>()

    // Active bottom-sheet dialogs (cleanly dismissed on detach / theme refresh)
    private var activeSheetDialog: Dialog? = null
    private var renderedDarkTheme: Boolean = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

    // Models filter & benchmark state
    private var fitsRamOnlyFilter: Boolean = false
    private var activeModelFilterTag: String = "All"
    private var benchmarkingModelId: String? = null
    private var lastAutoAppliedModelId: String? = null

    // Theme-aware tonal AMOLED / Light palette (v5.3 Safeguard #3)
    private val isDarkTheme: Boolean
        get() = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
    private val colorBg: Int
        get() = if (isDarkTheme) 0xFF000000.toInt() else 0xFFF8FAFC.toInt()
    private val colorCard: Int
        get() = if (isDarkTheme) 0xFF0E0E12.toInt() else 0xFFFFFFFF.toInt()
    private val colorSurface: Int
        get() = if (isDarkTheme) 0xFF16161D.toInt() else 0xFFF1F5F9.toInt()
    private val colorBorder: Int
        get() = if (isDarkTheme) 0xFF1E1E26.toInt() else 0xFFE2E8F0.toInt()
    private val colorText: Int
        get() = if (isDarkTheme) 0xFFF2F2F5.toInt() else 0xFF0F172A.toInt()
    private val colorMuted: Int
        get() = if (isDarkTheme) 0xFF9CA3AF.toInt() else 0xFF64748B.toInt()
    private val colorMutedBright: Int
        get() = if (isDarkTheme) 0xFFD1D5DB.toInt() else 0xFF334155.toInt()
    private val colorAccent: Int
        get() = if (isDarkTheme) 0xFF1D4ED8.toInt() else 0xFF2563EB.toInt()
    private val colorAccentText: Int
        get() = if (isDarkTheme) 0xFF38BDF8.toInt() else 0xFF0284C7.toInt()
    private val colorCyan: Int
        get() = if (isDarkTheme) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()
    private val colorReasoning: Int
        get() = if (isDarkTheme) 0xFFA78BFA.toInt() else 0xFF7C3AED.toInt()
    private val colorSuccess: Int
        get() = 0xFF10B981.toInt()
    private val colorWarning: Int
        get() = 0xFFF59E0B.toInt()
    private val colorDanger: Int
        get() = 0xFFEF4444.toInt()
    private val colorDangerMutedText: Int
        get() = if (isDarkTheme) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
    private val colorDangerMutedBg: Int
        get() = if (isDarkTheme) 0xFF1A1114.toInt() else 0xFFFEF2F2.toInt()
    private val colorDangerMutedBorder: Int
        get() = if (isDarkTheme) 0xFF3F1D24.toInt() else 0xFFFECACA.toInt()
    private val colorUserBubbleBg: Int
        get() = if (isDarkTheme) 0xFF141B2D.toInt() else 0xFFDBEAFE.toInt()
    private val colorUserBubbleBorder: Int
        get() = if (isDarkTheme) 0xFF2563EB.toInt() else 0xFF93C5FD.toInt()
    private val colorThinkBg: Int
        get() = if (isDarkTheme) 0xFF0A0912.toInt() else 0xFFF5F3FF.toInt()
    private val colorThinkBorder: Int
        get() = if (isDarkTheme) 0xFF2E234A.toInt() else 0xFFDDD6FE.toInt()
    private val colorThinkBody: Int
        get() = if (isDarkTheme) 0xFFC4B5FD.toInt() else 0xFF5B21B6.toInt()
    private val colorActiveCardBg: Int
        get() = if (isDarkTheme) 0xFF0A1220.toInt() else 0xFFEFF6FF.toInt()
    private val colorRepoTitle: Int
        get() = if (isDarkTheme) 0xFF93C5FD.toInt() else 0xFF1D4ED8.toInt()
    private val colorCodeBg: Int
        get() = if (isDarkTheme) 0xFF07070A.toInt() else 0xFFF1F5F9.toInt()

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var speechRecognizer: SpeechRecognizer? = null

    // Chat views
    private lateinit var viewModelStatusDot: View
    private lateinit var tvRamStatus: TextView
    private lateinit var tvRamMetrics: TextView
    private lateinit var btnModelStatusPill: TextView
    private lateinit var tvSessionTitle: TextView
    private lateinit var chatActionStripScroll: HorizontalScrollView
    private lateinit var chatScroll: ScrollView
    private lateinit var chatList: LinearLayout
    private lateinit var btnJumpToBottom: TextView
    private lateinit var attachmentRow: LinearLayout
    private lateinit var ivAttachmentThumb: ImageView
    private lateinit var tvAttachmentLabel: TextView
    private lateinit var etPrompt: EditText
    private lateinit var btnSendStop: TextView
    private lateinit var btnAudioClip: TextView
    private lateinit var btnVoiceLoopToggle: TextView
    private lateinit var btnBrainChip: TextView
    private lateinit var btnThinkToggle: TextView
    private lateinit var btnTuneToggle: TextView
    private lateinit var btnRagToggle: TextView
    private lateinit var btnTtsToggle: TextView

    // Tuning bottom-sheet live refs
    private var tvTempValRef: TextView? = null
    private var tvTopPValRef: TextView? = null
    private var tvTopKValRef: TextView? = null
    private var tvPresValRef: TextView? = null
    private var tvRepValRef: TextView? = null
    private var tvMaxTokValRef: TextView? = null
    private var seekTempRef: SeekBar? = null
    private var seekTopPRef: SeekBar? = null
    private var seekTopKRef: SeekBar? = null
    private var seekPresRef: SeekBar? = null
    private var seekRepRef: SeekBar? = null
    private var seekMaxTokRef: SeekBar? = null
    private var etCustomSysPromptRef: EditText? = null
    private val presetChips = mutableMapOf<String, TextView>()
    private val sysChips = mutableMapOf<String, TextView>()
    private val thinkModeChips = mutableMapOf<ThinkingBudgetMode, TextView>()
    private val visionBudgetChips = mutableMapOf<VisionTokenBudget, TextView>()

    // Live streaming UI refs + ~55ms throttle state
    private var streamingCardRef: LinearLayout? = null
    private var streamingStepBadge: TextView? = null
    private var streamingBubbleText: TextView? = null
    private var streamingThinkText: TextView? = null
    private var streamingThinkBox: LinearLayout? = null
    private var streamingThinkHeader: TextView? = null
    private var streamingThinkAutoCollapsed: Boolean = false
    private val streamFlushScheduled = AtomicBoolean(false)
    @Volatile private var latestStreamRawSnapshot: String = ""

    // Models & Engine Settings views
    private lateinit var tvModelsRamBar: TextView
    private lateinit var tvModelsStorageBar: TextView
    private lateinit var tvCtxValue: TextView
    private lateinit var tvThreadsValue: TextView
    private lateinit var tvKvLockHint: TextView
    private lateinit var enginePillHost: LinearLayout
    private lateinit var filterBarHost: LinearLayout
    private lateinit var etHfQuery: EditText
    private lateinit var btnHfSearch: TextView
    private lateinit var tvHfStatus: TextView
    private lateinit var hfResultsContainer: LinearLayout
    private lateinit var modelsListContainer: LinearLayout
    private var hfSearching: Boolean = false
    private var hfRepos: List<HfRepoSummary> = emptyList()
    private var expandedRepoId: String? = null
    private val repoFilesMap = mutableMapOf<String, List<HfModelBlob>>()
    private val downloadProgressMap = mutableMapOf<String, Int>()
    private val downloadDetailMap = mutableMapOf<String, String>()

    fun attach() {
        if (AppLockManager.isDuressSessionActive()) {
            chatHost.removeAllViews()
            modelsHost.removeAllViews()
            return
        }
        renderedDarkTheme = isDarkTheme
        initTts()
        buildChatUi()
        buildModelsUi()
        orchestrator.addListener(this)
        renderChatMessages()
        renderModelsList()
        onRuntimeStateChanged(orchestrator.getSnapshot())
    }

    fun onExternalModelsInventoryChanged() {
        postUiSafe {
            renderModelsList()
            onRuntimeStateChanged(orchestrator.getSnapshot())
        }
    }

    fun refreshTheme() {
        val currentDark = isDarkTheme
        if (currentDark == renderedDarkTheme) return
        renderedDarkTheme = currentDark
        dismissActiveSheetDialog()
        buildChatUi()
        buildModelsUi()
        renderChatMessages()
        renderModelsList()
        renderHfResults()
        onRuntimeStateChanged(orchestrator.getSnapshot())
    }

    fun setImeVisible(visible: Boolean) {
        if (isImeVisible == visible) return
        isImeVisible = visible
        if (::chatActionStripScroll.isInitialized) {
            chatActionStripScroll.visibility = if (visible) View.GONE else View.VISIBLE
        }
        if (visible && isPinnedNearBottom) {
            scrollToBottom(force = true)
        }
    }

    fun detach() {
        isDetached = true
        stopAgentOrLoad("Detached")
        setKeepScreenOn(false)
        isRecordingAudioFlag.set(false)
        dismissActiveSheetDialog()
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        historySheetController.dismiss()
        toolsSheetsController.dismiss()
        orchestrator.removeListener(this)
        clearPendingAttachments()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { voiceLoopController.destroy() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        runCatching { netExecutor.shutdownNow() }
        runCatching { audioExecutor.shutdownNow() }
        runCatching { ragIoExecutor.shutdownNow() }
    }

    private fun setKeepScreenOn(keepOn: Boolean) {
        val win = (context as? Activity)?.window ?: return
        postUiSafe {
            if (keepOn) {
                win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun dismissActiveSheetDialog() {
        runCatching { activeSheetDialog?.dismiss() }
        activeSheetDialog = null
        tvTempValRef = null
        tvTopPValRef = null
        tvTopKValRef = null
        tvPresValRef = null
        tvRepValRef = null
        tvMaxTokValRef = null
        seekTempRef = null
        seekTopPRef = null
        seekTopKRef = null
        seekPresRef = null
        seekRepRef = null
        seekMaxTokRef = null
        etCustomSysPromptRef = null
        presetChips.clear()
        sysChips.clear()
        thinkModeChips.clear()
        visionBudgetChips.clear()
    }

    fun prefillPrompt(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (::etPrompt.isInitialized) {
            etPrompt.setText(clean)
            etPrompt.setSelection(clean.length)
            etPrompt.requestFocus()
        }
    }

    /**
     * Cross-app Orb -> Chat handoff ("Continue in Full Chat").
     */
    fun openSharedSession(sessionId: String) {
        val found = store.getSessionById(sessionId)
        if (found != null) {
            switchSession(found)
        }
    }

    private fun insertTextIntoComposer(snippet: String) {
        val clean = snippet.trim()
        if (clean.isEmpty() || !::etPrompt.isInitialized) return
        val existing = etPrompt.text.toString().trim()
        etPrompt.setText(if (existing.isEmpty()) clean else "$existing\n$clean")
        etPrompt.setSelection(etPrompt.text.length)
        etPrompt.requestFocus()
    }

    private fun updateVoiceChipUi(state: AgentVoiceLoopController.VoiceState) {
        if (!::btnVoiceLoopToggle.isInitialized) return
        when (state) {
            AgentVoiceLoopController.VoiceState.LISTENING -> {
                btnVoiceLoopToggle.text = "🎙 Listening"
                btnVoiceLoopToggle.setTextColor(colorDanger)
            }
            AgentVoiceLoopController.VoiceState.THINKING -> {
                btnVoiceLoopToggle.text = "🎙 Thinking"
                btnVoiceLoopToggle.setTextColor(colorReasoning)
            }
            AgentVoiceLoopController.VoiceState.SPEAKING -> {
                btnVoiceLoopToggle.text = "🔊 Speaking"
                btnVoiceLoopToggle.setTextColor(colorSuccess)
            }
            AgentVoiceLoopController.VoiceState.IDLE -> {
                btnVoiceLoopToggle.text = if (voiceLoopController.isVoiceLoopActive()) "🎙 Loop On" else "🎙 Voice"
                btnVoiceLoopToggle.setTextColor(if (voiceLoopController.isVoiceLoopActive()) colorCyan else colorMutedBright)
            }
        }
    }

    private fun initTts() {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                runCatching { tts?.language = Locale.getDefault() }
            }
        }
    }

    private fun speakText(text: String) {
        val clean = text.replace("\\s+".toRegex(), " ").trim().take(1400)
        if (clean.isEmpty() || !ttsReady) return
        runCatching {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "asm_chat_tts")
        }
    }

    override fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot) {
        val loaded = snapshot.activeModelId != null
        val modelTag = snapshot.activeModelName ?: "Standby (No Model Loaded)"
        val tpsPart = if (snapshot.tokensPerSec > 0.1f) String.format(Locale.US, " · %.1f tok/s", snapshot.tokensPerSec) else ""

        // Auto-apply model-recommended profile when a new model becomes active
        if (loaded && autoApplyModelPreset && snapshot.activeModelId != lastAutoAppliedModelId) {
            lastAutoAppliedModelId = snapshot.activeModelId
            applyRecommendedProfileForModel(snapshot.activeFileName ?: snapshot.activeModelId ?: "")
        }

        if (::tvRamStatus.isInitialized) {
            val roleSuffix = snapshot.activeRoleTag?.let { " [$it]" }.orEmpty()
            tvRamStatus.text = "$modelTag$roleSuffix$tpsPart"
            tvRamMetrics.text = "${snapshot.estimatedUsedTokens}/${snapshot.effectiveContext} tok · ~${snapshot.ramUsedMb}MB · Free ${snapshot.freeOsRamMb}MB"
            updateModelStatusPill(loaded)
            updateToggleLabels()
            updateAudioChipLabel(snapshot)
        }
        if (::tvModelsRamBar.isInitialized) {
            val embTag = if (snapshot.embedderReady) "Vector RAG: ${snapshot.activeEmbedderName ?: "EmbeddingGemma 2"}" else "RAG: ${store.getFtsModeLabel()}"
            tvModelsRamBar.text = "Active: $modelTag | Free OS: ${snapshot.freeOsRamMb} MB | $embTag"
            refreshEngineSettingsPills(snapshot)
            renderModelsList()
            renderHfResults()
        }
    }

    private fun applyRecommendedProfileForModel(modelKey: String) {
        val profile = ModelProfileRegistry.resolveProfile(
            modelIdOrFileName = modelKey,
            thinkingMode = thinkingMode,
            hasVisionOrTools = false,
            workspaceProfile = orchestrator.getSnapshot().workspaceProfile
        )
        temperature = profile.temperature
        topP = profile.topP
        topK = profile.topK
        presencePenalty = profile.presencePenalty
        repeatPenalty = profile.repeatPenalty
        if (profile.family == ModelFamily.LFM_3) {
            // Mandatory LFM3 guard: default Thinking ON & repetition_penalty >= 1.1
            thinkingMode = ThinkingBudgetMode.SHORT_256
            repeatPenalty = maxOf(1.10f, repeatPenalty)
        }
        saveTuningPrefs()
    }

    private fun updateAudioChipLabel(snap: AsmRuntimeSnapshot) {
        if (!::btnAudioClip.isInitialized) return
        when {
            isRecordingAudioFlag.get() -> {
                btnAudioClip.text = "⏹ Stop WAV"
                btnAudioClip.setTextColor(colorDanger)
            }
            isListeningMic -> {
                btnAudioClip.text = "Listening..."
                btnAudioClip.setTextColor(colorDanger)
            }
            snap.hasNativeAudio -> {
                btnAudioClip.text = "🎙 Audio Clip"
                btnAudioClip.setTextColor(colorCyan)
            }
            else -> {
                btnAudioClip.text = "🎙 Dictate"
                btnAudioClip.setTextColor(colorAccentText)
            }
        }
    }

    private fun updateModelStatusPill(loaded: Boolean) {
        if (!::btnModelStatusPill.isInitialized) return
        val dotColor = when {
            isAutoLoading.get() -> colorCyan
            loaded -> colorSuccess
            modelManager.getAllModelsIncludingByom().any {
                !it.isMicroSlot && it.engineRoute != EngineRoute.MEDIAPIPE_EMBEDDER && modelManager.isModelInstalled(it)
            } -> colorWarning
            else -> colorMuted
        }
        if (::viewModelStatusDot.isInitialized) {
            viewModelStatusDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
        }
        if (isAutoLoading.get()) {
            btnModelStatusPill.text = "Loading…"
            btnModelStatusPill.setTextColor(colorCyan)
            btnModelStatusPill.background = makeRoundDrawable(colorSurface, colorCyan, 10)
            return
        }
        if (loaded) {
            btnModelStatusPill.text = if (isGenerating) "Busy" else "Ready"
            btnModelStatusPill.setTextColor(colorSuccess)
            btnModelStatusPill.background = makeRoundDrawable(
                if (isDarkTheme) 0xFF0A1F18.toInt() else 0xFFECFDF5.toInt(),
                colorSuccess,
                10
            )
        } else {
            val hasInstalled = modelManager.getAllModelsIncludingByom().any {
                !it.isMicroSlot && it.engineRoute != EngineRoute.MEDIAPIPE_EMBEDDER && modelManager.isModelInstalled(it)
            }
            btnModelStatusPill.text = if (hasInstalled) "Load" else "No Model"
            val pillColor = if (hasInstalled) colorWarning else colorMuted
            btnModelStatusPill.setTextColor(pillColor)
            btnModelStatusPill.background = makeRoundDrawable(
                if (hasInstalled) {
                    if (isDarkTheme) 0xFF1F1708.toInt() else 0xFFFFFBEB.toInt()
                } else {
                    colorSurface
                },
                if (hasInstalled) colorWarning else colorBorder,
                10
            )
        }
    }

    private fun selectEligibleAutoLoadModel(): Pair<LocalModelManager.ModelPreset?, String?> {
        return orchestrator.selectEligibleAutoLoadModel()
    }

    private fun reloadActiveOrLastModel() {
        if (!isUiAlive()) return
        val snap = orchestrator.getSnapshot()
        if (snap.activeModelId != null) {
            FerriteDialogCompat.showDialog(
                context = context,
                title = snap.activeModelName ?: "Loaded Model",
                message = "Loaded via ${snap.backendLabel} (~${snap.ramUsedMb} MB RAM). Unload to release memory?",
                positiveText = "Unload RAM",
                onPositive = {
                    stopAgentOrLoad("Model unloaded")
                    orchestrator.unloadModelAsync("Unloaded by user")
                    Toast.makeText(context, "Model RAM released", Toast.LENGTH_SHORT).show()
                },
                negativeText = "Keep Loaded",
                isDark = isDarkTheme,
                onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
            )?.let { activeDialogs.add(it) }
            return
        }
        if (!isAutoLoading.compareAndSet(false, true)) {
            Toast.makeText(context, "Model is already loading…", Toast.LENGTH_SHORT).show()
            return
        }
        val (target, reason) = selectEligibleAutoLoadModel()
        if (target == null) {
            isAutoLoading.set(false)
            updateModelStatusPill(false)
            Toast.makeText(context, reason ?: "No eligible model found.", Toast.LENGTH_LONG).show()
            return
        }
        val loadSeq = activeGenerationSeq.incrementAndGet()
        updateModelStatusPill(false)
        val modelFile = modelManager.getModelFile(target)
        val mmprojFile = modelManager.getMmprojFile(target)
        Toast.makeText(context, "Loading ${target.title}...", Toast.LENGTH_SHORT).show()
        orchestrator.loadModelAsync(target, modelFile, mmprojFile) { res ->
            postUiSafe {
                isAutoLoading.set(false)
                if (activeGenerationSeq.get() != loadSeq) {
                    updateModelStatusPill(orchestrator.isModelLoaded())
                    return@postUiSafe
                }
                res.onSuccess {
                    prefs.edit().putString("asm_last_loaded_model_file", target.fileName).apply()
                    Toast.makeText(context, "Ready: ${target.title}", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: "Load failed", Toast.LENGTH_LONG).show()
                }
                updateModelStatusPill(orchestrator.isModelLoaded())
            }
        }
    }

    private fun saveTuningPrefs() {
        prefs.edit()
            .putBoolean(ModelProfileRegistry.PREF_AUTO_APPLY_PRESET, autoApplyModelPreset)
            .putString(ModelProfileRegistry.PREF_THINKING_BUDGET, thinkingMode.id)
            .putBoolean("asm_thinking_enabled", thinkingMode != ThinkingBudgetMode.OFF)
            .putInt(ModelProfileRegistry.PREF_VISION_BUDGET, visionBudget.tokens)
            .putString("asm_tuning_preset", tuningPreset)
            .putFloat("asm_temperature", temperature)
            .putFloat("asm_top_p", topP)
            .putInt(ModelProfileRegistry.PREF_TOP_K, topK)
            .putFloat(ModelProfileRegistry.PREF_PRESENCE_PENALTY, presencePenalty)
            .putFloat(ModelProfileRegistry.PREF_REPEAT_PENALTY, repeatPenalty)
            .putInt("asm_max_tokens", maxTokens)
            .putString("asm_system_prompt_preset", systemPromptPreset)
            .putString("asm_system_prompt_custom", systemPromptCustom)
            .apply()
    }

    // -------------------------------------------------------------------------
    // CHAT TAB UI
    // -------------------------------------------------------------------------

    private fun buildChatUi() {
        chatHost.removeAllViews()
        chatHost.orientation = LinearLayout.VERTICAL
        chatHost.setBackgroundColor(colorBg)

        // 1. Compact 48dp Header Card (Merged Title + Chats ▾ + Model Dot + Status + RAG + Gear)
        val telemetryCard = makeCardContainer(padH = 10, padV = 6).apply {
            orientation = LinearLayout.VERTICAL
        }
        val compactHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }

        // Merged Thread Title + Chats ▾ + Live Model Status Dot
        val titleSelectorBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = makeRoundDrawable(colorSurface, colorBorder, 10)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { openHistoryDrawer() }
        }
        viewModelStatusDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(7)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorMuted)
            }
        }
        val titleStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvSessionTitle = TextView(context).apply {
            text = "${activeSession.title} ▾"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvRamStatus = TextView(context).apply {
            text = "Standby (No Model Loaded)"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleStack.addView(tvSessionTitle)
        titleStack.addView(tvRamStatus)
        titleSelectorBtn.addView(viewModelStatusDot)
        titleSelectorBtn.addView(titleStack)

        btnModelStatusPill = TextView(context).apply {
            text = "No Model"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = makeRoundDrawable(colorSurface, colorBorder, 10)
            setOnClickListener { reloadActiveOrLastModel() }
        }

        btnRagToggle = makeActionChip("RAG", colorSuccess) {
            openRagDocsBottomSheet()
        }

        btnTuneToggle = TextView(context).apply {
            text = "⚙"
            contentDescription = "AI Sampling & Session Tuning"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 10)
            setOnClickListener { openTuningBottomSheet() }
        }

        compactHeaderRow.addView(titleSelectorBtn)
        compactHeaderRow.addView(btnModelStatusPill, wrapMarginEnd(6))
        compactHeaderRow.addView(btnRagToggle, wrapMarginEnd(6))
        compactHeaderRow.addView(btnTuneToggle)
        telemetryCard.addView(compactHeaderRow)

        // Secondary Horizontal Action Strip (auto-hidden when IME keyboard is raised)
        chatActionStripScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = if (isImeVisible) View.GONE else View.VISIBLE
            setPadding(0, dp(6), 0, 0)
        }
        val actionStripRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnNewChat = makeActionChip("+ New", colorCyan) { startNewSession() }
        val btnChats = makeActionChip("Chats", colorMutedBright) { openHistoryDrawer() }
        val btnSkills = makeActionChip("⚡ Skills", colorCyan) { toolsSheetsController.openQuickSkillsSheet() }
        btnBrainChip = makeActionChip("🧠 Brain", colorWarning) { toolsSheetsController.openBrainFactsSheet() }
        btnVoiceLoopToggle = makeActionChip("🎙 Voice", colorMutedBright) {
            if (voiceLoopController.isVoiceLoopActive()) {
                voiceLoopController.stopAll()
            } else {
                voiceLoopController.startVoiceTurn()
            }
        }
        btnThinkToggle = makeActionChip("Think", colorReasoning) {
            thinkingMode = when (thinkingMode) {
                ThinkingBudgetMode.OFF -> ThinkingBudgetMode.SHORT_256
                ThinkingBudgetMode.SHORT_256 -> ThinkingBudgetMode.FULL
                ThinkingBudgetMode.FULL -> ThinkingBudgetMode.OFF
            }
            saveTuningPrefs()
            updateToggleLabels()
        }
        btnTtsToggle = makeActionChip(if (ttsAutoRead) "TTS On" else "TTS", if (ttsAutoRead) colorSuccess else colorMutedBright) {
            ttsAutoRead = !ttsAutoRead
            updateToggleLabels()
        }
        val btnExportMd = makeActionChip("⤵ .md", colorCyan) {
            onExportSingleChat(activeSession, DataExportHubController.SingleChatFormat.MARKDOWN)
        }
        tvRamMetrics = TextView(context).apply {
            text = "0/${currentCtx} tok · ~64MB"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        actionStripRow.addView(btnNewChat, wrapMarginEnd(6))
        actionStripRow.addView(btnChats, wrapMarginEnd(6))
        actionStripRow.addView(btnSkills, wrapMarginEnd(6))
        actionStripRow.addView(btnBrainChip, wrapMarginEnd(6))
        actionStripRow.addView(btnVoiceLoopToggle, wrapMarginEnd(6))
        actionStripRow.addView(btnThinkToggle, wrapMarginEnd(6))
        actionStripRow.addView(btnTtsToggle, wrapMarginEnd(6))
        actionStripRow.addView(btnExportMd, wrapMarginEnd(6))
        actionStripRow.addView(tvRamMetrics)
        chatActionStripScroll.addView(actionStripRow)
        telemetryCard.addView(chatActionStripScroll)

        chatHost.addView(telemetryCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        // 2. Messages Scroll Area + Pinned Auto-Scroll + 48dp Jump-to-Bottom Pill
        val scrollFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        chatScroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        chatList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }
        chatScroll.addView(chatList)
        btnJumpToBottom = TextView(context).apply {
            text = "↓"
            contentDescription = "Jump to latest message"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorCyan)
                setStroke(dp(1), Color.WHITE)
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(10)
                bottomMargin = dp(10)
            }
            setOnClickListener {
                isPinnedNearBottom = true
                visibility = View.GONE
                scrollToBottom(force = true)
            }
        }
        chatScroll.viewTreeObserver.addOnScrollChangedListener {
            if (!::chatScroll.isInitialized || !::chatList.isInitialized) return@addOnScrollChangedListener
            val contentBottom = chatList.bottom
            val viewportBottom = chatScroll.scrollY + chatScroll.height
            val nearBottom = (contentBottom - viewportBottom) <= dp(48)
            isPinnedNearBottom = nearBottom
            val shouldShowJump = !nearBottom && chatList.height > chatScroll.height + dp(48)
            btnJumpToBottom.visibility = if (shouldShowJump) View.VISIBLE else View.GONE
        }
        scrollFrame.addView(chatScroll)
        scrollFrame.addView(btnJumpToBottom)
        chatHost.addView(scrollFrame)

        // 3. Pending Multimodal Attachment Bar (Vision Bitmap / OCR / Audio WAV)
        attachmentRow = makeCardContainer(padH = 12, padV = 8).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        ivAttachmentThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            background = makeRoundDrawable(colorBg, colorBorder, 8)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                marginEnd = dp(8)
            }
        }
        tvAttachmentLabel = TextView(context).apply {
            setTextColor(colorReasoning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClearAttach = makeActionChip("Clear", colorMutedBright) {
            clearPendingAttachments()
        }
        attachmentRow.addView(ivAttachmentThumb)
        attachmentRow.addView(tvAttachmentLabel)
        attachmentRow.addView(btnClearAttach)
        chatHost.addView(attachmentRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        // 4. Docked Bottom Composer with v6.0 Context Strip
        val composerCard = makeCardContainer(padH = 12, padV = 8).apply {
            orientation = LinearLayout.VERTICAL
        }
        val attachScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val quickAttachRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnLastShot = makeActionChip("Last Smart Shot", colorCyan) { attachLastSmartScreenshot() }
        btnAudioClip = makeActionChip("🎙 Audio Clip", colorAccentText) { handleAudioClipOrDictateTap() }
        val btnClipVault = makeActionChip("Clipboard Vault", colorMutedBright) { openClipboardVaultPickerSheet() }
        val btnRagDocs = makeActionChip("RAG Docs", colorReasoning) { openRagDocsBottomSheet() }
        val btnCamOcr = makeActionChip("Camera", colorMutedBright) { onCaptureCameraImage() }
        val btnGalOcr = makeActionChip("Gallery", colorMutedBright) { onPickGalleryImage() }

        quickAttachRow.addView(btnLastShot, wrapMarginEnd(6))
        quickAttachRow.addView(btnAudioClip, wrapMarginEnd(6))
        quickAttachRow.addView(btnClipVault, wrapMarginEnd(6))
        quickAttachRow.addView(btnRagDocs, wrapMarginEnd(6))
        quickAttachRow.addView(btnCamOcr, wrapMarginEnd(6))
        quickAttachRow.addView(btnGalOcr)
        attachScroll.addView(quickAttachRow)

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etPrompt = EditText(context).apply {
            hint = "Ask Gemma 4 / Qwen3.5 / LFM3 or /skill..."
            setHintTextColor(colorMuted)
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            minHeight = dp(48)
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(6), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setText(sessionDrafts[activeSession.id].orEmpty())
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    handleSendOrStop()
                    true
                } else false
            }
        }
        btnSendStop = TextView(context).apply {
            text = "Send"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(68)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = makeRoundDrawable(colorAccent, colorAccent, 12)
            setOnClickListener { handleSendOrStop() }
        }
        inputRow.addView(etPrompt)
        inputRow.addView(btnSendStop)

        // Compact Slash Commands Strip (/sum, /ocr, /tldr, /fix, /translate)
        val slashScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val slashRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf(
            "/sum" to "Summarize concisely in 3 bullets: ",
            "/ocr" to "Read & organize the attached screenshot or OCR text: ",
            "/tldr" to "TL;DR key takeaways & next actions: ",
            "/fix" to "Check and fix mistakes/grammar clearly: ",
            "/translate" to "Translate clearly into English: "
        ).forEach { (cmd, template) ->
            slashRow.addView(makeActionChip(cmd, colorCyan) {
                if (cmd == "/ocr" && pendingOcrBitmap == null && pendingOcrAttachment == null) {
                    attachLastSmartScreenshot()
                }
                val existing = etPrompt.text.toString().trim()
                val nextText = if (existing.isEmpty()) template else "$template$existing"
                etPrompt.setText(nextText)
                etPrompt.setSelection(nextText.length)
            }, wrapMarginEnd(6))
        }
        slashScroll.addView(slashRow)

        composerCard.addView(slashScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        composerCard.addView(attachScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        composerCard.addView(inputRow)
        chatHost.addView(composerCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
    }

    // -------------------------------------------------------------------------
    // CHAT CONTEXT INTEGRATIONS (Smart Shot, Audio Clip / Dictation, Clipboard Vault, RAG Docs)
    // -------------------------------------------------------------------------

    private fun attachLastSmartScreenshot() {
        val path = prefs.getString(SmartScreenshotController.KEY_LAST_SMART_SHOT_PATH, "")?.trim().orEmpty()
        val file = if (path.isNotBlank()) File(path) else File(context.cacheDir, "last_smart_shot.png")
        if (!file.exists() || file.length() < 64L) {
            Toast.makeText(context, "No Smart Screenshot captured yet. Take a cutout first!", Toast.LENGTH_LONG).show()
            return
        }
        netExecutor.execute {
            val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            postUiSafe {
                if (bmp == null) {
                    Toast.makeText(context, "Could not decode last Smart Screenshot", Toast.LENGTH_SHORT).show()
                    return@postUiSafe
                }
                val scaled = scaleBitmapIfNeeded(bmp, maxEdge = 1024)
                if (scaled != bmp && !bmp.isRecycled) runCatching { bmp.recycle() }
                val prev = pendingOcrBitmap
                pendingOcrBitmap = scaled
                if (prev != null && prev != inFlightImageBitmap && !prev.isRecycled) {
                    runCatching { prev.recycle() }
                }
                ivAttachmentThumb.setImageBitmap(scaled)
                ivAttachmentThumb.visibility = View.VISIBLE
                runOcrOnBitmap(scaled, "Last Smart Screenshot", hasBitmap = true, indexIntoMultimodalRag = true)
            }
        }
    }

    private fun handleAudioClipOrDictateTap() {
        val snap = orchestrator.getSnapshot()
        if (isRecordingAudioFlag.get()) {
            isRecordingAudioFlag.set(false)
            updateAudioChipLabel(snap)
            return
        }
        if (snap.hasNativeAudio) {
            startRawWavAudioClipRecording()
        } else {
            // Mandatory v5.4 UX: offline Android SpeechRecognizer dictation fallback on non-audio models (Qwen3.5 / LFM3)
            toggleOfflineDictationFallback()
        }
    }

    private fun startRawWavAudioClipRecording() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(context, "Microphone permission required; falling back to dictation", Toast.LENGTH_SHORT).show()
            toggleOfflineDictationFallback()
            return
        }
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (t: Throwable) {
            Toast.makeText(context, "AudioRecord unavailable: ${t.message}", Toast.LENGTH_SHORT).show()
            toggleOfflineDictationFallback()
            return
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            toggleOfflineDictationFallback()
            return
        }

        isRecordingAudioFlag.set(true)
        updateAudioChipLabel(orchestrator.getSnapshot())
        Toast.makeText(context, "Recording 16 kHz audio for Gemma 4 CPU encoder (tap again to stop)...", Toast.LENGTH_SHORT).show()

        audioExecutor.execute {
            val pcmOut = ByteArrayOutputStream()
            val buf = ByteArray(minBuf)
            val startMs = System.currentTimeMillis()
            try {
                recorder.startRecording()
                while (isRecordingAudioFlag.get() && (System.currentTimeMillis() - startMs) < 28_000L) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) pcmOut.write(buf, 0, read)
                }
            } catch (_: Throwable) {
            } finally {
                isRecordingAudioFlag.set(false)
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
            val pcmBytes = pcmOut.toByteArray()
            val durSec = (pcmBytes.size / (sampleRate * 2f)).coerceAtLeast(0.1f)
            val wav = if (pcmBytes.size > 640) wrapPcm16ToWav(pcmBytes, sampleRate) else null
            postUiSafe {
                updateAudioChipLabel(orchestrator.getSnapshot())
                if (wav != null) {
                    pendingAudioWav = wav
                    pendingAudioDurationSec = durSec
                    refreshAttachmentBanner()
                    Toast.makeText(
                        context,
                        String.format(Locale.US, "Attached %.1fs 16kHz WAV clip for Gemma 4 Audio", durSec),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(context, "Audio clip too short", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun wrapPcm16ToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * 2
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
        header[20] = 1; header[21] = 0
        header[22] = 1; header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = 2; header[33] = 0
        header[34] = 16; header[35] = 0
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (pcm.size and 0xff).toByte()
        header[41] = ((pcm.size shr 8) and 0xff).toByte()
        header[42] = ((pcm.size shr 16) and 0xff).toByte()
        header[43] = ((pcm.size shr 24) and 0xff).toByte()
        return header + pcm
    }

    private fun toggleOfflineDictationFallback() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Toast.makeText(context, "Offline speech dictation unavailable on this device", Toast.LENGTH_SHORT).show()
            return
        }
        if (isListeningMic) {
            runCatching { speechRecognizer?.stopListening() }
            isListeningMic = false
            updateAudioChipLabel(orchestrator.getSnapshot())
            return
        }
        runCatching { speechRecognizer?.destroy() }
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListeningMic = true
                updateAudioChipLabel(orchestrator.getSnapshot())
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                isListeningMic = false
                updateAudioChipLabel(orchestrator.getSnapshot())
            }
            override fun onError(error: Int) {
                isListeningMic = false
                updateAudioChipLabel(orchestrator.getSnapshot())
            }
            override fun onResults(results: Bundle?) {
                isListeningMic = false
                updateAudioChipLabel(orchestrator.getSnapshot())
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (spoken.isNotBlank()) {
                    val existing = etPrompt.text.toString().trim()
                    etPrompt.setText(if (existing.isEmpty()) spoken else "$existing $spoken")
                    etPrompt.setSelection(etPrompt.text.length)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        runCatching { sr.startListening(intent) }
    }

    private fun openClipboardVaultPickerSheet() {
        toolsSheetsController.openClipboardVaultSheet()
    }

    private fun openRagDocsBottomSheet() {
        toolsSheetsController.openRagDocsSheet()
    }

    // -------------------------------------------------------------------------
    // TUNING BOTTOM SHEET (v5.4 Sampling + Thinking Mode + Vision Budget)
    // -------------------------------------------------------------------------

    private fun openTuningBottomSheet() {
        openStandardBottomSheet("AI Sampling & Model Tuning") { bodyCol ->
            // Auto-Apply Model Preset toggle row
            val autoRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = makeRoundDrawable(colorSurface, colorBorder, 12)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            }
            autoRow.addView(TextView(context).apply {
                text = "Auto-Apply Model Preset on Load"
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val autoPill = makeActionChip(if (autoApplyModelPreset) "ON" else "OFF", if (autoApplyModelPreset) colorSuccess else colorMutedBright) {
                autoApplyModelPreset = !autoApplyModelPreset
                saveTuningPrefs()
                dismissActiveSheetDialog()
                openTuningBottomSheet()
            }
            autoRow.addView(autoPill)
            bodyCol.addView(autoRow)

            // Thinking Mode pill row (Off / Short 256 / Full)
            bodyCol.addView(makeSectionLabel("Thinking Mode (Native ThinkingConfig on LiteRT)"))
            val thinkRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            }
            thinkModeChips.clear()
            ThinkingBudgetMode.values().forEachIndexed { idx, mode ->
                val chip = makeActionChip(mode.label, colorMutedBright) {
                    thinkingMode = mode
                    saveTuningPrefs()
                    refreshTuningUi()
                    updateToggleLabels()
                }.apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < 2) marginEnd = dp(6)
                    }
                }
                thinkModeChips[mode] = chip
                thinkRow.addView(chip)
            }
            bodyCol.addView(thinkRow)

            // Vision Token Budget pill row (140 / 280 / 560)
            bodyCol.addView(makeSectionLabel("Vision Token Budget (Image Resize)"))
            val visRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(14)
                }
            }
            visionBudgetChips.clear()
            VisionTokenBudget.values().forEachIndexed { idx, vb ->
                val chip = makeActionChip("${vb.tokens} tok", colorMutedBright) {
                    visionBudget = vb
                    saveTuningPrefs()
                    refreshTuningUi()
                }.apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < 2) marginEnd = dp(6)
                    }
                }
                visionBudgetChips[vb] = chip
                visRow.addView(chip)
            }
            bodyCol.addView(visRow)

            // Quick sampling presets
            val presetRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(14)
                }
            }
            presetChips.clear()
            listOf("focused" to "Focused", "balanced" to "Balanced", "creative" to "Creative").forEachIndexed { idx, (id, label) ->
                val chip = makeActionChip(label, colorMutedBright) {
                    applyTuningPreset(id)
                }.apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < 2) marginEnd = dp(6)
                    }
                }
                presetChips[id] = chip
                presetRow.addView(chip)
            }
            bodyCol.addView(presetRow)

            // Full-width precision sliders with flanking 40dp -/+ steppers (Safeguard #1)
            val tempCtrl = buildPrecisionSliderControl(
                title = "Temperature",
                initialValueText = String.format(Locale.US, "%.2f", temperature),
                max = 29,
                initialProgress = (((temperature - 0.05f) / 0.05f).roundToInt()).coerceIn(0, 29),
                step = 1,
                accentColor = colorAccent
            ) { p, commit ->
                temperature = (0.05f + p * 0.05f).coerceIn(0.05f, 1.50f)
                tuningPreset = "custom"
                tvTempValRef?.text = String.format(Locale.US, "%.2f", temperature)
                if (commit) saveTuningPrefs()
                refreshTuningSheetChipStates()
            }
            tvTempValRef = tempCtrl.second; seekTempRef = tempCtrl.third
            bodyCol.addView(tempCtrl.first)

            val topPCtrl = buildPrecisionSliderControl(
                title = "Top-P Nucleus",
                initialValueText = String.format(Locale.US, "%.2f", topP),
                max = 12,
                initialProgress = (((topP - 0.40f) / 0.05f).roundToInt()).coerceIn(0, 12),
                step = 1,
                accentColor = colorAccent
            ) { p, commit ->
                topP = (0.40f + p * 0.05f).coerceIn(0.40f, 1.00f)
                tuningPreset = "custom"
                tvTopPValRef?.text = String.format(Locale.US, "%.2f", topP)
                if (commit) saveTuningPrefs()
                refreshTuningSheetChipStates()
            }
            tvTopPValRef = topPCtrl.second; seekTopPRef = topPCtrl.third
            bodyCol.addView(topPCtrl.first)

            val topKCtrl = buildPrecisionSliderControl(
                title = "Top-K",
                initialValueText = "$topK",
                max = 127,
                initialProgress = (topK - 1).coerceIn(0, 127),
                step = 4,
                accentColor = colorAccent
            ) { p, commit ->
                topK = (p + 1).coerceIn(1, 128)
                tuningPreset = "custom"
                tvTopKValRef?.text = "$topK"
                if (commit) saveTuningPrefs()
                refreshTuningSheetChipStates()
            }
            tvTopKValRef = topKCtrl.second; seekTopKRef = topKCtrl.third
            bodyCol.addView(topKCtrl.first)

            val presCtrl = buildPrecisionSliderControl(
                title = "Presence Penalty (Qwen3.5 Anti-Loop)",
                initialValueText = String.format(Locale.US, "%.2f", presencePenalty),
                max = 20,
                initialProgress = (presencePenalty * 10f).roundToInt().coerceIn(0, 20),
                step = 1,
                accentColor = colorReasoning
            ) { p, commit ->
                presencePenalty = (p / 10f).coerceIn(0.0f, 2.0f)
                tvPresValRef?.text = String.format(Locale.US, "%.2f", presencePenalty)
                if (commit) saveTuningPrefs()
            }
            tvPresValRef = presCtrl.second; seekPresRef = presCtrl.third
            bodyCol.addView(presCtrl.first)

            val repCtrl = buildPrecisionSliderControl(
                title = "Repetition Penalty (LFM3 Guard >= 1.10)",
                initialValueText = String.format(Locale.US, "%.2f", repeatPenalty),
                max = 11,
                initialProgress = (((repeatPenalty - 0.85f) / 0.05f).roundToInt()).coerceIn(0, 11),
                step = 1,
                accentColor = colorReasoning
            ) { p, commit ->
                repeatPenalty = (0.85f + p * 0.05f).coerceIn(0.85f, 1.40f)
                tvRepValRef?.text = String.format(Locale.US, "%.2f", repeatPenalty)
                if (commit) saveTuningPrefs()
            }
            tvRepValRef = repCtrl.second; seekRepRef = repCtrl.third
            bodyCol.addView(repCtrl.first)

            val maxTokCtrl = buildPrecisionSliderControl(
                title = "Max Output Tokens",
                initialValueText = "$maxTokens",
                max = 30,
                initialProgress = ((maxTokens - 128) / 64).coerceIn(0, 30),
                step = 1,
                accentColor = colorReasoning
            ) { p, commit ->
                maxTokens = (128 + p * 64).coerceIn(128, 2048)
                tvMaxTokValRef?.text = "$maxTokens"
                if (commit) saveTuningPrefs()
            }
            tvMaxTokValRef = maxTokCtrl.second; seekMaxTokRef = maxTokCtrl.third
            bodyCol.addView(maxTokCtrl.first)

            // System Prompt Preset Section
            bodyCol.addView(makeSectionLabel("System Prompt Preset"))
            val sysRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            sysChips.clear()
            listOf("assistant" to "Assistant", "concise" to "Concise", "coder" to "Coder", "custom" to "Custom").forEachIndexed { idx, (id, label) ->
                val chip = makeActionChip(label, colorMutedBright) {
                    systemPromptPreset = id
                    saveTuningPrefs()
                    refreshTuningUi()
                }.apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < 3) marginEnd = dp(6)
                    }
                }
                sysChips[id] = chip
                sysRow.addView(chip)
            }
            bodyCol.addView(sysRow)

            val customPromptInput = EditText(context).apply {
                hint = "Custom system instruction..."
                setText(systemPromptCustom)
                setHintTextColor(colorMuted)
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                minHeight = dp(48)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundDrawable(colorSurface, colorBorder, 12)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        systemPromptCustom = s?.toString().orEmpty()
                        saveTuningPrefs()
                    }
                    override fun afterTextChanged(s: Editable?) {}
                })
            }
            etCustomSysPromptRef = customPromptInput
            bodyCol.addView(customPromptInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            })

            val snap = orchestrator.getSnapshot()
            if (snap.activeModelId != null) {
                bodyCol.addView(makeActionChip("Unload Active Model (~${snap.ramUsedMb} MB)", colorWarning) {
                    orchestrator.unloadModelAsync("Unloaded from tuning sheet")
                    Toast.makeText(context, "Model RAM released", Toast.LENGTH_SHORT).show()
                    dismissActiveSheetDialog()
                }.apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                })
            }
            bodyCol.addView(makeMutedDestructiveChip("Clear Current Session") {
                confirmClearCurrentSession()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            refreshTuningUi()
        }
    }

    private fun confirmClearCurrentSession() {
        if (!isUiAlive()) return
        FerriteDialogCompat.showDialog(
            context = context,
            title = "Clear Chat Session?",
            message = "Remove all messages in '${activeSession.title}' from local SQLite storage?",
            positiveText = "Clear Session",
            positiveDestructive = true,
            onPositive = {
                stopAgentOrLoad("Session cleared")
                sessionDrafts.remove(activeSession.id)
                store.deleteSession(activeSession.id)
                activeSession = store.ensureDefaultSession()
                messages = store.getMessages(activeSession.id).toMutableList()
                orchestrator.setSharedSessionId(activeSession.id)
                if (::etPrompt.isInitialized) etPrompt.setText(sessionDrafts[activeSession.id].orEmpty())
                ragIoExecutor.execute { runCatching { orchestrator.onNewConversationStarted() } }
                renderChatMessages()
                dismissActiveSheetDialog()
                Toast.makeText(context, "Chat session cleared", Toast.LENGTH_SHORT).show()
            },
            negativeText = "Cancel",
            isDark = isDarkTheme,
            onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
        )?.let { activeDialogs.add(it) }
    }

    private fun applyTuningPreset(presetId: String) {
        tuningPreset = presetId
        when (presetId) {
            "focused" -> {
                temperature = 0.20f; topP = 0.85f; topK = 20; maxTokens = 512
            }
            "creative" -> {
                temperature = 1.00f; topP = 0.95f; topK = 64; maxTokens = 1024
            }
            else -> {
                tuningPreset = "balanced"
                temperature = 0.70f; topP = 0.90f; topK = 40; maxTokens = 768
            }
        }
        saveTuningPrefs()
        refreshTuningUi()
        updateToggleLabels()
    }

    private fun refreshTuningSheetChipStates() {
        presetChips.forEach { (id, chip) ->
            val active = tuningPreset == id
            chip.setTextColor(if (active) Color.WHITE else colorMutedBright)
            chip.background = makeRoundDrawable(if (active) colorAccent else colorSurface, if (active) colorAccent else colorBorder, 12)
        }
        sysChips.forEach { (id, chip) ->
            val active = systemPromptPreset == id
            chip.setTextColor(if (active) Color.WHITE else colorMutedBright)
            chip.background = makeRoundDrawable(if (active) colorReasoning else colorSurface, if (active) colorReasoning else colorBorder, 12)
        }
        thinkModeChips.forEach { (mode, chip) ->
            val active = thinkingMode == mode
            chip.setTextColor(if (active) Color.WHITE else colorMutedBright)
            chip.background = makeRoundDrawable(if (active) colorReasoning else colorSurface, if (active) colorReasoning else colorBorder, 12)
        }
        visionBudgetChips.forEach { (vb, chip) ->
            val active = visionBudget == vb
            chip.setTextColor(if (active) Color.WHITE else colorMutedBright)
            chip.background = makeRoundDrawable(if (active) colorAccent else colorSurface, if (active) colorAccent else colorBorder, 12)
        }
    }

    private fun refreshTuningUi() {
        tvTempValRef?.text = String.format(Locale.US, "%.2f", temperature)
        tvTopPValRef?.text = String.format(Locale.US, "%.2f", topP)
        tvTopKValRef?.text = "$topK"
        tvPresValRef?.text = String.format(Locale.US, "%.2f", presencePenalty)
        tvRepValRef?.text = String.format(Locale.US, "%.2f", repeatPenalty)
        tvMaxTokValRef?.text = "$maxTokens"
        seekTempRef?.progress = (((temperature - 0.05f) / 0.05f).roundToInt()).coerceIn(0, 29)
        seekTopPRef?.progress = (((topP - 0.40f) / 0.05f).roundToInt()).coerceIn(0, 12)
        seekTopKRef?.progress = (topK - 1).coerceIn(0, 127)
        seekPresRef?.progress = (presencePenalty * 10f).roundToInt().coerceIn(0, 20)
        seekRepRef?.progress = (((repeatPenalty - 0.85f) / 0.05f).roundToInt()).coerceIn(0, 11)
        seekMaxTokRef?.progress = ((maxTokens - 128) / 64).coerceIn(0, 30)
        refreshTuningSheetChipStates()
        etCustomSysPromptRef?.visibility = if (systemPromptPreset == "custom") View.VISIBLE else View.GONE
    }

    private fun resolveSystemBasePrompt(): String {
        return when (systemPromptPreset) {
            "concise" -> "Answer directly in short bullet points or 2 sentences max."
            "coder" -> "Provide concise, production-ready code and minimal prose."
            "custom" -> systemPromptCustom.trim().ifEmpty { "You are a helpful, accurate on-device assistant." }
            else -> "You are a helpful, accurate on-device assistant."
        }
    }

    private fun updateToggleLabels() {
        if (!::btnRagToggle.isInitialized) return
        val enabledDocs = store.listRagDocuments().count { it.enabled }
        val snap = orchestrator.getSnapshot()
        btnThinkToggle.text = when (thinkingMode) {
            ThinkingBudgetMode.OFF -> "Fast"
            ThinkingBudgetMode.SHORT_256 -> "Think 256"
            ThinkingBudgetMode.FULL -> "Think Full"
        }
        btnThinkToggle.setTextColor(if (thinkingMode != ThinkingBudgetMode.OFF) colorReasoning else colorMutedBright)
        val ragKind = if (snap.embedderReady) "Vec" else store.getFtsModeLabel()
        btnRagToggle.text = if (ragEnabled) "$ragKind ($enabledDocs)" else "RAG Off"
        btnRagToggle.setTextColor(if (ragEnabled) colorSuccess else colorMutedBright)
        btnTtsToggle.text = if (ttsAutoRead) "TTS On" else "TTS"
        btnTtsToggle.setTextColor(if (ttsAutoRead) colorSuccess else colorMutedBright)
        if (::btnBrainChip.isInitialized) {
            val factCount = runCatching { store.getCoreFactCount() }.getOrDefault(0)
            btnBrainChip.text = if (factCount > 0) "🧠 Brain ($factCount)" else "🧠 Brain"
        }
    }

    // -------------------------------------------------------------------------
    // MESSAGE RENDERING (Starter Chips, Code Blocks, Thinking Trace, Confirmed App Action Cards)
    // -------------------------------------------------------------------------

    private fun renderChatMessages() {
        if (AppLockManager.isDuressSessionActive()) return
        chatList.removeAllViews()
        tvSessionTitle.text = "${activeSession.title} ▾"
        updateToggleLabels()

        if (messages.isEmpty()) {
            val emptyCard = makeCardContainer(padH = 16, padV = 16).apply {
                orientation = LinearLayout.VERTICAL
            }
            emptyCard.addView(TextView(context).apply {
                text = "Ferrite v6.0 · Offline Edge AI"
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            emptyCard.addView(TextView(context).apply {
                text = "Triple-engine private AI with 4-step ReAct tools, Mem0 Core Brain, FTS5/Vector RAG, and offline Skill Packs. Tap any starter chip — Tier-0 actions run in <5ms, or your pinned model auto-loads automatically."
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(6), 0, dp(12))
            })

            val starters = listOf(
                "Set media volume to 35%" to "🔊 Volume 35%",
                "Turn on Extra Dim at 55% for bedtime" to "🌙 Bedtime Dim",
                "Start a 20 minute audio sleep timer" to "⏱ 20m Sleep Timer",
                "Switch equalizer to Bass preset" to "🎛 Bass EQ",
                "Summarize my attached notes concisely" to "📄 Summarize RAG"
            )
            val chipWrap = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            starters.forEach { (promptText, chipLabel) ->
                chipWrap.addView(makeActionChip("$chipLabel · $promptText", colorAccentText) {
                    prefillPrompt(promptText)
                    handleSendOrStop()
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                })
            }
            emptyCard.addView(chipWrap)
            chatList.addView(emptyCard)
            return
        }

        messages.forEachIndexed { idx, msg ->
            chatList.addView(buildMessageView(msg, idx))
        }
        scrollToBottom(force = isPinnedNearBottom)
    }

    private fun buildMessageView(msg: AsmChatMessageRecord, msgIndex: Int): View {
        val isUser = msg.role == "user"
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (isUser) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundDrawable(
                if (isUser) colorUserBubbleBg else colorCard,
                if (isUser) colorUserBubbleBorder else colorBorder,
                14
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Header line with tabular tok/s + per-message actions (Pin / Edit & Fork / Retry / Speak / Copy)
        val metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val metaText = TextView(context).apply {
            val tpsLabel = if (msg.tokensPerSec > 0.1f) String.format(Locale.US, " · %.1f tok/s", msg.tokensPerSec) else ""
            text = if (isUser) "You" else "${msg.modelLabel ?: "Edge AI"}$tpsLabel"
            setTextColor(if (isUser) colorAccentText else colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        metaRow.addView(metaText)

        if (isUser) {
            metaRow.addView(makeInlineMiniBtn("Pin", colorWarning) {
                val snippet = msg.content.trim().take(200)
                if (snippet.length >= 3) {
                    store.upsertCoreFact(snippet, category = "user", pinned = true)
                    updateToggleLabels()
                    Toast.makeText(context, "Pinned to Core Brain", Toast.LENGTH_SHORT).show()
                }
            })
            metaRow.addView(makeInlineMiniBtn("Edit & Fork", colorAccentText) {
                forkFromUserMessage(msg)
            })
        } else {
            val toolCalls = ModelProfileRegistry.extractAppToolCalls(msg.content)
            val cleanText = AgentToolParser.stripToolMarkup(ModelProfileRegistry.stripToolCallMarkup(msg.content)).ifBlank { msg.content }
            if (cleanText.isNotBlank()) {
                metaRow.addView(makeInlineMiniBtn("Pin", colorWarning) {
                    val snippet = cleanText.trim().take(200)
                    if (snippet.length >= 3) {
                        store.upsertCoreFact(snippet, category = "assistant", pinned = true)
                        updateToggleLabels()
                        Toast.makeText(context, "Pinned to Core Brain", Toast.LENGTH_SHORT).show()
                    }
                })
                metaRow.addView(makeInlineMiniBtn("Speak", colorAccentText) { speakText(cleanText) })
                metaRow.addView(makeInlineMiniBtn("Copy", colorMutedBright) {
                    copyToClipboard("AI Reply", cleanText)
                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                })
            }
            metaRow.addView(makeInlineMiniBtn("Retry", colorReasoning) {
                retryFromAssistantMessage(msgIndex)
            })
            bubble.addView(metaRow)

            if (!msg.attachmentLabel.isNullOrBlank()) {
                bubble.addView(TextView(context).apply {
                    text = "Context: ${msg.attachmentLabel}"
                    setTextColor(colorReasoning)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, dp(4), 0, 0)
                })
            }

            if (msg.ragSources.isNotEmpty()) {
                bubble.addView(TextView(context).apply {
                    text = "RAG Sources: ${msg.ragSources.joinToString(", ")}"
                    setTextColor(colorSuccess)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, dp(4), 0, 0)
                })
            }

            // Collapsed Completed ReAct Tool Trace Summary ("Used N tools · X.Xs ▾")
            val traces = messageToolTraces[msg.id]
            if (!traces.isNullOrEmpty()) {
                bubble.addView(reactUiHelper.buildCollapsedToolTraceView(traces))
            }

            // Collapsible Thinking Trace Accordion (#A78BFA)
            if (!msg.thinking.isNullOrBlank()) {
                val thinkBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = makeRoundDrawable(colorThinkBg, colorThinkBorder, 10)
                }
                val tvThinkBody = TextView(context).apply {
                    text = msg.thinking
                    setTextColor(colorThinkBody)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    visibility = View.GONE
                    setPadding(0, dp(6), 0, 0)
                }
                val tvThinkToggle = TextView(context).apply {
                    text = "▸ Reasoning Trace (${msg.thinking.length} chars)"
                    setTextColor(colorReasoning)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setOnClickListener {
                        val expand = tvThinkBody.visibility != View.VISIBLE
                        tvThinkBody.visibility = if (expand) View.VISIBLE else View.GONE
                        text = if (expand) "▾ Hide Reasoning Trace" else "▸ Reasoning Trace (${msg.thinking.length} chars)"
                    }
                }
                thinkBox.addView(tvThinkToggle)
                thinkBox.addView(tvThinkBody)
                bubble.addView(thinkBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                })
            }

            // Render body with height-capped monospace code blocks + Copy Code / Expand
            appendFormattedMessageBody(bubble, cleanText.ifBlank { "(Action planned below)" })

            // Render inline confirmed AMOLED [Apply Action] / [Dismiss] cards for parsed low-arity tools
            toolCalls.forEachIndexed { tIdx, call ->
                val stateKey = "${msg.id}_${tIdx}_${call.name}"
                bubble.addView(buildConfirmedToolActionCard(call, stateKey))
            }

            wrapper.addView(bubble)
            return wrapper
        }

        bubble.addView(metaRow)
        if (!msg.attachmentLabel.isNullOrBlank()) {
            bubble.addView(TextView(context).apply {
                text = "Attached: ${msg.attachmentLabel}"
                setTextColor(colorReasoning)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(4), 0, 0)
            })
        }
        bubble.addView(TextView(context).apply {
            text = msg.content
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(2).toFloat(), 1.05f)
            setPadding(0, dp(6), 0, 0)
        })
        wrapper.addView(bubble)
        return wrapper
    }

    private fun appendFormattedMessageBody(parent: LinearLayout, text: String) {
        val codeFenceRegex = Regex("(?s)```([a-zA-Z0-9_+-]*)\n?(.*?)```")
        var cursor = 0
        val matches = codeFenceRegex.findAll(text).toList()
        if (matches.isEmpty()) {
            parent.addView(TextView(context).apply {
                this.text = text
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(dp(2).toFloat(), 1.05f)
                setPadding(0, dp(6), 0, 0)
            })
            return
        }
        for (m in matches) {
            val before = text.substring(cursor, m.range.first).trim()
            if (before.isNotEmpty()) {
                parent.addView(TextView(context).apply {
                    this.text = before
                    setTextColor(colorText)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setLineSpacing(dp(2).toFloat(), 1.05f)
                    setPadding(0, dp(6), 0, dp(4))
                })
            }
            val lang = m.groupValues[1].trim().ifEmpty { "code" }
            val code = m.groupValues[2].trimEnd()
            parent.addView(buildHeightCappedCodeBlock(lang, code))
            cursor = m.range.last + 1
        }
        val tail = text.substring(cursor).trim()
        if (tail.isNotEmpty()) {
            parent.addView(TextView(context).apply {
                this.text = tail
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(dp(2).toFloat(), 1.05f)
                setPadding(0, dp(6), 0, 0)
            })
        }
    }

    private fun buildHeightCappedCodeBlock(lang: String, code: String): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeRoundDrawable(colorCodeBg, colorBorder, 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
                bottomMargin = dp(4)
            }
        }
        val hdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hdr.addView(TextView(context).apply {
            text = lang.uppercase(Locale.US)
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        var expanded = false
        val codeTv = TextView(context).apply {
            text = code
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            maxLines = 12
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        }
        lateinit var btnExpand: TextView
        btnExpand = makeInlineMiniBtn("Expand", colorAccentText) {
            expanded = !expanded
            codeTv.maxLines = if (expanded) Integer.MAX_VALUE else 12
            btnExpand.text = if (expanded) "Collapse" else "Expand"
        }
        val btnCopy = makeInlineMiniBtn("Copy Code", colorMutedBright) {
            copyToClipboard("Code Block", code)
            Toast.makeText(context, "Code copied", Toast.LENGTH_SHORT).show()
        }
        hdr.addView(btnExpand)
        hdr.addView(btnCopy)
        box.addView(hdr)
        box.addView(codeTv)
        return box
    }

    private val toolUndoSnapshots = HashMap<String, Tier0CommandRouter.ActionUndoSnapshot>()

    private fun buildConfirmedToolActionCard(call: FloatingAppToolCall, stateKey: String): LinearLayout {
        val currentState = toolActionStates[stateKey] ?: FloatingAppToolCall.STATUS_PENDING
        val activeUndoSnap = toolUndoSnapshots[stateKey]?.takeIf { System.currentTimeMillis() - it.capturedAtMs <= 5_200L }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundDrawable(
                if (isDarkTheme) 0xFF0A141E.toInt() else 0xFFF0F9FF.toInt(),
                if (currentState == FloatingAppToolCall.STATUS_APPLIED) colorSuccess else colorCyan,
                12
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        card.addView(TextView(context).apply {
            text = "⚡ FloatingVolume App Action · ${call.name}"
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        })
        card.addView(TextView(context).apply {
            text = call.summary
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(8))
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        when (currentState) {
            FloatingAppToolCall.STATUS_APPLIED -> {
                btnRow.addView(makeBadgeView("Applied ✓", colorSuccess), wrapMarginEnd(8))
                if (activeUndoSnap != null) {
                    btnRow.addView(makeActionChip("Undo / Revert", colorWarning) {
                        Tier0CommandRouter.revertSnapshot(context, prefs, activeUndoSnap)
                        toolUndoSnapshots.remove(stateKey)
                        toolActionStates[stateKey] = FloatingAppToolCall.STATUS_DISMISSED
                        Toast.makeText(context, "Reverted previous device settings", Toast.LENGTH_SHORT).show()
                        renderChatMessages()
                    })
                }
            }
            FloatingAppToolCall.STATUS_DISMISSED -> {
                btnRow.addView(makeBadgeView("Dismissed / Reverted", colorMuted))
            }
            else -> {
                btnRow.addView(TextView(context).apply {
                    text = "Apply Action"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    background = makeRoundDrawable(colorAccent, colorAccent, 10)
                    setOnClickListener {
                        val res = Tier0CommandRouter.executeToolWithSnapshot(
                            context = context,
                            prefs = prefs,
                            toolName = call.name,
                            args = call.args,
                            customSummary = call.summary
                        )
                        if (res.needsWriteSettingsPermission) {
                            Toast.makeText(context, res.summary, Toast.LENGTH_LONG).show()
                            Tier0CommandRouter.openWriteSettingsPermission(context)
                            return@setOnClickListener
                        }
                        if (res.snapshot != null) {
                            toolUndoSnapshots[stateKey] = res.snapshot
                            mainHandler.postDelayed({
                                if (!isUiAlive()) return@postDelayed
                                if (toolUndoSnapshots.remove(stateKey) != null) {
                                    renderChatMessages()
                                }
                            }, 5_100L)
                        }
                        toolActionStates[stateKey] = FloatingAppToolCall.STATUS_APPLIED
                        Toast.makeText(context, "Applied: ${res.summary} (5s Undo ready)", Toast.LENGTH_SHORT).show()
                        renderChatMessages()
                    }
                }, wrapMarginEnd(8))
                btnRow.addView(makeActionChip("Dismiss", colorMutedBright) {
                    toolActionStates[stateKey] = FloatingAppToolCall.STATUS_DISMISSED
                    renderChatMessages()
                })
            }
        }
        card.addView(btnRow)
        return card
    }

    private fun forkFromUserMessage(msg: AsmChatMessageRecord) {
        stopAgentOrLoad("Forked thread")
        store.deleteMessagesFrom(activeSession.id, msg.createdAtMs)
        messages = store.getMessages(activeSession.id).toMutableList()
        renderChatMessages()
        prefillPrompt(msg.content)
        Toast.makeText(context, "Forked thread — edit prompt & tap Send", Toast.LENGTH_SHORT).show()
    }

    private fun retryFromAssistantMessage(assistantIdx: Int) {
        if (isGenerating || isAutoLoading.get()) return
        val prevUser = messages.take(assistantIdx).lastOrNull { it.role == "user" } ?: return
        val targetMsg = messages.getOrNull(assistantIdx) ?: return
        store.deleteMessagesFrom(activeSession.id, targetMsg.createdAtMs)
        messages = store.getMessages(activeSession.id).toMutableList()
        renderChatMessages()
        prefillPrompt(prevUser.content)
        store.deleteMessagesFrom(activeSession.id, prevUser.createdAtMs)
        messages = store.getMessages(activeSession.id).toMutableList()
        handleSendOrStop()
    }

    private fun clearPendingAttachments() {
        pendingOcrAttachment = null
        pendingAudioWav = null
        pendingAudioDurationSec = 0f
        val old = pendingOcrBitmap
        pendingOcrBitmap = null
        if (::ivAttachmentThumb.isInitialized) {
            ivAttachmentThumb.setImageDrawable(null)
            ivAttachmentThumb.visibility = View.GONE
        }
        if (::attachmentRow.isInitialized) {
            attachmentRow.visibility = View.GONE
        }
        if (old != null && old != inFlightImageBitmap && !old.isRecycled) {
            runCatching { old.recycle() }
        }
    }

    private fun refreshAttachmentBanner() {
        val parts = mutableListOf<String>()
        pendingOcrAttachment?.first?.let { parts.add(it) }
        if (pendingAudioWav != null) {
            parts.add(String.format(Locale.US, "🎙 %.1fs 16kHz WAV", pendingAudioDurationSec))
        }
        if (parts.isEmpty() && pendingOcrBitmap == null) {
            attachmentRow.visibility = View.GONE
        } else {
            tvAttachmentLabel.text = parts.joinToString(" · ").ifBlank { "Image attached" }
            attachmentRow.visibility = View.VISIBLE
        }
    }

    // -------------------------------------------------------------------------
    // SEND / AUTO-LOAD / BOUNDED ReAct LOOP / 55ms THROTTLED STREAMING / SESSIONS
    // -------------------------------------------------------------------------

    /**
     * Synchronously persists any non-empty partial assistant reply to SQLite WAL
     * BEFORE ragIoExecutor.shutdownNow() runs during Stop or detach(), so partial outputs
     * are never silently dropped.
     */
    private fun flushPartialStreamSynchronously(tag: String = "[Stopped]") {
        val raw = latestStreamRawSnapshot
        val sid = activeStreamSessionId
        if (!isGenerating || raw.isBlank() || sid.isNullOrBlank()) {
            activeStreamSessionId = null
            return
        }
        latestStreamRawSnapshot = ""
        activeStreamSessionId = null
        val parsed = AsmModelOrchestrator.parseThinkingOutput(raw)
        val cleanAnswer = AgentToolParser.sanitizeDisplayOutput(
            parsed.answer.ifBlank { raw }
        ).trim()
        if (cleanAnswer.isBlank()) return
        val snap = orchestrator.getSnapshot()
        val partialRecord = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = sid,
            role = "assistant",
            content = "$cleanAnswer\n\n$tag",
            thinking = if (thinkingMode != ThinkingBudgetMode.OFF) parsed.thinking else null,
            modelLabel = snap.activeModelName ?: "Edge AI"
        )
        runCatching { store.saveMessage(partialRecord) }
        if (activeSession.id == sid) {
            messages.add(partialRecord)
            if (isUiAlive()) {
                runCatching { renderChatMessages() }
            }
        }
    }

    private fun stopAgentOrLoad(reason: String = "Stopped by user") {
        val wasGenerating = isGenerating
        flushPartialStreamSynchronously("[Stopped]")
        activeGenerationSeq.incrementAndGet()
        isAutoLoading.set(false)
        isGenerating = false
        streamFlushScheduled.set(false)
        setKeepScreenOn(false)
        agentToolEngine.cancel()
        reactUiHelper.cancelPendingConfirmation(if (reason == "Stopped by user") "Cancelled by user" else reason)
        orchestrator.cancelGeneration()
        runCatching { voiceLoopController.stopAll() }
        if (::btnSendStop.isInitialized) {
            btnSendStop.text = "Send"
            btnSendStop.background = makeRoundDrawable(colorAccent, colorAccent, 12)
        }
        if (wasGenerating && reason == "Stopped by user" && isUiAlive()) {
            streamingStepBadge?.apply {
                text = "Cancelled by user"
                visibility = View.VISIBLE
            }
        }
        streamingCardRef = null
        streamingStepBadge = null
        streamingBubbleText = null
        streamingThinkText = null
        streamingThinkBox = null
        streamingThinkHeader = null
        updateModelStatusPill(orchestrator.isModelLoaded())
    }

    private fun handOffActiveChatToFloatingOrb() {
        orchestrator.setSharedSessionId(activeSession.id)
        val intent = Intent(context, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_OPEN_AI_AGENT
        }
        runCatching {
            if (FloatingVolumeService.isInstanceRunning) {
                context.startService(intent)
            } else {
                ContextCompat.startForegroundService(context, intent)
            }
        }
        Toast.makeText(context, "Handed off to Floating Orb — switch to your target app", Toast.LENGTH_SHORT).show()
        (context as? Activity)?.moveTaskToBack(true)
    }

    private fun executeSkillPackInChat(pack: SkillPackRepository.SkillPack) {
        if (isGenerating || isAutoLoading.get()) {
            stopAgentOrLoad("Switched to Skill Pack")
        }
        val res = SkillPackRepository.executePack(context, prefs, pack)
        val nowMs = System.currentTimeMillis()
        val userMsg = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = activeSession.id,
            role = "user",
            content = "/skill ${pack.name}",
            createdAtMs = nowMs
        )
        val replyMsg = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = activeSession.id,
            role = "assistant",
            content = "⚡ Skill Pack · ${res.summary}",
            modelLabel = "Skill Pack",
            createdAtMs = nowMs + 1L
        )
        store.saveMessage(userMsg)
        store.saveMessage(replyMsg)
        store.renameSessionIfDefault(activeSession.id, pack.name)
        activeSession = store.listSessions().firstOrNull { it.id == activeSession.id } ?: activeSession
        messages.add(userMsg)
        messages.add(replyMsg)
        SlimeEvolutionManager(context, prefs).recordInteractionXp(2)
        renderChatMessages()
        Toast.makeText(context, res.summary, Toast.LENGTH_SHORT).show()
        val followUp = res.followUpPrompt
        if (!followUp.isNullOrBlank()) {
            prefillPrompt(followUp)
            handleSendOrStop()
        }
    }

    private fun autoLoadModelAndSend(prompt: String) {
        if (!isAutoLoading.compareAndSet(false, true)) return
        val (target, errorReason) = selectEligibleAutoLoadModel()
        if (target == null) {
            isAutoLoading.set(false)
            updateModelStatusPill(false)
            Toast.makeText(context, errorReason ?: "Download or import a model in the Models tab first.", Toast.LENGTH_LONG).show()
            return
        }
        val loadSeq = activeGenerationSeq.incrementAndGet()
        btnSendStop.text = "Stop"
        btnSendStop.background = makeRoundDrawable(0xFFDC2626.toInt(), 0xFFDC2626.toInt(), 12)
        updateModelStatusPill(false)
        tvRamStatus.text = "Auto-loading ${target.title}…"
        Toast.makeText(context, "Auto-loading ${target.title}…", Toast.LENGTH_SHORT).show()

        val modelFile = modelManager.getModelFile(target)
        val mmprojFile = modelManager.getMmprojFile(target)
        orchestrator.loadModelAsync(target, modelFile, mmprojFile) { res ->
            postUiSafe {
                isAutoLoading.set(false)
                if (activeGenerationSeq.get() != loadSeq) {
                    btnSendStop.text = "Send"
                    btnSendStop.background = makeRoundDrawable(colorAccent, colorAccent, 12)
                    updateModelStatusPill(orchestrator.isModelLoaded())
                    return@postUiSafe
                }
                res.onSuccess {
                    prefs.edit().putString("asm_last_loaded_model_file", target.fileName).apply()
                    btnSendStop.text = "Send"
                    btnSendStop.background = makeRoundDrawable(colorAccent, colorAccent, 12)
                    updateModelStatusPill(true)
                    if (::etPrompt.isInitialized && etPrompt.text.toString().trim().isEmpty() && prompt.isNotBlank()) {
                        etPrompt.setText(prompt)
                    }
                    handleSendOrStop()
                }.onFailure { err ->
                    btnSendStop.text = "Send"
                    btnSendStop.background = makeRoundDrawable(colorAccent, colorAccent, 12)
                    updateModelStatusPill(false)
                    Toast.makeText(context, err.message ?: "Auto-load failed", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun scheduleStreamUiFlush(expectedGenSeq: Long) {
        if (!streamFlushScheduled.compareAndSet(false, true)) return
        mainHandler.postDelayed({
            streamFlushScheduled.set(false)
            if (!isUiAlive() || !isGenerating || activeGenerationSeq.get() != expectedGenSeq) return@postDelayed
            val snapshotRaw = latestStreamRawSnapshot
            val parsed = AsmModelOrchestrator.parseThinkingOutput(snapshotRaw)
            if (thinkingMode != ThinkingBudgetMode.OFF && !parsed.thinking.isNullOrBlank()) {
                streamingThinkBox?.visibility = View.VISIBLE
                streamingThinkText?.text = parsed.thinking.takeLast(450)
                if (parsed.answer.isNotBlank() && !streamingThinkAutoCollapsed) {
                    streamingThinkAutoCollapsed = true
                    streamingThinkText?.visibility = View.GONE
                    streamingThinkHeader?.text = "▸ Reasoning trace (${parsed.thinking.length} chars)"
                }
            } else {
                streamingThinkBox?.visibility = View.GONE
            }
            val displayAnswer = AgentToolParser.stripToolMarkup(parsed.answer)
            streamingBubbleText?.text = displayAnswer.ifBlank {
                if (thinkingMode != ThinkingBudgetMode.OFF) "Reasoning..." else "Generating..."
            }
            scrollToBottom(force = false)
        }, STREAM_FLUSH_INTERVAL_MS)
    }

    private fun handleSendOrStop() {
        if (isGenerating || isAutoLoading.get()) {
            stopAgentOrLoad("Stopped by user")
            return
        }
        val prompt = etPrompt.text.toString().trim()
        if (prompt.isEmpty() && pendingOcrAttachment == null && pendingOcrBitmap == null && pendingAudioWav == null) return

        // 1. Offline Skill Pack command fast-path ("/skill <name>" or "run skill <name>")
        val matchedSkill = SkillPackRepository.findByCommand(prefs, prompt)
        if (matchedSkill != null) {
            etPrompt.setText("")
            sessionDrafts.remove(activeSession.id)
            executeSkillPackInChat(matchedSkill)
            return
        }

        // 2. Tier-0 Deterministic Command Fast-Path (<5 ms, <40 chars, bypassed if any attachment/RAG active)
        val hasActiveRagContext = ragEnabled && runCatching { store.hasEnabledRagDocuments() }.getOrDefault(false)
        val hasActiveAttachment = pendingOcrAttachment != null ||
            pendingOcrBitmap != null ||
            pendingAudioWav != null ||
            hasActiveRagContext
        if (!hasActiveAttachment) {
            val tier0Parsed = Tier0CommandRouter.parse(prompt, hasAttachment = false)
            if (tier0Parsed != null) {
                etPrompt.setText("")
                sessionDrafts.remove(activeSession.id)
                val tier0Res = Tier0CommandRouter.executeToolWithSnapshot(
                    context = context,
                    prefs = prefs,
                    toolName = tier0Parsed.toolName,
                    args = tier0Parsed.args,
                    customSummary = tier0Parsed.humanSummary
                )
                val nowMs = System.currentTimeMillis()
                val userMsg = AsmChatMessageRecord(
                    id = UUID.randomUUID().toString(),
                    sessionId = activeSession.id,
                    role = "user",
                    content = prompt,
                    createdAtMs = nowMs
                )
                store.saveMessage(userMsg)
                store.renameSessionIfDefault(activeSession.id, userMsg.content)
                activeSession = store.listSessions().firstOrNull { it.id == activeSession.id } ?: activeSession
                messages.add(userMsg)
                if (tier0Res.needsWriteSettingsPermission) {
                    val reply = AsmChatMessageRecord(
                        id = UUID.randomUUID().toString(),
                        sessionId = activeSession.id,
                        role = "assistant",
                        content = "⚡ Tier-0 Fast-Path: ${tier0Res.summary}",
                        modelLabel = "Tier-0 Fast-Path",
                        createdAtMs = nowMs + 1L
                    )
                    store.saveMessage(reply)
                    messages.add(reply)
                    renderChatMessages()
                    Tier0CommandRouter.openWriteSettingsPermission(context)
                    return
                }
                val argsJson = tier0Parsed.args.entries.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" }
                val toolTag = "<tool_call>{\"name\":\"${tier0Parsed.toolName}\",\"arguments\":{$argsJson}}</tool_call>"
                val reply = AsmChatMessageRecord(
                    id = UUID.randomUUID().toString(),
                    sessionId = activeSession.id,
                    role = "assistant",
                    content = "⚡ Tier-0 (<5ms · 0 LLM wake): ${tier0Res.summary}\n$toolTag",
                    modelLabel = "Tier-0 Fast-Path",
                    createdAtMs = nowMs + 1L
                )
                store.saveMessage(reply)
                val stateKey = "${reply.id}_0_${tier0Parsed.toolName}"
                toolActionStates[stateKey] = FloatingAppToolCall.STATUS_APPLIED
                if (tier0Res.snapshot != null) {
                    toolUndoSnapshots[stateKey] = tier0Res.snapshot
                    mainHandler.postDelayed({
                        if (!isUiAlive()) return@postDelayed
                        if (toolUndoSnapshots.remove(stateKey) != null) {
                            renderChatMessages()
                        }
                    }, 5_100L)
                }
                messages.add(reply)
                SlimeEvolutionManager(context, prefs).recordInteractionXp(1)
                renderChatMessages()
                return
            }
        }

        // 3. Cold-Start Auto-Load (pinned -> last loaded -> lightest non-micro-slot model that fits RAM)
        if (!orchestrator.isModelLoaded()) {
            autoLoadModelAndSend(prompt)
            return
        }

        val ocrData = pendingOcrAttachment
        val attachedBmp = pendingOcrBitmap
        val attachedWav = pendingAudioWav
        val attachedAudioSec = pendingAudioDurationSec
        pendingOcrAttachment = null
        pendingOcrBitmap = null
        pendingAudioWav = null
        pendingAudioDurationSec = 0f
        inFlightImageBitmap = attachedBmp
        ivAttachmentThumb.setImageDrawable(null)
        ivAttachmentThumb.visibility = View.GONE
        attachmentRow.visibility = View.GONE
        etPrompt.setText("")
        sessionDrafts.remove(activeSession.id)

        val snap = orchestrator.getSnapshot()
        val route = snap.activeEngineRoute ?: EngineRoute.LLAMACPP_GGUF
        val modelKey = snap.activeFileName ?: snap.activeModelName ?: snap.activeModelId ?: "edge-model"
        val attachSummary = buildList {
            ocrData?.first?.let { add(it) }
            if (attachedWav != null) add(String.format(Locale.US, "Audio %.1fs", attachedAudioSec))
        }.joinToString(" · ").ifBlank { null }

        val effectivePrompt = buildString {
            if (ocrData != null) {
                if (ocrData.second.isNotBlank()) {
                    appendLine("[Attached OCR Text from ${ocrData.first}]")
                    appendLine(ocrData.second.take(1800))
                    appendLine()
                } else if (attachedBmp != null) {
                    appendLine("[Attached Image: ${ocrData.first}]")
                    appendLine()
                }
            }
            append(prompt.ifEmpty {
                when {
                    attachedWav != null -> "Listen to the attached audio clip and respond helpfully."
                    orchestrator.hasVisionSupport() && attachedBmp != null -> "Analyze the attached image and answer clearly."
                    else -> "Summarize the attached context concisely."
                }
            })
        }

        // Hold FLAG_KEEP_SCREEN_ON strictly during active generation
        val genSeq = activeGenerationSeq.incrementAndGet()
        val targetSessionId = activeSession.id
        activeStreamSessionId = targetSessionId
        isGenerating = true
        isPinnedNearBottom = true
        setKeepScreenOn(true)
        btnSendStop.text = "Stop"
        btnSendStop.background = makeRoundDrawable(0xFFDC2626.toInt(), 0xFFDC2626.toInt(), 12)
        updateModelStatusPill(true)
        streamingThinkAutoCollapsed = false
        latestStreamRawSnapshot = ""

        val userRecordInitial = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = targetSessionId,
            role = "user",
            content = prompt.ifEmpty { attachSummary ?: "Analyze attachment" },
            attachmentLabel = attachSummary,
            ragSources = emptyList()
        )
        store.saveMessage(userRecordInitial)
        store.renameSessionIfDefault(targetSessionId, userRecordInitial.content)
        activeSession = store.listSessions().firstOrNull { it.id == targetSessionId } ?: activeSession
        orchestrator.setSharedSessionId(targetSessionId)
        messages.add(userRecordInitial)
        renderChatMessages()

        val streamCard = makeCardContainer(padH = 12, padV = 10).apply {
            orientation = LinearLayout.VERTICAL
        }
        val stepBadge = reactUiHelper.buildStepBadge()
        streamingCardRef = streamCard
        streamingStepBadge = stepBadge

        streamingThinkBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeRoundDrawable(colorThinkBg, colorThinkBorder, 10)
            visibility = View.GONE
        }
        val thinkHdrRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        streamingThinkHeader = TextView(context).apply {
            text = "▾ Reasoning..."
            setTextColor(colorReasoning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val body = streamingThinkText ?: return@setOnClickListener
                val nextVis = if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                body.visibility = nextVis
                text = if (nextVis == View.VISIBLE) "▾ Reasoning..." else "▸ Reasoning (collapsed)"
            }
        }
        val btnSkipThink = makeInlineMiniBtn("Skip Thinking ⏭", colorCyan) {
            orchestrator.requestSkipThinking()
            streamingThinkBox?.visibility = View.GONE
            streamingBubbleText?.text = "Skipping thinking — generating direct answer..."
        }
        thinkHdrRow.addView(streamingThinkHeader)
        thinkHdrRow.addView(btnSkipThink)
        streamingThinkText = TextView(context).apply {
            setTextColor(colorThinkBody)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, 0)
        }
        streamingThinkBox?.addView(thinkHdrRow)
        streamingThinkBox?.addView(streamingThinkText)

        streamingBubbleText = TextView(context).apply {
            text = when {
                attachedWav != null -> "Encoding audio clip on CPU backend..."
                attachedBmp != null && orchestrator.hasVisionSupport() -> "Encoding vision tokens (${visionBudget.tokens} tok)..."
                ragEnabled -> "Searching local Brain & RAG knowledge..."
                else -> "Generating..."
            }
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6), 0, 0)
        }
        streamCard.addView(stepBadge)
        streamCard.addView(streamingThinkBox)
        streamCard.addView(streamingBubbleText)
        chatList.addView(streamCard)
        scrollToBottom(force = true)

        val priorTurns = messages.takeLast(8).dropLast(1).map { it.role to it.content }
        val stepTraces = java.util.Collections.synchronizedList(mutableListOf<ChatToolTraceItem>())

        // Off-main-thread Mem0 Auto-Extraction + Hybrid Vector/FTS RAG + Bounded 4-Step ReAct Loop
        ragIoExecutor.execute {
            if (activeGenerationSeq.get() != genSeq) return@execute

            // Mem0: auto-extract "remember that..." / "my name is..." facts silently
            val extractedFact = runCatching { store.tryAutoExtractCoreFact(prompt) }.getOrNull()
            if (extractedFact != null) {
                postUiSafe {
                    updateToggleLabels()
                    Toast.makeText(context, "Saved to Core Brain: ${extractedFact.factText.take(40)}", Toast.LENGTH_SHORT).show()
                }
            }
            val workingMemory = runCatching { store.buildWorkingMemoryBlock(effectivePrompt, 6) }.getOrDefault("")

            val queryVec = if (ragEnabled && orchestrator.isEmbedderReady()) {
                orchestrator.embedTextForRag(effectivePrompt)
            } else null
            val ragHits = if (ragEnabled) {
                store.searchTopChunks(effectivePrompt, topK = 3, queryEmbedding = queryVec)
            } else emptyList()
            val ragSources = ragHits.map { it.docTitle }.distinct()
            if (ragSources.isNotEmpty()) {
                val updatedUser = userRecordInitial.copy(ragSources = ragSources)
                store.saveMessage(updatedUser)
                postUiSafe {
                    val idx = messages.indexOfLast { it.id == userRecordInitial.id }
                    if (idx >= 0) messages[idx] = updatedUser
                }
            }

            val baseSystem = buildString {
                append(resolveSystemBasePrompt())
                if (workingMemory.isNotBlank()) {
                    append("\n\n")
                    append(workingMemory)
                }
                if (ragHits.isNotEmpty()) {
                    append("\n\nUse these retrieved local knowledge excerpts if relevant:\n")
                    ragHits.forEachIndexed { i, hit ->
                        append("[${i + 1}] (${hit.docTitle}): ${hit.chunkText}\n")
                    }
                }
            }
            val decoratedSystem = ModelProfileRegistry.decorateSystemPromptForEngine(
                baseSystemPrompt = baseSystem,
                route = route,
                thinkingMode = thinkingMode,
                includeAppTools = true
            )

            var finalTps = 0f
            val streamStartMs = SystemClock.uptimeMillis()
            lastTtftMs = 0L
            val stepRawBuf = StringBuilder()
            var lastRawFull = ""

            val loopAnswer = try {
                agentToolEngine.runBoundedReActLoop(
                    initialPrompt = effectivePrompt,
                    modelIdOrName = modelKey,
                    generateStep = { stepPrompt, stepIndex, onChunk ->
                        stepRawBuf.setLength(0)
                        val stepHistory = if (stepIndex == 1) {
                            priorTurns + ("user" to stepPrompt)
                        } else {
                            priorTurns + ("user" to stepPrompt)
                        }
                        val res = orchestrator.generateChatBlocking(
                            sessionKey = targetSessionId,
                            systemPrompt = decoratedSystem,
                            history = stepHistory,
                            maxTokens = maxTokens,
                            temperature = temperature,
                            topP = topP,
                            topK = topK,
                            presencePenalty = presencePenalty,
                            repeatPenalty = repeatPenalty,
                            thinkingMode = thinkingMode,
                            visionBudget = visionBudget,
                            imageBitmap = if (stepIndex == 1) attachedBmp else null,
                            audioWavBytes = if (stepIndex == 1) attachedWav else null,
                            onToken = { piece, tokPerSec ->
                                if (lastTtftMs == 0L) {
                                    lastTtftMs = (SystemClock.uptimeMillis() - streamStartMs).coerceAtLeast(1L)
                                }
                                stepRawBuf.append(piece)
                                onChunk(piece)
                                if (tokPerSec > 0f && ::tvRamMetrics.isInitialized) {
                                    postUiSafe {
                                        tvRamMetrics.text = String.format(
                                            Locale.US,
                                            "TTFT %dms · %.1f tok/s",
                                            lastTtftMs,
                                            tokPerSec
                                        )
                                    }
                                }
                            }
                        )
                        res.fold(
                            onSuccess = { (fullText, tps) ->
                                finalTps = tps
                                lastRawFull = fullText
                                fullText
                            },
                            onFailure = { err ->
                                val msg = "Error: ${err.message ?: "Inference failed"}"
                                lastRawFull = msg
                                msg
                            }
                        )
                    },
                    onStepStatus = { status ->
                        if (activeGenerationSeq.get() != genSeq) return@runBoundedReActLoop
                        streamingStepBadge?.apply {
                            text = status
                            visibility = View.VISIBLE
                        }
                        scrollToBottom(force = false)
                    },
                    onStreamChunk = { chunk ->
                        if (activeGenerationSeq.get() != genSeq) return@runBoundedReActLoop
                        latestStreamRawSnapshot = stepRawBuf.toString()
                        if (voiceLoopController.isVoiceLoopActive()) {
                            voiceLoopController.onStreamToken(chunk)
                        }
                        scheduleStreamUiFlush(genSeq)
                    },
                    onRequestConfirm = { call, respond ->
                        if (activeGenerationSeq.get() != genSeq) {
                            respond(false)
                            return@runBoundedReActLoop
                        }
                        val host = streamingCardRef
                        if (host == null) {
                            respond(false)
                        } else {
                            reactUiHelper.attachInlineConfirmationCard(
                                host = host,
                                call = call,
                                respond = respond,
                                onCancelled = {
                                    streamingStepBadge?.apply {
                                        text = "Cancelled by user"
                                        visibility = View.VISIBLE
                                    }
                                },
                                onTimedOut = {
                                    streamingStepBadge?.apply {
                                        text = "⏱ Confirmation timed out after 90s (auto-declined)"
                                        visibility = View.VISIBLE
                                    }
                                    val timeoutNote = AsmChatMessageRecord(
                                        id = UUID.randomUUID().toString(),
                                        sessionId = targetSessionId,
                                        role = "assistant",
                                        content = "⏱ Confirmation timed out after 90s (auto-declined) for: ${call.summary}",
                                        modelLabel = "Safety Guard"
                                    )
                                    runCatching { store.saveMessage(timeoutNote) }
                                    if (activeSession.id == targetSessionId) {
                                        messages.add(timeoutNote)
                                    }
                                }
                            )
                            scrollToBottom(force = true)
                        }
                    },
                    hideOverlayBeforeGesture = { actionAfterHide ->
                        actionAfterHide()
                    },
                    isFullScreenChatForeground = true,
                    onToolTraceRecorded = { toolName, ok, durationMs, obs ->
                        stepTraces.add(ChatToolTraceItem(toolName, ok, durationMs, obs))
                    },
                    onRequestOrbHandoff = { call ->
                        if (activeGenerationSeq.get() != genSeq) return@runBoundedReActLoop
                        streamingCardRef?.addView(
                            reactUiHelper.buildOrbHandoffCard(call) {
                                handOffActiveChatToFloatingOrb()
                            }
                        )
                        scrollToBottom(force = true)
                    },
                    onConfirmTimedOut = { call ->
                        if (activeGenerationSeq.get() != genSeq) return@runBoundedReActLoop
                        streamingStepBadge?.apply {
                            text = "⏱ Confirmation timed out after 90s (auto-declined)"
                            visibility = View.VISIBLE
                        }
                    }
                )
            } catch (t: Throwable) {
                "Error: ${t.message ?: "Agent loop failed"}"
            }

            val finalCombinedRaw = if (lastRawFull.contains("<think>") || lastRawFull.contains("<|channel>thought")) {
                val p = AsmModelOrchestrator.parseThinkingOutput(lastRawFull)
                if (!p.thinking.isNullOrBlank()) "<think>${p.thinking}</think>\n$loopAnswer" else loopAnswer
            } else {
                loopAnswer
            }
            val tracesSnapshot = synchronized(stepTraces) { stepTraces.toList() }

            postUiSafe {
                finishGeneration(genSeq, targetSessionId, finalCombinedRaw, finalTps, ragSources, tracesSnapshot)
            }
        }
    }

    private fun finishGeneration(
        genSeq: Long,
        targetSessionId: String,
        fullRaw: String,
        finalTps: Float,
        ragSources: List<String>,
        traces: List<ChatToolTraceItem>
    ) {
        if (activeGenerationSeq.get() != genSeq || activeSession.id != targetSessionId) {
            val doneBmp = inFlightImageBitmap
            inFlightImageBitmap = null
            if (doneBmp != null && doneBmp != pendingOcrBitmap && !doneBmp.isRecycled) {
                runCatching { doneBmp.recycle() }
            }
            return
        }
        isGenerating = false
        activeStreamSessionId = null
        latestStreamRawSnapshot = ""
        streamFlushScheduled.set(false)
        setKeepScreenOn(false)
        val doneBmp = inFlightImageBitmap
        inFlightImageBitmap = null
        if (doneBmp != null && doneBmp != pendingOcrBitmap && !doneBmp.isRecycled) {
            runCatching { doneBmp.recycle() }
        }
        btnSendStop.text = "Send"
        btnSendStop.background = makeRoundDrawable(colorAccent, colorAccent, 12)
        updateModelStatusPill(orchestrator.isModelLoaded())
        if (::tvRamMetrics.isInitialized && (lastTtftMs > 0L || finalTps > 0f)) {
            tvRamMetrics.text = String.format(
                Locale.US,
                "TTFT %dms · %.1f tok/s",
                lastTtftMs,
                finalTps
            )
        }
        streamingCardRef = null
        streamingStepBadge = null
        streamingBubbleText = null
        streamingThinkText = null
        streamingThinkBox = null
        streamingThinkHeader = null

        val parsed = AsmModelOrchestrator.parseThinkingOutput(fullRaw)
        val snap = orchestrator.getSnapshot()
        val assistantRecord = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = targetSessionId,
            role = "assistant",
            content = parsed.answer.ifBlank { fullRaw.trim().ifEmpty { "(Empty response)" } },
            thinking = if (thinkingMode != ThinkingBudgetMode.OFF) parsed.thinking else null,
            ragSources = ragSources,
            modelLabel = snap.activeModelName ?: "Edge AI",
            tokensPerSec = finalTps
        )
        if (traces.isNotEmpty()) {
            messageToolTraces[assistantRecord.id] = traces
        }
        store.saveMessage(assistantRecord)
        messages.add(assistantRecord)
        SlimeEvolutionManager(context, prefs).recordInteractionXp(1)
        renderChatMessages()

        val cleanSpeak = AgentToolParser.stripToolMarkup(ModelProfileRegistry.stripToolCallMarkup(assistantRecord.content))
        if (voiceLoopController.isVoiceLoopActive()) {
            voiceLoopController.onStreamComplete(cleanSpeak)
        } else if (ttsAutoRead && cleanSpeak.isNotBlank()) {
            speakText(cleanSpeak)
        }
    }

    private fun switchSession(target: AsmChatSession) {
        if (::etPrompt.isInitialized) {
            val draft = etPrompt.text.toString()
            if (draft.isNotEmpty()) sessionDrafts[activeSession.id] = draft else sessionDrafts.remove(activeSession.id)
        }
        stopAgentOrLoad("Switched chat session")
        activeSession = target
        prefs.edit().putString("last_active_chat_session_id", activeSession.id).apply()
        messages = store.getMessages(activeSession.id).toMutableList()
        orchestrator.setSharedSessionId(activeSession.id)
        if (::etPrompt.isInitialized) {
            val restored = sessionDrafts[activeSession.id].orEmpty()
            etPrompt.setText(restored)
            etPrompt.setSelection(restored.length)
        }
        isPinnedNearBottom = true
        // Mandatory LFM3 Guard #2 + Upgrade #6: recreate LiteRT Engine cleanly off the main thread
        ragIoExecutor.execute { runCatching { orchestrator.onNewConversationStarted() } }
        renderChatMessages()
    }

    private fun startNewSession() {
        val created = store.createSession("New Offline Chat")
        switchSession(created)
    }

    private fun handleDeleteSession(sessionId: String) {
        val deletingCurrent = activeSession.id == sessionId
        if (deletingCurrent) {
            stopAgentOrLoad("Deleted chat session")
        }
        sessionDrafts.remove(sessionId)
        store.deleteSession(sessionId)
        if (deletingCurrent) {
            val next = store.ensureDefaultSession()
            switchSession(next)
        }
    }

    private fun openHistoryDrawer() {
        historySheetController.show()
    }

    fun handleRagTxtUri(uri: Uri) {
        netExecutor.execute {
            try {
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "document.txt"
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (text.isBlank()) {
                    postUiSafe { Toast.makeText(context, "Selected .txt file is empty", Toast.LENGTH_SHORT).show() }
                    return@execute
                }
                val embedFn: ((String) -> FloatArray?)? = if (orchestrator.isEmbedderReady()) {
                    { chunk -> orchestrator.embedTextForRag(chunk) }
                } else null
                val doc = store.ingestTextDocument(name, text, embedFn)
                ragEnabled = true
                postUiSafe {
                    updateToggleLabels()
                    val mode = if (embedFn != null) "Vector + BM25" else "BM25"
                    Toast.makeText(context, "Indexed ${doc.title} (${doc.chunkCount} chunks · $mode)", Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                postUiSafe { Toast.makeText(context, "RAG import failed: ${t.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    fun handleOcrImageUri(uri: Uri) {
        val label = uri.lastPathSegment?.substringAfterLast('/') ?: "Gallery Image"
        Toast.makeText(context, "Loading image & running offline OCR...", Toast.LENGTH_SHORT).show()
        netExecutor.execute {
            val decoded = decodeScaledBitmapFromUri(uri, maxEdge = 1024)
            postUiSafe {
                if (decoded != null) {
                    val prev = pendingOcrBitmap
                    pendingOcrBitmap = decoded
                    if (prev != null && prev != inFlightImageBitmap && !prev.isRecycled) {
                        runCatching { prev.recycle() }
                    }
                    ivAttachmentThumb.setImageBitmap(decoded)
                    ivAttachmentThumb.visibility = View.VISIBLE
                    runOcrOnBitmap(decoded, label, hasBitmap = true, indexIntoMultimodalRag = false)
                } else {
                    runOcrOnUri(uri, label, hasBitmap = false, indexIntoMultimodalRag = false)
                }
            }
        }
    }

    fun handleOcrBitmap(bitmap: Bitmap) {
        val scaled = scaleBitmapIfNeeded(bitmap, maxEdge = 1024)
        val prev = pendingOcrBitmap
        pendingOcrBitmap = scaled
        if (prev != null && prev != inFlightImageBitmap && !prev.isRecycled) {
            runCatching { prev.recycle() }
        }
        ivAttachmentThumb.setImageBitmap(scaled)
        ivAttachmentThumb.visibility = View.VISIBLE
        runOcrOnBitmap(scaled, "Camera Capture", hasBitmap = true, indexIntoMultimodalRag = false)
    }

    private fun decodeScaledBitmapFromUri(uri: Uri, maxEdge: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            val longest = max(bounds.outWidth, bounds.outHeight)
            while (longest > 0 && longest / sample > maxEdge * 2) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val out = scaleBitmapIfNeeded(raw, maxEdge)
            if (out != raw && !raw.isRecycled) runCatching { raw.recycle() }
            out
        } catch (_: Throwable) {
            null
        }
    }

    private fun scaleBitmapIfNeeded(src: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxEdge || longest <= 0) {
            return if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        }
        val scale = maxEdge.toFloat() / longest.toFloat()
        val w = (src.width * scale).roundToInt().coerceAtLeast(16)
        val h = (src.height * scale).roundToInt().coerceAtLeast(16)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun runOcrOnBitmap(
        bitmap: Bitmap,
        label: String,
        hasBitmap: Boolean,
        indexIntoMultimodalRag: Boolean
    ) {
        if (!OfflineOcrFacade.isSupported) {
            pendingOcrAttachment = (if (hasBitmap) "Image: $label (Core Edition)" else "OCR Unavailable") to ""
            refreshAttachmentBanner()
            Toast.makeText(
                context,
                "Offline OCR is omitted in Core Edition. Install Full AI Edition APK for on-device text recognition.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        ocrFacade.recognizeBitmap(
            bitmap = bitmap,
            onSuccess = { text -> handleOcrTextResult(text, label, hasBitmap, indexIntoMultimodalRag) },
            onFailure = { errMsg ->
                if (hasBitmap) {
                    pendingOcrAttachment = "Image: $label" to ""
                    refreshAttachmentBanner()
                } else {
                    Toast.makeText(context, errMsg, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun runOcrOnUri(
        uri: Uri,
        label: String,
        hasBitmap: Boolean,
        indexIntoMultimodalRag: Boolean
    ) {
        if (!OfflineOcrFacade.isSupported) {
            Toast.makeText(
                context,
                "Offline OCR is omitted in Core Edition. Install Full AI Edition APK to read text from images.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        ocrFacade.recognizeUri(
            uri = uri,
            onSuccess = { text -> handleOcrTextResult(text, label, hasBitmap, indexIntoMultimodalRag) },
            onFailure = { errMsg ->
                Toast.makeText(context, errMsg, Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun handleOcrTextResult(
        text: String,
        label: String,
        hasBitmap: Boolean,
        indexIntoMultimodalRag: Boolean
    ) {
        val visionReady = orchestrator.hasVisionSupport()
        if (text.isEmpty() && !hasBitmap) {
            Toast.makeText(context, "No readable text found in $label. Try cropping closer to text.", Toast.LENGTH_SHORT).show()
        } else if (text.isEmpty()) {
            pendingOcrAttachment = (if (visionReady) "Vision: $label" else "Image: $label (load Vision model)") to ""
            refreshAttachmentBanner()
        } else {
            val words = text.split("\\s+".toRegex()).size
            val prefix = if (visionReady) "Vision + OCR" else "OCR"
            pendingOcrAttachment = "$prefix: $label ($words words)" to text
            refreshAttachmentBanner()
        }
        if (indexIntoMultimodalRag && orchestrator.getSnapshot().embedderHasVision) {
            val bmpCopy = pendingOcrBitmap?.takeIf { !it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false)
            if (bmpCopy != null) {
                netExecutor.execute {
                    val vec = orchestrator.embedImageForRag(bmpCopy)
                    runCatching { bmpCopy.recycle() }
                    if (vec != null) {
                        store.ingestImageDocument("SmartShot ${System.currentTimeMillis() % 10000}", text, vec)
                        postUiSafe { updateToggleLabels() }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // MODELS TAB (Zero-Bloat 6-Slot Lineup + Engine Settings + HF Search + BYOM)
    // -------------------------------------------------------------------------

    private fun buildModelsUi() {
        modelsHost.removeAllViews()
        modelsHost.orientation = LinearLayout.VERTICAL
        modelsHost.setBackgroundColor(colorBg)

        // 0. Compact Storage Summary Card (App & AI Storage Manager)
        storageManagerController?.createOrBindSummaryCard(isDarkTheme)?.let { storageCard ->
            modelsHost.addView(
                storageCard,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            )
        }

        // 1. Header Card (Optional AI Framing + RAM & Live Storage Telemetry)
        val headerCard = makeCardContainer(padH = 16, padV = 16).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerCard.addView(TextView(context).apply {
            text = if (BuildConfig.IS_FULL_EDITION) {
                "Optional Offline AI Models"
            } else {
                "Core Edition · AI Engines Excluded"
            }
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        })
        headerCard.addView(TextView(context).apply {
            text = if (BuildConfig.IS_FULL_EDITION) {
                "AI models are 100% optional. Floating volume, brightness, EQ & presets work right away with zero downloads."
            } else {
                "This lightweight Core APK (~5–8 MB) omits LiteRT-LM, MediaPipe, ML Kit OCR & llama.cpp native weights so downloads stay tiny. Install the Full AI Edition APK if you want offline AI inference."
            }
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeRoundDrawable(colorSurface, if (BuildConfig.IS_FULL_EDITION) colorBorder else colorWarning, 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        })
        tvModelsRamBar = TextView(context).apply {
            text = "Active: Standby | Free OS: ${orchestrator.readAvailableRamMb()} MB | RAG: ${store.getFtsModeLabel()}"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(2), 0, dp(4))
        }
        headerCard.addView(tvModelsRamBar)

        tvModelsStorageBar = TextView(context).apply {
            text = buildStorageSummaryText()
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(12))
        }
        headerCard.addView(tvModelsStorageBar)

        val actionScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val actionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(makeActionChip("Import .gguf / .litertlm", colorCyan) { onPickByomGguf() }, wrapMarginEnd(8))
        actionRow.addView(makeActionChip(if (modelManager.getHfToken().isNotBlank()) "HF Token ✓" else "Set HF Token", colorReasoning) {
            openHfTokenDialog(null)
        }, wrapMarginEnd(8))
        actionRow.addView(makeMutedDestructiveChip("Unload RAM") {
            orchestrator.unloadModelAsync("Unloaded from Models tab")
        }, wrapMarginEnd(8))
        actionRow.addView(makeActionChip("Storage Manager", colorCyan) {
            storageManagerController?.openStorageManagerSheet()
                ?: Toast.makeText(context, "Storage manager initializing…", Toast.LENGTH_SHORT).show()
        })
        actionScroll.addView(actionRow)
        headerCard.addView(actionScroll)
        modelsHost.addView(headerCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        // 2. Engine Settings Card (Workspace Profile, LiteRT Delegate, Thermal Mode, KV Precision w/ DeltaNet Lock, Ctx & Threads)
        val engineCard = makeCardContainer(padH = 16, padV = 16).apply {
            orientation = LinearLayout.VERTICAL
        }
        engineCard.addView(TextView(context).apply {
            text = "Engine & Hardware Optimization"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        })
        enginePillHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        engineCard.addView(enginePillHost)

        tvKvLockHint = TextView(context).apply {
            text = "DeltaNet Guard: Qwen3.5 automatically locks KV Cache to F16"
            setTextColor(colorWarning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            visibility = View.GONE
            setPadding(0, dp(2), 0, dp(8))
        }
        engineCard.addView(tvKvLockHint)

        val ctxCtrl = buildPrecisionSliderControl(
            title = "Context Window (Auto-Fit)",
            initialValueText = "${currentCtx} tok",
            max = 7,
            initialProgress = ((currentCtx - 512) / 512).coerceIn(0, 7),
            step = 1,
            accentColor = colorAccent
        ) { p, commit ->
            currentCtx = 512 + (p * 512)
            tvCtxValue.text = "${currentCtx} tok"
            if (commit) orchestrator.updateTuning(currentCtx, currentThreads)
        }
        tvCtxValue = ctxCtrl.second
        engineCard.addView(ctxCtrl.first)

        val threadsCtrl = buildPrecisionSliderControl(
            title = "CPU Threads (ARM64 NEON)",
            initialValueText = "${currentThreads} threads",
            max = 7,
            initialProgress = (currentThreads - 1).coerceIn(0, 7),
            step = 1,
            accentColor = colorAccent
        ) { p, commit ->
            currentThreads = p + 1
            tvThreadsValue.text = "${currentThreads} threads"
            if (commit) orchestrator.updateTuning(currentCtx, currentThreads)
        }
        tvThreadsValue = threadsCtrl.second
        engineCard.addView(threadsCtrl.first)

        modelsHost.addView(engineCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        // 3. Filter Bar (Fits My RAM Only + Filter Pills)
        filterBarHost = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        modelsHost.addView(filterBarHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
        rebuildModelFilterBar()

        // 4. Zero-Bloat 6-Slot Curated & BYOM Model Cards
        modelsListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        modelsHost.addView(modelsListContainer)

        // 5. On-Demand Live Hugging Face Search (GGUF + LiteRT)
        val hfCard = makeCardContainer(padH = 16, padV = 16).apply {
            orientation = LinearLayout.VERTICAL
        }
        val hfTitleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hfTitleRow.addView(TextView(context).apply {
            text = "Search Hugging Face (GGUF & LiteRT)"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hfTitleRow.addView(TextView(context).apply {
            text = "Live API"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
        })
        hfCard.addView(hfTitleRow)

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(8))
        }
        etHfQuery = EditText(context).apply {
            hint = "e.g. gemma-4, Qwen3.5, LFM3, litert..."
            setHintTextColor(colorMuted)
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            minHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    searchHuggingFaceModels(text.toString())
                    true
                } else false
            }
        }
        btnHfSearch = TextView(context).apply {
            text = "Go"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(52)
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = makeRoundDrawable(colorAccent, colorAccent, 12)
            setOnClickListener { searchHuggingFaceModels(etHfQuery.text.toString()) }
        }
        searchRow.addView(etHfQuery)
        searchRow.addView(btnHfSearch)
        hfCard.addView(searchRow)

        val quickChipScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val quickChipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("gemma-4 litert", "Qwen3.5 GGUF", "LFM3 LiteRT", "FunctionGemma", "EmbeddingGemma").forEach { tag ->
            quickChipRow.addView(makeActionChip(tag, colorMutedBright) {
                etHfQuery.setText(tag)
                searchHuggingFaceModels(tag)
            }, wrapMarginEnd(8))
        }
        quickChipScroll.addView(quickChipRow)
        hfCard.addView(quickChipScroll)

        tvHfStatus = TextView(context).apply {
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        hfCard.addView(tvHfStatus)

        hfResultsContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        hfCard.addView(hfResultsContainer)

        modelsHost.addView(hfCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(16)
        })

        refreshEngineSettingsPills(orchestrator.getSnapshot())
    }

    private fun refreshEngineSettingsPills(snap: AsmRuntimeSnapshot) {
        if (!::enginePillHost.isInitialized) return
        enginePillHost.removeAllViews()

        // 1. Workspace Profile
        enginePillHost.addView(makeSectionLabel("Workspace Profile"))
        enginePillHost.addView(makeSingleLinePillRow(
            options = listOf(
                ModelProfileRegistry.WORKSPACE_AUTO to "Auto",
                ModelProfileRegistry.WORKSPACE_1GB to "1GB Compact",
                ModelProfileRegistry.WORKSPACE_3GB to "3GB Standard"
            ),
            activeKey = snap.workspaceProfile
        ) { chosen ->
            orchestrator.updateEngineSettings(workspace = chosen)
        })

        // 2. LiteRT Delegate
        enginePillHost.addView(makeSectionLabel("LiteRT-LM 0.19.1 Delegate (Audio Forced CPU)"))
        enginePillHost.addView(makeSingleLinePillRow(
            options = listOf(
                ModelProfileRegistry.DELEGATE_AUTO to "Auto (3s Fallback)",
                ModelProfileRegistry.DELEGATE_CPU to "CPU",
                ModelProfileRegistry.DELEGATE_GPU to "GPU"
            ),
            activeKey = snap.delegateMode
        ) { chosen ->
            orchestrator.updateEngineSettings(delegate = chosen)
        })

        // 3. Thermal Mode
        enginePillHost.addView(makeSectionLabel("Thermal Mode"))
        enginePillHost.addView(makeSingleLinePillRow(
            options = listOf(
                ModelProfileRegistry.THERMAL_COOL to "Cool",
                ModelProfileRegistry.THERMAL_BALANCED to "Balanced",
                ModelProfileRegistry.THERMAL_FAST to "Fast"
            ),
            activeKey = snap.thermalMode
        ) { chosen ->
            orchestrator.updateEngineSettings(thermal = chosen)
        })

        // 4. KV Cache Precision (locked to F16 when DeltaNet model is active)
        enginePillHost.addView(makeSectionLabel(if (snap.isDeltaNetLocked) "KV Cache Precision (Locked F16 · DeltaNet)" else "KV Cache Precision (GGUF)"))
        val effectiveKv = if (snap.isDeltaNetLocked) ModelProfileRegistry.KV_F16 else snap.kvPrecision
        enginePillHost.addView(makeSingleLinePillRow(
            options = listOf(
                ModelProfileRegistry.KV_F16 to "F16",
                ModelProfileRegistry.KV_Q8_0 to "Q8_0",
                ModelProfileRegistry.KV_Q4_0 to "Q4_0"
            ),
            activeKey = effectiveKv
        ) { chosen ->
            if (snap.isDeltaNetLocked && chosen != ModelProfileRegistry.KV_F16) {
                Toast.makeText(context, "DeltaNet Guard: Qwen3.5 requires F16 KV cache", Toast.LENGTH_SHORT).show()
            } else {
                orchestrator.updateEngineSettings(kv = chosen)
            }
        })
        if (::tvKvLockHint.isInitialized) {
            tvKvLockHint.visibility = if (snap.isDeltaNetLocked) View.VISIBLE else View.GONE
        }

        // 5. Idle Auto-Unload Timer (0 MB standby when inactive)
        enginePillHost.addView(makeSectionLabel("Idle Model Auto-Unload (Saves RAM)"))
        val curIdleMins = modelManager.getIdleAutoUnloadMinutes()
        enginePillHost.addView(makeSingleLinePillRow(
            options = listOf(
                "2" to "2m",
                "5" to "5m",
                "15" to "15m",
                "0" to "Never"
            ),
            activeKey = curIdleMins.toString()
        ) { chosen ->
            modelManager.setIdleAutoUnloadMinutes(chosen.toIntOrNull() ?: 5)
            refreshEngineSettingsPills(orchestrator.getSnapshot())
        })

        // 6. Voice Loop Mic Mode & TTS Speed + MCP Audit Log
        enginePillHost.addView(makeSectionLabel("Voice Loop Mic & TTS Speed"))
        val curMicMode = AgentVoiceLoopController.getMicMode(prefs).id
        enginePillHost.addView(makeSingleLinePillRow(
            options = listOf(
                AgentVoiceLoopController.MicMode.TOGGLE.id to "Tap Toggle",
                AgentVoiceLoopController.MicMode.PUSH_TO_TALK.id to "Push-to-Talk"
            ),
            activeKey = curMicMode
        ) { chosen ->
            prefs.edit().putString(AgentVoiceLoopController.KEY_VOICE_MIC_MODE, chosen).apply()
            refreshEngineSettingsPills(orchestrator.getSnapshot())
        })
        val curTtsRate = prefs.getFloat(AgentVoiceLoopController.KEY_TTS_RATE, 1.0f)
        val activeRateKey = when {
            curTtsRate < 0.95f -> "0.9"
            curTtsRate > 1.10f -> "1.2"
            else -> "1.0"
        }
        enginePillHost.addView(makeSingleLinePillRow(
            options = listOf("0.9" to "TTS 0.9x", "1.0" to "TTS 1.0x", "1.2" to "TTS 1.2x"),
            activeKey = activeRateKey
        ) { chosen ->
            val r = chosen.toFloatOrNull() ?: 1.0f
            voiceLoopController.setTtsRatePitch(r, 1.0f)
            refreshEngineSettingsPills(orchestrator.getSnapshot())
        })
        enginePillHost.addView(makeActionChip("Inspect MCP Audit Log (${mcpBridgeClient.getAuditLog().size})", colorCyan) {
            val entries = mcpBridgeClient.getAuditLog()
            val msg = if (entries.isEmpty()) {
                "No MCP bridge calls recorded yet."
            } else {
                entries.joinToString("\n") { e ->
                    "[${if (e.ok) "OK" else "FAIL"}] ${e.method} (${e.toolName}): ${e.detail}"
                }
            }
            FerriteDialogCompat.showDialog(
                context = context,
                title = "MCP Tool Call Audit (Redacted)",
                message = msg,
                positiveText = "Close",
                neutralText = if (entries.isNotEmpty()) "Clear Log" else null,
                onNeutral = { mcpBridgeClient.clearAuditLog() },
                isDark = isDarkTheme
            )
        })
    }

    private fun rebuildModelFilterBar() {
        if (!::filterBarHost.isInitialized) return
        filterBarHost.removeAllViews()
        val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val fitsChip = makeActionChip(
            if (fitsRamOnlyFilter) "✓ Fits My RAM" else "Fits My RAM Only",
            if (fitsRamOnlyFilter) Color.WHITE else colorSuccess
        ) {
            fitsRamOnlyFilter = !fitsRamOnlyFilter
            rebuildModelFilterBar()
            renderModelsList()
        }.apply {
            if (fitsRamOnlyFilter) background = makeRoundDrawable(colorSuccess, colorSuccess, 12)
        }
        row.addView(fitsChip, wrapMarginEnd(6))

        listOf("All", "LiteRT", "Vision", "Audio", "Thinking", "Q4").forEach { tag ->
            val active = activeModelFilterTag == tag
            val chip = makeActionChip(tag, if (active) Color.WHITE else colorMutedBright) {
                activeModelFilterTag = tag
                rebuildModelFilterBar()
                renderModelsList()
            }.apply {
                if (active) background = makeRoundDrawable(colorAccent, colorAccent, 12)
            }
            row.addView(chip, wrapMarginEnd(6))
        }
        scroll.addView(row)
        filterBarHost.addView(scroll)
    }

    /**
     * Headroom-based RAM Fit Math (v5.3 Safeguard #4):
     * - >= 1200 MB free left -> Fits RAM (#10B981)
     * - 500..1199 MB free left -> Tight (#F59E0B)
     * - < 500 MB free left -> Exceeds RAM (#EF4444)
     */
    private fun computeRamFitBadge(estRamMb: Int): Triple<String, Int, Int> {
        val availRamMb = orchestrator.readAvailableRamMb().coerceAtLeast(256)
        val freeAfterLoad = availRamMb - estRamMb
        return when {
            freeAfterLoad >= 1200 -> Triple("Fits RAM", colorSuccess, freeAfterLoad)
            freeAfterLoad >= 500 -> Triple("Tight", colorWarning, freeAfterLoad)
            else -> Triple("Exceeds RAM", colorDanger, freeAfterLoad)
        }
    }

    private fun makeBadgeView(label: String, badgeColor: Int): TextView {
        val fill = when (badgeColor) {
            colorSuccess -> if (isDarkTheme) 0xFF0A1F18.toInt() else 0xFFECFDF5.toInt()
            colorWarning -> if (isDarkTheme) 0xFF1F1708.toInt() else 0xFFFFFBEB.toInt()
            colorDanger -> if (isDarkTheme) 0xFF1F0E12.toInt() else 0xFFFEF2F2.toInt()
            colorReasoning -> if (isDarkTheme) 0xFF1A132D.toInt() else 0xFFF5F3FF.toInt()
            else -> if (isDarkTheme) 0xFF0A1B26.toInt() else 0xFFE0F2FE.toInt()
        }
        return TextView(context).apply {
            text = label
            setTextColor(badgeColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = makeRoundDrawable(fill, badgeColor, 10)
        }
    }

    private fun roleTagColor(roleTag: String): Int {
        return when (roleTag) {
            "Action Router" -> colorWarning
            "RAG Embedder" -> colorSuccess
            "1GB Compact" -> colorCyan
            "Fast Reasoning" -> colorReasoning
            "All-in-One" -> colorAccentText
            "Flagship" -> colorDanger
            else -> colorMutedBright
        }
    }

    private fun matchesModelFilter(preset: LocalModelManager.ModelPreset, freeAfterLoad: Int): Boolean {
        if (fitsRamOnlyFilter && freeAfterLoad < 500) return false
        return when (activeModelFilterTag) {
            "LiteRT" -> preset.fileName.endsWith(".litertlm", ignoreCase = true)
            "Vision" -> preset.supportsVision
            "Audio" -> preset.supportsAudio
            "Thinking" -> preset.isLfm3 || preset.capabilities.contains("Thinking", ignoreCase = true)
            "Q4" -> preset.fileName.contains("Q4", ignoreCase = true) || preset.fileName.contains("int4", ignoreCase = true)
            else -> true
        }
    }

    private fun readModelsStorageInfo(): Triple<Long, Long, Int> {
        val dir = runCatching { modelManager.getModelsDir() }.getOrNull()
        val freeBytes = runCatching {
            val target = if (dir != null && dir.exists()) dir else context.filesDir
            StatFs(target.absolutePath).availableBytes
        }.getOrDefault(0L)
        val installed = runCatching { modelManager.listInstalledModels() }.getOrDefault(emptyList())
        val usedBytes = installed.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        return Triple(freeBytes, usedBytes, installed.size)
    }

    private fun formatStorageLabel(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format(Locale.US, "%.2f GB", mb / 1024.0)
        else String.format(Locale.US, "%.0f MB", mb)
    }

    private fun parseSizeLabelToBytes(label: String): Long {
        val clean = label.trim().uppercase(Locale.US)
        val num = Regex("""([0-9]+(?:\.[0-9]+)?)""").find(clean)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return 0L
        return when {
            clean.contains("GB") -> (num * 1024.0 * 1024.0 * 1024.0).toLong()
            clean.contains("MB") -> (num * 1024.0 * 1024.0).toLong()
            else -> 0L
        }
    }

    private fun buildStorageSummaryText(): String {
        val (freeBytes, usedBytes, count) = readModelsStorageInfo()
        val countText = if (count == 0) "none installed" else "$count installed"
        return "Free Storage: ${formatStorageLabel(freeBytes)} · Downloaded AI: ${formatStorageLabel(usedBytes)} ($countText)"
    }

    fun renderModelsList() {
        if (AppLockManager.isDuressSessionActive()) return
        if (!::modelsListContainer.isInitialized) return
        if (::tvModelsStorageBar.isInitialized) {
            tvModelsStorageBar.text = buildStorageSummaryText()
        }
        val (freeDiskBytes, _, _) = readModelsStorageInfo()
        modelsListContainer.removeAllViews()
        val snap = orchestrator.getSnapshot()
        val allPresets = modelManager.getAllModelsIncludingByom()
        val pinnedId = modelManager.getPinnedModelId()

        // Active custom URL downloads
        downloadProgressMap.filterKeys { it.startsWith("url_") }.forEach { (key, pct) ->
            val card = makeCardContainer(padH = 16, padV = 14).apply { orientation = LinearLayout.VERTICAL }
            card.addView(TextView(context).apply {
                text = key.removePrefix("url_")
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100; progress = pct
            })
            card.addView(TextView(context).apply {
                text = downloadDetailMap[key] ?: "Downloading ${pct}%..."
                setTextColor(colorAccentText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setPadding(0, dp(4), 0, dp(8))
            })
            card.addView(makeMutedDestructiveChip("Pause / Cancel") {
                modelManager.cancelDownload()
                downloadProgressMap.remove(key)
                downloadDetailMap.remove(key)
                renderModelsList()
                storageManagerController?.refresh()
            })
            modelsListContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }

        for (preset in allPresets) {
            val (fitLabel, fitColor, freeAfterLoad) = computeRamFitBadge(preset.estimatedRamMb)
            if (!matchesModelFilter(preset, freeAfterLoad)) continue

            val file = modelManager.getModelFile(preset)
            val mmprojFile = modelManager.getMmprojFile(preset)
            val mmprojReady = mmprojFile != null
            val installed = modelManager.isModelInstalled(preset)
            val isEmbedder = preset.engineRoute == EngineRoute.MEDIAPIPE_EMBEDDER
            val isActive = if (isEmbedder) {
                snap.embedderReady && (snap.activeEmbedderName?.contains(preset.fileName.removeSuffix(".litertlm"), true) == true || snap.activeEmbedderName == preset.title)
            } else {
                snap.activeFileName == preset.fileName && snap.status != AsmRuntimeStatus.IDLE
            }
            val isPinned = !isEmbedder && pinnedId == preset.id
            val dlPct = downloadProgressMap[preset.id]
            val dlDetail = downloadDetailMap[preset.id]
            val cachedBench = orchestrator.getCachedBenchmark(preset.id)
            val reqBytes = parseSizeLabelToBytes(preset.sizeLabel)
            val lowDisk = !installed && freeDiskBytes > 0L && reqBytes > 0L &&
                freeDiskBytes < (reqBytes + 500L * 1024L * 1024L)

            val card = makeCardContainer(padH = 16, padV = 14).apply {
                orientation = LinearLayout.VERTICAL
                if (isActive) {
                    background = makeRoundDrawable(colorActiveCardBg, if (isEmbedder) colorSuccess else colorAccent, 16)
                }
            }

            // Top Pill Row: Role Tag + RAM Fit Badge + Storage Requirement + optional Low Disk / Gated / Pinned tags
            val tagScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
            }
            val tagRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tierBadge = modelManager.recommendModelTier(
                preset,
                orchestrator.readTotalRamMb(),
                freeDiskBytes / (1024L * 1024L)
            )
            tagRow.addView(makeBadgeView(preset.roleTag, roleTagColor(preset.roleTag)), wrapMarginEnd(6))
            tagRow.addView(makeBadgeView("${tierBadge.label} · ${tierBadge.speedHint}", colorCyan), wrapMarginEnd(6))
            tagRow.addView(makeBadgeView(fitLabel, fitColor), wrapMarginEnd(6))
            tagRow.addView(
                makeBadgeView(
                    if (installed) "Installed · ${preset.sizeLabel}" else "Storage: ${preset.sizeLabel}",
                    if (installed) colorSuccess else colorMuted
                ),
                wrapMarginEnd(6)
            )
            if (lowDisk) {
                tagRow.addView(makeBadgeView("Low Disk Space", colorDanger), wrapMarginEnd(6))
            }
            if (preset.requiresHfToken) {
                tagRow.addView(makeBadgeView("HF Token Required", colorWarning), wrapMarginEnd(6))
            }
            if (!preset.ramTag.isNullOrBlank()) {
                tagRow.addView(makeBadgeView(preset.ramTag, colorDanger), wrapMarginEnd(6))
            }
            if (isEmbedder) {
                tagRow.addView(makeBadgeView(if (isActive) "Active Vector Embedder" else "Slot 2 · UniversalEmbedder", if (isActive) colorSuccess else colorMuted))
            } else if (isPinned) {
                tagRow.addView(makeBadgeView("Pinned Default", colorCyan))
            }
            tagScroll.addView(tagRow)
            card.addView(tagScroll)

            // Model Title
            card.addView(TextView(context).apply {
                text = preset.title
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
            })

            // Compact Technical Metadata Line
            val visionPairStatus = when {
                preset.engineRoute == EngineRoute.LLAMACPP_GGUF && !preset.mmprojFileName.isNullOrBlank() && mmprojReady ->
                    " · mmproj-F16 READY"
                preset.engineRoute == EngineRoute.LLAMACPP_GGUF && !preset.mmprojFileName.isNullOrBlank() ->
                    " · Pairs ${preset.mmprojFileName} (${preset.mmprojSizeLabel ?: "175 MB"})"
                else -> ""
            }
            card.addView(TextView(context).apply {
                text = "Disk: ${preset.sizeLabel} · Est RAM: ~${preset.estimatedRamMb}MB · ${preset.contextWindow} ctx · ${preset.capabilities}$visionPairStatus"
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setPadding(0, dp(4), 0, dp(8))
            })

            // Cached 1-Tap Benchmark Readout (if available)
            if (cachedBench != null) {
                card.addView(TextView(context).apply {
                    text = cachedBench.toCompactLabel()
                    setTextColor(colorCyan)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(0, 0, 0, dp(8))
                })
            }

            if (dlPct != null) {
                card.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100; progress = dlPct
                })
                card.addView(TextView(context).apply {
                    text = dlDetail ?: "Downloading ${dlPct}%..."
                    setTextColor(colorAccentText)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(4), 0, dp(8))
                })
            }

            val btnScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

            if (dlPct != null) {
                btnRow.addView(makeMutedDestructiveChip("Pause / Cancel") {
                    modelManager.cancelDownload()
                    downloadProgressMap.remove(preset.id)
                    downloadDetailMap.remove(preset.id)
                    renderModelsList()
                    storageManagerController?.refresh()
                })
            } else if (installed) {
                if (isEmbedder) {
                    if (isActive) {
                        btnRow.addView(makeMutedDestructiveChip("Unload Embedder") {
                            orchestrator.unloadEmbedderAsync {
                                Toast.makeText(context, "RAG switched to BM25 Fallback", Toast.LENGTH_SHORT).show()
                                renderModelsList()
                            }
                        }, wrapMarginEnd(8))
                    } else {
                        btnRow.addView(makeActionChip("Activate Vector Embedder", colorSuccess) {
                            Toast.makeText(context, "Loading ${preset.title} via UniversalEmbedder...", Toast.LENGTH_SHORT).show()
                            orchestrator.loadModelAsync(preset, file, null) { res ->
                                res.onSuccess {
                                    Toast.makeText(context, "Active Vector Embedder: ${preset.title}", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Embedder load failed", Toast.LENGTH_LONG).show()
                                }
                                renderModelsList()
                            }
                        }, wrapMarginEnd(8))
                    }
                } else {
                    if (isActive) {
                        btnRow.addView(makeMutedDestructiveChip("Unload") {
                            orchestrator.unloadModelAsync()
                        }, wrapMarginEnd(8))
                        val benchLabel = if (benchmarkingModelId == preset.id) "Benchmarking..." else "⚡ Benchmark"
                        btnRow.addView(makeActionChip(benchLabel, colorCyan) {
                            if (benchmarkingModelId != null) return@makeActionChip
                            benchmarkingModelId = preset.id
                            renderModelsList()
                            orchestrator.runQuickBenchmarkAsync(preset, file) { bRes ->
                                benchmarkingModelId = null
                                bRes.onSuccess { b ->
                                    Toast.makeText(context, b.toCompactLabel(), Toast.LENGTH_LONG).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, "Benchmark failed: ${err.message}", Toast.LENGTH_SHORT).show()
                                }
                                renderModelsList()
                            }
                        }, wrapMarginEnd(8))
                    } else {
                        btnRow.addView(makeActionChip("Load Model", colorAccentText) {
                            Toast.makeText(context, "Loading ${preset.title}...", Toast.LENGTH_SHORT).show()
                            orchestrator.loadModelAsync(preset, file, mmprojFile) { res ->
                                res.onSuccess {
                                    prefs.edit().putString("asm_last_loaded_model_file", preset.fileName).apply()
                                    Toast.makeText(context, "Ready: ${preset.title}", Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Load failed", Toast.LENGTH_LONG).show()
                                }
                                renderModelsList()
                            }
                        }, wrapMarginEnd(8))
                    }

                    // Pin as Default (Chat + Orb)
                    btnRow.addView(makeActionChip(if (isPinned) "Pinned ✓" else "Pin Default", if (isPinned) colorCyan else colorMutedBright) {
                        modelManager.setPinnedModelId(if (isPinned) "" else preset.id)
                        renderModelsList()
                    }, wrapMarginEnd(8))

                    // Explicit 1-tap mmproj-F16.gguf pairing button if weights installed without vision projector
                    if (preset.engineRoute == EngineRoute.LLAMACPP_GGUF && !preset.mmprojFileName.isNullOrBlank() && !mmprojReady) {
                        btnRow.addView(makeActionChip("+ Get mmproj-F16", colorReasoning) {
                            downloadProgressMap[preset.id] = 1
                            downloadDetailMap[preset.id] = "Fetching ${preset.mmprojFileName}..."
                            renderModelsList()
                            storageManagerController?.refresh()
                            modelManager.downloadMmprojOnlyAsync(
                                preset = preset,
                                onProgress = { pct, det ->
                                    postUiSafe {
                                        downloadProgressMap[preset.id] = pct
                                        downloadDetailMap[preset.id] = det
                                        renderModelsList()
                                    }
                                },
                                onComplete = { _, msg ->
                                    postUiSafe {
                                        downloadProgressMap.remove(preset.id)
                                        downloadDetailMap.remove(preset.id)
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                        renderModelsList()
                                        storageManagerController?.refresh()
                                    }
                                }
                            )
                        }, wrapMarginEnd(8))
                    }
                }

                btnRow.addView(makeMutedDestructiveChip("Delete") {
                    FerriteDialogCompat.showDialog(
                        context = context,
                        title = "Delete ${preset.title}?",
                        message = "Remove ${preset.fileName} (${preset.sizeLabel}) from device storage?",
                        positiveText = "Delete",
                        positiveDestructive = true,
                        onPositive = {
                            if (isEmbedder && isActive) {
                                orchestrator.unloadEmbedderAsync()
                            } else if (isActive) {
                                orchestrator.unloadModelBlocking()
                            }
                            modelManager.deleteModel(preset)
                            renderModelsList()
                            onRuntimeStateChanged(orchestrator.getSnapshot())
                            storageManagerController?.refresh()
                            Toast.makeText(context, "Deleted ${preset.title}", Toast.LENGTH_SHORT).show()
                        },
                        negativeText = "Cancel",
                        isDark = isDarkTheme,
                        onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
                    )?.let { activeDialogs.add(it) }
                })
            } else {
                val dlLabel = when {
                    preset.requiresHfToken -> "Download (HF Token)"
                    preset.engineRoute == EngineRoute.LLAMACPP_GGUF && !preset.mmprojFileName.isNullOrBlank() -> "Download + mmproj-F16"
                    preset.fileName.endsWith(".litertlm", true) -> "Download LiteRT"
                    else -> "Download GGUF"
                }
                btnRow.addView(makeActionChip(dlLabel, if (preset.requiresHfToken) colorWarning else colorAccentText) {
                    if (preset.requiresHfToken && modelManager.getHfToken().isBlank()) {
                        openHfTokenDialog(preset)
                    } else {
                        startModelDownload(preset)
                    }
                })
            }

            btnScroll.addView(btnRow)
            card.addView(btnScroll)
            modelsListContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }
    }

    /**
     * Mandatory Fix #4: Gated Gemma license HF Bearer token prompt + 1-tap BYOM fallback.
     */
    private fun openHfTokenDialog(pendingPreset: LocalModelManager.ModelPreset?) {
        openStandardBottomSheet("Hugging Face Token (Gated Models)") { bodyCol ->
            bodyCol.addView(TextView(context).apply {
                text = "Models under the gated Gemma license (such as FunctionGemma 270M) require a Hugging Face read token after accepting the model license on huggingface.co. You can also import a local .litertlm / .gguf file via BYOM."
                setTextColor(colorMutedBright)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, 0, 0, dp(12))
            })
            val etToken = EditText(context).apply {
                hint = "hf_xxxxxxxxxxxxxxxxxxxx"
                setText(modelManager.getHfToken())
                setHintTextColor(colorMuted)
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.MONOSPACE
                setSingleLine(true)
                minHeight = dp(48)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundDrawable(colorSurface, colorBorder, 12)
            }
            bodyCol.addView(etToken, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })
            val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(TextView(context).apply {
                text = if (pendingPreset != null) "Save & Download" else "Save Token"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                background = makeRoundDrawable(colorAccent, colorAccent, 12)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                setOnClickListener {
                    modelManager.saveHfToken(etToken.text.toString())
                    dismissActiveSheetDialog()
                    Toast.makeText(context, "HF token saved locally", Toast.LENGTH_SHORT).show()
                    if (pendingPreset != null) startModelDownload(pendingPreset)
                }
            })
            btnRow.addView(makeActionChip("Import Local BYOM", colorCyan) {
                dismissActiveSheetDialog()
                onPickByomGguf()
            })
            bodyCol.addView(btnRow)
        }
    }

    private fun startModelDownload(preset: LocalModelManager.ModelPreset) {
        downloadProgressMap[preset.id] = 1
        downloadDetailMap[preset.id] = "Connecting to Hugging Face..."
        renderModelsList()
        storageManagerController?.refresh()
        modelManager.downloadModelAsync(
            preset = preset,
            onProgress = { pct, detail ->
                postUiSafe {
                    downloadProgressMap[preset.id] = pct
                    downloadDetailMap[preset.id] = detail
                    renderModelsList()
                }
            },
            onComplete = { ok, msg ->
                postUiSafe {
                    downloadProgressMap.remove(preset.id)
                    downloadDetailMap.remove(preset.id)
                    if (!ok && msg == "HF_TOKEN_REQUIRED") {
                        Toast.makeText(context, "Gated model requires Hugging Face Bearer token (401/403)", Toast.LENGTH_LONG).show()
                        openHfTokenDialog(preset)
                    } else {
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                    renderModelsList()
                    storageManagerController?.refresh()
                }
            }
        )
    }

    fun handleByomGgufUri(uri: Uri) {
        Toast.makeText(context, "Verifying model header & importing...", Toast.LENGTH_SHORT).show()
        storageManagerController?.refresh()
        modelManager.importByomGgufAsync(uri) { _, msg ->
            postUiSafe {
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                renderModelsList()
                storageManagerController?.refresh()
            }
        }
    }

    // -------------------------------------------------------------------------
    // LIVE HUGGING FACE SEARCH (.gguf & .litertlm)
    // -------------------------------------------------------------------------

    private fun extractQuantFromName(filename: String): String {
        val m = Regex("(IQ[1-4]_[A-Z0-9_]+|Q[2-8]_[A-Z0-9_]+|mixed_int4|q8_ekv\\d+|F16|BF16)", RegexOption.IGNORE_CASE).find(filename)
        return m?.value?.uppercase(Locale.US) ?: if (filename.endsWith(".litertlm", true)) "LITERT" else "GGUF"
    }

    private fun searchHuggingFaceModels(rawQuery: String) {
        val q = rawQuery.trim()
        if (q.isEmpty() || hfSearching) return
        hfSearching = true
        expandedRepoId = null
        tvHfStatus.visibility = View.VISIBLE
        tvHfStatus.setTextColor(colorAccentText)
        tvHfStatus.text = "Searching huggingface.co for $q..."
        hfResultsContainer.removeAllViews()

        netExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val encoded = URLEncoder.encode(q, "UTF-8")
                val url = URL("https://huggingface.co/api/models?search=$encoded&sort=downloads&direction=-1&limit=8")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", "Ferrite-v6.0.1-Android")
                    val tok = modelManager.getHfToken()
                    if (tok.isNotBlank()) setRequestProperty("Authorization", "Bearer $tok")
                }
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(body)
                val parsed = mutableListOf<HfRepoSummary>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    if (id.isNotEmpty()) {
                        parsed.add(HfRepoSummary(id, obj.optLong("downloads", 0L), obj.optInt("likes", 0)))
                    }
                }
                postUiSafe {
                    hfSearching = false
                    hfRepos = parsed
                    if (parsed.isEmpty()) {
                        tvHfStatus.setTextColor(colorMutedBright)
                        tvHfStatus.text = "No repos matched '$q'."
                    } else {
                        tvHfStatus.visibility = View.GONE
                    }
                    renderHfResults()
                }
            } catch (t: Throwable) {
                postUiSafe {
                    hfSearching = false
                    tvHfStatus.setTextColor(colorWarning)
                    tvHfStatus.text = "HF search error: ${t.message ?: "network error"}"
                }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
    }

    private fun inspectHfRepoFiles(repoId: String) {
        if (expandedRepoId == repoId) {
            expandedRepoId = null
            renderHfResults()
            return
        }
        expandedRepoId = repoId
        if (repoFilesMap.containsKey(repoId)) {
            renderHfResults()
            return
        }
        renderHfResults()

        netExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://huggingface.co/api/models/$repoId?blobs=true")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", "Ferrite-v6.0.1-Android")
                    val tok = modelManager.getHfToken()
                    if (tok.isNotBlank()) setRequestProperty("Authorization", "Bearer $tok")
                }
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val siblings = root.optJSONArray("siblings") ?: JSONArray()
                val blobs = mutableListOf<HfModelBlob>()
                for (i in 0 until siblings.length()) {
                    val s = siblings.optJSONObject(i) ?: continue
                    val rf = s.optString("rfilename", "")
                    if (rf.endsWith(".gguf", true) || rf.endsWith(".litertlm", true)) {
                        val lfsObj = s.optJSONObject("lfs")
                        val sizeBytes = lfsObj?.optLong("size", 0L)?.takeIf { it > 0L } ?: s.optLong("size", 0L)
                        blobs.add(HfModelBlob(rf, sizeBytes, extractQuantFromName(rf)))
                    }
                }
                blobs.sortBy { it.sizeBytes }
                postUiSafe {
                    repoFilesMap[repoId] = blobs
                    renderHfResults()
                }
            } catch (t: Throwable) {
                postUiSafe {
                    tvHfStatus.visibility = View.VISIBLE
                    tvHfStatus.setTextColor(colorWarning)
                    tvHfStatus.text = "Failed to inspect $repoId: ${t.message ?: "error"}"
                }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
    }

    private fun renderHfResults() {
        if (!::hfResultsContainer.isInitialized) return
        hfResultsContainer.removeAllViews()
        if (hfRepos.isEmpty()) return

        for (repo in hfRepos) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundDrawable(colorSurface, colorBorder, 12)
            }
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setOnClickListener { inspectHfRepoFiles(repo.id) }
            }
            val leftCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(TextView(context).apply {
                text = repo.id
                setTextColor(colorRepoTitle)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            leftCol.addView(TextView(context).apply {
                text = "${repo.downloads} downloads · ${repo.likes} likes"
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            })
            headerRow.addView(leftCol)
            headerRow.addView(TextView(context).apply {
                text = if (expandedRepoId == repo.id) "▾" else "▸"
                setTextColor(colorMutedBright)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(8), 0, dp(4), 0)
            })
            box.addView(headerRow)

            if (expandedRepoId == repo.id) {
                val blobs = repoFilesMap[repo.id]
                if (blobs == null) {
                    box.addView(TextView(context).apply {
                        text = "Loading .gguf / .litertlm files..."
                        setTextColor(colorMutedBright)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setPadding(0, dp(6), 0, 0)
                    })
                } else if (blobs.isEmpty()) {
                    box.addView(TextView(context).apply {
                        text = "No standalone .gguf or .litertlm files in this repo."
                        setTextColor(colorMuted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setPadding(0, dp(6), 0, 0)
                    })
                } else {
                    for (blob in blobs.take(6)) {
                        val mb = (blob.sizeBytes / (1024L * 1024L)).toInt().coerceAtLeast(1)
                        val estRam = (mb * 1.22).toInt().coerceAtLeast(160)
                        val (fitLabel, fitColor, _) = computeRamFitBadge(estRam)
                        val sizeLabel = if (mb >= 1024) String.format(Locale.US, "%.2f GB", mb / 1024f) else "${mb} MB"

                        val row = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(10), dp(8), dp(10), dp(8))
                            background = makeRoundDrawable(colorCard, colorBorder, 10)
                        }
                        val infoCol = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
                        }
                        val isMmproj = blob.rfilename.contains("mmproj", true)
                        infoCol.addView(TextView(context).apply {
                            text = if (isMmproj) "Vision mmproj (${blob.quantLabel}) · $sizeLabel" else "${blob.quantLabel} · $sizeLabel · ~${estRam}MB RAM"
                            setTextColor(if (isMmproj) colorReasoning else colorText)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            typeface = Typeface.MONOSPACE
                            fontFeatureSettings = "tnum"
                        })
                        val badgeRow = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, dp(4), 0, 0)
                        }
                        if (isMmproj) {
                            badgeRow.addView(makeBadgeView("Vision mmproj", colorReasoning))
                        } else {
                            badgeRow.addView(makeBadgeView(fitLabel, fitColor))
                        }
                        infoCol.addView(badgeRow)
                        row.addView(infoCol)
                        row.addView(makeActionChip("Get", colorAccentText) {
                            val fileName = blob.rfilename.substringAfterLast('/')
                            val url = "https://huggingface.co/${repo.id}/resolve/main/${blob.rfilename}"
                            startUrlDownload(fileName, url)
                        })
                        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(8)
                        })
                    }
                }
            }

            hfResultsContainer.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }
    }

    private fun startUrlDownload(fileName: String, url: String) {
        val dlKey = "url_$fileName"
        downloadProgressMap[dlKey] = 1
        downloadDetailMap[dlKey] = "Connecting to Hugging Face..."
        Toast.makeText(context, "Downloading $fileName...", Toast.LENGTH_SHORT).show()
        renderModelsList()
        storageManagerController?.refresh()
        modelManager.downloadModelFromUrl(
            fileName = fileName,
            urlString = url,
            onProgress = { pct, detail ->
                postUiSafe {
                    downloadProgressMap[dlKey] = pct
                    downloadDetailMap[dlKey] = detail
                    renderModelsList()
                }
            },
            onComplete = { ok, msg ->
                postUiSafe {
                    downloadProgressMap.remove(dlKey)
                    downloadDetailMap.remove(dlKey)
                    if (!ok && msg == "HF_TOKEN_REQUIRED") {
                        openHfTokenDialog(null)
                    } else {
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                    renderModelsList()
                    storageManagerController?.refresh()
                }
            }
        )
    }

    // -------------------------------------------------------------------------
    // SHARED BOTTOM SHEET & ERGONOMIC AMOLED / LIGHT UI HELPERS
    // -------------------------------------------------------------------------

    private fun openStandardBottomSheet(title: String, populateBody: (LinearLayout) -> Unit) {
        if (!isUiAlive()) return
        dismissActiveSheetDialog()
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val sheetRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = makeTopRoundedDrawable(colorCard, colorBorder, 20)
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }

        // Non-compounding IME + navigation bar inset handling (Safeguard #2 & #5)
        val basePadLeft = sheetRoot.paddingLeft
        val basePadTop = sheetRoot.paddingTop
        val basePadRight = sheetRoot.paddingRight
        val basePadBottom = sheetRoot.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(sheetRoot) { view, insets ->
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(basePadLeft, basePadTop, basePadRight, basePadBottom + bottomInset)
            insets
        }

        sheetRoot.addView(View(context).apply {
            background = makeRoundDrawable(colorBorder, colorBorder, 4)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        })

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        headerRow.addView(TextView(context).apply {
            text = title
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        headerRow.addView(TextView(context).apply {
            text = "✕"
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            setOnClickListener { dismissActiveSheetDialog() }
        })
        sheetRoot.addView(headerRow)

        val bodyScroll = ScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val bodyCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        populateBody(bodyCol)
        bodyScroll.addView(bodyCol)
        sheetRoot.addView(bodyScroll)

        dialog.setContentView(sheetRoot)
        dialog.setOnDismissListener {
            if (activeSheetDialog == dialog) {
                activeSheetDialog = null
                updateToggleLabels()
            }
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            FerritePlatformCompat.setSoftInputAdjustResizeCompat(this)
        }
        activeSheetDialog = dialog
        dialog.show()
    }

    private fun makeSingleLinePillRow(
        options: List<Pair<String, String>>,
        activeKey: String,
        onSelect: (String) -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        options.forEachIndexed { idx, (key, label) ->
            val active = activeKey == key
            val chip = makeActionChip(label, if (active) Color.WHITE else colorMutedBright) {
                onSelect(key)
            }.apply {
                gravity = Gravity.CENTER
                if (active) background = makeRoundDrawable(colorAccent, colorAccent, 12)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < options.lastIndex) marginEnd = dp(6)
                }
            }
            row.addView(chip)
        }
        return row
    }

    private fun makeSectionLabel(label: String): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(2), 0, dp(6))
        }
    }

    private fun makeInlineMiniBtn(label: String, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener { onClick() }
        }
    }

    // Unified theming handled by FerriteDialogCompat (no android.R.style refs).

    /**
     * Full-width precision slider with above-track tabular monospace readout and flanking
     * 40dp -/+ fine-adjustment buttons routed through one shared applyValue callback (Safeguard #1).
     */
    private fun buildPrecisionSliderControl(
        title: String,
        initialValueText: String,
        max: Int,
        initialProgress: Int,
        step: Int,
        accentColor: Int,
        applyValue: (progress: Int, commit: Boolean) -> Unit
    ): Triple<LinearLayout, TextView, SeekBar> {
        val block = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        header.addView(TextView(context).apply {
            text = title
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val tvVal = TextView(context).apply {
            text = initialValueText
            setTextColor(colorAccentText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        header.addView(tvVal)
        block.addView(header)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        val seekBar = SeekBar(context).apply {
            this.max = max
            progress = initialProgress.coerceIn(0, max)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) applyValue(p, false)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    applyValue(sb?.progress ?: progress, true)
                }
            })
        }
        skinAsmSeekBar(seekBar, accentColor)

        val btnMinus = TextView(context).apply {
            text = "−"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            background = makeRoundDrawable(colorSurface, colorBorder, 10)
            setOnClickListener {
                val next = (seekBar.progress - step).coerceIn(0, seekBar.max)
                seekBar.progress = next
                applyValue(next, true)
            }
        }
        val btnPlus = TextView(context).apply {
            text = "+"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            background = makeRoundDrawable(colorSurface, colorBorder, 10)
            setOnClickListener {
                val next = (seekBar.progress + step).coerceIn(0, seekBar.max)
                seekBar.progress = next
                applyValue(next, true)
            }
        }
        row.addView(btnMinus)
        row.addView(seekBar)
        row.addView(btnPlus)
        block.addView(row)
        return Triple(block, tvVal, seekBar)
    }

    private fun scrollToBottom(force: Boolean = false) {
        if (!::chatScroll.isInitialized) return
        if (!force && !isPinnedNearBottom) return
        chatScroll.post {
            chatScroll.fullScroll(View.FOCUS_DOWN)
            if (force && ::btnJumpToBottom.isInitialized) {
                isPinnedNearBottom = true
                btnJumpToBottom.visibility = View.GONE
            }
        }
    }

    companion object {
        private const val STREAM_FLUSH_INTERVAL_MS = 55L
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun skinAsmSeekBar(seekBar: SeekBar, accentColor: Int) {
        val trackBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(3).toFloat()
            setColor(colorBorder)
        }
        val progressFill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(3).toFloat()
            setColor(accentColor)
        }
        val progressClip = ClipDrawable(progressFill, Gravity.START, ClipDrawable.HORIZONTAL)
        progressClip.level = if (seekBar.max > 0) {
            ((seekBar.progress.toLong() * 10000L) / seekBar.max).toInt().coerceIn(0, 10000)
        } else 0
        val layer = LayerDrawable(arrayOf(trackBg, progressClip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            setLayerGravity(0, Gravity.CENTER_VERTICAL)
            setLayerGravity(1, Gravity.CENTER_VERTICAL)
            setLayerHeight(0, dp(5))
            setLayerHeight(1, dp(5))
        }
        seekBar.progressDrawable = layer
        seekBar.thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(dp(18), dp(18))
            setColor(accentColor)
            setStroke(dp(2), Color.WHITE)
        }
        seekBar.thumbOffset = dp(9)
        seekBar.splitTrack = false
        seekBar.setPadding(dp(8), dp(8), dp(8), dp(8))
    }

    private fun makeCardContainer(padH: Int, padV: Int): LinearLayout {
        return LinearLayout(context).apply {
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
            background = makeRoundDrawable(colorCard, colorBorder, 16)
        }
    }

    private fun makeActionChip(label: String, accentColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            setOnClickListener { onClick() }
        }
    }

    private fun makeMutedDestructiveChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(colorDangerMutedText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = makeRoundDrawable(colorDangerMutedBg, colorDangerMutedBorder, 12)
            setOnClickListener { onClick() }
        }
    }

    private fun makeRoundDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun makeTopRoundedDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        val r = dp(radiusDp).toFloat()
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }

    private fun wrapMarginEnd(endDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(endDp)
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
