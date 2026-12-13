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
 * Deprecated in v5.5: thin compatibility facade delegating 100% of inference,
 * DIZZY_ERROR state, and Skip Thinking directly to AsmModelOrchestrator.
 */
@Deprecated("v5.5: Use AsmModelOrchestrator directly.")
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun isModelLoadedInRam(): Boolean = orchestrator.isModelLoaded()

    fun isVisionCapable(): Boolean = orchestrator.hasVisionSupport()

    fun isDizzyEvictedOrOom(): Boolean = orchestrator.isDizzyEvictedOrOom()

    fun getStatusBadgeText(): String {
        val snap = orchestrator.getSnapshot()
        val engTag = when (snap.activeEngineRoute) {
            EngineRoute.LITERT_CHAT -> "LiteRT"
            EngineRoute.LLAMACPP_GGUF -> "GGUF"
            else -> "Local"
        }
        return when {
            orchestrator.isDizzyEvictedOrOom() -> "Model Evicted · Tap Reload"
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
                    mainHandler.post { onResult(visionText.text.trim()) }
                }
                .addOnFailureListener {
                    mainHandler.post { onResult("") }
                }
        } catch (_: Exception) {
            mainHandler.post { onResult("") }
        }
    }

    fun requestSkipThinking() {
        orchestrator.requestSkipThinking()
    }

    fun cancelGeneration() {
        orchestrator.cancelGeneration()
    }

    fun unloadModel() {
        orchestrator.unloadModelAsync("Unloaded via compatibility facade")
    }

    fun destroy() {
        try { ocrRecognizer.close() } catch (_: Exception) {}
    }

    /**
     * Pure delegating shim to AsmModelOrchestrator — zero duplicate executors or prompt loops.
     */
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
        if (!orchestrator.isModelLoaded()) {
            val fallback = if (screenOcrText.isNotBlank()) {
                "No local LLM loaded. Offline OCR preview:\n${screenOcrText.take(600)}"
            } else {
                "No local LLM loaded yet. Load a model in the Models tab or use instant Tier-0 commands like 'volume 40'."
            }
            mainHandler.post {
                onTokenChunk(fallback)
                onComplete(fallback, emptyList())
            }
            return
        }

        val ctxPrompt = buildString {
            if (foregroundPkg.isNotBlank()) appendLine("Foreground app: $foregroundPkg")
            if (screenOcrText.isNotBlank()) appendLine("Screen OCR:\n${screenOcrText.take(1400)}")
            if (uiNodes.isNotEmpty()) appendLine("Visible UI:\n${uiNodes.take(24).joinToString("\n")}")
            append(userPrompt.trim())
        }
        val sb = StringBuilder()
        orchestrator.generateChatAsync(
            sessionKey = orchestrator.getSharedSessionId() ?: "legacy_shim",
            systemPrompt = "You are Ferrite, a fast offline Android AI assistant. Be concise and accurate.",
            history = listOf("user" to ctxPrompt),
            maxTokens = 384,
            temperature = 0.70f,
            topP = 0.90f,
            topK = 40,
            presencePenalty = 0.0f,
            repeatPenalty = 1.05f,
            thinkingMode = ThinkingBudgetMode.OFF,
            visionBudget = VisionTokenBudget.BALANCED_280,
            imageBitmap = attachedBitmap?.takeIf { !it.isRecycled && orchestrator.hasVisionSupport() },
            onToken = { piece, _ ->
                sb.append(piece)
                val snap = sb.toString()
                mainHandler.post { onTokenChunk(snap) }
            },
            onComplete = { fullRaw, _ ->
                val out = fullRaw.trim().ifBlank { sb.toString().trim() }
                mainHandler.post { onComplete(out, emptyList()) }
            },
            onError = { errMsg ->
                mainHandler.post { onComplete("Local inference error: $errMsg", emptyList()) }
            }
        )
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
