package com.example.floatingvolume

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.example.floatingvolume.data.engine.LlmAsmEngineImpl
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class AsmRuntimeStatus {
    IDLE,
    LOADING,
    READY,
    GENERATING,
    ERROR
}

data class AsmRuntimeSnapshot(
    val status: AsmRuntimeStatus = AsmRuntimeStatus.IDLE,
    val activeModelId: String? = null,
    val activeModelName: String? = null,
    val activeFileName: String? = null,
    val activeMmprojFileName: String? = null,
    val hasVision: Boolean = false,
    val backendLabel: String = "Standby · ARM64 NEON",
    val ramUsedMb: Int = 64,
    val ramCeilingMb: Int = 1200,
    val freeOsRamMb: Int = 0,
    val effectiveContext: Int = 1536,
    val threadCount: Int = 4,
    val tokensPerSec: Float = 0f,
    val lastError: String? = null
)

data class ParsedThinkingReply(
    val thinking: String?,
    val answer: String
)

/**
 * Process-wide singleton orchestrating the ARM64 NEON GGUF engine.
 * Shared between MainActivity (in-app Chat & Models tabs) and FloatingVolumeService (AI Search Orb)
 * so GGUF weights are never double-mapped into RAM.
 */
class AsmModelOrchestrator private constructor(private val appContext: Context) {

