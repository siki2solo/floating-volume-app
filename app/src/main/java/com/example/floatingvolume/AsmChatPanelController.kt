package com.example.floatingvolume

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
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
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
    private var currentCtx: Int = 1536
    private var currentThreads: Int = 4

    // Thinking & AI Sampling Tuning state
    private var thinkingEnabled: Boolean = prefs.getBoolean("asm_thinking_enabled", true)
    private var tuningPreset: String = prefs.getString("asm_tuning_preset", "balanced") ?: "balanced"
    private var temperature: Float = prefs.getFloat("asm_temperature", 0.45f).coerceIn(0.05f, 1.50f)
    private var topP: Float = prefs.getFloat("asm_top_p", 0.90f).coerceIn(0.40f, 1.00f)
    private var maxTokens: Int = prefs.getInt("asm_max_tokens", 512).coerceIn(128, 2048)
    private var systemPromptPreset: String = prefs.getString("asm_system_prompt_preset", "assistant") ?: "assistant"
    private var systemPromptCustom: String = prefs.getString("asm_system_prompt_custom", "You are Ferrite ASM, a concise offline assistant.") ?: "You are Ferrite ASM, a concise offline assistant."
    private var tuningPanelOpen: Boolean = false

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var speechRecognizer: SpeechRecognizer? = null

    // Chat views
    private lateinit var tvRamStatus: TextView
    private lateinit var tvRamMetrics: TextView
    private lateinit var btnUnloadRam: TextView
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
    private lateinit var tuningPanel: LinearLayout
    private lateinit var tvTempLabel: TextView
    private lateinit var tvTopPLabel: TextView
    private lateinit var tvMaxTokLabel: TextView
    private lateinit var seekTemp: SeekBar
    private lateinit var seekTopP: SeekBar
    private lateinit var seekMaxTok: SeekBar
    private lateinit var etCustomSysPrompt: EditText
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
        initTts()
        buildChatUi()
        buildModelsUi()
        orchestrator.addListener(this)
        renderChatMessages()
        renderModelsList()
    }

    fun detach() {
        orchestrator.removeListener(this)
        clearPendingImageAttachment()
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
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
        val modelTag = snapshot.activeModelName ?: "Standby (No GGUF Loaded)"
        val tpsPart = if (snapshot.tokensPerSec > 0.1f) String.format(Locale.US, " · %.1f tok/s", snapshot.tokensPerSec) else ""
        if (::tvRamStatus.isInitialized) {
            tvRamStatus.text = "$modelTag · ${snapshot.backendLabel}$tpsPart"
            tvRamMetrics.text = "RAM ~${snapshot.ramUsedMb}MB / Free ${snapshot.freeOsRamMb}MB · ${snapshot.effectiveContext} ctx"
            btnUnloadRam.visibility = if (snapshot.activeModelId != null) View.VISIBLE else View.GONE
        }
        if (::tvModelsRamBar.isInitialized) {
            tvModelsRamBar.text = "Active: $modelTag | Free OS RAM: ${snapshot.freeOsRamMb} MB"
            renderModelsList()
            renderHfResults()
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
        chatHost.setBackgroundColor(COLOR_BG)

        // 1. Clean Live RAM Strip (Zero clutter)
        val telemetryCard = makeCardContainer(padH = 12, padV = 10).apply {
            orientation = LinearLayout.VERTICAL
        }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val leftInfo = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvRamStatus = TextView(context).apply {
            text = "Standby · ARM64 NEON"
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        tvRamMetrics = TextView(context).apply {
            text = "RAM ~64MB · ${currentCtx} ctx"
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
        }
        leftInfo.addView(tvRamStatus)
        leftInfo.addView(tvRamMetrics)

        btnUnloadRam = makeActionChip("Unload", 0xFFEF4444.toInt()) {
            orchestrator.unloadModelAsync("Unloaded by user")
            Toast.makeText(context, "GGUF RAM released", Toast.LENGTH_SHORT).show()
        }.apply { visibility = View.GONE }

        topRow.addView(leftInfo)
        topRow.addView(btnUnloadRam)
        telemetryCard.addView(topRow)
        chatHost.addView(telemetryCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 2. Session, Think & Tuning Bar
        val toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvSessionTitle = TextView(context).apply {
            text = activeSession.title
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { openHistoryDrawer() }
        }
        val btnHistory = makeActionChip("Chats", COLOR_MUTED_BRIGHT) { openHistoryDrawer() }
        val btnNewChat = makeActionChip("+ New", COLOR_ACCENT) { startNewSession() }
        btnThinkToggle = makeActionChip(if (thinkingEnabled) "Think" else "Fast", if (thinkingEnabled) COLOR_REASONING else COLOR_MUTED_BRIGHT) {
            thinkingEnabled = !thinkingEnabled
            saveTuningPrefs()
            updateToggleLabels()
        }
        btnTuneToggle = makeActionChip("Tune", if (tuningPreset != "balanced") COLOR_ACCENT else COLOR_MUTED_BRIGHT) {
            tuningPanelOpen = !tuningPanelOpen
            tuningPanel.visibility = if (tuningPanelOpen) View.VISIBLE else View.GONE
            updateToggleLabels()
        }
        btnRagToggle = makeActionChip(if (ragEnabled) "RAG" else "RAG Off", if (ragEnabled) COLOR_SUCCESS else COLOR_MUTED_BRIGHT) {
            openRagManagerDialog()
        }
        btnTtsToggle = makeActionChip(if (ttsAutoRead) "TTS On" else "TTS", if (ttsAutoRead) COLOR_SUCCESS else COLOR_MUTED_BRIGHT) {
            ttsAutoRead = !ttsAutoRead
            updateToggleLabels()
        }
        toolbar.addView(tvSessionTitle)
        toolbar.addView(btnHistory, wrapMarginEnd(4))
        toolbar.addView(btnNewChat, wrapMarginEnd(4))
        toolbar.addView(btnThinkToggle, wrapMarginEnd(4))
        toolbar.addView(btnTuneToggle, wrapMarginEnd(4))
        toolbar.addView(btnRagToggle, wrapMarginEnd(4))
        toolbar.addView(btnTtsToggle)
        chatHost.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 2b. Collapsible AI Sampling & System Prompt Drawer
        tuningPanel = makeCardContainer(padH = 12, padV = 10).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (tuningPanelOpen) View.VISIBLE else View.GONE
        }
        tuningPanel.addView(TextView(context).apply {
            text = "AI Sampling & System Prompt"
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        })

        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetChips.clear()
        listOf(
            "focused" to "Focused",
            "balanced" to "Balanced",
            "creative" to "Creative"
        ).forEach { (id, label) ->
            val chip = makeActionChip(label, COLOR_MUTED_BRIGHT) {
                applyTuningPreset(id)
            }
            presetChips[id] = chip
            presetRow.addView(chip, wrapMarginEnd(6))
        }
        tuningPanel.addView(presetRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        tvTempLabel = TextView(context).apply {
            setTextColor(COLOR_MUTED_BRIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        }
        seekTemp = SeekBar(context).apply {
            max = 29 // 0.05..1.50 step 0.05
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    temperature = (0.05f + p * 0.05f).coerceIn(0.05f, 1.50f)
                    tuningPreset = "custom"
                    saveTuningPrefs()
                    refreshTuningUi()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        tvTopPLabel = TextView(context).apply {
            setTextColor(COLOR_MUTED_BRIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        }
        seekTopP = SeekBar(context).apply {
            max = 12 // 0.40..1.00 step 0.05
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    topP = (0.40f + p * 0.05f).coerceIn(0.40f, 1.00f)
                    tuningPreset = "custom"
                    saveTuningPrefs()
                    refreshTuningUi()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        tvMaxTokLabel = TextView(context).apply {
            setTextColor(COLOR_MUTED_BRIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        }
        seekMaxTok = SeekBar(context).apply {
            max = 30 // 128..2048 step 64
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    maxTokens = (128 + p * 64).coerceIn(128, 2048)
                    tuningPreset = "custom"
                    saveTuningPrefs()
                    refreshTuningUi()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        skinAsmSeekBar(seekTemp, COLOR_ACCENT)
        skinAsmSeekBar(seekTopP, COLOR_ACCENT)
        skinAsmSeekBar(seekMaxTok, COLOR_REASONING)

        tuningPanel.addView(tvTempLabel)
        tuningPanel.addView(seekTemp)
        tuningPanel.addView(tvTopPLabel)
        tuningPanel.addView(seekTopP)
        tuningPanel.addView(tvMaxTokLabel)
        tuningPanel.addView(seekMaxTok)

        tuningPanel.addView(TextView(context).apply {
            text = "System Prompt Preset"
            setTextColor(COLOR_MUTED_BRIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(6), 0, dp(4))
        })
        val sysRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sysChips.clear()
        listOf(
            "assistant" to "Assistant",
            "concise" to "Concise",
            "coder" to "Coder",
            "custom" to "Custom"
        ).forEach { (id, label) ->
            val chip = makeActionChip(label, COLOR_MUTED_BRIGHT) {
                systemPromptPreset = id
                saveTuningPrefs()
                refreshTuningUi()
            }
            sysChips[id] = chip
            sysRow.addView(chip, wrapMarginEnd(5))
        }
        tuningPanel.addView(sysRow)

        etCustomSysPrompt = EditText(context).apply {
            hint = "Custom system instruction..."
            setText(systemPromptCustom)
            setHintTextColor(COLOR_MUTED)
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = makeRoundDrawable(COLOR_BG, COLOR_BORDER, 8)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    systemPromptCustom = s?.toString().orEmpty()
                    saveTuningPrefs()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        tuningPanel.addView(etCustomSysPrompt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        chatHost.addView(tuningPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        refreshTuningUi()

        // 3. Messages Scroll Area
        chatScroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        chatList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        chatScroll.addView(chatList)
        chatHost.addView(chatScroll)

        // 4. Pending Vision + OCR Attachment Strip
        attachmentRow = makeCardContainer(padH = 10, padV = 6).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        ivAttachmentThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            background = makeRoundDrawable(COLOR_BG, COLOR_BORDER, 6)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(8)
            }
        }
        tvAttachmentLabel = TextView(context).apply {
            setTextColor(COLOR_REASONING)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClearAttach = makeActionChip("Clear", COLOR_MUTED_BRIGHT) {
            clearPendingImageAttachment()
        }
        attachmentRow.addView(ivAttachmentThumb)
        attachmentRow.addView(tvAttachmentLabel)
        attachmentRow.addView(btnClearAttach)
        chatHost.addView(attachmentRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        // 5. Ergonomic Bottom Composer (Camera/Gallery OCR, Voice Mic, Prompt Input, Send/Stop)
        val composerCard = makeCardContainer(padH = 8, padV = 8).apply {
            orientation = LinearLayout.VERTICAL
        }
        val quickAttachRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCamOcr = makeActionChip("Camera OCR", COLOR_MUTED_BRIGHT) { onCaptureCameraImage() }
        val btnGalOcr = makeActionChip("Gallery OCR", COLOR_MUTED_BRIGHT) { onPickGalleryImage() }
        val btnRagAdd = makeActionChip("+ .txt RAG", COLOR_REASONING) { onPickRagTxt() }
        btnMic = makeActionChip("Mic", COLOR_ACCENT) { toggleVoiceMic() }
        quickAttachRow.addView(btnCamOcr, wrapMarginEnd(6))
        quickAttachRow.addView(btnGalOcr, wrapMarginEnd(6))
        quickAttachRow.addView(btnRagAdd, wrapMarginEnd(6))
        quickAttachRow.addView(btnMic)

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etPrompt = EditText(context).apply {
            hint = "Ask offline ARM64 AI..."
            setHintTextColor(COLOR_MUTED)
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(6), dp(8), dp(6), dp(8))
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = makeRoundDrawable(COLOR_ACCENT, COLOR_ACCENT, 10)
            setOnClickListener { handleSendOrStop() }
        }
        inputRow.addView(etPrompt)
        inputRow.addView(btnSendStop)

        composerCard.addView(quickAttachRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        composerCard.addView(inputRow)
        chatHost.addView(composerCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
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

    private fun refreshTuningUi() {
        if (!::tvTempLabel.isInitialized) return
        tvTempLabel.text = String.format(Locale.US, "Temperature: %.2f", temperature)
        tvTopPLabel.text = String.format(Locale.US, "Top-P: %.2f", topP)
        tvMaxTokLabel.text = "Max Tokens: $maxTokens"
        seekTemp.progress = (((temperature - 0.05f) / 0.05f).toInt()).coerceIn(0, 29)
        seekTopP.progress = (((topP - 0.40f) / 0.05f).toInt()).coerceIn(0, 12)
        seekMaxTok.progress = ((maxTokens - 128) / 64).coerceIn(0, 30)

        presetChips.forEach { (id, chip) ->
            val active = tuningPreset == id
            chip.setTextColor(if (active) Color.WHITE else COLOR_MUTED_BRIGHT)
            chip.background = makeRoundDrawable(
                if (active) COLOR_ACCENT else COLOR_SURFACE,
                if (active) COLOR_ACCENT else COLOR_BORDER,
                8
            )
        }
        sysChips.forEach { (id, chip) ->
            val active = systemPromptPreset == id
            chip.setTextColor(if (active) Color.WHITE else COLOR_MUTED_BRIGHT)
            chip.background = makeRoundDrawable(
                if (active) COLOR_REASONING else COLOR_SURFACE,
                if (active) COLOR_REASONING else COLOR_BORDER,
                8
            )
        }
        etCustomSysPrompt.visibility = if (systemPromptPreset == "custom") View.VISIBLE else View.GONE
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
        btnThinkToggle.setTextColor(if (thinkingEnabled) COLOR_REASONING else COLOR_MUTED_BRIGHT)
        btnTuneToggle.setTextColor(if (tuningPanelOpen || tuningPreset != "balanced") COLOR_ACCENT else COLOR_MUTED_BRIGHT)
        btnRagToggle.text = if (ragEnabled) "RAG ($docCount)" else "RAG Off"
        btnRagToggle.setTextColor(if (ragEnabled) COLOR_SUCCESS else COLOR_MUTED_BRIGHT)
        btnTtsToggle.text = if (ttsAutoRead) "TTS On" else "TTS"
        btnTtsToggle.setTextColor(if (ttsAutoRead) COLOR_SUCCESS else COLOR_MUTED_BRIGHT)
    }

    private fun renderChatMessages() {
        chatList.removeAllViews()
        tvSessionTitle.text = activeSession.title
        updateToggleLabels()

        if (messages.isEmpty()) {
            val emptyCard = makeCardContainer(padH = 14, padV = 16).apply {
                orientation = LinearLayout.VERTICAL
            }
            emptyCard.addView(TextView(context).apply {
                text = "Offline ARM64 NEON Chat"
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
            })
            emptyCard.addView(TextView(context).apply {
                text = "100% private GGUF inference directly on your CPU via libllm_asm_jni.so. Load any model in Models, toggle Think/Fast or Tune sampling presets, and chat completely offline."
                setTextColor(COLOR_MUTED)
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
                if (isUser) 0xFF141B2D.toInt() else COLOR_CARD,
                if (isUser) 0xFF2563EB.toInt() else COLOR_BORDER,
                12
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
            setTextColor(if (isUser) COLOR_ACCENT else COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        metaRow.addView(metaText)
        if (!isUser && msg.content.isNotBlank()) {
            metaRow.addView(TextView(context).apply {
                text = "Speak"
                setTextColor(COLOR_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(8), dp(2), dp(4), dp(2))
                setOnClickListener { speakText(msg.content) }
            })
            metaRow.addView(TextView(context).apply {
                text = "Copy"
                setTextColor(COLOR_MUTED_BRIGHT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(6), dp(2), 0, dp(2))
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
                setTextColor(COLOR_REASONING)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(4), 0, 0)
            })
        }

        if (msg.ragSources.isNotEmpty()) {
            bubble.addView(TextView(context).apply {
                text = "RAG Sources: ${msg.ragSources.joinToString(", ")}"
                setTextColor(COLOR_SUCCESS)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(4), 0, 0)
            })
        }

        // Collapsible Thinking Trace Accordion (#A78BFA)
        if (!msg.thinking.isNullOrBlank()) {
            val thinkBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = makeRoundDrawable(0xFF0A0912.toInt(), 0xFF2E234A.toInt(), 8)
            }
            val tvThinkBody = TextView(context).apply {
                text = msg.thinking
                setTextColor(0xFFC4B5FD.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                visibility = View.GONE
                setPadding(0, dp(6), 0, 0)
            }
            val tvThinkToggle = TextView(context).apply {
                text = "▸ Reasoning Trace (${msg.thinking.length} chars)"
                setTextColor(COLOR_REASONING)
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
            setTextColor(COLOR_TEXT)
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
            Toast.makeText(context, "Load a GGUF model in the Models tab first.", Toast.LENGTH_LONG).show()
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

        // Build streaming placeholder
        isGenerating = true
        btnSendStop.text = "Stop"
        btnSendStop.background = makeRoundDrawable(0xFFDC2626.toInt(), 0xFFDC2626.toInt(), 10)

        val streamCard = makeCardContainer(padH = 12, padV = 10).apply {
            orientation = LinearLayout.VERTICAL
        }
        streamingThinkBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = makeRoundDrawable(0xFF0A0912.toInt(), 0xFF2E234A.toInt(), 8)
            visibility = View.GONE
        }
        streamingThinkText = TextView(context).apply {
            setTextColor(0xFFC4B5FD.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
        }
        streamingThinkBox?.addView(streamingThinkText)
        streamingBubbleText = TextView(context).apply {
            text = if (attachedBmp != null && orchestrator.hasVisionSupport()) "Encoding image tokens..." else "Generating..."
            setTextColor(COLOR_TEXT)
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
        btnSendStop.background = makeRoundDrawable(COLOR_ACCENT, COLOR_ACCENT, 10)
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
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Offline Chat History")
            .setItems(labels) { _, which ->
                activeSession = sessions[which]
                messages = store.getMessages(activeSession.id).toMutableList()
                renderChatMessages()
            }
            .setPositiveButton("New Chat") { _, _ -> startNewSession() }
            .setNeutralButton("Delete Current") { _, _ ->
                store.deleteSession(activeSession.id)
                activeSession = store.ensureDefaultSession()
                messages = store.getMessages(activeSession.id).toMutableList()
                renderChatMessages()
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
            setTextColor(COLOR_MUTED_BRIGHT)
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
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(makeActionChip("Remove", 0xFFEF4444.toInt()) {
                store.deleteRagDocument(doc.id)
                updateToggleLabels()
                Toast.makeText(context, "Removed ${doc.title}", Toast.LENGTH_SHORT).show()
            })
            container.addView(row)
        }
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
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
        modelsHost.setBackgroundColor(COLOR_BG)

        val headerCard = makeCardContainer(padH = 14, padV = 12).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerCard.addView(TextView(context).apply {
            text = "ARM64 NEON GGUF Hub"
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        })
        tvModelsRamBar = TextView(context).apply {
            text = "Active: Standby | Free OS RAM: ${orchestrator.readAvailableRamMb()} MB"
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, dp(10))
        }
        headerCard.addView(tvModelsRamBar)

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnImportByom = makeActionChip("Import Local .gguf (BYOM)", COLOR_ACCENT) { onPickByomGguf() }
        val btnUnloadTop = makeActionChip("Unload RAM", 0xFFEF4444.toInt()) {
            orchestrator.unloadModelAsync("Unloaded from Models tab")
        }
        actionRow.addView(btnImportByom, wrapMarginEnd(8))
        actionRow.addView(btnUnloadTop)
        headerCard.addView(actionRow)
        modelsHost.addView(headerCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // On-Demand Live Hugging Face GGUF Search Card
        val hfCard = makeCardContainer(padH = 14, padV = 12).apply {
            orientation = LinearLayout.VERTICAL
        }
        val hfTitleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hfTitleRow.addView(TextView(context).apply {
            text = "Search Hugging Face GGUF"
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hfTitleRow.addView(TextView(context).apply {
            text = "On-demand"
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
        })
        hfCard.addView(hfTitleRow)

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }
        etHfQuery = EditText(context).apply {
            hint = "e.g. Qwen3 0.6B, SmolLM2, Llama-3.2..."
            setHintTextColor(COLOR_MUTED)
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeRoundDrawable(COLOR_BG, COLOR_BORDER, 8)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    searchHuggingFaceGguf(text.toString())
                    true
                } else false
            }
        }
        btnHfSearch = makeActionChip("Go", Color.WHITE) {
            searchHuggingFaceGguf(etHfQuery.text.toString())
        }.apply {
            background = makeRoundDrawable(COLOR_ACCENT, COLOR_ACCENT, 8)
            setPadding(dp(14), dp(9), dp(14), dp(9))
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
            quickChipRow.addView(makeActionChip(tag, COLOR_MUTED_BRIGHT) {
                etHfQuery.setText(tag)
                searchHuggingFaceGguf(tag)
            }, wrapMarginEnd(6))
        }
        quickChipScroll.addView(quickChipRow)
        hfCard.addView(quickChipScroll)

        tvHfStatus = TextView(context).apply {
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        hfCard.addView(tvHfStatus)

        hfResultsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        hfCard.addView(hfResultsContainer)

        modelsHost.addView(hfCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // Engine Tuning Card (Context Window + NEON Threads)
        val tuningCard = makeCardContainer(padH = 14, padV = 12).apply {
            orientation = LinearLayout.VERTICAL
        }
        tvCtxValue = TextView(context).apply {
            text = "Context Window: ${currentCtx} tokens (Auto-Fit on large models)"
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
        }
        val seekCtx = SeekBar(context).apply {
            max = 7 // 512..4096 in 512 steps
            progress = ((currentCtx - 512) / 512).coerceIn(0, 7)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    currentCtx = 512 + (p * 512)
                    tvCtxValue.text = "Context Window: ${currentCtx} tokens (Auto-Fit on large models)"
                    orchestrator.updateTuning(currentCtx, currentThreads)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        tvThreadsValue = TextView(context).apply {
            text = "ARM64 NEON Threads: ${currentThreads}"
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(8), 0, 0)
        }
        val seekThreads = SeekBar(context).apply {
            max = 7 // 1..8 threads
            progress = (currentThreads - 1).coerceIn(0, 7)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    currentThreads = p + 1
                    tvThreadsValue.text = "ARM64 NEON Threads: ${currentThreads}"
                    orchestrator.updateTuning(currentCtx, currentThreads)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        skinAsmSeekBar(seekCtx, COLOR_ACCENT)
        skinAsmSeekBar(seekThreads, COLOR_ACCENT)
        tuningCard.addView(tvCtxValue)
        tuningCard.addView(seekCtx)
        tuningCard.addView(tvThreadsValue)
        tuningCard.addView(seekThreads)
        modelsHost.addView(tuningCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        modelsListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        modelsHost.addView(modelsListContainer)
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
        tvHfStatus.setTextColor(COLOR_ACCENT)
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
                    setRequestProperty("User-Agent", "Ferrite-ARM64-Studio/5.0")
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
                        tvHfStatus.setTextColor(COLOR_MUTED_BRIGHT)
                        tvHfStatus.text = "No public GGUF repos matched '$q'."
                    } else {
                        tvHfStatus.visibility = View.GONE
                    }
                    renderHfResults()
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    hfSearching = false
                    tvHfStatus.setTextColor(0xFFFBBF24.toInt())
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
                    setRequestProperty("User-Agent", "Ferrite-ARM64-Studio/5.0")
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
                    tvHfStatus.setTextColor(0xFFFBBF24.toInt())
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

        val freeRamMb = orchestrator.readAvailableRamMb().coerceAtLeast(512)
        for (repo in hfRepos) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = makeRoundDrawable(COLOR_BG, COLOR_BORDER, 10)
            }
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { inspectHfRepoFiles(repo.id) }
            }
            val leftCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(TextView(context).apply {
                text = repo.id
                setTextColor(0xFF93C5FD.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            leftCol.addView(TextView(context).apply {
                text = "${repo.downloads} downloads · ${repo.likes} likes"
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
            })
            headerRow.addView(leftCol)
            headerRow.addView(TextView(context).apply {
                text = if (expandedRepoId == repo.id) "▾" else "▸"
                setTextColor(COLOR_MUTED_BRIGHT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            box.addView(headerRow)

            if (expandedRepoId == repo.id) {
                val blobs = repoFilesMap[repo.id]
                if (blobs == null) {
                    box.addView(TextView(context).apply {
                        text = "Loading .gguf files..."
                        setTextColor(COLOR_MUTED_BRIGHT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setPadding(0, dp(6), 0, 0)
                    })
                } else if (blobs.isEmpty()) {
                    box.addView(TextView(context).apply {
                        text = "No standalone .gguf files in this repo."
                        setTextColor(COLOR_MUTED)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setPadding(0, dp(6), 0, 0)
                    })
                } else {
                    for (blob in blobs.take(6)) {
                        val mb = (blob.sizeBytes / (1024L * 1024L)).toInt().coerceAtLeast(1)
                        val estRam = (mb * 1.22).toInt().coerceAtLeast(160)
                        val fits = estRam <= (freeRamMb * 0.72f)
                        val tight = !fits && estRam <= freeRamMb
                        val sizeLabel = if (mb >= 1024) String.format(Locale.US, "%.2f GB", mb / 1024f) else "${mb} MB"

                        val row = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(8), dp(6), dp(8), dp(6))
                            background = makeRoundDrawable(COLOR_CARD, COLOR_BORDER, 8)
                        }
                        val infoCol = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val isMmproj = blob.rfilename.contains("mmproj", ignoreCase = true)
                        infoCol.addView(TextView(context).apply {
                            text = if (isMmproj) {
                                "Vision mmproj (${blob.quantLabel}) · $sizeLabel"
                            } else {
                                "${blob.quantLabel} · $sizeLabel"
                            }
                            setTextColor(if (isMmproj) COLOR_REASONING else COLOR_TEXT)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            typeface = Typeface.MONOSPACE
                        })
                        infoCol.addView(TextView(context).apply {
                            text = if (isMmproj) {
                                "Vision projector · pairs with model"
                            } else {
                                (if (fits) "Fits RAM" else if (tight) "Tight RAM" else "Exceeds Free RAM") + " (~${estRam}MB)"
                            }
                            setTextColor(
                                when {
                                    isMmproj -> COLOR_REASONING
                                    fits -> COLOR_SUCCESS
                                    tight -> 0xFFFBBF24.toInt()
                                    else -> 0xFFEF4444.toInt()
                                }
                            )
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        })
                        row.addView(infoCol)
                        row.addView(makeActionChip("Get", COLOR_ACCENT) {
                            val fileName = blob.rfilename.substringAfterLast('/')
                            val url = "https://huggingface.co/${repo.id}/resolve/main/${blob.rfilename}"
                            startUrlDownload(fileName, url)
                        })
                        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(6)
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
            val card = makeCardContainer(padH = 14, padV = 12).apply {
                orientation = LinearLayout.VERTICAL
            }
            card.addView(TextView(context).apply {
                text = key.removePrefix("url_")
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = pct
            })
            card.addView(TextView(context).apply {
                text = downloadDetailMap[key] ?: "Downloading ${pct}%..."
                setTextColor(COLOR_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, dp(6))
            })
            card.addView(makeActionChip("Pause / Cancel", 0xFFEF4444.toInt()) {
                modelManager.cancelDownload()
                downloadProgressMap.remove(key)
                downloadDetailMap.remove(key)
                renderModelsList()
            })
            modelsListContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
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

            val card = makeCardContainer(padH = 14, padV = 12).apply {
                orientation = LinearLayout.VERTICAL
                if (isActive) {
                    background = makeRoundDrawable(0xFF0A1220.toInt(), COLOR_ACCENT, 12)
                }
            }
            card.addView(TextView(context).apply {
                text = preset.title
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            })
            val visionTag = when {
                mmprojReady -> " · Vision mmproj READY"
                preset.supportsVision -> " · Includes Vision mmproj (${preset.mmprojSizeLabel ?: "mmproj"})"
                else -> ""
            }
            card.addView(TextView(context).apply {
                text = "${preset.sizeLabel} · ~${preset.estimatedRamMb}MB RAM · ${preset.contextWindow} ctx · ${preset.capabilities}$visionTag"
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(3), 0, dp(8))
            })

            if (dlPct != null) {
                val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = dlPct
                }
                card.addView(bar)
                card.addView(TextView(context).apply {
                    text = dlDetail ?: "Downloading ${dlPct}%..."
                    setTextColor(COLOR_ACCENT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(3), 0, dp(6))
                })
            }

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            if (dlPct != null) {
                btnRow.addView(makeActionChip("Pause / Cancel", 0xFFEF4444.toInt()) {
                    modelManager.cancelDownload()
                    downloadProgressMap.remove(preset.id)
                    downloadDetailMap.remove(preset.id)
                    renderModelsList()
                })
            } else if (installed) {
                if (isActive) {
                    btnRow.addView(makeActionChip("Unload", 0xFFEF4444.toInt()) {
                        orchestrator.unloadModelAsync()
                    }, wrapMarginEnd(8))
                } else {
                    btnRow.addView(makeActionChip("Load Model", COLOR_ACCENT) {
                        Toast.makeText(context, "Mapping ${preset.title}...", Toast.LENGTH_SHORT).show()
                        orchestrator.loadModelAsync(preset, file, mmprojFile) { res ->
                            res.onSuccess {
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
                btnRow.addView(makeActionChip("Delete", COLOR_MUTED_BRIGHT) {
                    if (isActive) orchestrator.unloadModelBlocking()
                    modelManager.deleteModel(preset)
                    renderModelsList()
                })
            } else {
                btnRow.addView(makeActionChip(if (preset.supportsVision) "Download Model + Vision" else "Download GGUF", COLOR_ACCENT) {
                    startModelDownload(preset)
                })
            }
            card.addView(btnRow)
            modelsListContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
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
    // AMOLED UI Helpers
    // -------------------------------------------------------------------------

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
            setColor(COLOR_BORDER)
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
            setSize(dp(16), dp(16))
            setColor(accentColor)
            setStroke(dp(2), Color.WHITE)
        }
        seekBar.thumbOffset = dp(8)
        seekBar.splitTrack = false
        seekBar.setPadding(dp(8), dp(6), dp(8), dp(6))
    }

    private fun makeCardContainer(padH: Int, padV: Int): LinearLayout {
        return LinearLayout(context).apply {
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
            background = makeRoundDrawable(COLOR_CARD, COLOR_BORDER, 16)
        }
    }

    private fun makeActionChip(label: String, accentColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = makeRoundDrawable(COLOR_SURFACE, COLOR_BORDER, 8)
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

    private fun wrapMarginEnd(endDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(endDp)
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val COLOR_BG = 0xFF000000.toInt()
        private const val COLOR_CARD = 0xFF0A0A0D.toInt()
        private const val COLOR_SURFACE = 0xFF121217.toInt()
        private const val COLOR_BORDER = 0xFF1E1E26.toInt()
        private const val COLOR_TEXT = 0xFFF4F4F5.toInt()
        private const val COLOR_MUTED = 0xFF71717A.toInt()
        private const val COLOR_MUTED_BRIGHT = 0xFFA1A1AA.toInt()
        private const val COLOR_ACCENT = 0xFF3B82F6.toInt()
        private const val COLOR_REASONING = 0xFFA78BFA.toInt()
        private const val COLOR_SUCCESS = 0xFF10B981.toInt()
    }
}
