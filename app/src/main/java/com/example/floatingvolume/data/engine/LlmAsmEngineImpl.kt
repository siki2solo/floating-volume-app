package com.example.floatingvolume.data.engine

import android.graphics.Bitmap
import android.util.Log
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Direct JNI bridge to libllm_asm_jni.so (llama.cpp + libmtmd ARM64 NEON multimodal runner).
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

    @Volatile
    var visionEnabled: Boolean = false
        private set

    private val nativeHandle = AtomicLong(0L)
    private val closed = AtomicBoolean(false)

    interface NativeTokenCallback {
        fun onToken(token: String)
    }

    private external fun nativeLoadModel(modelPath: String, mmprojPath: String, nCtx: Int, nThreads: Int): Long
    private external fun nativeHasVision(handlePtr: Long): Boolean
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
    private external fun nativeGenerateMultimodal(
        handlePtr: Long,
        systemPrompt: String,
        roles: Array<String>,
        contents: Array<String>,
        imageRgb: ByteArray?,
        imageWidth: Int,
        imageHeight: Int,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        callback: NativeTokenCallback
    ): Int
    private external fun nativeCancel(handlePtr: Long)
    private external fun nativeFreeModel(handlePtr: Long)

    fun isLoaded(): Boolean = nativeHandle.get() != 0L

    fun hasVisionSupport(): Boolean = isLoaded() && visionEnabled

    fun loadModelBlocking(
        modelFile: File,
        mmprojFile: File? = null,
        nCtx: Int,
        nThreads: Int
    ): Result<Unit> {
        return runCatching {
            require(nativeLibLoaded) { "libllm_asm_jni.so could not load on this device ABI." }
            require(modelFile.exists() && modelFile.length() > 64L) {
                "GGUF model file is missing or incomplete: ${modelFile.name}"
            }
            closeActiveHandle()
            closed.set(false)
            val mmprojPath = mmprojFile
                ?.takeIf { it.exists() && it.length() > 64L }
                ?.absolutePath
                .orEmpty()
            val ptr = nativeLoadModel(modelFile.absolutePath, mmprojPath, nCtx, nThreads)
            check(ptr != 0L) { "Native ARM64 GGUF handle allocation failed." }
            val err = nativeGetLastError(ptr)
            if (err.isNotBlank()) {
                nativeFreeModel(ptr)
                error(err)
            }
            val quant = nativeGetQuantLabel(ptr).ifBlank { "GGUF" }
            val hasVis = runCatching { nativeHasVision(ptr) }.getOrDefault(false)
            visionEnabled = hasVis
            backendLabel = if (hasVis) "ARM64 NEON $quant + Vision" else "ARM64 NEON $quant"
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
        imageRgb: ByteArray? = null,
        imageWidth: Int = 0,
        imageHeight: Int = 0,
        onToken: (String) -> Unit
    ): Int {
        val ptr = nativeHandle.get()
        if (ptr == 0L) {
            onToken("No GGUF model is loaded in ARM64 NEON runtime.")
            return -1
        }
        val roles = history.map { it.first }.toTypedArray()
        val contents = history.map { it.second }.toTypedArray()
        val cb = object : NativeTokenCallback {
            override fun onToken(token: String) {
                onToken(token)
            }
        }
        val useVision = imageRgb != null && imageWidth > 0 && imageHeight > 0 && visionEnabled
        return if (useVision) {
            nativeGenerateMultimodal(
                ptr,
                systemPrompt,
                roles,
                contents,
                imageRgb,
                imageWidth,
                imageHeight,
                maxTokens.coerceIn(64, 4096),
                temperature.coerceIn(0.05f, 1.50f),
                topP.coerceIn(0.40f, 1.00f),
                cb
            )
        } else {
            nativeGenerateChat(
                ptr,
                systemPrompt,
                roles,
                contents,
                maxTokens.coerceIn(64, 4096),
                temperature.coerceIn(0.05f, 1.50f),
                topP.coerceIn(0.40f, 1.00f),
                cb
            )
        }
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
        visionEnabled = false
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

        fun bitmapToRgbBytes(bitmap: Bitmap, maxEdge: Int = 672): Triple<ByteArray, Int, Int>? {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
            var scaled: Bitmap? = null
            return try {
                val srcW = bitmap.width
                val srcH = bitmap.height
                val longest = max(srcW, srcH)
                val work = if (longest > maxEdge) {
                    val scale = maxEdge.toFloat() / longest.toFloat()
                    val dstW = (srcW * scale).roundToInt().coerceAtLeast(16)
                    val dstH = (srcH * scale).roundToInt().coerceAtLeast(16)
                    Bitmap.createScaledBitmap(bitmap, dstW, dstH, true).also { scaled = it }
                } else {
                    bitmap
                }
                val w = work.width
                val h = work.height
                val argb = IntArray(w * h)
                work.getPixels(argb, 0, w, 0, 0, w, h)
                val rgb = ByteArray(w * h * 3)
                var j = 0
                for (i in argb.indices) {
                    val px = argb[i]
                    rgb[j++] = ((px shr 16) and 0xFF).toByte()
                    rgb[j++] = ((px shr 8) and 0xFF).toByte()
                    rgb[j++] = (px and 0xFF).toByte()
                }
                Triple(rgb, w, h)
            } catch (t: Throwable) {
                Log.w(TAG, "bitmapToRgbBytes failed", t)
                null
            } finally {
                val tmp = scaled
                if (tmp != null && tmp != bitmap && !tmp.isRecycled) {
                    runCatching { tmp.recycle() }
                }
            }
        }
    }
}
