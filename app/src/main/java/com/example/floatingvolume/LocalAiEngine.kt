package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalAiEngine(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val modelManager: LocalModelManager
) {
    data class PlannedAction(
        val type: String,
        val arg: String,
        val summary: String,
        val requiresConfirmation: Boolean
    )

    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelRequested = AtomicBoolean(false)
    private val ocrRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    @Volatile
    private var llmInference: LlmInference? = null

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var activeBackendLabel: String = "Quick Offline"

    @Volatile
    private var isGenerating: Boolean = false

    private var idleUnloadRunnable: Runnable? = null

    fun isModelLoadedInRam(): Boolean = llmInference != null

    fun getStatusBadgeText(): String {
        return when {
            llmInference != null -> "Local LLM · $activeBackendLabel"
            modelManager.hasActiveModelFile() -> "Model Ready (Idle)"
            else -> "Quick Offline"
        }
    }

    fun extractTextOffline(bitmap: Bitmap, onResult: (String) -> Unit) {
        if (bitmap.isRecycled) {
            mainHandler.post { onResult("") }
            return
        }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            ocrRecognizer.process(image)
                .addOnSuccessListener { visionText ->
                    val cleaned = visionText.text.trim()
                    mainHandler.post { onResult(cleaned) }
                }
                .addOnFailureListener {
                    mainHandler.post { onResult("") }
                }
        } catch (_: Exception) {
            mainHandler.post { onResult("") }
        }
    }

    fun cancelGeneration() {
        cancelRequested.set(true)
    }

    fun unloadModel() {
        cancelIdleUnload()
        inferenceExecutor.execute {
            closeEngineInternal()
        }
    }

    fun destroy() {
        cancelRequested.set(true)
        cancelIdleUnload()
        try { ocrRecognizer.close() } catch (_: Exception) {}
        inferenceExecutor.execute {
            closeEngineInternal()
        }
    }

    private fun closeEngineInternal() {
        try {
            llmInference?.close()
        } catch (_: Exception) {}
        llmInference = null
        loadedModelPath = null
        activeBackendLabel = "Quick Offline"
    }

    private fun cancelIdleUnload() {
        idleUnloadRunnable?.let { mainHandler.removeCallbacks(it) }
        idleUnloadRunnable = null
    }

    private fun scheduleIdleUnload() {
        cancelIdleUnload()
        val mins = prefs.getInt(KEY_AUTO_UNLOAD_MIN, DEFAULT_AUTO_UNLOAD_MIN).coerceIn(1, 30)
        val r = Runnable { unloadModel() }
        idleUnloadRunnable = r
        mainHandler.postDelayed(r, mins * 60_000L)
    }

    fun generateResponse(
        userPrompt: String,
        screenOcrText: String,
        uiNodes: List<String>,
        foregroundPkg: String,
        allowAutomation: Boolean,
        onTokenChunk: (String) -> Unit,
        onComplete: (String, List<PlannedAction>) -> Unit
    ) {
        if (isGenerating) {
            mainHandler.post { onComplete("Still finishing the previous response…", emptyList()) }
            return
        }

        // 1. Check direct instant phone automation commands first for crisp zero-latency control
        if (allowAutomation) {
            val directActions = detectDirectAutomationCommands(userPrompt, foregroundPkg)
            if (directActions.isNotEmpty()) {
                val reply = buildString {
                    append("Offline Agent planned ")
                    append(directActions.size)
                    append(if (directActions.size == 1) " action:\n" else " actions:\n")
                    directActions.forEachIndexed { idx, act ->
                        append("${idx + 1}. ${act.summary}\n")
                    }
                }.trim()
                mainHandler.post {
                    onTokenChunk(reply)
                    onComplete(reply, directActions)
                }
                return
            }
        }

        // 2. If a local MediaPipe .task/.bin model is installed, run on-device LLM inference
        val modelPath = modelManager.getActiveModelPath()
        if (modelPath.isNotBlank() && File(modelPath).exists()) {
            isGenerating = true
            cancelRequested.set(false)
            cancelIdleUnload()

            inferenceExecutor.execute {
                var session: LlmInferenceSession? = null
                try {
                    val engine = ensureLlmLoaded(modelPath)
                    if (engine == null) {
                        isGenerating = false
                        val fallback = buildInstantOfflineResponse(userPrompt, screenOcrText, uiNodes, foregroundPkg)
                        mainHandler.post {
                            onTokenChunk(fallback)
                            onComplete(fallback, emptyList())
                        }
                        return@execute
                    }

                    val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                        .setTemperature(0.65f)
                        .setTopK(40)
                        .setTopP(0.92f)
                        .build()
                    session = LlmInferenceSession.createFromOptions(engine, sessionOptions)

                    val composedPrompt = buildLocalLlmPrompt(
                        userPrompt = userPrompt,
                        screenOcrText = screenOcrText,
                        uiNodes = uiNodes,
                        foregroundPkg = foregroundPkg,
                        allowAutomation = allowAutomation
                    )
                    session.addQueryChunk(composedPrompt)

                    val accumulated = StringBuilder()
                    val finished = AtomicBoolean(false)
                    session.generateResponseAsync { partialResult, done ->
                        if (cancelRequested.get()) {
                            if (finished.compareAndSet(false, true)) {
                                isGenerating = false
                                scheduleIdleUnload()
                                val text = accumulated.toString().ifBlank { "Stopped." }
                                mainHandler.post { onComplete(text, emptyList()) }
                            }
                            return@generateResponseAsync
                        }
                        if (!partialResult.isNullOrEmpty()) {
                            accumulated.append(partialResult)
                            val snapshot = stripActionTagsForDisplay(accumulated.toString())
                            mainHandler.post { onTokenChunk(snapshot) }
                        }
                        if (done && finished.compareAndSet(false, true)) {
                            isGenerating = false
                            scheduleIdleUnload()
                            val rawText = accumulated.toString().trim()
                            val parsedActions = if (allowAutomation) {
                                parseActionTags(rawText, foregroundPkg)
                            } else {
                                emptyList()
                            }
                            val displayText = stripActionTagsForDisplay(rawText)
                                .ifBlank {
                                    if (parsedActions.isNotEmpty()) {
                                        "Executing ${parsedActions.size} on-device action(s)…"
                                    } else {
                                        "Done."
                                    }
                                }
                            try { session?.close() } catch (_: Exception) {}
                            mainHandler.post { onComplete(displayText, parsedActions) }
                        }
                    }
                } catch (e: Exception) {
                    try { session?.close() } catch (_: Exception) {}
                    isGenerating = false
                    scheduleIdleUnload()
                    val fallback = buildInstantOfflineResponse(userPrompt, screenOcrText, uiNodes, foregroundPkg)
                    val msg = "Local LLM fallback (${e.message ?: "runtime error"}):\n\n$fallback"
                    mainHandler.post {
                        onTokenChunk(msg)
                        onComplete(msg, emptyList())
                    }
                }
            }
            return
        }

        // 3. Zero-download instant offline OCR & screen intelligence fallback
        val instant = buildInstantOfflineResponse(userPrompt, screenOcrText, uiNodes, foregroundPkg)
        mainHandler.post {
            onTokenChunk(instant)
            onComplete(instant, emptyList())
        }
    }

    private fun ensureLlmLoaded(modelPath: String): LlmInference? {
        if (llmInference != null && loadedModelPath == modelPath) {
            return llmInference
        }
        closeEngineInternal()

        val preferredPref = prefs.getString(KEY_BACKEND, DEFAULT_BACKEND) ?: DEFAULT_BACKEND
        val tryGpuFirst = preferredPref != BACKEND_CPU

        if (tryGpuFirst) {
            try {
                val gpuOpts = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(modelPath)
                    .setMaxTokens(768)
                    .setPreferredBackend(LlmInference.Backend.GPU)
                    .build()
                val created = LlmInference.createFromOptions(context, gpuOpts)
                llmInference = created
                loadedModelPath = modelPath
                activeBackendLabel = "GPU"
                return created
            } catch (_: Exception) {
                // Fall back seamlessly to CPU XNNPACK
            }
        }

        return try {
            val cpuOpts = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelPath)
                .setMaxTokens(768)
                .setPreferredBackend(LlmInference.Backend.CPU)
                .build()
            val created = LlmInference.createFromOptions(context, cpuOpts)
            llmInference = created
            loadedModelPath = modelPath
            activeBackendLabel = "CPU"
            created
        } catch (_: Exception) {
            null
        }
    }

    private fun buildLocalLlmPrompt(
        userPrompt: String,
        screenOcrText: String,
        uiNodes: List<String>,
        foregroundPkg: String,
        allowAutomation: Boolean
    ): String {
        val sb = StringBuilder()
        sb.append("You are an offline on-device Android AI assistant. Be concise, accurate, and helpful.\n")
        if (allowAutomation) {
            sb.append("If the user asks to automate phone actions, emit one tag per step:\n")
            sb.append("[ACTION: OPEN_APP | AppName] [ACTION: TAP_TEXT | Label] [ACTION: SCROLL | down|up|left|right] [ACTION: TYPE | text] [ACTION: BACK] [ACTION: HOME] [ACTION: RECENTS] [ACTION: VOLUME | 0-100] [ACTION: TORCH | toggle]\n")
        }
        if (foregroundPkg.isNotBlank()) {
            sb.append("Current app package: ").append(foregroundPkg).append("\n")
        }
        if (screenOcrText.isNotBlank()) {
            sb.append("On-screen text (offline OCR):\n")
            sb.append(screenOcrText.take(1600)).append("\n")
        }
        if (uiNodes.isNotEmpty()) {
            sb.append("Visible UI controls:\n")
            sb.append(uiNodes.take(24).joinToString(" | ")).append("\n")
        }
        sb.append("User request: ").append(userPrompt.trim()).append("\nAssistant:")
        return sb.toString()
    }

    private fun stripActionTagsForDisplay(text: String): String {
        return text.replace(Regex("\\[ACTION:[^\\]]+\\]"), "").trim()
    }

    private fun parseActionTags(text: String, foregroundPkg: String): List<PlannedAction> {
        val regex = Regex("\\[ACTION:\\s*([A-Z_]+)(?:\\s*\\|\\s*([^\\]]+))?\\]")
        val actions = mutableListOf<PlannedAction>()
        regex.findAll(text).forEach { match ->
            val type = match.groupValues[1].trim().uppercase(Locale.US)
            val arg = match.groupValues[2].trim()
            val sensitive = isSensitiveAction(type, arg, foregroundPkg)
            val summary = when (type) {
                "OPEN_APP" -> "Open app \"$arg\""
                "TAP_TEXT" -> "Tap \"$arg\""
                "SCROLL" -> "Scroll ${arg.ifBlank { "down" }}"
                "TYPE" -> "Type \"$arg\""
                "BACK" -> "Press Back"
                "HOME" -> "Go Home"
                "RECENTS" -> "Open Recents"
                "VOLUME" -> "Set volume to $arg%"
                "TORCH" -> "Toggle Flashlight"
                else -> "$type $arg".trim()
            }
            actions.add(PlannedAction(type, arg, summary, sensitive))
        }
        return actions
    }

    private fun detectDirectAutomationCommands(prompt: String, foregroundPkg: String): List<PlannedAction> {
        val cleaned = prompt.trim()
        val lower = cleaned.lowercase(Locale.US)
        val actions = mutableListOf<PlannedAction>()

        val segments = cleaned.split(Regex("\\s+(?:and then|then|and)\\s+", RegexOption.IGNORE_CASE))
        for (seg in segments) {
            val s = seg.trim()
            val sl = s.lowercase(Locale.US)
            when {
                sl.startsWith("open ") && sl.length > 5 -> {
                    val appName = s.substring(5).trim()
                    actions.add(
                        PlannedAction(
                            type = "OPEN_APP",
                            arg = appName,
                            summary = "Open app \"$appName\"",
                            requiresConfirmation = isSensitiveAction("OPEN_APP", appName, foregroundPkg)
                        )
                    )
                }
                sl.startsWith("launch ") && sl.length > 7 -> {
                    val appName = s.substring(7).trim()
                    actions.add(
                        PlannedAction(
                            type = "OPEN_APP",
                            arg = appName,
                            summary = "Open app \"$appName\"",
                            requiresConfirmation = isSensitiveAction("OPEN_APP", appName, foregroundPkg)
                        )
                    )
                }
                sl.startsWith("tap ") && sl.length > 4 -> {
                    val label = s.substring(4).trim().trim('"', '\'')
                    actions.add(
                        PlannedAction(
                            type = "TAP_TEXT",
                            arg = label,
                            summary = "Tap \"$label\"",
                            requiresConfirmation = isSensitiveAction("TAP_TEXT", label, foregroundPkg)
                        )
                    )
                }
                sl.startsWith("click ") && sl.length > 6 -> {
                    val label = s.substring(6).trim().trim('"', '\'')
                    actions.add(
                        PlannedAction(
                            type = "TAP_TEXT",
                            arg = label,
                            summary = "Tap \"$label\"",
                            requiresConfirmation = isSensitiveAction("TAP_TEXT", label, foregroundPkg)
                        )
                    )
                }
                sl.contains("scroll down") || sl == "down" -> {
                    actions.add(PlannedAction("SCROLL", "down", "Scroll down", false))
                }
                sl.contains("scroll up") || sl == "up" -> {
                    actions.add(PlannedAction("SCROLL", "up", "Scroll up", false))
                }
                sl.contains("scroll left") -> {
                    actions.add(PlannedAction("SCROLL", "left", "Scroll left", false))
                }
                sl.contains("scroll right") -> {
                    actions.add(PlannedAction("SCROLL", "right", "Scroll right", false))
                }
                sl.startsWith("type ") && sl.length > 5 -> {
                    val text = s.substring(5).trim()
                    actions.add(
                        PlannedAction(
                            type = "TYPE",
                            arg = text,
                            summary = "Type \"$text\"",
                            requiresConfirmation = isSensitiveAction("TYPE", text, foregroundPkg)
                        )
                    )
                }
                sl == "go back" || sl == "back" || sl == "press back" -> {
                    actions.add(PlannedAction("BACK", "", "Press Back", false))
                }
                sl == "go home" || sl == "home" -> {
                    actions.add(PlannedAction("HOME", "", "Go Home", false))
                }
                sl == "recents" || sl == "recent apps" -> {
                    actions.add(PlannedAction("RECENTS", "", "Open Recents", false))
                }
                sl.contains("mute") -> {
                    actions.add(PlannedAction("VOLUME", "0", "Mute media volume (0%)", false))
                }
                sl.contains("volume") -> {
                    val pct = Regex("(\\d{1,3})").find(sl)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
                    if (pct != null) {
                        actions.add(PlannedAction("VOLUME", pct.toString(), "Set volume to $pct%", false))
                    }
                }
                sl.contains("flashlight") || sl.contains("torch") -> {
                    actions.add(PlannedAction("TORCH", "toggle", "Toggle Flashlight", false))
                }
            }
        }
        return if (actions.isNotEmpty() && !lower.contains("explain") && !lower.contains("translate")) {
            actions
        } else {
            emptyList()
        }
    }

    private fun isSensitiveAction(type: String, arg: String, foregroundPkg: String): Boolean {
        val pkgLower = foregroundPkg.lowercase(Locale.US)
        val argLower = arg.lowercase(Locale.US)
        val sensitiveApp = pkgLower == "com.android.vending" ||
            pkgLower == "com.android.settings" ||
            pkgLower.contains("bank") ||
            pkgLower.contains("wallet") ||
            pkgLower.contains("pay") ||
            pkgLower.contains("packageinstaller")
        val sensitiveKeyword = listOf(
            "pay", "buy", "purchase", "checkout", "delete", "uninstall",
            "remove", "erase", "reset", "transfer", "send", "confirm order"
        ).any { argLower.contains(it) }
        return (sensitiveApp && (type == "TAP_TEXT" || type == "TYPE")) || sensitiveKeyword
    }

    private fun buildInstantOfflineResponse(
        prompt: String,
        ocrText: String,
        uiNodes: List<String>,
        foregroundPkg: String
    ): String {
        val lower = prompt.lowercase(Locale.US)
        val cleanOcr = ocrText.trim()

        if (cleanOcr.isBlank() && uiNodes.isEmpty()) {
            return buildString {
                append("Instant Offline Mode active (no .task LLM loaded yet).\n")
                append("• Tap \"Read Screen\" or \"Crop & Explain\" to scan text offline with bundled ML Kit OCR.\n")
                append("• Try direct commands: \"open YouTube\", \"scroll down\", \"tap Search\", \"volume 40%\", or \"go back\".\n")
                append("• For full conversational AI & translation, import or download a compact .task model in Settings -> Offline AI.")
            }
        }

        val lines = cleanOcr.lines().map { it.trim() }.filter { it.isNotBlank() }
        val words = cleanOcr.split(Regex("\\s+")).filter { it.isNotBlank() }
        val urls = Regex("https?://\\S+|www\\.\\S+").findAll(cleanOcr).map { it.value }.distinct().toList()
        val emails = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}").findAll(cleanOcr).map { it.value }.distinct().toList()
        val numbers = Regex("\\b\\d[\\d,.:/%-]{2,}\\b").findAll(cleanOcr).map { it.value }.distinct().take(6).toList()

        return when {
            lower.contains("extract") || lower.contains("link") || lower.contains("email") || lower.contains("number") -> {
                buildString {
                    append("Offline OCR Extraction (${words.size} words):\n")
                    if (urls.isNotEmpty()) append("• Links: ${urls.joinToString(", ")}\n")
                    if (emails.isNotEmpty()) append("• Emails: ${emails.joinToString(", ")}\n")
                    if (numbers.isNotEmpty()) append("• Numbers/Values: ${numbers.joinToString(", ")}\n")
                    if (urls.isEmpty() && emails.isEmpty() && numbers.isEmpty()) {
                        append("• Key lines:\n")
                        lines.take(6).forEach { append("  - $it\n") }
                    }
                }.trim()
            }
            lower.contains("translate") -> {
                buildString {
                    append("Captured Text (Offline OCR · ${words.size} words):\n")
                    append(lines.take(8).joinToString("\n"))
                    append("\n\nTip: Import a local Qwen2.5/Gemma .task model in Settings -> Offline AI for full offline neural translation into any language.")
                }
            }
            lower.contains("summarize") || lower.contains("explain") || lower.contains("read") -> {
                val preview = lines.take(6).joinToString("\n• ")
                buildString {
                    append("Offline Screen Snapshot")
                    if (foregroundPkg.isNotBlank()) append(" (${foregroundPkg.substringAfterLast('.')})")
                    append(" · ${words.size} words")
                    if (uiNodes.isNotEmpty()) append(" · ${uiNodes.size} controls")
                    append(":\n")
                    if (preview.isNotBlank()) {
                        append("• $preview")
                    } else {
                        append("• Visible controls: ${uiNodes.take(8).joinToString(", ")}")
                    }
                    append("\n\n(Load a local .task model in Settings -> Offline AI for deeper reasoning & Q&A.)")
                }
            }
            else -> {
                val queryTerms = lower.split(Regex("\\W+")).filter { it.length >= 3 }
                val matchedLines = lines.filter { line ->
                    val ll = line.lowercase(Locale.US)
                    queryTerms.any { term -> ll.contains(term) }
                }.take(5)
                buildString {
                    if (matchedLines.isNotEmpty()) {
                        append("Matching on-screen lines:\n")
                        matchedLines.forEach { append("• $it\n") }
                    } else {
                        append("On-screen text (${words.size} words):\n")
                        lines.take(5).forEach { append("• $it\n") }
                    }
                    append("\nImport a .task LLM in Settings -> Offline AI for full conversational answers.")
                }.trim()
            }
        }
    }

    companion object {
        const val KEY_BACKEND = "ai_agent_backend"
        const val KEY_AUTO_UNLOAD_MIN = "ai_agent_auto_unload_min"
        const val BACKEND_AUTO = "auto"
        const val BACKEND_CPU = "cpu"
        const val DEFAULT_BACKEND = "auto"
        const val DEFAULT_AUTO_UNLOAD_MIN = 5
    }
}
