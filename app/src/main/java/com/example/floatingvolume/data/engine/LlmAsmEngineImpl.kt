package com.example.floatingvolume.data.engine

import android.util.Log
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Direct JNI bridge to libllm_asm_jni.so (hand-written ARM64 NEON assembly + C++17 GGUF runner).
 * Package name MUST remain "com.example.floatingvolume.data.engine" to match compiled JNI symbol names 1:1.
 */
class LlmAsmEngineImpl : Closeable {

    val engineName: String = "ARM64 NEON GGUF"

    @Volatile
    var backendLabel: String = "ARM64 NEON"
        private set

    @Volatile
    var loadedContextWindow: Int = 0
        private set

    private val nativeHandle = AtomicLong(0L)
    private val closed = AtomicBoolean(false)

    interface NativeTokenCallback {
        fun onToken(token: String)
    }

    private external fun nativeLoadModel(modelPath: String, nCtx: Int, nThreads: Int): Long
    private external fun nativeGetLastError(handlePtr: Long): String
    private external fun nativeGetQuantLabel(handlePtr: Long): String
    private external fun nativeGetDiagnostics(handlePtr: Long): String
    private external fun nativeGenerate(
        handlePtr: Long,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        callback: NativeTokenCallback
    ): Int
    private external fun nativeGenerateChat(
        handlePtr: Long,
        systemPrompt: String,
        roles: Array<String>,
        contents: Array<String>,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        callback: NativeTokenCallback
    ): Int
    private external fun nativeCancel(handlePtr: Long)
    private external fun nativeFreeModel(handlePtr: Long)

    fun isLoaded(): Boolean = nativeHandle.get() != 0L

    fun loadModelBlocking(modelFile: File, nCtx: Int, nThreads: Int): Result<Unit> {
        return runCatching {
            require(nativeLibLoaded) { "libllm_asm_jni.so could not load on this device ABI." }
            require(modelFile.exists() && modelFile.length() > 64L) {
                "GGUF model file is missing or incomplete: ${modelFile.name}"
            }
            closeActiveHandle()
            closed.set(false)
            val ptr = nativeLoadModel(modelFile.absolutePath, nCtx, nThreads)
            check(ptr != 0L) { "Native ARM64 GGUF handle allocation failed." }
            val err = nativeGetLastError(ptr)
            if (err.isNotBlank()) {
                nativeFreeModel(ptr)
                error(err)
            }
            val quant = nativeGetQuantLabel(ptr).ifBlank { "GGUF" }
            backendLabel = "ARM64 NEON $quant"
            loadedContextWindow = nCtx
            nativeHandle.set(ptr)
        }
    }

    fun generateChatBlocking(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 768,
        temperature: Float = 0.45f,
        topP: Float = 0.90f,
        onToken: (String) -> Unit
    ): Int {
        val ptr = nativeHandle.get()
        if (ptr == 0L) {
            onToken("No GGUF model is loaded in ARM64 NEON runtime.")
            return -1
        }
        val roles = history.map { it.first }.toTypedArray()
        val contents = history.map { it.second }.toTypedArray()
        return nativeGenerateChat(
            ptr,
            systemPrompt,
            roles,
            contents,
            maxTokens.coerceIn(64, 4096),
            temperature.coerceIn(0.05f, 1.50f),
            topP.coerceIn(0.40f, 1.00f),
            object : NativeTokenCallback {
                override fun onToken(token: String) {
                    onToken(token)
                }
            }
        )
    }

    fun getNativeDiagnostics(): String {
        val ptr = nativeHandle.get()
        if (ptr == 0L) return "Standby (no GGUF weights mapped)"
        return runCatching { nativeGetDiagnostics(ptr) }
            .getOrElse { "Diagnostics unavailable: ${it.message}" }
    }

    fun cancelGeneration() {
        val ptr = nativeHandle.get()
        if (ptr != 0L) {
            nativeCancel(ptr)
        }
    }

    private fun closeActiveHandle() {
        val ptr = nativeHandle.getAndSet(0L)
        loadedContextWindow = 0
        if (ptr != 0L) {
            nativeCancel(ptr)
            nativeFreeModel(ptr)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            closeActiveHandle()
        }
    }

    companion object {
        private const val TAG = "LlmAsmEngineImpl"

        val nativeLibLoaded: Boolean = try {
            System.loadLibrary("llm_asm_jni")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load libllm_asm_jni.so", t)
            false
        }
    }
}
