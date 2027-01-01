package com.example.floatingvolume.data.engine

import android.graphics.Bitmap
import android.util.Log
import com.example.floatingvolume.LogScrubber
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

    @Volatile
    var kvPrecisionLabel: String = "F16"
        private set

    private val nativeHandle = AtomicLong(0L)
    private val closed = AtomicBoolean(false)

    interface NativeTokenCallback {
        fun onToken(token: String)
    }

    private external fun nativeLoadModel(modelPath: String, mmprojPath: String, nCtx: Int, nThreads: Int): Long
    private external fun nativeLoadModelEx(
        modelPath: String,
        mmprojPath: String,
        nCtx: Int,
        nThreads: Int,
        kvPrecision: Int
    ): Long
    private external fun nativeLoadModelStudioEx(
        modelPath: String,
        mmprojPath: String,
        nCtx: Int,
        nThreads: Int,
        kvPrecision: Int,
        flashAttn: Boolean,
        loadMode: Int,
        nBatch: Int,
        nUbatch: Int,
        minP: Float,
        seed: Int,
        chatTemplateOverride: String,
        loraPath: String,
        draftPath: String,
        corePinMode: Int
    ): Long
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
    private external fun nativeGenerateMultimodalEx(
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
        topK: Int,
        presencePenalty: Float,
        repeatPenalty: Float,
        callback: NativeTokenCallback
    ): Int
    private external fun nativeCancel(handlePtr: Long)
    private external fun nativeFreeModel(handlePtr: Long)

    fun isLoaded(): Boolean = nativeHandle.get() != 0L

    fun hasVisionSupport(): Boolean = isLoaded() && visionEnabled

    private val handleLock = java.util.concurrent.locks.ReentrantReadWriteLock()

    fun loadModelBlocking(
        modelFile: File,
        mmprojFile: File? = null,
        nCtx: Int,
        nThreads: Int,
        kvPrecision: Int = 0
    ): Result<Unit> {
        return runCatching {
            require(nativeLibLoaded) { "libllm_asm_jni.so could not load on this device ABI." }
            require(modelFile.exists() && modelFile.length() > 64L) {
                "GGUF model file is missing or incomplete: ${modelFile.name}"
            }
            closed.set(false)
            val mmprojPath = mmprojFile
                ?.takeIf { it.exists() && it.length() > 64L }
                ?.absolutePath
                .orEmpty()
            val studio = activeStudioProfile
            val ptr = if (studio != null) {
                val loadModeInt = when (studio.loadMode) {
                    com.example.floatingvolume.ModelLoadMode.MMAP -> 0
                    com.example.floatingvolume.ModelLoadMode.MLOCK -> 1
                    com.example.floatingvolume.ModelLoadMode.STANDARD -> 2
                }
                val pinInt = when (studio.corePinMode) {
                    com.example.floatingvolume.CorePinMode.AUTO -> 0
                    com.example.floatingvolume.CorePinMode.EFFICIENCY -> 1
                    com.example.floatingvolume.CorePinMode.PERFORMANCE -> 2
                }
                nativeLoadModelStudioEx(
                    modelFile.absolutePath,
                    mmprojPath,
                    nCtx,
                    nThreads,
                    kvPrecision,
                    studio.flashAttention,
                    loadModeInt,
                    studio.nBatch,
                    studio.nUbatch,
                    studio.minP,
                    studio.seed,
                    studio.chatTemplateMode.id,
                    studio.loraAdapterPath,
                    studio.draftModelPath,
                    pinInt
                )
            } else {
                nativeLoadModelEx(modelFile.absolutePath, mmprojPath, nCtx, nThreads, kvPrecision)
            }
            check(ptr != 0L) { "Native ARM64 GGUF handle allocation failed." }
            val err = nativeGetLastError(ptr)
            if (err.isNotBlank()) {
                nativeFreeModel(ptr)
                error(err)
            }
            val quant = nativeGetQuantLabel(ptr).ifBlank { "GGUF" }
            val hasVis = runCatching { nativeHasVision(ptr) }.getOrDefault(false)
            visionEnabled = hasVis
            kvPrecisionLabel = when (kvPrecision) {
                1 -> "Q8_0"
                2 -> "Q4_0"
                else -> "F16"
            }
            backendLabel = if (hasVis) {
                "llama.cpp NEON $quant + Vision (KV $kvPrecisionLabel)"
            } else {
                "llama.cpp NEON $quant (KV $kvPrecisionLabel)"
            }
            val prevPtr: Long
            handleLock.writeLock().lock()
            try {
                prevPtr = nativeHandle.getAndSet(ptr)
                loadedContextWindow = nCtx
                visionEnabled = hasVis
            } finally {
                handleLock.writeLock().unlock()
            }
            if (prevPtr != 0L) {
                nativeCancel(prevPtr)
                nativeFreeModel(prevPtr)
            }
        }
    }

    fun generateChatBlocking(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 768,
        temperature: Float = 0.70f,
        topP: Float = 0.80f,
        topK: Int = 20,
        presencePenalty: Float = 0.0f,
        repeatPenalty: Float = 1.00f,
        imageRgb: ByteArray? = null,
        imageWidth: Int = 0,
        imageHeight: Int = 0,
        onToken: (String) -> Unit
    ): Int {
        handleLock.readLock().lock()
        try {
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
            return nativeGenerateMultimodalEx(
                ptr,
                systemPrompt,
                roles,
                contents,
                if (useVision) imageRgb else null,
                if (useVision) imageWidth else 0,
                if (useVision) imageHeight else 0,
                maxTokens.coerceIn(64, 4096),
                temperature.coerceIn(0.05f, 1.50f),
                topP.coerceIn(0.30f, 1.00f),
                topK.coerceIn(1, 128),
                presencePenalty.coerceIn(0.0f, 2.0f),
                repeatPenalty.coerceIn(0.80f, 1.50f),
                cb
            )
        } finally {
            handleLock.readLock().unlock()
        }
    }

    fun getNativeDiagnostics(): String {
        handleLock.readLock().lock()
        return try {
            val ptr = nativeHandle.get()
            if (ptr == 0L) "Standby (no GGUF weights mapped)"
            else runCatching { nativeGetDiagnostics(ptr) }
                .getOrElse { "Diagnostics unavailable: ${it.message}" }
        } finally {
            handleLock.readLock().unlock()
        }
    }

    fun cancelGeneration() {
        handleLock.readLock().lock()
        try {
            val ptr = nativeHandle.get()
            if (ptr != 0L) {
                nativeCancel(ptr)
            }
        } finally {
            handleLock.readLock().unlock()
        }
    }

    private fun closeActiveHandle() {
        val ptr: Long
        handleLock.writeLock().lock()
        try {
            ptr = nativeHandle.getAndSet(0L)
            loadedContextWindow = 0
            visionEnabled = false
        } finally {
            handleLock.writeLock().unlock()
        }
        if (ptr != 0L) {
            nativeCancel(ptr)
            nativeFreeModel(ptr)
        }
    }

    @Volatile
    private var activeStudioProfile: com.example.floatingvolume.ModelStudioProfile? = null

    fun applyStudioProfile(profile: com.example.floatingvolume.ModelStudioProfile) {
        activeStudioProfile = profile
        kvPrecisionLabel = when (profile.kvCachePrecision) {
            com.example.floatingvolume.KvCachePrecision.F16 -> "F16"
            com.example.floatingvolume.KvCachePrecision.Q8_0 -> "Q8_0"
            com.example.floatingvolume.KvCachePrecision.Q4_0 -> "Q4_0"
        }
    }

    fun runtimeCapabilitySummary(): String {
        val s = activeStudioProfile
        val fa = if (s?.flashAttention != false) "FA" else "no-FA"
        val kv = kvPrecisionLabel
        val mode = s?.loadMode?.id ?: "mmap"
        return "llama.cpp NEON (guarded JNI+) · KV $kv · $fa · $mode"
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
            Log.e(TAG, LogScrubber.scrub("Failed to load libllm_asm_jni.so: ${t.javaClass.simpleName}"))
            false
        }

        fun bitmapToRgbBytes(bitmap: Bitmap, maxEdge: Int = 560): Triple<ByteArray, Int, Int>? {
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
                Log.w(TAG, LogScrubber.scrub("bitmapToRgbBytes failed: ${t.javaClass.simpleName}"))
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
