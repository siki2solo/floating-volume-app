package com.example.floatingvolume

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.UUID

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

    private val orchestrator = AsmModelOrchestrator.getInstance(context)
    private val modelManager = LocalModelManager(context)
    private val store = AsmChatRagStore(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var activeSession: AsmChatSession = store.ensureDefaultSession()
    private var messages: MutableList<AsmChatMessageRecord> = store.getMessages(activeSession.id).toMutableList()
    private var pendingOcrAttachment: Pair<String, String>? = null
    private var ragEnabled: Boolean = true
    private var ttsAutoRead: Boolean = false
    private var isGenerating: Boolean = false
    private var isListeningMic: Boolean = false
    private var currentCtx: Int = 1536
    private var currentThreads: Int = 4

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var speechRecognizer: SpeechRecognizer? = null

    // Chat views
    private lateinit var tvRamStatus: TextView
    private lateinit var tvRamMetrics: TextView
    private lateinit var btnUnloadRam: TextView
    private lateinit var btnCopyDiag: TextView
    private lateinit var tvSessionTitle: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var chatList: LinearLayout
    private lateinit var attachmentRow: LinearLayout
    private lateinit var tvAttachmentLabel: TextView
    private lateinit var etPrompt: EditText
    private lateinit var btnSendStop: TextView
    private lateinit var btnMic: TextView
    private lateinit var btnRagToggle: TextView
    private lateinit var btnTtsToggle: TextView
    private var streamingBubbleText: TextView? = null
    private var streamingThinkText: TextView? = null
    private var streamingThinkBox: LinearLayout? = null

    // Models views
    private lateinit var tvModelsRamBar: TextView
    private lateinit var tvCtxValue: TextView
    private lateinit var tvThreadsValue: TextView
    private lateinit var modelsListContainer: LinearLayout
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
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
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
        }
    }

    private fun buildChatUi() {
        chatHost.removeAllViews()
        chatHost.orientation = LinearLayout.VERTICAL
        chatHost.setBackgroundColor(COLOR_BG)

        // 1. Live RAM Telemetry Strip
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

        btnCopyDiag = makeActionChip("Diag", COLOR_ACCENT) {
            copyToClipboard("ARM64 Diagnostics", orchestrator.buildDiagnosticsReport())
            Toast.makeText(context, "Diagnostics copied", Toast.LENGTH_SHORT).show()
        }

        topRow.addView(leftInfo)
        topRow.addView(btnUnloadRam, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        topRow.addView(btnCopyDiag)
        telemetryCard.addView(topRow)
        chatHost.addView(telemetryCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 2. Session & Tool Bar (History Drawer, New Chat, RAG Docs, TTS)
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
        btnRagToggle = makeActionChip(if (ragEnabled) "RAG On" else "RAG Off", if (ragEnabled) COLOR_REASONING else COLOR_MUTED_BRIGHT) {
            openRagManagerDialog()
        }
        btnTtsToggle = makeActionChip(if (ttsAutoRead) "TTS On" else "TTS", if (ttsAutoRead) COLOR_SUCCESS else COLOR_MUTED_BRIGHT) {
            ttsAutoRead = !ttsAutoRead
            updateToggleLabels()
        }
        toolbar.addView(tvSessionTitle)
        toolbar.addView(btnHistory, wrapMarginEnd(6))
        toolbar.addView(btnNewChat, wrapMarginEnd(6))
        toolbar.addView(btnRagToggle, wrapMarginEnd(6))
        toolbar.addView(btnTtsToggle)
        chatHost.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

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

        // 4. Pending OCR Attachment Strip
        attachmentRow = makeCardContainer(padH = 10, padV = 6).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        tvAttachmentLabel = TextView(context).apply {
            setTextColor(COLOR_REASONING)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClearAttach = makeActionChip("Clear", COLOR_MUTED_BRIGHT) {
            pendingOcrAttachment = null
            attachmentRow.visibility = View.GONE
        }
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

    private fun updateToggleLabels() {
        if (!::btnRagToggle.isInitialized) return
        val docCount = store.listRagDocuments().size
        btnRagToggle.text = if (ragEnabled) "RAG ($docCount)" else "RAG Off"
        btnRagToggle.setTextColor(if (ragEnabled) COLOR_REASONING else COLOR_MUTED_BRIGHT)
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
                text = "100% private GGUF inference directly on your CPU via libllm_asm_jni.so. Load any model in the Models tab, attach Camera/Gallery OCR or .txt RAG notes, and chat completely offline."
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

        // Header line (Role / Model / tok/s / Speak button)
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

    private fun handleSendOrStop() {
        if (isGenerating) {
            orchestrator.cancelGeneration()
            return
        }
        val prompt = etPrompt.text.toString().trim()
        if (prompt.isEmpty() && pendingOcrAttachment == null) return
        if (!orchestrator.isModelLoaded()) {
            Toast.makeText(context, "Load a GGUF model in the Models tab first.", Toast.LENGTH_LONG).show()
            return
        }

        val ocrData = pendingOcrAttachment
        pendingOcrAttachment = null
        attachmentRow.visibility = View.GONE
        etPrompt.setText("")

        val effectivePrompt = buildString {
            if (ocrData != null) {
                appendLine("[Attached OCR Text from ${ocrData.first}]")
                appendLine(ocrData.second.take(1800))
                appendLine()
            }
            append(prompt.ifEmpty { "Summarize the attached OCR text concisely." })
        }

        val ragHits = if (ragEnabled) store.searchTopChunks(effectivePrompt, topK = 3) else emptyList()
        val ragSources = ragHits.map { it.docTitle }.distinct()

        val userRecord = AsmChatMessageRecord(
            id = UUID.randomUUID().toString(),
            sessionId = activeSession.id,
            role = "user",
            content = prompt.ifEmpty { "Analyze attached OCR image" },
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
            text = "Generating..."
            setTextColor(COLOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(4), 0, 0)
        }
        streamCard.addView(streamingThinkBox)
        streamCard.addView(streamingBubbleText)
        chatList.addView(streamCard)
        scrollToBottom()

        val systemPrompt = buildString {
            append("You are an offline ARM64 NEON AI assistant built into Floating Volume. Be accurate, concise, and helpful.")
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
            maxTokens = 512,
            onToken = { piece, _ ->
                rawAccumulator.append(piece)
                val parsed = AsmModelOrchestrator.parseThinkingOutput(rawAccumulator.toString())
                if (!parsed.thinking.isNullOrBlank()) {
                    streamingThinkBox?.visibility = View.VISIBLE
                    streamingThinkText?.text = "Thinking: ${parsed.thinking.takeLast(450)}"
                }
                streamingBubbleText?.text = parsed.answer.ifBlank { "Reasoning..." }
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
            thinking = parsed.thinking,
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
        try {
            val image = InputImage.fromFilePath(context, uri)
            runOcrOnInputImage(image, uri.lastPathSegment?.substringAfterLast('/') ?: "Gallery Image")
        } catch (t: Throwable) {
            Toast.makeText(context, "Could not open image: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun handleOcrBitmap(bitmap: Bitmap) {
        val image = InputImage.fromBitmap(bitmap, 0)
        runOcrOnInputImage(image, "Camera Capture")
    }

    private fun runOcrOnInputImage(image: InputImage, label: String) {
        Toast.makeText(context, "Running offline ML Kit OCR...", Toast.LENGTH_SHORT).show()
        ocrRecognizer.process(image)
            .addOnSuccessListener { result ->
                val text = result.text.trim()
                if (text.isEmpty()) {
                    Toast.makeText(context, "No readable text found in $label", Toast.LENGTH_SHORT).show()
                } else {
                    val words = text.split("\\s+".toRegex()).size
                    pendingOcrAttachment = "$label ($words words)" to text
                    tvAttachmentLabel.text = "Attached OCR: $label · $words words"
                    attachmentRow.visibility = View.VISIBLE
                }
            }
            .addOnFailureListener { err ->
                Toast.makeText(context, "OCR failed: ${err.message}", Toast.LENGTH_SHORT).show()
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
    // MODELS TAB (5 Curated Public-Mirror GGUF Models + BYOM + Engine Tuning)
    // -------------------------------------------------------------------------

    private fun buildModelsUi() {
        modelsHost.removeAllViews()
        modelsHost.orientation = LinearLayout.VERTICAL
        modelsHost.setBackgroundColor(COLOR_BG)

        val headerCard = makeCardContainer(padH = 14, padV = 12).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerCard.addView(TextView(context).apply {
            text = "ARM64 NEON GGUF Models"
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

    fun renderModelsList() {
        if (!::modelsListContainer.isInitialized) return
        modelsListContainer.removeAllViews()
        val snap = orchestrator.getSnapshot()
        val allPresets = modelManager.getAllModelsIncludingByom()

        for (preset in allPresets) {
            val file = modelManager.getModelFile(preset)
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
            card.addView(TextView(context).apply {
                text = "${preset.sizeLabel} · ~${preset.estimatedRamMb}MB RAM · ${preset.contextWindow} ctx · ${preset.capabilities}"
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
                        orchestrator.loadModelAsync(preset, file) { res ->
                            res.onSuccess {
                                Toast.makeText(context, "Loaded ${preset.title}", Toast.LENGTH_SHORT).show()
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
                btnRow.addView(makeActionChip("Download GGUF", COLOR_ACCENT) {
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
            onComplete = { ok, msg ->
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
        modelManager.importByomGgufAsync(uri) { ok, msg ->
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

    private fun makeCardContainer(padH: Int, padV: Int): LinearLayout {
        return LinearLayout(context).apply {
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
            background = makeRoundDrawable(COLOR_CARD, COLOR_BORDER, 12)
        }
    }

    private fun makeActionChip(label: String, accentColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = makeRoundDrawable(0xFF141418.toInt(), COLOR_BORDER, 8)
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
        private const val COLOR_CARD = 0xFF0C0C0E.toInt()
        private const val COLOR_BORDER = 0xFF1F1F24.toInt()
        private const val COLOR_TEXT = 0xFFF4F4F5.toInt()
        private const val COLOR_MUTED = 0xFF71717A.toInt()
        private const val COLOR_MUTED_BRIGHT = 0xFFA1A1AA.toInt()
        private const val COLOR_ACCENT = 0xFF3B82F6.toInt()
        private const val COLOR_REASONING = 0xFFA78BFA.toInt()
        private const val COLOR_SUCCESS = 0xFF22C55E.toInt()
    }
}
