package com.example.floatingvolume

import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Controls the AMOLED Pitch-Black (#000000) Offline AI Chat tab and GGUF Models tab
 * inside MainActivity. Shares the singleton AsmModelOrchestrator with the Floating AI Search Orb.
 */
class AsmChatPanelController(
    private val context: Context,
    private val chatHost: LinearLayout,
    private val modelsHost: LinearLayout,
    private val onPickByomGguf: () -> Unit,
    private val onPickRagTxt: () -> Unit,
    private val onPickGalleryImage: () -> Unit,
    private val onCaptureCameraImage: () -> Unit
) : AsmModelOrchestrator.StateListener {

    private data class HfRepoSummary(
        val id: String,
        val downloads: Long,
        val likes: Int
    )

    private data class HfGgufBlob(
        val rfilename: String,
        val sizeBytes: Long,
        val quantLabel: String
    )

    private val prefs = context.applicationContext.getSharedPreferences("floating_volume_prefs", Context.MODE_PRIVATE)
    private val orchestrator = AsmModelOrchestrator.getInstance(context)
    private val modelManager = LocalModelManager(context)
    private val store = AsmChatRagStore(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val netExecutor = Executors.newSingleThreadExecutor()
    private val ocrRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var activeSession: AsmChatSession = store.ensureDefaultSession()
    private var messages: MutableList<AsmChatMessageRecord> = store.getMessages(activeSession.id).toMutableList()
    private var pendingOcrAttachment: Pair<String, String>? = null
    private var pendingOcrBitmap: Bitmap? = null
    private var inFlightImageBitmap: Bitmap? = null
    private var ragEnabled: Boolean = true
    private var ttsAutoRead: Boolean = false
    private var isGenerating: Boolean = false
    private var isListeningMic: Boolean = false
    private var currentCtx: Int = 2048
    private var currentThreads: Int = 3

    // Thinking & AI Sampling Tuning state
    private var thinkingEnabled: Boolean = prefs.getBoolean("asm_thinking_enabled", true)
    private var tuningPreset: String = prefs.getString("asm_tuning_preset", "balanced") ?: "balanced"
    private var temperature: Float = prefs.getFloat("asm_temperature", 0.45f).coerceIn(0.05f, 1.50f)
    private var topP: Float = prefs.getFloat("asm_top_p", 0.90f).coerceIn(0.40f, 1.00f)
    private var maxTokens: Int = prefs.getInt("asm_max_tokens", 512).coerceIn(128, 2048)
    private var systemPromptPreset: String = prefs.getString("asm_system_prompt_preset", "assistant") ?: "assistant"
    private var systemPromptCustom: String = prefs.getString("asm_system_prompt_custom", "You are Ferrite ASM, a concise offline assistant.") ?: "You are Ferrite ASM, a concise offline assistant."
    private var activeTuningDialog: Dialog? = null
    private var renderedDarkTheme: Boolean = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

    // Theme-aware tonal AMOLED / Light palette (Safeguard #3)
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

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var speechRecognizer: SpeechRecognizer? = null

    // Chat views
    private lateinit var tvRamStatus: TextView
    private lateinit var tvRamMetrics: TextView
    private lateinit var btnModelStatusPill: TextView
    private lateinit var tvSessionTitle: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var chatList: LinearLayout
    private lateinit var attachmentRow: LinearLayout
    private lateinit var ivAttachmentThumb: ImageView
    private lateinit var tvAttachmentLabel: TextView
    private lateinit var etPrompt: EditText
    private lateinit var btnSendStop: TextView
    private lateinit var btnMic: TextView
    private lateinit var btnThinkToggle: TextView
    private lateinit var btnTuneToggle: TextView
    private lateinit var btnRagToggle: TextView
    private lateinit var btnTtsToggle: TextView

    // Tuning bottom-sheet live refs (updated while dialog is open)
    private var tvTempValRef: TextView? = null
    private var tvTopPValRef: TextView? = null
    private var tvMaxTokValRef: TextView? = null
    private var seekTempRef: SeekBar? = null
    private var seekTopPRef: SeekBar? = null
    private var seekMaxTokRef: SeekBar? = null
    private var etCustomSysPromptRef: EditText? = null
    private val presetChips = mutableMapOf<String, TextView>()
    private val sysChips = mutableMapOf<String, TextView>()
    private var streamingBubbleText: TextView? = null
    private var streamingThinkText: TextView? = null
    private var streamingThinkBox: LinearLayout? = null

    // Models & Hugging Face GGUF Search views
    private lateinit var tvModelsRamBar: TextView
    private lateinit var tvCtxValue: TextView
    private lateinit var tvThreadsValue: TextView
    private lateinit var etHfQuery: EditText
    private lateinit var btnHfSearch: TextView
    private lateinit var tvHfStatus: TextView
    private lateinit var hfResultsContainer: LinearLayout
    private lateinit var modelsListContainer: LinearLayout
    private var hfSearching: Boolean = false
    private var hfRepos: List<HfRepoSummary> = emptyList()
    private var expandedRepoId: String? = null
    private val repoFilesMap = mutableMapOf<String, List<HfGgufBlob>>()
    private val downloadProgressMap = mutableMapOf<String, Int>()
    private val downloadDetailMap = mutableMapOf<String, String>()

    fun attach() {
        renderedDarkTheme = isDarkTheme
        initTts()
        buildChatUi()
        buildModelsUi()
        orchestrator.addListener(this)
        renderChatMessages()
        renderModelsList()
        onRuntimeStateChanged(orchestrator.getSnapshot())
    }

    fun refreshTheme() {
        val currentDark = isDarkTheme
        if (currentDark == renderedDarkTheme) return
        renderedDarkTheme = currentDark
        dismissTuningDialog()
        buildChatUi()
        buildModelsUi()
        renderChatMessages()
        renderModelsList()
        renderHfResults()
        onRuntimeStateChanged(orchestrator.getSnapshot())
    }

    fun detach() {
        dismissTuningDialog()
        orchestrator.removeListener(this)
        clearPendingImageAttachment()
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
    }

    private fun dismissTuningDialog() {
        runCatching { activeTuningDialog?.dismiss() }
        activeTuningDialog = null
        tvTempValRef = null
        tvTopPValRef = null
        tvMaxTokValRef = null
        seekTempRef = null
        seekTopPRef = null
        seekMaxTokRef = null
        etCustomSysPromptRef = null
        presetChips.clear()
        sysChips.clear()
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

    private fun initTts() {
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                runCatching { tts?.language = Locale.getDefault() }
            }
        }
    }

    private fun speakText(text: String) {
        val clean = text.replace("\\s+".toRegex(), " ").trim().take(1200)
        if (clean.isEmpty() || !ttsReady) return
        runCatching {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "asm_chat_tts")
        }
    }

    override fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot) {
        val loaded = snapshot.activeModelId != null
        val modelTag = snapshot.activeModelName ?: "Standby (No GGUF Loaded)"
        val tpsPart = if (snapshot.tokensPerSec > 0.1f) String.format(Locale.US, " · %.1f tok/s", snapshot.tokensPerSec) else ""
        if (::tvRamStatus.isInitialized) {
            tvRamStatus.text = "$modelTag$tpsPart"
            tvRamMetrics.text = "RAM ~${snapshot.ramUsedMb}MB / Free ${snapshot.freeOsRamMb}MB · ${snapshot.effectiveContext} ctx"
            updateModelStatusPill(loaded)
        }
        if (::tvModelsRamBar.isInitialized) {
            tvModelsRamBar.text = "Active: $modelTag | Free OS RAM: ${snapshot.freeOsRamMb} MB"
            renderModelsList()
            renderHfResults()
        }
    }

    private fun updateModelStatusPill(loaded: Boolean) {
        if (!::btnModelStatusPill.isInitialized) return
        if (loaded) {
            btnModelStatusPill.text = if (isGenerating) "Busy" else "Ready"
            btnModelStatusPill.setTextColor(colorSuccess)
            btnModelStatusPill.background = makeRoundDrawable(
                if (isDarkTheme) 0xFF0A1F18.toInt() else 0xFFECFDF5.toInt(),
                colorSuccess,
                12
            )
        } else {
            val hasInstalled = modelManager.getAllModelsIncludingByom().any { modelManager.isModelInstalled(it) }
            btnModelStatusPill.text = if (hasInstalled) "Evicted · Tap to Reload" else "No Model"
            val pillColor = if (hasInstalled) colorWarning else colorMuted
            btnModelStatusPill.setTextColor(pillColor)
            btnModelStatusPill.background = makeRoundDrawable(
                if (hasInstalled) {
                    if (isDarkTheme) 0xFF1F1708.toInt() else 0xFFFFFBEB.toInt()
                } else {
                    colorSurface
                },
                if (hasInstalled) colorWarning else colorBorder,
                12
            )
        }
    }

    private fun reloadActiveOrLastModel() {
        val snap = orchestrator.getSnapshot()
        if (snap.activeModelId != null) {
            AlertDialog.Builder(context, alertDialogTheme())
                .setTitle(snap.activeModelName ?: "Loaded GGUF Model")
                .setMessage("Model is loaded in RAM (~${snap.ramUsedMb} MB). Do you want to unload it to free memory?")
                .setPositiveButton("Unload RAM") { _, _ ->
                    orchestrator.unloadModelAsync("Unloaded by user")
                    Toast.makeText(context, "GGUF RAM released", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Keep Loaded", null)
                .show()
            return
        }
        val installed = modelManager.getAllModelsIncludingByom().filter { modelManager.isModelInstalled(it) }
        if (installed.isEmpty()) {
            Toast.makeText(context, "Download or import a GGUF model in the Models tab first.", Toast.LENGTH_LONG).show()
            return
        }
        val lastFile = prefs.getString("asm_last_loaded_model_file", null)
        val target = installed.firstOrNull { it.fileName == lastFile } ?: installed.first()
        val modelFile = modelManager.getModelFile(target)
        val mmprojFile = modelManager.getMmprojFile(target)
        Toast.makeText(context, "Reloading ${target.title}...", Toast.LENGTH_SHORT).show()
        orchestrator.loadModelAsync(target, modelFile, mmprojFile) { res ->
            res.onSuccess {
                prefs.edit().putString("asm_last_loaded_model_file", target.fileName).apply()
                val msg = if (orchestrator.hasVisionSupport()) {
                    "Ready: ${target.title} (+ Vision)"
                } else {
                    "Ready: ${target.title}"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(context, err.message ?: "Reload failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun saveTuningPrefs() {
        prefs.edit()
            .putBoolean("asm_thinking_enabled", thinkingEnabled)
            .putString("asm_tuning_preset", tuningPreset)
            .putFloat("asm_temperature", temperature)
            .putFloat("asm_top_p", topP)
            .putInt("asm_max_tokens", maxTokens)
            .putString("asm_system_prompt_preset", systemPromptPreset)
            .putString("asm_system_prompt_custom", systemPromptCustom)
            .apply()
    }

    private fun buildChatUi() {
        chatHost.removeAllViews()
        chatHost.orientation = LinearLayout.VERTICAL
        chatHost.setBackgroundColor(colorBg)

        // 1. Compact Top Status Strip (Active Model, Live Ready/Reload Pill, RAG, 48dp Gear)
        val telemetryCard = makeCardContainer(padH = 12, padV = 10).apply {
            orientation = LinearLayout.VERTICAL
        }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val leftInfo = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        tvRamStatus = TextView(context).apply {
            text = "Standby (No GGUF Loaded)"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvRamMetrics = TextView(context).apply {
            text = "RAM ~64MB · ${currentCtx} ctx"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        leftInfo.addView(tvRamStatus)
        leftInfo.addView(tvRamMetrics)

        btnModelStatusPill = TextView(context).apply {
            text = "No Model"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            setOnClickListener { reloadActiveOrLastModel() }
        }

        btnRagToggle = makeActionChip(if (ragEnabled) "RAG" else "RAG Off", if (ragEnabled) colorSuccess else colorMutedBright) {
            openRagManagerDialog()
        }

        btnTuneToggle = TextView(context).apply {
            text = "⚙"
            contentDescription = "AI Sampling & Session Tuning"
            setTextColor(if (tuningPreset != "balanced") colorAccentText else colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            setOnClickListener { openTuningBottomSheet() }
        }

        topRow.addView(leftInfo)
        topRow.addView(btnModelStatusPill, wrapMarginEnd(6))
        topRow.addView(btnRagToggle, wrapMarginEnd(6))
        topRow.addView(btnTuneToggle)
        telemetryCard.addView(topRow)

        // Compact Session Strip inside header card
        val sessionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        tvSessionTitle = TextView(context).apply {
            text = activeSession.title
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { openHistoryDrawer() }
        }
        val btnHistory = makeActionChip("Chats", colorMutedBright) { openHistoryDrawer() }
        val btnNewChat = makeActionChip("+ New", colorAccentText) { startNewSession() }
        btnThinkToggle = makeActionChip(if (thinkingEnabled) "Think" else "Fast", if (thinkingEnabled) colorReasoning else colorMutedBright) {
            thinkingEnabled = !thinkingEnabled
            saveTuningPrefs()
            updateToggleLabels()
        }
        btnTtsToggle = makeActionChip(if (ttsAutoRead) "TTS On" else "TTS", if (ttsAutoRead) colorSuccess else colorMutedBright) {
            ttsAutoRead = !ttsAutoRead
            updateToggleLabels()
        }
        sessionRow.addView(tvSessionTitle)
        sessionRow.addView(btnHistory, wrapMarginEnd(6))
        sessionRow.addView(btnNewChat, wrapMarginEnd(6))
        sessionRow.addView(btnThinkToggle, wrapMarginEnd(6))
        sessionRow.addView(btnTtsToggle)
        telemetryCard.addView(sessionRow)

        chatHost.addView(telemetryCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 2. Full-Height Messages Scroll Area
        chatScroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        chatList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        chatScroll.addView(chatList)
        chatHost.addView(chatScroll)

        // 3. Pending Vision + OCR Attachment Strip
        attachmentRow = makeCardContainer(padH = 12, padV = 8).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        ivAttachmentThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            background = makeRoundDrawable(colorBg, colorBorder, 8)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginEnd = dp(8)
            }
        }
        tvAttachmentLabel = TextView(context).apply {
            setTextColor(colorReasoning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClearAttach = makeActionChip("Clear", colorMutedBright) {
            clearPendingImageAttachment()
        }
        attachmentRow.addView(ivAttachmentThumb)
        attachmentRow.addView(tvAttachmentLabel)
        attachmentRow.addView(btnClearAttach)
        chatHost.addView(attachmentRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        // 4. Docked Ergonomic Bottom Composer (Camera/Gallery OCR, Voice Mic, Prompt Input, Send/Stop)
        val composerCard = makeCardContainer(padH = 12, padV = 10).apply {
            orientation = LinearLayout.VERTICAL
        }
        val attachScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val quickAttachRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCamOcr = makeActionChip("Camera OCR", colorMutedBright) { onCaptureCameraImage() }
        val btnGalOcr = makeActionChip("Gallery OCR", colorMutedBright) { onPickGalleryImage() }
        val btnRagAdd = makeActionChip("+ .txt RAG", colorReasoning) { onPickRagTxt() }
        btnMic = makeActionChip("Mic", colorAccentText) { toggleVoiceMic() }
        quickAttachRow.addView(btnCamOcr, wrapMarginEnd(8))
        quickAttachRow.addView(btnGalOcr, wrapMarginEnd(8))
        quickAttachRow.addView(btnRagAdd, wrapMarginEnd(8))
        quickAttachRow.addView(btnMic)
        attachScroll.addView(quickAttachRow)

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etPrompt = EditText(context).apply {
            hint = "Ask offline ARM64 AI..."
            setHintTextColor(colorMuted)
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            minHeight = dp(48)
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(6), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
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

        composerCard.addView(attachScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        composerCard.addView(inputRow)
        chatHost.addView(composerCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
    }

    /**
     * Thumb-zone bottom sheet for AI Sampling (Temperature, Top-P, Max Tokens with flanking
     * 40dp -/+ fine-adjustment steppers), System Prompt, and Session Reset (Safeguards #1, #2, #3).
     */
    private fun openTuningBottomSheet() {
        if (activeTuningDialog?.isShowing == true) {
            dismissTuningDialog()
            return
        }
        dismissTuningDialog()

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

        // Grab handle
        sheetRoot.addView(View(context).apply {
            background = makeRoundDrawable(colorBorder, colorBorder, 4)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        })

        // Header row
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        headerRow.addView(TextView(context).apply {
            text = "AI Sampling & Session Tuning"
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
            setOnClickListener { dismissTuningDialog() }
        })
        sheetRoot.addView(headerRow)

        val bodyScroll = ScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val bodyCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Preset pills
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        presetChips.clear()
        listOf("focused" to "Focused", "balanced" to "Balanced", "creative" to "Creative").forEachIndexed { idx, (id, label) ->
            val chip = makeActionChip(label, colorMutedBright) {
                applyTuningPreset(id)
            }.apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) marginEnd = dp(8)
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
            updateToggleLabels()
        }
        tvTempValRef = tempCtrl.second
        seekTempRef = tempCtrl.third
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
            updateToggleLabels()
        }
        tvTopPValRef = topPCtrl.second
        seekTopPRef = topPCtrl.third
        bodyCol.addView(topPCtrl.first)

        val maxTokCtrl = buildPrecisionSliderControl(
            title = "Max Output Tokens",
            initialValueText = "$maxTokens",
            max = 30,
            initialProgress = ((maxTokens - 128) / 64).coerceIn(0, 30),
            step = 1,
            accentColor = colorReasoning
        ) { p, commit ->
            maxTokens = (128 + p * 64).coerceIn(128, 2048)
            tuningPreset = "custom"
            tvMaxTokValRef?.text = "$maxTokens"
            if (commit) saveTuningPrefs()
            refreshTuningSheetChipStates()
            updateToggleLabels()
        }
        tvMaxTokValRef = maxTokCtrl.second
        seekMaxTokRef = maxTokCtrl.third
        bodyCol.addView(maxTokCtrl.first)

        // System Prompt Preset Section
        bodyCol.addView(TextView(context).apply {
            text = "System Prompt Preset"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(8))
        })
        val sysRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        sysChips.clear()
        listOf(
            "assistant" to "Assistant",
            "concise" to "Concise",
            "coder" to "Coder",
            "custom" to "Custom"
        ).forEachIndexed { idx, (id, label) ->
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
            bottomMargin = dp(16)
        })

        // Memory & Session Actions (isolated muted destructive Clear Session)
        val snap = orchestrator.getSnapshot()
        if (snap.activeModelId != null) {
            bodyCol.addView(makeActionChip("Unload Active Model (~${snap.ramUsedMb} MB)", colorWarning) {
                orchestrator.unloadModelAsync("Unloaded from tuning sheet")
                Toast.makeText(context, "GGUF RAM released", Toast.LENGTH_SHORT).show()
                dismissTuningDialog()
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

        bodyScroll.addView(bodyCol)
        sheetRoot.addView(bodyScroll)

        dialog.setContentView(sheetRoot)
        dialog.setOnDismissListener {
            if (activeTuningDialog == dialog) {
                activeTuningDialog = null
                tvTempValRef = null
                tvTopPValRef = null
                tvMaxTokValRef = null
                seekTempRef = null
                seekTopPRef = null
                seekMaxTokRef = null
                etCustomSysPromptRef = null
                presetChips.clear()
                sysChips.clear()
                updateToggleLabels()
            }
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        activeTuningDialog = dialog
        refreshTuningUi()
        dialog.show()
        updateToggleLabels()
    }

    private fun confirmClearCurrentSession() {
        AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Clear Chat Session?")
            .setMessage("This removes all messages in '${activeSession.title}' from local storage.")
            .setPositiveButton("Clear Session") { _, _ ->
                if (isGenerating) orchestrator.cancelGeneration()
                store.deleteSession(activeSession.id)
                activeSession = store.ensureDefaultSession()
                messages = store.getMessages(activeSession.id).toMutableList()
                renderChatMessages()
                dismissTuningDialog()
                Toast.makeText(context, "Chat session cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyTuningPreset(presetId: String) {
        tuningPreset = presetId
        when (presetId) {
            "focused" -> {
                temperature = 0.15f
                topP = 0.85f
                maxTokens = 512
            }
            "creative" -> {
                temperature = 0.85f
                topP = 0.95f
                maxTokens = 1024
            }
            else -> {
                tuningPreset = "balanced"
                temperature = 0.45f
                topP = 0.90f
                maxTokens = 768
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
            chip.background = makeRoundDrawable(
                if (active) colorAccent else colorSurface,
                if (active) colorAccent else colorBorder,
                12
            )
        }
        sysChips.forEach { (id, chip) ->
            val active = systemPromptPreset == id
            chip.setTextColor(if (active) Color.WHITE else colorMutedBright)
            chip.background = makeRoundDrawable(
                if (active) colorReasoning else colorSurface,
                if (active) colorReasoning else colorBorder,
                12
            )
        }
    }

    private fun refreshTuningUi() {
        tvTempValRef?.text = String.format(Locale.US, "%.2f", temperature)
        tvTopPValRef?.text = String.format(Locale.US, "%.2f", topP)
        tvMaxTokValRef?.text = "$maxTokens"
        seekTempRef?.progress = (((temperature - 0.05f) / 0.05f).roundToInt()).coerceIn(0, 29)
        seekTopPRef?.progress = (((topP - 0.40f) / 0.05f).roundToInt()).coerceIn(0, 12)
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
        val docCount = store.listRagDocuments().size
        btnThinkToggle.text = if (thinkingEnabled) "Think" else "Fast"
        btnThinkToggle.setTextColor(if (thinkingEnabled) colorReasoning else colorMutedBright)
        val tuneOpen = activeTuningDialog?.isShowing == true
        btnTuneToggle.setTextColor(if (tuneOpen || tuningPreset != "balanced") colorAccentText else colorText)
        btnRagToggle.text = if (ragEnabled) "RAG ($docCount)" else "RAG Off"
        btnRagToggle.setTextColor(if (ragEnabled) colorSuccess else colorMutedBright)
        btnTtsToggle.text = if (ttsAutoRead) "TTS On" else "TTS"
        btnTtsToggle.setTextColor(if (ttsAutoRead) colorSuccess else colorMutedBright)
    }

    private fun renderChatMessages() {
        chatList.removeAllViews()
        tvSessionTitle.text = activeSession.title
        updateToggleLabels()

        if (messages.isEmpty()) {
            val emptyCard = makeCardContainer(padH = 16, padV = 16).apply {
                orientation = LinearLayout.VERTICAL
            }
            emptyCard.addView(TextView(context).apply {
                text = "Offline ARM64 NEON Chat"
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
            })
            emptyCard.addView(TextView(context).apply {
                text = "100% private GGUF inference directly on your CPU via libllm_asm_jni.so. Load any model in Models, tap ⚙ to tune sampling & system prompt, and chat completely offline."
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(6), 0, 0)
            })
            chatList.addView(emptyCard)
            return
        }

        for (msg in messages) {
            chatList.addView(buildMessageView(msg))
        }
        scrollToBottom()
    }

    private fun buildMessageView(msg: AsmChatMessageRecord): View {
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

        // Header line (Role / Model / tok/s / Speak / Copy)
        val metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val metaText = TextView(context).apply {
            val tpsLabel = if (msg.tokensPerSec > 0.1f) String.format(Locale.US, " · %.1f tok/s", msg.tokensPerSec) else ""
            text = if (isUser) "You" else "${msg.modelLabel ?: "ARM64 NEON"}$tpsLabel"
            setTextColor(if (isUser) colorAccentText else colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        metaRow.addView(metaText)
        if (!isUser && msg.content.isNotBlank()) {
            metaRow.addView(TextView(context).apply {
                text = "Speak"
                setTextColor(colorAccentText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(10), dp(4), dp(6), dp(4))
                setOnClickListener { speakText(msg.content) }
            })
            metaRow.addView(TextView(context).apply {
                text = "Copy"
                setTextColor(colorMutedBright)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(6), dp(4), 0, dp(4))
                setOnClickListener {
                    copyToClipboard("AI Reply", msg.content)
                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                }
            })
        }
        bubble.addView(metaRow)

        if (!msg.attachmentLabel.isNullOrBlank()) {
            bubble.addView(TextView(context).apply {
                text = "OCR: ${msg.attachmentLabel}"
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

        bubble.addView(TextView(context).apply {
            text = msg.content.ifBlank { "(thinking...)" }
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(2).toFloat(), 1.05f)
            setPadding(0, dp(6), 0, 0)
        })

        wrapper.addView(bubble)
        return wrapper
    }

    private fun clearPendingImageAttachment() {
        pendingOcrAttachment = null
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

    private fun handleSendOrStop() {
        if (isGenerating) {
            orchestrator.cancelGeneration()
            return
        }
        val prompt = etPrompt.text.toString().trim()
        if (prompt.isEmpty() && pendingOcrAttachment == null && pendingOcrBitmap == null) return
        if (!orchestrator.isModelLoaded()) {
            Toast.makeText(context, "Load a GGUF model in the Models tab or tap Reload above.", Toast.LENGTH_LONG).show()
            return
        }

        val ocrData = pendingOcrAttachment
        val attachedBmp = pendingOcrBitmap
        pendingOcrAttachment = null
        pendingOcrBitmap = null
        inFlightImageBitmap = attachedBmp
        ivAttachmentThumb.setImageDrawable(null)
        ivAttachmentThumb.visibility = View.GONE
        attachmentRow.visibility = View.GONE
        etPrompt.setText("")

        val effectivePrompt = buildString {
            if (ocrData != null) {
                if (ocrData.second.isNotBlank()) {
                    appendLine("[Attached OCR Text from ${ocrData.first}]")
                    appendLine(ocrData.second.take(1800))
                    appendLine()
                } else if (attachedBmp != null) {
                    appendLine("[Attached Visual Image: ${ocrData.first}]")
                    appendLine()
                }
            }
            append(prompt.ifEmpty {
                if (orchestrator.hasVisionSupport()) {
                    "Analyze the attached image and answer clearly."
                } else {
                    "Summarize the attached OCR text concisely."
                }
            })
            if (!thinkingEnabled) {
                append(" /no_think")
            }
        }

        val ragHits = if (ragEnabled) store.searchTopChunks(effectivePrompt, topK = 3) else emptyList()
        val ragSources = ragHits.map { it.docTitle }.distinct()

        val userRecord = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = activeSession.id,
            role = "user",
            content = prompt.ifEmpty { if (attachedBmp != null) "Analyze attached image" else "Analyze attached OCR image" },
            attachmentLabel = ocrData?.first,
            ragSources = ragSources
        )
        store.saveMessage(userRecord)
        store.renameSessionIfDefault(activeSession.id, userRecord.content)
        activeSession = store.listSessions().firstOrNull { it.id == activeSession.id } ?: activeSession
        messages.add(userRecord)
        renderChatMessages()

        // Build streaming placeholder with instant Stop button
        isGenerating = true
        btnSendStop.text = "Stop"
        btnSendStop.background = makeRoundDrawable(0xFFDC2626.toInt(), 0xFFDC2626.toInt(), 12)
        updateModelStatusPill(true)

        val streamCard = makeCardContainer(padH = 12, padV = 10).apply {
            orientation = LinearLayout.VERTICAL
        }
        streamingThinkBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = makeRoundDrawable(colorThinkBg, colorThinkBorder, 10)
            visibility = View.GONE
        }
        streamingThinkText = TextView(context).apply {
            setTextColor(colorThinkBody)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
        }
        streamingThinkBox?.addView(streamingThinkText)
        streamingBubbleText = TextView(context).apply {
            text = if (attachedBmp != null && orchestrator.hasVisionSupport()) "Encoding image tokens..." else "Generating..."
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(4), 0, 0)
        }
        streamCard.addView(streamingThinkBox)
        streamCard.addView(streamingBubbleText)
        chatList.addView(streamCard)
        scrollToBottom()

        val systemPrompt = buildString {
            append(resolveSystemBasePrompt())
            if (!thinkingEnabled) {
                append(" Respond directly without chain-of-thought reasoning blocks. /no_think")
            }
            if (ragHits.isNotEmpty()) {
                append("\n\nUse these retrieved local document excerpts if relevant:\n")
                ragHits.forEachIndexed { i, hit ->
                    append("[${i + 1}] (${hit.docTitle}): ${hit.chunkText}\n")
                }
            }
        }

        val recentTurns = messages.takeLast(8).dropLast(1).map { it.role to it.content } + ("user" to effectivePrompt)
        val rawAccumulator = StringBuilder()

        orchestrator.generateChatAsync(
            systemPrompt = systemPrompt,
            history = recentTurns,
            maxTokens = maxTokens,
            temperature = temperature,
            topP = topP,
            imageBitmap = attachedBmp,
            onToken = { piece, _ ->
                rawAccumulator.append(piece)
                val parsed = AsmModelOrchestrator.parseThinkingOutput(rawAccumulator.toString())
                if (thinkingEnabled && !parsed.thinking.isNullOrBlank()) {
                    streamingThinkBox?.visibility = View.VISIBLE
                    streamingThinkText?.text = "Thinking: ${parsed.thinking.takeLast(450)}"
                } else {
                    streamingThinkBox?.visibility = View.GONE
                }
                streamingBubbleText?.text = parsed.answer.ifBlank { if (thinkingEnabled) "Reasoning..." else "Generating..." }
                scrollToBottom()
            },
            onComplete = { fullRaw, finalTps ->
                finishGeneration(fullRaw, finalTps, ragSources)
            },
            onError = { errMsg ->
                finishGeneration("Error: $errMsg", 0f, ragSources)
            }
        )
    }

    private fun finishGeneration(fullRaw: String, finalTps: Float, ragSources: List<String>) {
        isGenerating = false
        val doneBmp = inFlightImageBitmap
        inFlightImageBitmap = null
        if (doneBmp != null && doneBmp != pendingOcrBitmap && !doneBmp.isRecycled) {
            runCatching { doneBmp.recycle() }
        }
        btnSendStop.text = "Send"
        btnSendStop.background = makeRoundDrawable(colorAccent, colorAccent, 12)
        updateModelStatusPill(orchestrator.isModelLoaded())
        streamingBubbleText = null
        streamingThinkText = null
        streamingThinkBox = null

        val parsed = AsmModelOrchestrator.parseThinkingOutput(fullRaw)
        val snap = orchestrator.getSnapshot()
        val assistantRecord = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = activeSession.id,
            role = "assistant",
            content = parsed.answer.ifBlank { fullRaw.trim().ifEmpty { "(Empty response)" } },
            thinking = if (thinkingEnabled) parsed.thinking else null,
            ragSources = ragSources,
            modelLabel = snap.activeModelName ?: "ARM64 NEON",
            tokensPerSec = finalTps
        )
        store.saveMessage(assistantRecord)
        messages.add(assistantRecord)
        renderChatMessages()
        if (ttsAutoRead) {
            speakText(assistantRecord.content)
        }
    }

    private fun startNewSession() {
        if (isGenerating) orchestrator.cancelGeneration()
        activeSession = store.createSession("New Offline Chat")
        messages = mutableListOf()
        renderChatMessages()
    }

    private fun openHistoryDrawer() {
        val sessions = store.listSessions()
        val labels = sessions.map { "${it.title} (${it.messageCount} msgs)" }.toTypedArray()
        AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Offline Chat History")
            .setItems(labels) { _, which ->
                activeSession = sessions[which]
                messages = store.getMessages(activeSession.id).toMutableList()
                renderChatMessages()
            }
            .setPositiveButton("New Chat") { _, _ -> startNewSession() }
            .setNeutralButton("Delete Current") { _, _ ->
                confirmClearCurrentSession()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openRagManagerDialog() {
        val docs = store.listRagDocuments()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        container.addView(TextView(context).apply {
            text = if (docs.isEmpty()) {
                "No .txt documents indexed yet. Import a .txt file to enable offline BM25 search inside chat prompts."
            } else {
                "Indexed ${docs.size} local document(s) for offline BM25 retrieval:"
            }
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 0, 0, dp(10))
        })
        for (doc in docs) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(TextView(context).apply {
                text = "${doc.title} (${doc.chunkCount} chunks)"
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(makeMutedDestructiveChip("Remove") {
                store.deleteRagDocument(doc.id)
                updateToggleLabels()
                Toast.makeText(context, "Removed ${doc.title}", Toast.LENGTH_SHORT).show()
            })
            container.addView(row)
        }
        AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Offline .txt RAG Knowledge")
            .setView(container)
            .setPositiveButton("Import .txt") { _, _ -> onPickRagTxt() }
            .setNeutralButton(if (ragEnabled) "Disable RAG" else "Enable RAG") { _, _ ->
                ragEnabled = !ragEnabled
                updateToggleLabels()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    fun handleRagTxtUri(uri: Uri) {
        try {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "document.txt"
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (text.isBlank()) {
                Toast.makeText(context, "Selected .txt file is empty", Toast.LENGTH_SHORT).show()
                return
            }
            val doc = store.ingestTextDocument(name, text)
            ragEnabled = true
            updateToggleLabels()
            Toast.makeText(context, "Indexed ${doc.title} (${doc.chunkCount} chunks)", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Toast.makeText(context, "RAG import failed: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun handleOcrImageUri(uri: Uri) {
        val label = uri.lastPathSegment?.substringAfterLast('/') ?: "Gallery Image"
        Toast.makeText(context, "Loading image & running offline OCR...", Toast.LENGTH_SHORT).show()
        netExecutor.execute {
            val decoded = decodeScaledBitmapFromUri(uri, maxEdge = 1024)
            mainHandler.post {
                if (decoded != null) {
                    val prev = pendingOcrBitmap
                    pendingOcrBitmap = decoded
                    if (prev != null && prev != inFlightImageBitmap && !prev.isRecycled) {
                        runCatching { prev.recycle() }
                    }
                    ivAttachmentThumb.setImageBitmap(decoded)
                    ivAttachmentThumb.visibility = View.VISIBLE
                    val input = InputImage.fromBitmap(decoded, 0)
                    runOcrOnInputImage(input, label, hasBitmap = true)
                } else {
                    try {
                        val image = InputImage.fromFilePath(context, uri)
                        runOcrOnInputImage(image, label, hasBitmap = false)
                    } catch (t: Throwable) {
                        Toast.makeText(context, "Could not open image: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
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
        val image = InputImage.fromBitmap(scaled, 0)
        runOcrOnInputImage(image, "Camera Capture", hasBitmap = true)
    }

    private fun decodeScaledBitmapFromUri(uri: Uri, maxEdge: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            var sample = 1
            val longest = max(bounds.outWidth, bounds.outHeight)
            while (longest > 0 && longest / sample > maxEdge * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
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

    private fun runOcrOnInputImage(image: InputImage, label: String, hasBitmap: Boolean) {
        ocrRecognizer.process(image)
            .addOnSuccessListener { result ->
                val text = result.text.trim()
                val visionReady = orchestrator.hasVisionSupport()
                if (text.isEmpty() && !hasBitmap) {
                    Toast.makeText(context, "No readable text found in $label", Toast.LENGTH_SHORT).show()
                } else if (text.isEmpty()) {
                    pendingOcrAttachment = label to ""
                    tvAttachmentLabel.text = if (visionReady) {
                        "Vision Photo: $label (native pixels)"
                    } else {
                        "Image attached: $label (no OCR text · load Vision GGUF)"
                    }
                    attachmentRow.visibility = View.VISIBLE
                } else {
                    val words = text.split("\\s+".toRegex()).size
                    pendingOcrAttachment = "$label ($words words)" to text
                    tvAttachmentLabel.text = if (visionReady) {
                        "Vision + OCR: $label · $words words"
                    } else {
                        "Attached OCR: $label · $words words"
                    }
                    attachmentRow.visibility = View.VISIBLE
                }
            }
            .addOnFailureListener { err ->
                if (hasBitmap) {
                    pendingOcrAttachment = label to ""
                    tvAttachmentLabel.text = "Image attached: $label"
                    attachmentRow.visibility = View.VISIBLE
                } else {
                    Toast.makeText(context, "OCR failed: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            }
    }

    private fun toggleVoiceMic() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Toast.makeText(context, "Speech recognition service unavailable on this device", Toast.LENGTH_SHORT).show()
            return
        }
        if (isListeningMic) {
            runCatching { speechRecognizer?.stopListening() }
            isListeningMic = false
            btnMic.text = "Mic"
            return
        }
        runCatching { speechRecognizer?.destroy() }
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        speechRecognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListeningMic = true
                btnMic.text = "Listening..."
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                isListeningMic = false
                btnMic.text = "Mic"
            }
            override fun onError(error: Int) {
                isListeningMic = false
                btnMic.text = "Mic"
            }
            override fun onResults(results: Bundle?) {
                isListeningMic = false
                btnMic.text = "Mic"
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
        }
        runCatching { sr.startListening(intent) }
    }

    // -------------------------------------------------------------------------
    // MODELS TAB (Curated + Live Hugging Face GGUF Search + BYOM + Engine Tuning)
    // -------------------------------------------------------------------------

    private fun buildModelsUi() {
        modelsHost.removeAllViews()
        modelsHost.orientation = LinearLayout.VERTICAL
        modelsHost.setBackgroundColor(colorBg)

        val headerCard = makeCardContainer(padH = 16, padV = 16).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerCard.addView(TextView(context).apply {
            text = "ARM64 NEON GGUF Hub"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        })
        tvModelsRamBar = TextView(context).apply {
            text = "Active: Standby | Free OS RAM: ${orchestrator.readAvailableRamMb()} MB"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(12))
        }
        headerCard.addView(tvModelsRamBar)

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnImportByom = makeActionChip("Import Local .gguf (BYOM)", colorAccentText) { onPickByomGguf() }
        val btnUnloadTop = makeMutedDestructiveChip("Unload RAM") {
            orchestrator.unloadModelAsync("Unloaded from Models tab")
        }
        actionRow.addView(btnImportByom, wrapMarginEnd(8))
        actionRow.addView(btnUnloadTop)
        headerCard.addView(actionRow)
        modelsHost.addView(headerCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        // On-Demand Live Hugging Face GGUF Search Card
        val hfCard = makeCardContainer(padH = 16, padV = 16).apply {
            orientation = LinearLayout.VERTICAL
        }
        val hfTitleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hfTitleRow.addView(TextView(context).apply {
            text = "Search Hugging Face GGUF"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hfTitleRow.addView(TextView(context).apply {
            text = "On-demand"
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
            hint = "e.g. Qwen3 0.6B, SmolLM2, Llama-3.2..."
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
                    searchHuggingFaceGguf(text.toString())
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
            setOnClickListener { searchHuggingFaceGguf(etHfQuery.text.toString()) }
        }
        searchRow.addView(etHfQuery)
        searchRow.addView(btnHfSearch)
        hfCard.addView(searchRow)

        val quickChipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val quickChipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        listOf("Qwen3.5", "InternVL3.5", "Qwen3 0.6B", "SmolLM2", "Llama-3.2 1B").forEach { tag ->
            quickChipRow.addView(makeActionChip(tag, colorMutedBright) {
                etHfQuery.setText(tag)
                searchHuggingFaceGguf(tag)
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

        hfResultsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        hfCard.addView(hfResultsContainer)

        modelsHost.addView(hfCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        // Engine Tuning Card (Full-width precision sliders + flanking 40dp -/+ steppers, Safeguard #1)
        val tuningCard = makeCardContainer(padH = 16, padV = 16).apply {
            orientation = LinearLayout.VERTICAL
        }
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
        tuningCard.addView(ctxCtrl.first)

        val threadsCtrl = buildPrecisionSliderControl(
            title = "ARM64 NEON Threads",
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
        tuningCard.addView(threadsCtrl.first)

        modelsHost.addView(tuningCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        })

        modelsListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        modelsHost.addView(modelsListContainer)
    }

    /**
     * Safer RAM Fit Math (Safeguard #4):
     * Evaluates remaining OS headroom (availRamMb - estRamMb) instead of a raw % threshold.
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

    private fun makeRamFitBadgeView(label: String, badgeColor: Int): TextView {
        val fill = when (badgeColor) {
            colorSuccess -> if (isDarkTheme) 0xFF0A1F18.toInt() else 0xFFECFDF5.toInt()
            colorWarning -> if (isDarkTheme) 0xFF1F1708.toInt() else 0xFFFFFBEB.toInt()
            else -> if (isDarkTheme) 0xFF1F0E12.toInt() else 0xFFFEF2F2.toInt()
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

    private fun extractQuantFromName(filename: String): String {
        val m = Regex("(IQ[1-4]_[A-Z0-9_]+|Q[2-8]_[A-Z0-9_]+|F16|BF16)", RegexOption.IGNORE_CASE).find(filename)
        return m?.value?.uppercase(Locale.US) ?: "GGUF"
    }

    private fun searchHuggingFaceGguf(rawQuery: String) {
        val q = rawQuery.trim()
        if (q.isEmpty() || hfSearching) return
        hfSearching = true
        expandedRepoId = null
        tvHfStatus.visibility = View.VISIBLE
        tvHfStatus.setTextColor(colorAccentText)
        tvHfStatus.text = "Searching huggingface.co for $q GGUF..."
        hfResultsContainer.removeAllViews()

        netExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val encoded = URLEncoder.encode(q, "UTF-8")
                val url = URL("https://huggingface.co/api/models?search=$encoded&filter=gguf&sort=downloads&direction=-1&limit=8")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", "Ferrite-ARM64-Studio/5.3")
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
                        parsed.add(
                            HfRepoSummary(
                                id = id,
                                downloads = obj.optLong("downloads", 0L),
                                likes = obj.optInt("likes", 0)
                            )
                        )
                    }
                }
                mainHandler.post {
                    hfSearching = false
                    hfRepos = parsed
                    if (parsed.isEmpty()) {
                        tvHfStatus.setTextColor(colorMutedBright)
                        tvHfStatus.text = "No public GGUF repos matched '$q'."
                    } else {
                        tvHfStatus.visibility = View.GONE
                    }
                    renderHfResults()
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    hfSearching = false
                    tvHfStatus.setTextColor(colorWarning)
                    tvHfStatus.text = "Could not query huggingface.co: ${t.message ?: "network error"}"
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
                    setRequestProperty("User-Agent", "Ferrite-ARM64-Studio/5.3")
                }
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val siblings = root.optJSONArray("siblings") ?: JSONArray()
                val ggufs = mutableListOf<HfGgufBlob>()
                for (i in 0 until siblings.length()) {
                    val s = siblings.optJSONObject(i) ?: continue
                    val rf = s.optString("rfilename", "")
                    if (rf.endsWith(".gguf", ignoreCase = true)) {
                        val lfsObj = s.optJSONObject("lfs")
                        val sizeBytes = lfsObj?.optLong("size", 0L)?.takeIf { it > 0L } ?: s.optLong("size", 0L)
                        ggufs.add(
                            HfGgufBlob(
                                rfilename = rf,
                                sizeBytes = sizeBytes,
                                quantLabel = extractQuantFromName(rf)
                            )
                        )
                    }
                }
                ggufs.sortBy { it.sizeBytes }
                mainHandler.post {
                    repoFilesMap[repoId] = ggufs
                    renderHfResults()
                }
            } catch (t: Throwable) {
                mainHandler.post {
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
                        text = "Loading .gguf files..."
                        setTextColor(colorMutedBright)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setPadding(0, dp(6), 0, 0)
                    })
                } else if (blobs.isEmpty()) {
                    box.addView(TextView(context).apply {
                        text = "No standalone .gguf files in this repo."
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
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = dp(8)
                            }
                        }
                        val isMmproj = blob.rfilename.contains("mmproj", ignoreCase = true)
                        infoCol.addView(TextView(context).apply {
                            text = if (isMmproj) {
                                "Vision mmproj (${blob.quantLabel}) · $sizeLabel"
                            } else {
                                "${blob.quantLabel} · $sizeLabel · ~${estRam}MB RAM"
                            }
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
                            badgeRow.addView(TextView(context).apply {
                                text = "Vision projector · pairs with model"
                                setTextColor(colorReasoning)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                            })
                        } else {
                            badgeRow.addView(makeRamFitBadgeView(fitLabel, fitColor))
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
        modelManager.downloadModelFromUrl(
            fileName = fileName,
            urlString = url,
            onProgress = { pct, detail ->
                mainHandler.post {
                    downloadProgressMap[dlKey] = pct
                    downloadDetailMap[dlKey] = detail
                    renderModelsList()
                }
            },
            onComplete = { _, msg ->
                mainHandler.post {
                    downloadProgressMap.remove(dlKey)
                    downloadDetailMap.remove(dlKey)
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    renderModelsList()
                }
            }
        )
    }

    fun renderModelsList() {
        if (!::modelsListContainer.isInitialized) return
        modelsListContainer.removeAllViews()
        val snap = orchestrator.getSnapshot()
        val allPresets = modelManager.getAllModelsIncludingByom()

        // Active Hugging Face custom URL downloads (if any)
        downloadProgressMap.filterKeys { it.startsWith("url_") }.forEach { (key, pct) ->
            val card = makeCardContainer(padH = 16, padV = 14).apply {
                orientation = LinearLayout.VERTICAL
            }
            card.addView(TextView(context).apply {
                text = key.removePrefix("url_")
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = pct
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
            })
            modelsListContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })
        }

        for (preset in allPresets) {
            val file = modelManager.getModelFile(preset)
            val mmprojFile = modelManager.getMmprojFile(preset)
            val mmprojReady = mmprojFile != null
            val installed = modelManager.isModelInstalled(preset)
            val isActive = snap.activeFileName == preset.fileName && snap.status != AsmRuntimeStatus.IDLE
            val dlPct = downloadProgressMap[preset.id]
            val dlDetail = downloadDetailMap[preset.id]
            val (fitLabel, fitColor, _) = computeRamFitBadge(preset.estimatedRamMb)

            val card = makeCardContainer(padH = 16, padV = 14).apply {
                orientation = LinearLayout.VERTICAL
                if (isActive) {
                    background = makeRoundDrawable(colorActiveCardBg, colorAccent, 16)
                }
            }

            // Title + RAM Compatibility Pill Badge (Safeguard #4)
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(context).apply {
                text = preset.title
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            })
            titleRow.addView(makeRamFitBadgeView(fitLabel, fitColor))
            card.addView(titleRow)

            val visionTag = when {
                mmprojReady -> " · Vision mmproj READY"
                preset.supportsVision -> " · Includes Vision mmproj (${preset.mmprojSizeLabel ?: "mmproj"})"
                else -> ""
            }
            card.addView(TextView(context).apply {
                text = "Disk: ${preset.sizeLabel} · Est RAM: ~${preset.estimatedRamMb}MB · ${preset.contextWindow} ctx · ${preset.capabilities}$visionTag"
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setPadding(0, dp(4), 0, dp(10))
            })

            if (dlPct != null) {
                val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = dlPct
                }
                card.addView(bar)
                card.addView(TextView(context).apply {
                    text = dlDetail ?: "Downloading ${dlPct}%..."
                    setTextColor(colorAccentText)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(4), 0, dp(8))
                })
            }

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            if (dlPct != null) {
                btnRow.addView(makeMutedDestructiveChip("Pause / Cancel") {
                    modelManager.cancelDownload()
                    downloadProgressMap.remove(preset.id)
                    downloadDetailMap.remove(preset.id)
                    renderModelsList()
                })
            } else if (installed) {
                if (isActive) {
                    btnRow.addView(makeMutedDestructiveChip("Unload") {
                        orchestrator.unloadModelAsync()
                    }, wrapMarginEnd(8))
                } else {
                    btnRow.addView(makeActionChip("Load Model", colorAccentText) {
                        Toast.makeText(context, "Mapping ${preset.title}...", Toast.LENGTH_SHORT).show()
                        orchestrator.loadModelAsync(preset, file, mmprojFile) { res ->
                            res.onSuccess {
                                prefs.edit().putString("asm_last_loaded_model_file", preset.fileName).apply()
                                val msg = if (orchestrator.hasVisionSupport()) {
                                    "Loaded ${preset.title} (+ Vision)"
                                } else {
                                    "Loaded ${preset.title}"
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "Load failed", Toast.LENGTH_LONG).show()
                            }
                            renderModelsList()
                        }
                    }, wrapMarginEnd(8))
                }
                // Confirmation-gated muted Delete action
                btnRow.addView(makeMutedDestructiveChip("Delete") {
                    AlertDialog.Builder(context, alertDialogTheme())
                        .setTitle("Delete ${preset.title}?")
                        .setMessage("Remove this local GGUF model (${preset.sizeLabel}) from device storage?")
                        .setPositiveButton("Delete") { _, _ ->
                            if (isActive) orchestrator.unloadModelBlocking()
                            modelManager.deleteModel(preset)
                            renderModelsList()
                            onRuntimeStateChanged(orchestrator.getSnapshot())
                            Toast.makeText(context, "Deleted ${preset.title}", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                })
            } else {
                btnRow.addView(makeActionChip(if (preset.supportsVision) "Download Model + Vision" else "Download GGUF", colorAccentText) {
                    startModelDownload(preset)
                })
            }
            card.addView(btnRow)
            modelsListContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })
        }
    }

    private fun startModelDownload(preset: LocalModelManager.ModelPreset) {
        downloadProgressMap[preset.id] = 1
        downloadDetailMap[preset.id] = "Connecting to public mirror..."
        renderModelsList()
        modelManager.downloadModelAsync(
            preset = preset,
            onProgress = { pct, detail ->
                mainHandler.post {
                    downloadProgressMap[preset.id] = pct
                    downloadDetailMap[preset.id] = detail
                    renderModelsList()
                }
            },
            onComplete = { _, msg ->
                mainHandler.post {
                    downloadProgressMap.remove(preset.id)
                    downloadDetailMap.remove(preset.id)
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    renderModelsList()
                }
            }
        )
    }

    fun handleByomGgufUri(uri: Uri) {
        Toast.makeText(context, "Verifying GGUF magic header & importing...", Toast.LENGTH_SHORT).show()
        modelManager.importByomGgufAsync(uri) { _, msg ->
            mainHandler.post {
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                renderModelsList()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Tonal AMOLED / Light Ergonomic UI Helpers
    // -------------------------------------------------------------------------

    private fun alertDialogTheme(): Int {
        return if (isDarkTheme) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
    }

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

    private fun scrollToBottom() {
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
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
        } else {
            0
        }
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
