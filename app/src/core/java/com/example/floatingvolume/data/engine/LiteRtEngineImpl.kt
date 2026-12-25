package com.example.floatingvolume.data.engine

import android.content.Context
import android.graphics.Bitmap
import com.example.floatingvolume.ThinkingBudgetMode
import com.example.floatingvolume.VisionTokenBudget
import java.io.Closeable
import java.io.File

/**
 * Core Edition stub for LiteRtEngineImpl.
 * Excludes com.google.ai.edge.litertlm (~21.64 MiB) so Core APK stays lightweight.
 */
class LiteRtEngineImpl(@Suppress("UNUSED_PARAMETER") private val appContext: Context) : Closeable {

    @Volatile
    var backendLabel: String = "Core Edition (LiteRT Omitted)"
        private set

    @Volatile
    var visionEnabled: Boolean = false
        private set

    @Volatile
    var audioEnabled: Boolean = false
        private set

    @Volatile
    var loadedContextWindow: Int = 0
        private set

    fun isLoaded(): Boolean = false

    fun hasVisionSupport(): Boolean = false

    fun hasAudioSupport(): Boolean = false

    fun loadModelBlocking(
        @Suppress("UNUSED_PARAMETER") modelFile: File,
        @Suppress("UNUSED_PARAMETER") nCtx: Int,
        @Suppress("UNUSED_PARAMETER") delegateMode: String,
        @Suppress("UNUSED_PARAMETER") supportsVision: Boolean,
        @Suppress("UNUSED_PARAMETER") supportsAudio: Boolean,
        @Suppress("UNUSED_PARAMETER") isLfm3: Boolean
    ): Result<Unit> {
        return Result.failure(UnsupportedOperationException(CORE_LITERT_MSG))
    }

    fun resetConversationBlocking() {}

    fun generateChatBlocking(
        @Suppress("UNUSED_PARAMETER") sessionKey: String,
        @Suppress("UNUSED_PARAMETER") systemPrompt: String,
        @Suppress("UNUSED_PARAMETER") history: List<Pair<String, String>>,
        @Suppress("UNUSED_PARAMETER") maxTokens: Int,
        @Suppress("UNUSED_PARAMETER") temperature: Float,
        @Suppress("UNUSED_PARAMETER") topP: Float,
        @Suppress("UNUSED_PARAMETER") topK: Int,
        @Suppress("UNUSED_PARAMETER") repeatPenalty: Float,
        @Suppress("UNUSED_PARAMETER") thinkingMode: ThinkingBudgetMode,
        @Suppress("UNUSED_PARAMETER") visionBudget: VisionTokenBudget,
        @Suppress("UNUSED_PARAMETER") imageBitmap: Bitmap?,
        @Suppress("UNUSED_PARAMETER") audioWavBytes: ByteArray?,
        @Suppress("UNUSED_PARAMETER") onThoughtChunk: (String) -> Unit,
        @Suppress("UNUSED_PARAMETER") onAnswerChunk: (String) -> Unit
    ): Result<String> {
        return Result.failure(UnsupportedOperationException(CORE_LITERT_MSG))
    }

    fun cancelGeneration() {}

    fun getDiagnostics(): String =
        "Core Edition: LiteRT-LM (21.6 MiB) is omitted to keep APK size compact."

    fun applyStudioProfile(@Suppress("UNUSED_PARAMETER") profile: com.example.floatingvolume.ModelStudioProfile) {}

    fun runtimeCapabilitySummary(): String =
        "Core Edition · LiteRT-LM omitted"

    override fun close() {}

    companion object {
        private const val CORE_LITERT_MSG =
            "LiteRT-LM models require the Full AI Edition APK. Install Full Edition to run Gemma 4 or LFM3 offline."
    }
}