    interface StateListener {
        fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot)
    }

    private val engine = LlmAsmEngineImpl()
    private val slotLock = ReentrantLock()
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<StateListener>()

    @Volatile
    private var configuredContext: Int = 1536

    @Volatile
    private var configuredThreads: Int = 4

    @Volatile
    private var lastAutoFitSummary: String = "standby"

    @Volatile
    private var snapshot: AsmRuntimeSnapshot = AsmRuntimeSnapshot(
        freeOsRamMb = readAvailableRamMb(),
        effectiveContext = 1536,
        threadCount = 4
    )

    fun getSnapshot(): AsmRuntimeSnapshot = snapshot.copy(freeOsRamMb = readAvailableRamMb())

    fun addListener(listener: StateListener) {
        listeners.addIfAbsent(listener)
        mainHandler.post { listener.onRuntimeStateChanged(getSnapshot()) }
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
    }

    fun updateTuning(contextWindow: Int, threadCount: Int) {
        configuredContext = contextWindow.coerceIn(512, 4096)
        configuredThreads = threadCount.coerceIn(1, 8)
        publish(snapshot.copy(effectiveContext = configuredContext, threadCount = configuredThreads))
    }

    fun isModelLoaded(): Boolean = engine.isLoaded() && snapshot.activeFileName != null

    fun hasVisionSupport(): Boolean = engine.hasVisionSupport()

    fun loadModelAsync(
        spec: LocalModelManager.ModelPreset,
        modelFile: File,
        mmprojFile: File? = null,
        onDone: ((Result<Unit>) -> Unit)? = null
    ) {
        worker.execute {
            val res = loadModelBlocking(spec, modelFile, mmprojFile)
            if (onDone != null) {
                mainHandler.post { onDone(res) }
            }
        }
    }

    fun loadModelBlocking(
        spec: LocalModelManager.ModelPreset,
        modelFile: File,
        mmprojFile: File? = null
    ): Result<Unit> {
        return slotLock.withLock {
            val availMb = readAvailableRamMb()
            if (availMb in 1..420) {
                val msg = "Low OS free RAM (${availMb} MB available). Close background apps and retry."
                publish(snapshot.copy(status = AsmRuntimeStatus.ERROR, freeOsRamMb = availMb, lastError = msg))
                return@withLock Result.failure(IllegalStateException(msg))
            }

            val resolvedMmproj = (mmprojFile ?: LocalModelManager(appContext).getMmprojFile(spec))
                ?.takeIf { it.exists() && it.length() > 64L }
            val requiredRamMb = 64 + spec.estimatedRamMb + if (resolvedMmproj != null) 140 else 0
            val ceilingMb = maxOf(1200, requiredRamMb + 128)
            val (effectiveCtx, fitTag) = computeAutoFitContext(spec, availMb)
            lastAutoFitSummary = "${effectiveCtx} ctx ($fitTag, osFree=${availMb}MB)"

            publish(
                snapshot.copy(
                    status = AsmRuntimeStatus.LOADING,
                    activeModelId = spec.id,
                    activeModelName = spec.title,
                    activeFileName = modelFile.name,
                    activeMmprojFileName = resolvedMmproj?.name,
                    hasVision = false,
                    backendLabel = if (resolvedMmproj != null) {
                        "Mapping GGUF + Vision (${effectiveCtx} ctx)..."
                    } else {
                        "Mapping GGUF (${effectiveCtx} ctx)..."
                    },
                    ramCeilingMb = ceilingMb,
                    freeOsRamMb = availMb,
                    effectiveContext = effectiveCtx,
                    threadCount = configuredThreads,
                    lastError = null
                )
            )

            val result = engine.loadModelBlocking(modelFile, resolvedMmproj, effectiveCtx, configuredThreads)
            result.fold(
                onSuccess = {
                    val ctxLabel = if (fitTag.startsWith("auto")) "${effectiveCtx} ctx (auto)" else "${effectiveCtx} ctx"
                    val visOk = engine.hasVisionSupport()
                    publish(
                        snapshot.copy(
                            status = AsmRuntimeStatus.READY,
                            activeModelId = spec.id,
                            activeModelName = spec.title,
                            activeFileName = modelFile.name,
                            activeMmprojFileName = if (visOk) resolvedMmproj?.name else null,
                            hasVision = visOk,
                            backendLabel = "${engine.backendLabel} · $ctxLabel",
                            ramUsedMb = requiredRamMb.coerceAtMost(ceilingMb),
                            ramCeilingMb = ceilingMb,
                            freeOsRamMb = readAvailableRamMb(),
                            effectiveContext = effectiveCtx,
                            threadCount = configuredThreads,
                            tokensPerSec = 0f,
                            lastError = null
                        )
                    )
                },
                onFailure = { err ->
                    lastAutoFitSummary = "load failed"
                    publish(
                        snapshot.copy(
                            status = AsmRuntimeStatus.ERROR,
                            activeModelId = null,
                            activeModelName = null,
                            activeFileName = null,
                            activeMmprojFileName = null,
                            hasVision = false,
                            backendLabel = "Standby · ARM64 NEON",
                            ramUsedMb = 64,
                            freeOsRamMb = readAvailableRamMb(),
                            tokensPerSec = 0f,
                            lastError = err.message ?: "Failed to map GGUF weights."
                        )
                    )
                }
            )
            result
        }
    }

    fun generateChatAsync(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 768,
        temperature: Float = 0.45f,
        topP: Float = 0.90f,
        imageBitmap: Bitmap? = null,
        onToken: (String, Float) -> Unit,
        onComplete: (String, Float) -> Unit,
        onError: (String) -> Unit
    ) {
        worker.execute {
            val result = generateChatBlocking(
                systemPrompt = systemPrompt,
                history = history,
                maxTokens = maxTokens,
                temperature = temperature,
                topP = topP,
                imageBitmap = imageBitmap
            ) { tok, tps ->
                mainHandler.post { onToken(tok, tps) }
            }
            result.fold(
                onSuccess = { (fullText, finalTps) ->
                    mainHandler.post { onComplete(fullText, finalTps) }
                },
                onFailure = { err ->
                    mainHandler.post { onError(err.message ?: "ARM64 NEON generation failed.") }
                }
            )
        }
    }

    fun generateChatBlocking(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 768,
        temperature: Float = 0.45f,
        topP: Float = 0.90f,
        imageBitmap: Bitmap? = null,
        onToken: ((String, Float) -> Unit)? = null
    ): Result<Pair<String, Float>> {
        return slotLock.withLock {
            if (!engine.isLoaded()) {
                return@withLock Result.failure(IllegalStateException("No GGUF model loaded. Open the Models tab to load one."))
            }
            val rgbTriple = if (imageBitmap != null && !imageBitmap.isRecycled && engine.hasVisionSupport()) {
                LlmAsmEngineImpl.bitmapToRgbBytes(imageBitmap, 672)
            } else {
                null
            }
            val sb = StringBuilder()
            var firstTokenNs = 0L
            var decodeCount = 0
            var currentTps = 0f
            publish(snapshot.copy(status = AsmRuntimeStatus.GENERATING, tokensPerSec = 0f, lastError = null))
            try {
                engine.generateChatBlocking(
                    systemPrompt = systemPrompt,
                    history = history,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    topP = topP,
                    imageRgb = rgbTriple?.first,
                    imageWidth = rgbTriple?.second ?: 0,
                    imageHeight = rgbTriple?.third ?: 0
                ) { piece ->
                    val now = System.nanoTime()
                    if (firstTokenNs == 0L) firstTokenNs = now
                    decodeCount++
                    if (decodeCount >= 2) {
                        val elapsedSec = ((now - firstTokenNs) / 1_000_000_000f).coerceAtLeast(0.08f)
                        currentTps = (decodeCount - 1) / elapsedSec
                    }
                    sb.append(piece)
                    onToken?.invoke(piece, currentTps)
                }
                publish(
                    snapshot.copy(
                        status = if (engine.isLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.IDLE,
                        tokensPerSec = currentTps,
                        freeOsRamMb = readAvailableRamMb()
                    )
                )
                Result.success(sb.toString() to currentTps)
            } catch (t: Throwable) {
                publish(
                    snapshot.copy(
                        status = if (engine.isLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.ERROR,
                        lastError = t.message
                    )
                )
                Result.failure(t)
            }
        }
    }

    fun cancelGeneration() {
        engine.cancelGeneration()
    }

    fun unloadModelAsync(reason: String? = null, onDone: (() -> Unit)? = null) {
        engine.cancelGeneration()
        worker.execute {
            unloadModelBlocking(reason)
            if (onDone != null) {
                mainHandler.post { onDone() }
            }
        }
    }

    fun unloadModelBlocking(reason: String? = null) {
        slotLock.withLock {
            engine.close()
            lastAutoFitSummary = "standby"
            publish(
                AsmRuntimeSnapshot(
                    status = AsmRuntimeStatus.IDLE,
                    activeModelId = null,
                    activeModelName = null,
                    activeFileName = null,
                    activeMmprojFileName = null,
                    hasVision = false,
                    backendLabel = "Standby · ARM64 NEON",
                    ramUsedMb = 64,
                    ramCeilingMb = 1200,
                    freeOsRamMb = readAvailableRamMb(),
                    effectiveContext = configuredContext,
                    threadCount = configuredThreads,
                    tokensPerSec = 0f,
                    lastError = reason
                )
            )
        }
    }

    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && engine.isLoaded()) {
            unloadModelAsync("Unloaded GGUF weights under Android memory pressure (level=$level)")
        }
    }

    fun buildDiagnosticsReport(): String {
        val snap = getSnapshot()
        val abi = Build.SUPPORTED_ABIS.joinToString(",")
        return buildString {
            appendLine("=== Floating Volume · ARM64 NEON GGUF Diagnostics ===")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: $abi | libllm_asm_jni loaded=${LlmAsmEngineImpl.nativeLibLoaded}")
            appendLine("Status: ${snap.status} | Active: ${snap.activeModelName ?: "None"} (${snap.activeFileName ?: "-"})")
            appendLine("Vision mmproj: ${snap.activeMmprojFileName ?: "None"} | hasVision=${snap.hasVision}")
            appendLine("Backend: ${snap.backendLabel} | Threads: ${snap.threadCount} | Auto-Fit: $lastAutoFitSummary")
            appendLine("RAM: ~${snap.ramUsedMb} MB est / Ceiling ${snap.ramCeilingMb} MB | OS Free: ${snap.freeOsRamMb} MB")
            if (!snap.lastError.isNullOrBlank()) {
                appendLine("Last Error: ${snap.lastError}")
            }
            appendLine("--- Native Engine ---")
            append(engine.getNativeDiagnostics())
        }
    }

    private fun computeAutoFitContext(spec: LocalModelManager.ModelPreset, availMb: Int): Pair<Int, String> {
        val requested = minOf(configuredContext, spec.contextWindow).coerceIn(512, 4096)
        if (spec.estimatedRamMb >= 2500) {
            return when {
                availMb <= 0 -> requested.coerceAtMost(1024) to "auto-default"
                availMb >= 4200 -> requested.coerceAtMost(2048) to "auto-high"
                availMb >= 2800 -> requested.coerceAtMost(1024) to "auto-mid"
                else -> 512 to "auto-tight"
            }
        }
        return if (availMb in 1..1100 && requested > 1024) {
            1024 to "auto-compact"
        } else {
            requested to "configured"
        }
    }

    fun readAvailableRamMb(): Int {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return 0
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            (info.availMem / (1024L * 1024L)).toInt().coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }
    }

    private fun publish(next: AsmRuntimeSnapshot) {
        snapshot = next
        mainHandler.post {
            for (listener in listeners) {
                listener.onRuntimeStateChanged(next)
            }
        }
    }

    companion object {
        @Volatile
        private var instance: AsmModelOrchestrator? = null

        fun getInstance(context: Context): AsmModelOrchestrator {
            return instance ?: synchronized(this) {
                instance ?: AsmModelOrchestrator(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Splits reasoning traces (<think>...</think> or Gemma 4 <|channel>thought...<channel|>)
         * from the final assistant answer so the UI can fold traces cleanly.
         */
        fun parseThinkingOutput(raw: String): ParsedThinkingReply {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ParsedThinkingReply(null, "")

            // Case 1: <think>...</think> (Qwen3 / DeepSeek style)
            val thinkStart = trimmed.indexOf("<think>")
            if (thinkStart >= 0) {
                val thinkEnd = trimmed.indexOf("</think>", thinkStart + 7)
                if (thinkEnd > thinkStart) {
                    val thought = trimmed.substring(thinkStart + 7, thinkEnd).trim()
                    val answer = (trimmed.substring(0, thinkStart) + trimmed.substring(thinkEnd + 8)).trim()
                    return ParsedThinkingReply(thought.ifBlank { null }, answer)
                } else {
                    val thought = trimmed.substring(thinkStart + 7).trim()
                    return ParsedThinkingReply(thought.ifBlank { null }, "")
                }
            }

            // Case 2: Gemma 4 <|channel>thought ... <channel|>
            val gemmaStart = trimmed.indexOf("<|channel>thought")
            if (gemmaStart >= 0) {
                val gemmaEnd = trimmed.indexOf("<channel|>", gemmaStart + 17)
                if (gemmaEnd > gemmaStart) {
                    val thought = trimmed.substring(gemmaStart + 17, gemmaEnd).trim()
                    val answer = (trimmed.substring(0, gemmaStart) + trimmed.substring(gemmaEnd + 10)).trim()
                    return ParsedThinkingReply(thought.ifBlank { null }, answer)
                } else {
                    val thought = trimmed.substring(gemmaStart + 17).trim()
                    return ParsedThinkingReply(thought.ifBlank { null }, "")
                }
            }

            return ParsedThinkingReply(null, trimmed)
        }
    }
}
