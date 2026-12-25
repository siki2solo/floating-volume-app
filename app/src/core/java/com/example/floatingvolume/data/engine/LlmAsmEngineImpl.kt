package com.example.floatingvolume.data.engine

import android.graphics.Bitmap
import java.io.Closeable
import java.io.File

/**
 * Core Edition stub for LlmAsmEngineImpl.
 * Excludes native libllm_asm_jni.so so Core APK stays lightweight (~4-8 MiB).
 */
class LlmAsmEngineImpl : Closeable {

    val engineName: String = "Core Edition (No Local LLM)"

    @Volatile
    var backendLabel: String = "Core Edition"
        private set

    @Volatile
    var loadedContextWindow: Int = 0
        private set

    @Volatile
    var visionEnabled: Boolean = false
        private set

    @Volatile
    var kvPrecisionLabel: String = "Disabled"
        private set

    interface NativeTokenCallback {
        fun onToken(token: String)
    }

    fun isLoaded(): Boolean = false

    fun hasVisionSupport(): Boolean = false

    fun loadModelBlocking(
        @Suppress("UNUSED_PARAMETER") modelFile: File,
        @Suppress("UNUSED_PARAMETER") mmprojFile: File? = null,
        @Suppress("UNUSED_PARAMETER") nCtx: Int,
        @Suppress("UNUSED_PARAMETER") nThreads: Int,
        @Suppress("UNUSED_PARAMETER") kvPrecision: Int = 0
    ): Result<Unit> {
        return Result.failure(UnsupportedOperationException(CORE_AI_UNAVAILABLE_MSG))
    }

    fun generateChatBlocking(
        @Suppress("UNUSED_PARAMETER") systemPrompt: String,
        @Suppress("UNUSED_PARAMETER") history: List<Pair<String, String>>,
        @Suppress("UNUSED_PARAMETER") maxTokens: Int = 768,
        @Suppress("UNUSED_PARAMETER") temperature: Float = 0.70f,
        @Suppress("UNUSED_PARAMETER") topP: Float = 0.80f,
        @Suppress("UNUSED_PARAMETER") topK: Int = 20,
        @Suppress("UNUSED_PARAMETER") presencePenalty: Float = 0.0f,
        @Suppress("UNUSED_PARAMETER") repeatPenalty: Float = 1.00f,
        @Suppress("UNUSED_PARAMETER") imageRgb: ByteArray? = null,
        @Suppress("UNUSED_PARAMETER") imageWidth: Int = 0,
        @Suppress("UNUSED_PARAMETER") imageHeight: Int = 0,
        onToken: (String) -> Unit
    ): Int {
        onToken(CORE_AI_UNAVAILABLE_MSG)
        return -1
    }

    fun getNativeDiagnostics(): String =
        "Core Edition: native libllm_asm_jni.so is omitted to keep APK size small."

    fun cancelGeneration() {}

    fun applyStudioProfile(@Suppress("UNUSED_PARAMETER") profile: com.example.floatingvolume.ModelStudioProfile) {}

    fun runtimeCapabilitySummary(): String =
        "Core Edition · Native llama.cpp JNI omitted"

    override fun close() {}

    companion object {
        const val nativeLibLoaded: Boolean = false
        private const val CORE_AI_UNAVAILABLE_MSG =
            "Offline GGUF AI models require the Full AI Edition APK. Core Edition includes volume controls, presets, EQ, timers, and widgets without heavy AI libraries."

        fun bitmapToRgbBytes(
            @Suppress("UNUSED_PARAMETER") bitmap: Bitmap,
            @Suppress("UNUSED_PARAMETER") maxEdge: Int = 560
        ): Triple<ByteArray, Int, Int>? = null
    }
}
