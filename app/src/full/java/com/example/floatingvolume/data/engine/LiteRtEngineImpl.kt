package com.example.floatingvolume.data.engine

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.example.floatingvolume.LogScrubber
import com.example.floatingvolume.ModelProfileRegistry
import com.example.floatingvolume.ThinkingBudgetMode
import com.example.floatingvolume.VisionTokenBudget
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Google AI Edge LiteRT-LM 0.19.1 inference runner for .litertlm chat/multimodal bundles
 * (Gemma 4 E2B / E4B, Liquid LFM3-1.7B, FunctionGemma 270M).
 *
 * Mandatory runtime invariants:
 * 1. Dedicated single-thread executor for all Engine & Conversation lifecycle operations.
 * 2. Always forces audioBackend = Backend.CPU() even when text/vision run on Backend.GPU().
 * 3. AUTO delegate mode silently falls back from GPU to CPU if GPU init fails OR emits 0 tokens in 3s.
 * 4. Calls conversation.cancelProcess() before close() with an AtomicBoolean double-close guard.
 * 5. LFM3-1.7B guards: recreates Engine on new conversation (issue #3165), auto-resets Engine on
 *    context overflow ("Task failed with state: 7"), passes repetition_penalty = 1.1, Thinking ON.
 * 6. Native LiteRT ThinkingConfig(enableThinking, thinkingTokenBudget) — never manually injects <|think|>.
 */
class LiteRtEngineImpl(private val appContext: Context) : Closeable {

    private val engineExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LiteRtSingleThread").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var activeConversation: Conversation? = null

    @Volatile
    private var loadedModelFile: File? = null

    @Volatile
    private var loadedMaxTokens: Int = 2048

    @Volatile
    private var loadedSupportsVision: Boolean = false

    @Volatile
    private var loadedSupportsAudio: Boolean = false

    @Volatile
    private var loadedIsLfm3: Boolean = false

    @Volatile
    private var requestedDelegate: String = ModelProfileRegistry.DELEGATE_AUTO

    @Volatile
    private var activeBackendIsGpu: Boolean = false

    @Volatile
    private var activeConversationSessionKey: String? = null

    @Volatile
    var backendLabel: String = "LiteRT-LM 0.19.1"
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

    fun isLoaded(): Boolean = engine != null && loadedModelFile != null

    fun hasVisionSupport(): Boolean = isLoaded() && visionEnabled

    fun hasAudioSupport(): Boolean = isLoaded() && audioEnabled

    fun loadModelBlocking(
        modelFile: File,
        nCtx: Int,
        delegateMode: String,
        supportsVision: Boolean,
        supportsAudio: Boolean,
        isLfm3: Boolean
    ): Result<Unit> {
        return runOnEngineThread {
            runCatching {
                require(modelFile.exists() && modelFile.length() > 1024L) {
                    "LiteRT-LM model file missing or incomplete: ${modelFile.name}"
                }
                closeInternal()
                closed.set(false)
                loadedModelFile = modelFile
                loadedMaxTokens = nCtx.coerceIn(512, 4096)
                loadedSupportsVision = supportsVision
                loadedSupportsAudio = supportsAudio
                loadedIsLfm3 = isLfm3
                requestedDelegate = delegateMode
                activeConversationSessionKey = null

                val tryGpuFirst = delegateMode == ModelProfileRegistry.DELEGATE_GPU ||
                    delegateMode == ModelProfileRegistry.DELEGATE_AUTO

                if (tryGpuFirst) {
                    val gpuRes = runCatching {
                        initializeEngineInternal(
                            modelFile = modelFile,
                            nCtx = loadedMaxTokens,
                            useGpu = true,
                            enableVision = supportsVision,
                            enableAudio = supportsAudio
                        )
                    }
                    if (gpuRes.isSuccess) {
                        activeBackendIsGpu = true
                        visionEnabled = supportsVision
                        audioEnabled = supportsAudio
                        loadedContextWindow = loadedMaxTokens
                        backendLabel = buildBackendLabel(useGpu = true)
                        return@runCatching
                    }
                    Log.w(TAG, LogScrubber.scrub("LiteRT GPU init failed (${gpuRes.exceptionOrNull()?.javaClass?.simpleName ?: "error"}); checking fallback"))
                    if (delegateMode == ModelProfileRegistry.DELEGATE_GPU) {
                        throw gpuRes.exceptionOrNull() ?: IllegalStateException("LiteRT GPU backend failed.")
                    }
                }

                // CPU execution (or AUTO silent fallback from GPU)
                initializeEngineInternal(
                    modelFile = modelFile,
                    nCtx = loadedMaxTokens,
                    useGpu = false,
                    enableVision = supportsVision,
                    enableAudio = supportsAudio
                )
                activeBackendIsGpu = false
                visionEnabled = supportsVision
                audioEnabled = supportsAudio
                loadedContextWindow = loadedMaxTokens
                backendLabel = buildBackendLabel(useGpu = false)
            }
        }
    }

    /**
     * Resets conversation state cleanly.
     * For LFM3-1.7B, destroys and recreates the entire LiteRT-LM Engine to clear
     * short-convolution carry-over state (LiteRT-LM issue #3165).
     */
    fun resetConversationBlocking() {
        runOnEngineThread {
            closeConversationInternal()
            activeConversationSessionKey = null
            if (loadedIsLfm3 && loadedModelFile != null) {
                recreateEngineInternal(useGpu = activeBackendIsGpu)
            }
        }
    }

    fun generateChatBlocking(
        sessionKey: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        thinkingMode: ThinkingBudgetMode,
        visionBudget: VisionTokenBudget,
        imageBitmap: Bitmap?,
        audioWavBytes: ByteArray?,
        onThoughtChunk: (String) -> Unit,
        onAnswerChunk: (String) -> Unit
    ): Result<String> {
        return runOnEngineThread {
            val modelFile = loadedModelFile
                ?: return@runOnEngineThread Result.failure(IllegalStateException("No LiteRT-LM model loaded."))

            // LFM3-1.7B guard: starting a new conversation MUST recreate the Engine (issue #3165)
            val isNewSession = activeConversationSessionKey != null && activeConversationSessionKey != sessionKey
            if (loadedIsLfm3 && isNewSession) {
                Log.i(TAG, "LFM3-1.7B new conversation detected: recreating Engine to clear short-conv state (#3165)")
                recreateEngineInternal(useGpu = activeBackendIsGpu)
            }
            activeConversationSessionKey = sessionKey

            val attempt = executeTurnInternal(
                systemPrompt = systemPrompt,
                history = history,
                maxTokens = maxTokens,
                temperature = temperature,
                topP = topP,
                topK = topK,
                repeatPenalty = repeatPenalty,
                thinkingMode = thinkingMode,
                visionBudget = visionBudget,
                imageBitmap = imageBitmap,
                audioWavBytes = audioWavBytes,
                onThoughtChunk = onThoughtChunk,
                onAnswerChunk = onAnswerChunk
            )

            // Guard 1: AUTO GPU -> CPU 3-second zero-token silent fallback
            if (attempt.shouldFallbackToCpu && requestedDelegate == ModelProfileRegistry.DELEGATE_AUTO && activeBackendIsGpu) {
                Log.w(TAG, "LiteRT GPU stalled or failed (0 tokens in 3s); silently falling back to CPU backend")
                recreateEngineInternal(useGpu = false)
                activeBackendIsGpu = false
                backendLabel = buildBackendLabel(useGpu = false) + " (CPU fallback)"
                val retryCpu = executeTurnInternal(
                    systemPrompt = systemPrompt,
                    history = history,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    topP = topP,
                    topK = topK,
                    repeatPenalty = repeatPenalty,
                    thinkingMode = thinkingMode,
                    visionBudget = visionBudget,
                    imageBitmap = imageBitmap,
                    audioWavBytes = audioWavBytes,
                    onThoughtChunk = onThoughtChunk,
                    onAnswerChunk = onAnswerChunk
                )
                return@runOnEngineThread retryCpu.toResult()
            }

            // Guard 2: LFM3-1.7B context overflow ("Task failed with state: 7") auto-reset & retry
            if (attempt.isState7Overflow) {
                Log.w(TAG, "LiteRT context overflow (Task failed with state: 7) — auto-resetting Engine & retrying latest turn")
                recreateEngineInternal(useGpu = activeBackendIsGpu)
                val trimmedHistory = history.takeLast(2)
                val retryClean = executeTurnInternal(
                    systemPrompt = systemPrompt,
                    history = trimmedHistory,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    topP = topP,
                    topK = topK,
                    repeatPenalty = repeatPenalty,
                    thinkingMode = thinkingMode,
                    visionBudget = visionBudget,
                    imageBitmap = imageBitmap,
                    audioWavBytes = audioWavBytes,
                    onThoughtChunk = onThoughtChunk,
                    onAnswerChunk = onAnswerChunk
                )
                return@runOnEngineThread retryClean.toResult()
            }

            attempt.toResult()
        }
    }

    fun cancelGeneration() {
        val conv = activeConversation
        if (conv != null) {
            runCatching { conv.cancelProcess() }
        }
    }

    fun getDiagnostics(): String {
        val f = loadedModelFile ?: return "Standby (no .litertlm loaded)"
        return buildString {
            appendLine("Engine: Google AI Edge LiteRT-LM 0.19.1")
            appendLine("Model: ${f.name} | Ctx: $loadedContextWindow")
            appendLine("Delegate: $requestedDelegate (active=${if (activeBackendIsGpu) "GPU" else "CPU"}, audio=CPU forced)")
            appendLine("Vision=${visionEnabled} | NativeAudio=${audioEnabled} | LFM3Guard=${loadedIsLfm3}")
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runOnEngineThread { closeInternal() }
        }
    }

    private data class TurnOutcome(
        val text: String = "",
        val error: Throwable? = null,
        val shouldFallbackToCpu: Boolean = false,
        val isState7Overflow: Boolean = false
    ) {
        fun toResult(): Result<String> {
            return if (error == null) Result.success(text) else Result.failure(error)
        }
    }

    private fun executeTurnInternal(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        thinkingMode: ThinkingBudgetMode,
        visionBudget: VisionTokenBudget,
        imageBitmap: Bitmap?,
        audioWavBytes: ByteArray?,
        onThoughtChunk: (String) -> Unit,
        onAnswerChunk: (String) -> Unit
    ): TurnOutcome {
        val eng = engine ?: return TurnOutcome(error = IllegalStateException("LiteRT Engine not initialized."))
        // Always close any prior conversation safely before building a clean configured session
        closeConversationInternal()

        val promptHistoryText = if (history.size > 1) {
            buildString {
                if (systemPrompt.isNotBlank()) {
                    append(systemPrompt.trim()).append("\n\n")
                }
                append("Recent conversation context:\n")
                history.dropLast(1).takeLast(6).forEach { (role, body) ->
                    val tag = if (role == "assistant" || role == "model") "Assistant" else "User"
                    append(tag).append(": ").append(body.take(420)).append("\n")
                }
            }.trim()
        } else {
            systemPrompt.trim()
        }

        val lastUserText = history.lastOrNull { it.first == "user" }?.second?.trim()
            ?: history.lastOrNull()?.second?.trim()
            ?: "Hello"

        val convConfig = buildConversationConfigCompat(
            systemPrompt = promptHistoryText,
            temperature = temperature,
            topP = topP,
            topK = topK,
            repeatPenalty = repeatPenalty,
            maxOutputTokens = maxTokens,
            thinkingMode = thinkingMode
        )

        val conv = try {
            eng.createConversation(convConfig)
        } catch (t: Throwable) {
            val msg = t.message.orEmpty()
            return TurnOutcome(
                error = t,
                shouldFallbackToCpu = activeBackendIsGpu,
                isState7Overflow = msg.contains("state: 7", ignoreCase = true)
            )
        }
        activeConversation = conv

        val contentParts = mutableListOf<Content>()
        // Skip vision overhead on text-only turns; resize according to VisionTokenBudget (140/280/560)
        if (imageBitmap != null && !imageBitmap.isRecycled && visionEnabled) {
            val pngBytes = encodeBitmapForVisionBudget(imageBitmap, visionBudget)
            if (pngBytes != null && pngBytes.isNotEmpty()) {
                contentParts.add(Content.ImageBytes(pngBytes))
            }
        }
        // Skip audio overhead on text-only turns; audio adapter is forced to Backend.CPU()
        if (audioWavBytes != null && audioWavBytes.isNotEmpty() && audioEnabled) {
            contentParts.add(Content.AudioBytes(audioWavBytes))
        }
        contentParts.add(Content.Text(lastUserText))

        val userMessage = Message.user(Contents.of(contentParts))
        val answerSb = StringBuilder()
        val thoughtSb = StringBuilder()
        val tokenCount = AtomicInteger(0)
        val firstTokenLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)

        try {
            conv.sendMessageAsync(
                userMessage,
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        val thought = extractThoughtChannel(message)
                        val text = message.toString()
                        if (thought.isNotEmpty()) {
                            tokenCount.incrementAndGet()
                            firstTokenLatch.countDown()
                            thoughtSb.append(thought)
                            onThoughtChunk(thought)
                        }
                        if (text.isNotEmpty()) {
                            tokenCount.incrementAndGet()
                            firstTokenLatch.countDown()
                            answerSb.append(text)
                            onAnswerChunk(text)
                        }
                    }

                    override fun onDone() {
                        firstTokenLatch.countDown()
                        doneLatch.countDown()
                    }

                    override fun onError(throwable: Throwable) {
                        errorRef.set(throwable)
                        firstTokenLatch.countDown()
                        doneLatch.countDown()
                    }
                }
            )

            // 3-second zero-token GPU stall watchdog
            if (activeBackendIsGpu && requestedDelegate == ModelProfileRegistry.DELEGATE_AUTO) {
                val gotFirst = firstTokenLatch.await(3_000L, TimeUnit.MILLISECONDS)
                if (!gotFirst && tokenCount.get() == 0 && errorRef.get() == null) {
                    runCatching { conv.cancelProcess() }
                    closeConversationInternal()
                    return TurnOutcome(
                        error = IllegalStateException("GPU emitted 0 tokens within 3s"),
                        shouldFallbackToCpu = true
                    )
                }
            }

            val completed = doneLatch.await(180L, TimeUnit.SECONDS)
            if (!completed && errorRef.get() == null) {
                runCatching { conv.cancelProcess() }
                errorRef.set(IllegalStateException("LiteRT generation timed out after 180s"))
            }
        } catch (t: Throwable) {
            errorRef.set(t)
        } finally {
            // Always clean up conversation (cancelProcess poisons Conversation instance)
            closeConversationInternal()
        }

        val err = errorRef.get()
        if (err != null) {
            val msg = err.message.orEmpty()
            return TurnOutcome(
                error = err,
                shouldFallbackToCpu = activeBackendIsGpu && tokenCount.get() == 0,
                isState7Overflow = msg.contains("state: 7", ignoreCase = true) ||
                    msg.contains("context", ignoreCase = true) && loadedIsLfm3
            )
        }

        val fullOut = if (thoughtSb.isNotEmpty() && !answerSb.contains("<think>")) {
            "<think>${thoughtSb.toString().trim()}</think>\n${answerSb.toString().trim()}"
        } else {
            answerSb.toString()
        }
        return TurnOutcome(text = fullOut)
    }

    private fun initializeEngineInternal(
        modelFile: File,
        nCtx: Int,
        useGpu: Boolean,
        enableVision: Boolean,
        enableAudio: Boolean
    ) {
        val textBackend = if (useGpu) Backend.GPU() else Backend.CPU()
        val visBackend = if (enableVision) (if (useGpu) Backend.GPU() else Backend.CPU()) else null
        // Mandatory fix: ALWAYS force audioBackend to Backend.CPU() even when text/vision run on GPU
        val audBackend = if (enableAudio) Backend.CPU() else null
        val cacheDir = File(appContext.cacheDir, "litert_cache").apply { if (!exists()) mkdirs() }.absolutePath

        val config = EngineConfig(
            modelPath = modelFile.absolutePath,
            backend = textBackend,
            visionBackend = visBackend,
            audioBackend = audBackend,
            maxNumTokens = nCtx,
            cacheDir = cacheDir
        )
        val eng = Engine(config)
        eng.initialize()
        engine = eng
    }

    private fun recreateEngineInternal(useGpu: Boolean) {
        val f = loadedModelFile ?: return
        closeConversationInternal()
        runCatching { engine?.close() }
        engine = null
        initializeEngineInternal(
            modelFile = f,
            nCtx = loadedMaxTokens,
            useGpu = useGpu,
            enableVision = loadedSupportsVision,
            enableAudio = loadedSupportsAudio
        )
    }

    private fun closeConversationInternal() {
        val conv = activeConversation
        activeConversation = null
        if (conv != null) {
            runCatching { conv.cancelProcess() }
            runCatching { conv.close() }
        }
    }

    private fun closeInternal() {
        closeConversationInternal()
        val eng = engine
        engine = null
        loadedModelFile = null
        loadedContextWindow = 0
        visionEnabled = false
        audioEnabled = false
        activeConversationSessionKey = null
        if (eng != null) {
            runCatching { eng.close() }
        }
    }

    private fun buildBackendLabel(useGpu: Boolean): String {
        val accel = if (useGpu) "GPU" else "CPU"
        val audioTag = if (loadedSupportsAudio) " · Audio=CPU" else ""
        val lfmTag = if (loadedIsLfm3) " · LFM3 Guard" else ""
        return "LiteRT 0.19.1 ($accel$audioTag$lfmTag)"
    }

    /**
     * Constructs ConversationConfig with native LiteRT ThinkingConfig(enableThinking, thinkingTokenBudget)
     * and SamplerConfig (topK, topP, temperature, plus repetitionPenalty when present in 0.19.1).
     */
    private fun buildConversationConfigCompat(
        systemPrompt: String,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        maxOutputTokens: Int,
        thinkingMode: ThinkingBudgetMode
    ): ConversationConfig {
        val sysContents = if (systemPrompt.isNotBlank()) Contents.of(systemPrompt) else null
        val sampler = buildSamplerConfigCompat(topK, topP, temperature, repeatPenalty)
        val enableThinking = thinkingMode != ThinkingBudgetMode.OFF
        val budget = thinkingMode.tokenBudget

        // Try instantiating native ThinkingConfig(enableThinking, thinkingTokenBudget) if exposed in 0.19.1
        val thinkingCfgObj = runCatching {
            val tcClass = Class.forName("com.google.ai.edge.litertlm.ThinkingConfig")
            val ctor2 = tcClass.constructors.firstOrNull { c ->
                val p = c.parameterTypes
                p.size >= 2 && (p[0] == Boolean::class.javaPrimitiveType || p[0] == Boolean::class.javaObjectType) &&
                    (p[1] == Int::class.javaPrimitiveType || p[1] == Int::class.javaObjectType)
            }
            if (ctor2 != null && ctor2.parameterTypes.size == 2) {
                ctor2.newInstance(enableThinking, budget)
            } else {
                val ctor1 = tcClass.constructors.firstOrNull { it.parameterTypes.size == 1 }
                ctor1?.newInstance(enableThinking)
            }
        }.getOrNull()

        if (thinkingCfgObj != null) {
            val builtViaThinking = runCatching {
                val ccClass = ConversationConfig::class.java
                val matchCtor = ccClass.constructors.firstOrNull { c ->
                    c.parameterTypes.any { it.name.endsWith("ThinkingConfig") }
                }
                if (matchCtor != null) {
                    val args = matchCtor.parameterTypes.map { pt ->
                        when {
                            pt == Contents::class.java -> sysContents
                            pt == SamplerConfig::class.java -> sampler
                            pt.name.endsWith("ThinkingConfig") -> thinkingCfgObj
                            pt == Int::class.javaPrimitiveType || pt == Int::class.javaObjectType -> maxOutputTokens
                            pt == List::class.java -> emptyList<Any>()
                            pt == Map::class.java -> emptyMap<String, Any>()
                            pt == Boolean::class.javaPrimitiveType || pt == Boolean::class.javaObjectType -> false
                            else -> null
                        }
                    }.toTypedArray()
                    matchCtor.newInstance(*args) as ConversationConfig
                } else null
            }.getOrNull()
            if (builtViaThinking != null) return builtViaThinking
        }

        return ConversationConfig(
            systemInstruction = sysContents,
            samplerConfig = sampler
        )
    }

    private fun buildSamplerConfigCompat(
        topK: Int,
        topP: Float,
        temperature: Float,
        repeatPenalty: Float
    ): SamplerConfig {
        // Attempt extended SamplerConfig constructor if repetitionPenalty parameter exists in 0.19.1
        val extended = runCatching {
            val scClass = SamplerConfig::class.java
            val ctor = scClass.constructors.firstOrNull { it.parameterTypes.size >= 4 && !it.isSynthetic }
            if (ctor != null) {
                val types = ctor.parameterTypes
                val args = arrayOfNulls<Any>(types.size)
                var doubleIdx = 0
                for (i in types.indices) {
                    val t = types[i]
                    args[i] = when {
                        t == Int::class.javaPrimitiveType || t == Int::class.javaObjectType -> {
                            if (i == 0) topK.coerceIn(1, 128) else 0
                        }
                        t == Double::class.javaPrimitiveType || t == Double::class.javaObjectType -> {
                            val v = when (doubleIdx++) {
                                0 -> topP.coerceIn(0.30f, 1.00f).toDouble()
                                1 -> temperature.coerceIn(0.01f, 1.50f).toDouble()
                                else -> repeatPenalty.coerceIn(0.80f, 1.50f).toDouble()
                            }
                            v
                        }
                        t == Float::class.javaPrimitiveType || t == Float::class.javaObjectType -> {
                            val v = when (doubleIdx++) {
                                0 -> topP.coerceIn(0.30f, 1.00f)
                                1 -> temperature.coerceIn(0.01f, 1.50f)
                                else -> repeatPenalty.coerceIn(0.80f, 1.50f)
                            }
                            v
                        }
                        else -> null
                    }
                }
                ctor.newInstance(*args) as? SamplerConfig
            } else null
        }.getOrNull()

        return extended ?: SamplerConfig(
            topK = topK.coerceIn(1, 128),
            topP = topP.coerceIn(0.30f, 1.00f).toDouble(),
            temperature = temperature.coerceIn(0.01f, 1.50f).toDouble()
        )
    }

    private fun extractThoughtChannel(message: Message): String {
        return runCatching {
            val getter = message.javaClass.methods.firstOrNull {
                it.name == "getChannels" && it.parameterTypes.isEmpty()
            }
            val map = getter?.invoke(message) as? Map<*, *>
            map?.get("thought")?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun encodeBitmapForVisionBudget(bitmap: Bitmap, budget: VisionTokenBudget): ByteArray? {
        var scaled: Bitmap? = null
        return try {
            val maxEdge = budget.maxEdgePx
            val longest = max(bitmap.width, bitmap.height)
            val work = if (longest > maxEdge) {
                val scale = maxEdge.toFloat() / longest.toFloat()
                val dstW = (bitmap.width * scale).roundToInt().coerceAtLeast(32)
                val dstH = (bitmap.height * scale).roundToInt().coerceAtLeast(32)
                Bitmap.createScaledBitmap(bitmap, dstW, dstH, true).also { scaled = it }
            } else {
                bitmap
            }
            ByteArrayOutputStream().use { out ->
                work.compress(Bitmap.CompressFormat.PNG, 92, out)
                out.toByteArray()
            }
        } catch (t: Throwable) {
            Log.w(TAG, LogScrubber.scrub("encodeBitmapForVisionBudget failed: ${t.javaClass.simpleName}"))
            null
        } finally {
            val tmp = scaled
            if (tmp != null && tmp != bitmap && !tmp.isRecycled) {
                runCatching { tmp.recycle() }
            }
        }
    }

    private fun <T> runOnEngineThread(block: () -> T): T {
        val future: Future<T> = engineExecutor.submit<T>(block)
        return future.get()
    }

    @Volatile
    private var studioDelegateHint: String = ModelProfileRegistry.DELEGATE_AUTO

    @Volatile
    private var studioYnnpackExperimental: Boolean = false

    @Volatile
    private var studioGpuOomCapMb: Int = 2048

    fun applyStudioProfile(profile: com.example.floatingvolume.ModelStudioProfile) {
        studioDelegateHint = profile.delegateMode.id
        studioYnnpackExperimental = profile.ynnpackExperimental
        studioGpuOomCapMb = profile.gpuOomSafetyCapMb
        requestedDelegate = when (profile.delegateMode) {
            com.example.floatingvolume.StudioDelegateMode.CPU -> ModelProfileRegistry.DELEGATE_CPU
            com.example.floatingvolume.StudioDelegateMode.GPU -> ModelProfileRegistry.DELEGATE_GPU
            com.example.floatingvolume.StudioDelegateMode.NPU, com.example.floatingvolume.StudioDelegateMode.AUTO -> ModelProfileRegistry.DELEGATE_AUTO
        }
    }

    fun runtimeCapabilitySummary(): String =
        "LiteRT-LM 0.19.1 (pinned) · GPU/CPU 3s fallback · YNNPACK=${if (studioYnnpackExperimental) "guarded" else "off"} · OOM cap=${studioGpuOomCapMb}MB"

    companion object {
        private const val TAG = "LiteRtEngineImpl"
    }
}
