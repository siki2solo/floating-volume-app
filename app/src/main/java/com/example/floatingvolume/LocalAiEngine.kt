package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Floating AI Search Orb offline engine backed by the shared ARM64 NEON GGUF
 * AsmModelOrchestrator (zero MediaPipe SDK) + bundled offline ML Kit OCR.
 */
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

    private val orchestrator = AsmModelOrchestrator.getInstance(context)
    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelRequested = AtomicBoolean(false)
    private val ocrRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    @Volatile
    private var isGenerating: Boolean = false

    private var idleUnloadRunnable: Runnable? = null

    fun isModelLoadedInRam(): Boolean = orchestrator.isModelLoaded()

    fun isVisionCapable(): Boolean = orchestrator.hasVisionSupport()

    fun getStatusBadgeText(): String {
        val snap = orchestrator.getSnapshot()
        val engTag = when (snap.activeEngineRoute) {
            EngineRoute.LITERT_CHAT -> "LiteRT"
            EngineRoute.LLAMACPP_GGUF -> "GGUF"
            else -> "Local"
        }
        return when {
            orchestrator.isModelLoaded() && snap.hasNativeAudio -> "$engTag · Vision+Audio · ${snap.activeModelName ?: "Model"}"
            orchestrator.isModelLoaded() && snap.hasVision -> "$engTag · Vision · ${snap.activeModelName ?: "Model"}"
            orchestrator.isModelLoaded() -> "$engTag · ${snap.activeModelName ?: "Model"}"
            modelManager.hasActiveModelFile() -> "Local Model Ready (Idle)"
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
        orchestrator.cancelGeneration()
    }

    fun unloadModel() {
        cancelIdleUnload()
        orchestrator.unloadModelAsync("Unloaded from AI Search Orb")
    }

    fun destroy() {
        cancelRequested.set(true)
        cancelIdleUnload()
        try { ocrRecognizer.close() } catch (_: Exception) {}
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
        attachedBitmap: Bitmap? = null,
        onTokenChunk: (String) -> Unit,
        onComplete: (String, List<PlannedAction>) -> Unit
    ) {
        if (isGenerating) {
            mainHandler.post { onComplete("Still finishing the previous response…", emptyList()) }
            return
        }

        // 1. Direct instant phone automation commands for crisp zero-latency control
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

        // 2. Run on-device ARM64 NEON GGUF inference via shared AsmModelOrchestrator
        val modelPath = modelManager.getActiveModelPath()
        val modelFile = if (modelPath.isNotBlank()) File(modelPath) else null
        if (orchestrator.isModelLoaded() || (modelFile != null && modelFile.exists())) {
            isGenerating = true
            cancelRequested.set(false)
            cancelIdleUnload()

            inferenceExecutor.execute {
                try {
                    if (!orchestrator.isModelLoaded() && modelFile != null && modelFile.exists()) {
                        val preset = modelManager.findPresetForPath(modelFile.absolutePath)
                        val mmprojFile = modelManager.getMmprojFile(preset)
                        val loadRes = orchestrator.loadModelBlocking(preset, modelFile, mmprojFile)
                        if (loadRes.isFailure) {
                            isGenerating = false
                            val fallback = buildInstantOfflineResponse(userPrompt, screenOcrText, uiNodes, foregroundPkg)
                            val msg = "ARM64 NEON load notice (${loadRes.exceptionOrNull()?.message ?: "low RAM"}):\n\n$fallback"
                            mainHandler.post {
                                onTokenChunk(msg)
                                onComplete(msg, emptyList())
                            }
                            return@execute
                        }
                    }

                    val hasVision = orchestrator.hasVisionSupport() && attachedBitmap != null && !attachedBitmap.isRecycled
                    val systemPrompt = buildLocalLlmPrompt(
                        userPrompt = "",
                        screenOcrText = screenOcrText,
                        uiNodes = uiNodes,
                        foregroundPkg = foregroundPkg,
                        allowAutomation = allowAutomation,
                        hasAttachedImage = hasVision
                    )
                    val accumulated = StringBuilder()
                    val genRes = orchestrator.generateChatBlocking(
                        systemPrompt = systemPrompt,
                        history = listOf("user" to userPrompt.trim()),
                        maxTokens = 384,
                        imageBitmap = if (hasVision) attachedBitmap else null
                    ) { tokenPiece, _ ->
                        if (cancelRequested.get()) {
                            orchestrator.cancelGeneration()
                            return@generateChatBlocking
                        }
                        accumulated.append(tokenPiece)
                        val parsed = AsmModelOrchestrator.parseThinkingOutput(accumulated.toString())
                        val live = stripActionTagsForDisplay(parsed.answer.ifBlank { "Thinking..." })
                        mainHandler.post { onTokenChunk(live) }
                    }

                    isGenerating = false
                    scheduleIdleUnload()

                    genRes.fold(
                        onSuccess = { (rawOut, _) ->
                            val parsed = AsmModelOrchestrator.parseThinkingOutput(rawOut)
                            val cleanRaw = parsed.answer.ifBlank { rawOut.trim() }
                            val parsedActions = if (allowAutomation) {
                                parseActionTags(cleanRaw, foregroundPkg)
                            } else {
                                emptyList()
                            }
                            val displayText = stripActionTagsForDisplay(cleanRaw)
                                .ifBlank {
                                    if (parsedActions.isNotEmpty()) {
                                        "Executing ${parsedActions.size} on-device action(s)…"
                                    } else {
                                        "Done."
                                    }
                                }
                            mainHandler.post { onComplete(displayText, parsedActions) }
                        },
                        onFailure = { err ->
                            val fallback = buildInstantOfflineResponse(userPrompt, screenOcrText, uiNodes, foregroundPkg)
                            val msg = "ARM64 NEON fallback (${err.message ?: "interrupted"}):\n\n$fallback"
                            mainHandler.post {
                                onTokenChunk(msg)
                                onComplete(msg, emptyList())
                            }
                        }
                    )
                } catch (e: Exception) {
                    isGenerating = false
                    scheduleIdleUnload()
                    val fallback = buildInstantOfflineResponse(userPrompt, screenOcrText, uiNodes, foregroundPkg)
                    val msg = "ARM64 NEON fallback (${e.message ?: "runtime error"}):\n\n$fallback"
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

    private fun buildLocalLlmPrompt(
        userPrompt: String,
        screenOcrText: String,
        uiNodes: List<String>,
        foregroundPkg: String,
        allowAutomation: Boolean,
        hasAttachedImage: Boolean = false
    ): String {
        val sb = StringBuilder()
        sb.append("You are an offline on-device Android AI assistant. Be concise, accurate, and helpful.\n")
        if (hasAttachedImage) {
            sb.append("An image from the user's screen is attached natively to this request. Describe visual details accurately and combine with OCR text when helpful.\n")
        }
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
                append("Instant Offline Mode active (no .gguf model loaded yet).\n")
                append("• Tap \"Read Screen\" or \"Crop & Explain\" to scan text offline with bundled ML Kit OCR.\n")
                append("• Try direct commands: \"open YouTube\", \"scroll down\", \"tap Search\", \"volume 40%\", or \"go back\".\n")
                append("• For full ARM64 NEON conversational AI & translation, download or import a .gguf model in the Models tab.")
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
                    append("\n\nTip: Load a local Qwen3 or Gemma 4 .gguf model in the Models tab for full offline ARM64 NEON neural translation.")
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
                    append("\n\n(Load a local .gguf model in the Models tab for deeper ARM64 NEON reasoning & Q&A.)")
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
                    append("\nLoad a .gguf model in the Models tab for full ARM64 NEON conversational answers.")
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
