package com.example.floatingvolume

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.example.floatingvolume.data.engine.EmbeddingGemmaEngineImpl
import com.example.floatingvolume.data.engine.LiteRtEngineImpl
import com.example.floatingvolume.data.engine.LlmAsmEngineImpl
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class AsmRuntimeStatus {
    IDLE,
    LOADING,
    READY,
    GENERATING,
    ERROR
}

data class AsmBenchmarkResult(
    val modelId: String,
    val prefillTokPerSec: Float,
    val decodeTokPerSec: Float,
    val peakRamDeltaMb: Int,
    val timestampMs: Long
) {
    fun toCompactLabel(): String {
        return String.format(
            Locale.US,
            "Bench: %.1f prefill · %.1f dec tok/s · +%d MB",
            prefillTokPerSec,
            decodeTokPerSec,
            peakRamDeltaMb
        )
    }
}

data class AsmRuntimeSnapshot(
    val status: AsmRuntimeStatus = AsmRuntimeStatus.IDLE,
    val activeModelId: String? = null,
    val activeModelName: String? = null,
    val activeFileName: String? = null,
    val activeRoleTag: String? = null,
    val activeEngineRoute: EngineRoute? = null,
    val activeMmprojFileName: String? = null,
    val hasVision: Boolean = false,
    val hasNativeAudio: Boolean = false,
    val isDeltaNetLocked: Boolean = false,
    val isLfm3Active: Boolean = false,
    val embedderReady: Boolean = false,
    val activeEmbedderName: String? = null,
    val embedderHasVision: Boolean = false,
    val backendLabel: String = "Standby · Triple-Engine v6.0.1",
    val ramUsedMb: Int = 64,
    val ramCeilingMb: Int = 3968,
    val freeOsRamMb: Int = 0,
    val totalOsRamMb: Int = 0,
    val effectiveContext: Int = 2048,
    val estimatedUsedTokens: Int = 0,
    val threadCount: Int = 3,
    val tokensPerSec: Float = 0f,
    val workspaceProfile: String = ModelProfileRegistry.WORKSPACE_AUTO,
    val delegateMode: String = ModelProfileRegistry.DELEGATE_AUTO,
    val thermalMode: String = ModelProfileRegistry.THERMAL_BALANCED,
    val kvPrecision: String = ModelProfileRegistry.KV_F16,
    val lastError: String? = null
)

data class ParsedThinkingReply(
    val thinking: String?,
    val answer: String
)

/**
 * Process-wide v6.0.1 Triple-Engine singleton orchestrating:
 * 1. LiteRT-LM 0.19.1 (Gemma 4 E2B/E4B, Liquid LFM3-1.7B, FunctionGemma 270M)
 * 2. MediaPipe Tasks Retrieval UniversalEmbedder (Slot 2 EmbeddingGemma 2 isolated RAG slot)
 * 3. llama.cpp + libmtmd ARM64 NEON (Qwen3.5-0.8B + mmproj-F16, Qwen3.5-4B, BYOM GGUF)
 *
 * Shared across MainActivity (Chat & Models tabs) and FloatingVolumeService (Floating Agent Orb)
 * so model weights are never double-mapped into RAM.
 */
class AsmModelOrchestrator private constructor(private val appContext: Context) {

    interface StateListener {
        fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot)
    }

    private val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
    private val ggufEngine = LlmAsmEngineImpl()
    private val liteRtEngine = LiteRtEngineImpl(appContext)
    private val embeddingEngine = EmbeddingGemmaEngineImpl(appContext)
    val neuralVoiceFacade = NeuralVoiceFacade(appContext)
    val studioProfileStore = ModelStudioProfileStore(
        loadJson = { prefs.getString(ModelStudioProfileStore.PREF_STUDIO_PROFILES_JSON, "").orEmpty() },
        saveJson = { json -> prefs.edit().putString(ModelStudioProfileStore.PREF_STUDIO_PROFILES_JSON, json).apply() }
    )
    val libraryStore = LibraryStore(
        loadJson = { prefs.getString(LibraryStore.PREF_LIBRARY_INDEX_JSON, "").orEmpty() },
        saveJson = { json -> prefs.edit().putString(LibraryStore.PREF_LIBRARY_INDEX_JSON, json).apply() },
        isDuressActive = { AppLockManager.isDuressSessionActive() }
    )

    fun getSocTopology(): SocTopologyInfo = SocTopologyHelper.probe(appContext)

    fun getActiveStudioProfile(): ModelStudioProfile {
        val key = activeSpec?.id ?: activeSpec?.fileName ?: "default_studio"
        val soc = getSocTopology()
        return studioProfileStore.getProfile(key, soc.recommendedThreads)
    }

    fun saveStudioProfile(profile: ModelStudioProfile): ModelStudioProfile {
        val saved = studioProfileStore.saveProfile(profile)
        ggufEngine.applyStudioProfile(saved)
        liteRtEngine.applyStudioProfile(saved)
        return saved
    }

    fun getRuntimeCapabilitiesReadout(): String =
        "${liteRtEngine.runtimeCapabilitySummary()} | ${ggufEngine.runtimeCapabilitySummary()} | ${neuralVoiceFacade.statusSummary()}"

    private val slotLock = ReentrantLock()
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<StateListener>()
    private val skipThinkingFlag = AtomicBoolean(false)

    @Volatile
    private var activeRoute: EngineRoute? = null

    @Volatile
    private var activeSpec: LocalModelManager.ModelPreset? = null

    @Volatile
    private var configuredContext: Int = 2048

    @Volatile
    private var configuredThreads: Int = 3

    @Volatile
    private var workspaceProfile: String = resolveInitialWorkspaceProfile()

    @Volatile
    private var delegateMode: String = prefs.getString(
        ModelProfileRegistry.PREF_DELEGATE_MODE,
        ModelProfileRegistry.DELEGATE_AUTO
    ) ?: ModelProfileRegistry.DELEGATE_AUTO

    @Volatile
    private var thermalMode: String = prefs.getString(
        ModelProfileRegistry.PREF_THERMAL_MODE,
        ModelProfileRegistry.THERMAL_BALANCED
    ) ?: ModelProfileRegistry.THERMAL_BALANCED

    @Volatile
    private var kvPrecision: String = prefs.getString(
        ModelProfileRegistry.PREF_KV_PRECISION,
        ModelProfileRegistry.KV_F16
    ) ?: ModelProfileRegistry.KV_F16

    @Volatile
    private var lastAutoFitSummary: String = "standby"

    @Volatile
    private var sharedOrbSessionId: String? = null
    private val currentlyThinkingFlag = AtomicBoolean(false)
    private val evictedOrOomFlag = AtomicBoolean(false)
    private val embeddingExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EmbeddingGemma2Bg").apply { isDaemon = true }
    }

    @Volatile
    private var lastLoadedSpec: LocalModelManager.ModelPreset? = null

    @Volatile
    private var lastLoadedFile: File? = null

    @Volatile
    private var lastLoadedMmproj: File? = null

    @Volatile
    private var lastActivityElapsedMs: Long = 0L

    private val idleUnloadRunnable = Runnable {
        val unloadMins = LocalModelManager(appContext, prefs).getIdleAutoUnloadMinutes()
        if (isModelLoaded() && !currentlyThinkingFlag.get() &&
            LocalModelManager.shouldAutoUnload(lastActivityElapsedMs, android.os.SystemClock.elapsedRealtime(), unloadMins)
        ) {
            unloadModelAsync("Auto-unloaded after ${unloadMins}m idle to free RAM")
        }
    }

    private fun touchModelActivityAndScheduleIdleUnload() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        if (!isModelLoaded()) return
        lastActivityElapsedMs = android.os.SystemClock.elapsedRealtime()
        val unloadMins = LocalModelManager(appContext, prefs).getIdleAutoUnloadMinutes()
        if (unloadMins > 0) {
            mainHandler.postDelayed(idleUnloadRunnable, unloadMins * 60_000L + 250L)
        }
    }

    @Volatile
    private var snapshot: AsmRuntimeSnapshot = AsmRuntimeSnapshot(
        freeOsRamMb = readAvailableRamMb(),
        totalOsRamMb = readTotalRamMb(),
        effectiveContext = 2048,
        threadCount = 3,
        workspaceProfile = workspaceProfile,
        delegateMode = delegateMode,
        thermalMode = thermalMode,
        kvPrecision = kvPrecision
    )

    init {
        autoRestoreSavedEmbedderAsync()
    }

    private fun resolveInitialWorkspaceProfile(): String {
        val stored = prefs.getString(ModelProfileRegistry.PREF_WORKSPACE_PROFILE, null)
        if (!stored.isNullOrBlank()) return stored
        val detected = ModelProfileRegistry.detectDefaultWorkspaceProfile(readTotalRamMb(), readAvailableRamMb())
        prefs.edit().putString(ModelProfileRegistry.PREF_WORKSPACE_PROFILE, detected).apply()
        return detected
    }

    fun getSnapshot(): AsmRuntimeSnapshot = snapshot.copy(
        freeOsRamMb = readAvailableRamMb(),
        totalOsRamMb = readTotalRamMb(),
        embedderReady = embeddingEngine.isReady(),
        activeEmbedderName = embeddingEngine.activeModelName,
        embedderHasVision = embeddingEngine.supportsImageEmbedding
    )

    fun addListener(listener: StateListener) {
        listeners.addIfAbsent(listener)
        mainHandler.post { listener.onRuntimeStateChanged(getSnapshot()) }
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
    }

    fun getSharedSessionId(): String? = sharedOrbSessionId

    fun setSharedSessionId(sessionId: String?) {
        sharedOrbSessionId = sessionId
    }

    fun updateTuning(contextWindow: Int, threadCount: Int) {
        configuredContext = contextWindow.coerceIn(512, 4096)
        configuredThreads = threadCount.coerceIn(1, 8)
        publish(snapshot.copy(effectiveContext = configuredContext, threadCount = configuredThreads))
    }

    fun updateEngineSettings(
        workspace: String? = null,
        delegate: String? = null,
        thermal: String? = null,
        kv: String? = null
    ) {
        val ed = prefs.edit()
        if (!workspace.isNullOrBlank()) {
            workspaceProfile = workspace
            ed.putString(ModelProfileRegistry.PREF_WORKSPACE_PROFILE, workspace)
        }
        if (!delegate.isNullOrBlank()) {
            delegateMode = delegate
            ed.putString(ModelProfileRegistry.PREF_DELEGATE_MODE, delegate)
        }
        if (!thermal.isNullOrBlank()) {
            thermalMode = thermal
            ed.putString(ModelProfileRegistry.PREF_THERMAL_MODE, thermal)
            configuredThreads = when (thermal) {
                ModelProfileRegistry.THERMAL_COOL -> 2
                ModelProfileRegistry.THERMAL_FAST -> 6
                else -> 4
            }
        }
        if (!kv.isNullOrBlank()) {
            kvPrecision = kv
            ed.putString(ModelProfileRegistry.PREF_KV_PRECISION, kv)
        }
        ed.apply()
        publish(
            snapshot.copy(
                workspaceProfile = workspaceProfile,
                delegateMode = delegateMode,
                thermalMode = thermalMode,
                kvPrecision = kvPrecision,
                threadCount = configuredThreads
            )
        )
    }

    fun isModelLoaded(): Boolean = when (activeRoute) {
        EngineRoute.LITERT_CHAT -> liteRtEngine.isLoaded()
        EngineRoute.LLAMACPP_GGUF -> ggufEngine.isLoaded()
        else -> false
    } && snapshot.activeFileName != null

    fun hasVisionSupport(): Boolean = when (activeRoute) {
        EngineRoute.LITERT_CHAT -> liteRtEngine.hasVisionSupport()
        EngineRoute.LLAMACPP_GGUF -> ggufEngine.hasVisionSupport()
        else -> false
    }

    fun hasNativeAudioSupport(): Boolean =
        activeRoute == EngineRoute.LITERT_CHAT && liteRtEngine.hasAudioSupport()

    fun isEmbedderReady(): Boolean = embeddingEngine.isReady()

    /**
     * Serializes all EmbeddingGemma 2 text embeddings on a dedicated single-threaded background executor.
     * Never blocks the Android main thread so Slime Canvas animations stay at 60fps.
     */
    fun embedTextForRag(text: String): FloatArray? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        if (!embeddingEngine.isReady()) return null
        return runCatching {
            embeddingExecutor.submit<FloatArray?> {
                embeddingEngine.embedTextBlocking(text)
            }.get()
        }.getOrNull()
    }

    /**
     * Serializes all EmbeddingGemma 2 image embeddings on a dedicated single-threaded background executor.
     * Never blocks the Android main thread so EATING_MEMORY animations never drop frames.
     */
    fun embedImageForRag(bitmap: Bitmap): FloatArray? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        if (!embeddingEngine.isReady() || bitmap.isRecycled) return null
        return runCatching {
            embeddingExecutor.submit<FloatArray?> {
                embeddingEngine.embedImageBlocking(bitmap)
            }.get()
        }.getOrNull()
    }

    fun embedTextForRagAsync(text: String, onResult: (FloatArray?) -> Unit) {
        embeddingExecutor.execute {
            val vec = if (embeddingEngine.isReady()) embeddingEngine.embedTextBlocking(text) else null
            mainHandler.post { onResult(vec) }
        }
    }

    fun getCachedBenchmark(modelId: String): AsmBenchmarkResult? {
        val raw = prefs.getString("asm_bench_$modelId", null) ?: return null
        val parts = raw.split("|")
        if (parts.size < 4) return null
        return AsmBenchmarkResult(
            modelId = modelId,
            prefillTokPerSec = parts[0].toFloatOrNull() ?: return null,
            decodeTokPerSec = parts[1].toFloatOrNull() ?: return null,
            peakRamDeltaMb = parts[2].toIntOrNull() ?: 0,
            timestampMs = parts[3].toLongOrNull() ?: 0L
        )
    }

    private fun saveBenchmark(res: AsmBenchmarkResult) {
        prefs.edit().putString(
            "asm_bench_${res.modelId}",
            "${res.prefillTokPerSec}|${res.decodeTokPerSec}|${res.peakRamDeltaMb}|${res.timestampMs}"
        ).apply()
    }

    fun onNewConversationStarted() {
        worker.execute {
            if (activeRoute == EngineRoute.LITERT_CHAT) {
                liteRtEngine.resetConversationBlocking()
            }
            publish(snapshot.copy(estimatedUsedTokens = 0))
        }
    }

    fun requestSkipThinking() {
        skipThinkingFlag.set(true)
        currentlyThinkingFlag.set(false)
        cancelGeneration()
    }

    fun isCurrentlyThinking(): Boolean = currentlyThinkingFlag.get()

    fun isDizzyEvictedOrOom(): Boolean = evictedOrOomFlag.get()

    fun setThermalCoolMode(cool: Boolean) {
        if (cool && thermalMode != ModelProfileRegistry.THERMAL_COOL) {
            thermalMode = ModelProfileRegistry.THERMAL_COOL
            configuredThreads = minOf(configuredThreads, 2)
            publish(snapshot.copy(thermalMode = thermalMode, threadCount = configuredThreads))
        }
    }

    /**
     * Shared safe auto-load selector used by Chat, Floating Orb, and dizzy-orb reload.
     * Excludes micro-slots (FunctionGemma, EmbeddingGemma) and models exceeding safe OS RAM headroom (<500 MB).
     * Priority: preferredId -> pinned model -> last valid chat model -> lightest installed eligible model.
     */
    fun selectEligibleAutoLoadModel(preferredId: String? = null): Pair<LocalModelManager.ModelPreset?, String?> {
        val mgr = LocalModelManager(appContext)
        val allChatInstalled = mgr.getAllModelsIncludingByom().filter { preset ->
            val route = ModelProfileRegistry.detectEngineRoute(preset.fileName, preset.engineRoute)
            val isMicroName = preset.id.contains("functiongemma", ignoreCase = true) ||
                preset.id.contains("embeddinggemma", ignoreCase = true) ||
                preset.fileName.contains("functiongemma", ignoreCase = true) ||
                preset.fileName.contains("embeddinggemma", ignoreCase = true)
            !preset.isMicroSlot &&
                !isMicroName &&
                route != EngineRoute.MEDIAPIPE_EMBEDDER &&
                mgr.isModelInstalled(preset)
        }
        if (allChatInstalled.isEmpty()) {
            return null to "Download or import a chat model in the Models tab first."
        }
        val availMb = readAvailableRamMb()
        val safeFit = if (availMb > 0) {
            allChatInstalled.filter { (availMb - it.estimatedRamMb) >= 500 }
        } else {
            allChatInstalled
        }
        if (safeFit.isEmpty()) {
            return null to "Installed models exceed safe free RAM (<500 MB headroom). Free memory or load manually in Models tab."
        }
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        val pinnedId = mgr.getPinnedModelId()
        val lastFile = prefs.getString("asm_last_loaded_model_file", null)
            ?.takeIf { it.isNotBlank() }
            ?: lastLoadedFile?.name
            ?: mgr.getActiveModelPath().takeIf { it.isNotBlank() }?.let { File(it).name }

        val picked = preferredId?.takeIf { it.isNotBlank() }?.let { id -> safeFit.firstOrNull { it.id == id } }
            ?: safeFit.firstOrNull { it.id == pinnedId }
            ?: safeFit.firstOrNull { it.fileName == lastFile }
            ?: safeFit.minByOrNull { it.estimatedRamMb }
        return picked to null
    }

    fun reloadLastModelAsync(onDone: ((Result<Unit>) -> Unit)? = null) {
        val mgr = LocalModelManager(appContext)
        val (target, errorReason) = selectEligibleAutoLoadModel(lastLoadedSpec?.id)
        if (target == null) {
            mainHandler.post {
                onDone?.invoke(Result.failure(IllegalStateException(errorReason ?: "No eligible local chat model found to reload.")))
            }
            return
        }
        val file = mgr.getModelFile(target)
        if (!file.exists()) {
            mainHandler.post {
                onDone?.invoke(Result.failure(IllegalStateException("Selected model file is missing on disk.")))
            }
            return
        }
        val mmproj = mgr.getMmprojFile(target)
        loadModelAsync(target, file, mmproj, onDone)
    }

    fun loadModelAsync(
        spec: LocalModelManager.ModelPreset,
        modelFile: File,
        mmprojFile: File? = null,
        onDone: ((Result<Unit>) -> Unit)? = null
    ) {
        worker.execute {
            runCatching { MemoryCoordinator.prepareForHeavyWorkload("model_load") }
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
        val route = ModelProfileRegistry.detectEngineRoute(modelFile.name, spec.engineRoute)

        // Slot 2 (EmbeddingGemma 2): ALWAYS isolate in MediaPipe UniversalEmbedder — NEVER route into LiteRT chat Conversation API
        if (route == EngineRoute.MEDIAPIPE_EMBEDDER) {
            return loadEmbedderBlocking(spec, modelFile)
        }

        return slotLock.withLock {
            lastLoadedSpec = spec
            lastLoadedFile = modelFile
            lastLoadedMmproj = mmprojFile
            val memSample = MemoryPressureAndroidHelper.sample(appContext)
            val availMb = memSample.availableRamMb.takeIf { it > 0 } ?: readAvailableRamMb()
            if (!MemoryPressureGuard.shouldAllowHeavyLoad(
                    availableRamMb = availMb,
                    totalRamMb = memSample.totalRamMb,
                    isLowMemory = memSample.isLowMemory,
                    thermalSevere = memSample.thermalSevere
                ) || availMb in 1..420
            ) {
                val msg = if (memSample.thermalSevere) {
                    "Device thermal state is severe. Cooling down before loading model."
                } else {
                    "Low OS free RAM (${availMb} MB available). Close background apps and retry."
                }
                evictedOrOomFlag.set(true)
                publish(snapshot.copy(status = AsmRuntimeStatus.ERROR, freeOsRamMb = availMb, lastError = msg))
                return@withLock Result.failure(IllegalStateException(msg))
            }
            evictedOrOomFlag.set(false)

            // Mutual memory arbitration: release any active/idle native ASR slots when RAM is tight
            if (availMb in 1..1400 || memSample.isLowMemory || memSample.thermalSevere) {
                runCatching { NativeAsrBridge.unloadIdle() }
            }

            // Close the opposite engine cleanly so two LLM weights are never mapped simultaneously
            if (route == EngineRoute.LITERT_CHAT) {
                ggufEngine.close()
            } else {
                liteRtEngine.close()
            }

            val resolvedMmproj = if (route == EngineRoute.LLAMACPP_GGUF) {
                (mmprojFile ?: LocalModelManager(appContext).getMmprojFile(spec))
                    ?.takeIf { it.exists() && it.length() > 64L }
            } else null

            val isDeltaNet = spec.isDeltaNet || ModelProfileRegistry.isDeltaNetModel(modelFile.name)
            val isLfm3 = spec.isLfm3 || ModelProfileRegistry.isLfm3Model(modelFile.name)
            val supportsAudio = spec.supportsAudio || ModelProfileRegistry.supportsNativeAudio(modelFile.name)
            val requiredRamMb = 64 + spec.estimatedRamMb + if (resolvedMmproj != null) 140 else 0
            val ceilingMb = maxOf(3968, requiredRamMb + 128)
            val (effectiveCtx, fitTag) = computeAutoFitContext(spec, availMb)
            val effectiveThreads = computeThermalThreads()
            lastAutoFitSummary = "${effectiveCtx} ctx ($fitTag, osFree=${availMb}MB)"

            publish(
                snapshot.copy(
                    status = AsmRuntimeStatus.LOADING,
                    activeModelId = spec.id,
                    activeModelName = spec.title,
                    activeFileName = modelFile.name,
                    activeRoleTag = spec.roleTag,
                    activeEngineRoute = route,
                    activeMmprojFileName = resolvedMmproj?.name,
                    hasVision = false,
                    hasNativeAudio = false,
                    isDeltaNetLocked = isDeltaNet,
                    isLfm3Active = isLfm3,
                    backendLabel = if (route == EngineRoute.LITERT_CHAT) {
                        "Initializing LiteRT-LM 0.19.1 (${delegateMode.uppercase(Locale.US)})..."
                    } else if (resolvedMmproj != null) {
                        "Mapping GGUF + mmproj-F16 (${effectiveCtx} ctx)..."
                    } else {
                        "Mapping GGUF (${effectiveCtx} ctx)..."
                    },
                    ramCeilingMb = ceilingMb,
                    freeOsRamMb = availMb,
                    effectiveContext = effectiveCtx,
                    threadCount = effectiveThreads,
                    lastError = null
                )
            )

            val result = if (route == EngineRoute.LITERT_CHAT) {
                liteRtEngine.loadModelBlocking(
                    modelFile = modelFile,
                    nCtx = effectiveCtx,
                    delegateMode = delegateMode,
                    supportsVision = spec.supportsVision,
                    supportsAudio = supportsAudio,
                    isLfm3 = isLfm3
                )
            } else {
                val kvInt = ModelProfileRegistry.resolveKvPrecisionInt(kvPrecision, modelFile.name)
                ggufEngine.loadModelBlocking(
                    modelFile = modelFile,
                    mmprojFile = resolvedMmproj,
                    nCtx = effectiveCtx,
                    nThreads = effectiveThreads,
                    kvPrecision = kvInt
                )
            }

            result.fold(
                onSuccess = {
                    activeRoute = route
                    activeSpec = spec
                    val ctxLabel = if (fitTag.startsWith("auto")) "${effectiveCtx} ctx (auto)" else "${effectiveCtx} ctx"
                    val visOk = hasVisionSupport()
                    val audOk = hasNativeAudioSupport()
                    val bLabel = if (route == EngineRoute.LITERT_CHAT) {
                        "${liteRtEngine.backendLabel} · $ctxLabel"
                    } else {
                        "${ggufEngine.backendLabel} · $ctxLabel"
                    }
                    publish(
                        snapshot.copy(
                            status = AsmRuntimeStatus.READY,
                            activeModelId = spec.id,
                            activeModelName = spec.title,
                            activeFileName = modelFile.name,
                            activeRoleTag = spec.roleTag,
                            activeEngineRoute = route,
                            activeMmprojFileName = if (visOk) resolvedMmproj?.name else null,
                            hasVision = visOk,
                            hasNativeAudio = audOk,
                            isDeltaNetLocked = isDeltaNet,
                            isLfm3Active = isLfm3,
                            backendLabel = bLabel,
                            ramUsedMb = requiredRamMb.coerceAtMost(ceilingMb),
                            ramCeilingMb = ceilingMb,
                            freeOsRamMb = readAvailableRamMb(),
                            effectiveContext = effectiveCtx,
                            estimatedUsedTokens = 0,
                            threadCount = effectiveThreads,
                            tokensPerSec = 0f,
                            lastError = null
                        )
                    )
                    touchModelActivityAndScheduleIdleUnload()
                },
                onFailure = { err ->
                    activeRoute = null
                    activeSpec = null
                    lastAutoFitSummary = "load failed"
                    publish(
                        snapshot.copy(
                            status = AsmRuntimeStatus.ERROR,
                            activeModelId = null,
                            activeModelName = null,
                            activeFileName = null,
                            activeRoleTag = null,
                            activeEngineRoute = null,
                            activeMmprojFileName = null,
                            hasVision = false,
                            hasNativeAudio = false,
                            isDeltaNetLocked = false,
                            isLfm3Active = false,
                            backendLabel = "Standby · Triple-Engine v6.0.1",
                            ramUsedMb = 64,
                            freeOsRamMb = readAvailableRamMb(),
                            tokensPerSec = 0f,
                            lastError = err.message ?: "Failed to load model."
                        )
                    )
                }
            )
            result
        }
    }

    fun loadEmbedderBlocking(spec: LocalModelManager.ModelPreset, modelFile: File): Result<Unit> {
        val res = embeddingEngine.loadModelBlocking(modelFile)
        if (res.isSuccess) {
            prefs.edit()
                .putString(ModelProfileRegistry.PREF_ACTIVE_EMBEDDER_PATH, modelFile.absolutePath)
                .putString(ModelProfileRegistry.PREF_ACTIVE_EMBEDDER_NAME, spec.title)
                .apply()
        }
        publish(
            snapshot.copy(
                embedderReady = embeddingEngine.isReady(),
                activeEmbedderName = embeddingEngine.activeModelName,
                embedderHasVision = embeddingEngine.supportsImageEmbedding,
                lastError = if (res.isFailure) res.exceptionOrNull()?.message else snapshot.lastError
            )
        )
        return res
    }

    fun unloadEmbedderAsync(onDone: (() -> Unit)? = null) {
        worker.execute {
            embeddingEngine.close()
            prefs.edit()
                .remove(ModelProfileRegistry.PREF_ACTIVE_EMBEDDER_PATH)
                .remove(ModelProfileRegistry.PREF_ACTIVE_EMBEDDER_NAME)
                .apply()
            publish(
                snapshot.copy(
                    embedderReady = false,
                    activeEmbedderName = null,
                    embedderHasVision = false
                )
            )
            if (onDone != null) mainHandler.post { onDone() }
        }
    }

    fun generateChatAsync(
        sessionKey: String = "default",
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 768,
        temperature: Float = 0.70f,
        topP: Float = 0.90f,
        topK: Int = 40,
        presencePenalty: Float = 0.0f,
        repeatPenalty: Float = 1.05f,
        thinkingMode: ThinkingBudgetMode = ThinkingBudgetMode.SHORT_256,
        visionBudget: VisionTokenBudget = VisionTokenBudget.BALANCED_280,
        imageBitmap: Bitmap? = null,
        audioWavBytes: ByteArray? = null,
        onToken: (String, Float) -> Unit,
        onComplete: (String, Float) -> Unit,
        onError: (String) -> Unit
    ) {
        worker.execute {
            val result = generateChatBlocking(
                sessionKey = sessionKey,
                systemPrompt = systemPrompt,
                history = history,
                maxTokens = maxTokens,
                temperature = temperature,
                topP = topP,
                topK = topK,
                presencePenalty = presencePenalty,
                repeatPenalty = repeatPenalty,
                thinkingMode = thinkingMode,
                visionBudget = visionBudget,
                imageBitmap = imageBitmap,
                audioWavBytes = audioWavBytes
            ) { tok, tps ->
                mainHandler.post { onToken(tok, tps) }
            }
            result.fold(
                onSuccess = { (fullText, finalTps) ->
                    mainHandler.post { onComplete(fullText, finalTps) }
                },
                onFailure = { err ->
                    mainHandler.post { onError(err.message ?: "On-device inference failed.") }
                }
            )
        }
    }

    fun generateChatBlocking(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 768,
        temperature: Float = 0.70f,
        topP: Float = 0.90f,
        imageBitmap: Bitmap? = null,
        thinkingModeOverride: ThinkingBudgetMode? = null,
        onToken: ((String, Float) -> Unit)? = null
    ): Result<Pair<String, Float>> {
        val thinkMode = thinkingModeOverride ?: ThinkingBudgetMode.fromId(
            prefs.getString(ModelProfileRegistry.PREF_THINKING_BUDGET, ThinkingBudgetMode.SHORT_256.id)
        )
        val visBudget = VisionTokenBudget.fromTokens(
            prefs.getInt(ModelProfileRegistry.PREF_VISION_BUDGET, VisionTokenBudget.BALANCED_280.tokens)
        )
        val topK = prefs.getInt(ModelProfileRegistry.PREF_TOP_K, 40)
        val presPen = prefs.getFloat(ModelProfileRegistry.PREF_PRESENCE_PENALTY, 0.0f)
        val repPen = prefs.getFloat(ModelProfileRegistry.PREF_REPEAT_PENALTY, 1.05f)
        return generateChatBlocking(
            sessionKey = sharedOrbSessionId ?: "orb_default",
            systemPrompt = systemPrompt,
            history = history,
            maxTokens = maxTokens,
            temperature = temperature,
            topP = topP,
            topK = topK,
            presencePenalty = presPen,
            repeatPenalty = repPen,
            thinkingMode = thinkMode,
            visionBudget = visBudget,
            imageBitmap = imageBitmap,
            audioWavBytes = null,
            onToken = onToken
        )
    }

    fun generateChatBlocking(
        sessionKey: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        presencePenalty: Float,
        repeatPenalty: Float,
        thinkingMode: ThinkingBudgetMode,
        visionBudget: VisionTokenBudget,
        imageBitmap: Bitmap?,
        audioWavBytes: ByteArray?,
        onToken: ((String, Float) -> Unit)?
    ): Result<Pair<String, Float>> {
        return slotLock.withLock {
            val route = activeRoute
            if (route == null || !isModelLoaded()) {
                return@withLock Result.failure(IllegalStateException("No model loaded. Open the Models tab to load one."))
            }
            skipThinkingFlag.set(false)
            currentlyThinkingFlag.set(thinkingMode != ThinkingBudgetMode.OFF)
            val activeModelTag = snapshot.activeModelId ?: snapshot.activeFileName.orEmpty()
            val slimePersona = SlimeEvolutionManager(appContext).getChatPersonaPrompt(
                isToolRoutingPass = false,
                modelNameOrId = activeModelTag
            )
            val effectiveSystemPrompt = if (
                slimePersona.isNotBlank() &&
                !systemPrompt.contains("Persona:", ignoreCase = true)
            ) {
                if (systemPrompt.isBlank()) slimePersona else "${systemPrompt.trim()}\n$slimePersona"
            } else {
                systemPrompt
            }
            val estPromptTokens = ((effectiveSystemPrompt.length + history.sumOf { it.second.length }) / 4).coerceAtLeast(16)
            val sb = StringBuilder()
            var firstTokenNs = 0L
            var decodeCount = 0
            var currentTps = 0f
            publish(
                snapshot.copy(
                    status = AsmRuntimeStatus.GENERATING,
                    tokensPerSec = 0f,
                    estimatedUsedTokens = estPromptTokens.coerceAtMost(snapshot.effectiveContext),
                    lastError = null
                )
            )
            try {
                if (route == EngineRoute.LITERT_CHAT) {
                    val effectiveRepPen = if (snapshot.isLfm3Active) maxOf(1.10f, repeatPenalty) else repeatPenalty
                    val thoughtOpen = AtomicBoolean(false)
                    val thoughtClosed = AtomicBoolean(false)
                    val res = liteRtEngine.generateChatBlocking(
                        sessionKey = sessionKey,
                        systemPrompt = effectiveSystemPrompt,
                        history = history,
                        maxTokens = maxTokens,
                        temperature = temperature,
                        topP = topP,
                        topK = topK,
                        repeatPenalty = effectiveRepPen,
                        thinkingMode = thinkingMode,
                        visionBudget = visionBudget,
                        imageBitmap = imageBitmap,
                        audioWavBytes = audioWavBytes,
                        onThoughtChunk = { piece ->
                            currentlyThinkingFlag.set(true)
                            val now = System.nanoTime()
                            if (firstTokenNs == 0L) firstTokenNs = now
                            decodeCount++
                            if (decodeCount >= 2) {
                                val sec = ((now - firstTokenNs) / 1_000_000_000f).coerceAtLeast(0.08f)
                                currentTps = (decodeCount - 1) / sec
                            }
                            if (thoughtOpen.compareAndSet(false, true)) {
                                sb.append("<think>")
                                onToken?.invoke("<think>", currentTps)
                            }
                            sb.append(piece)
                            onToken?.invoke(piece, currentTps)
                        },
                        onAnswerChunk = { piece ->
                            currentlyThinkingFlag.set(false)
                            val now = System.nanoTime()
                            if (firstTokenNs == 0L) firstTokenNs = now
                            decodeCount++
                            if (decodeCount >= 2) {
                                val sec = ((now - firstTokenNs) / 1_000_000_000f).coerceAtLeast(0.08f)
                                currentTps = (decodeCount - 1) / sec
                            }
                            if (thoughtOpen.get() && thoughtClosed.compareAndSet(false, true)) {
                                sb.append("</think>\n")
                                onToken?.invoke("</think>\n", currentTps)
                            }
                            sb.append(piece)
                            onToken?.invoke(piece, currentTps)
                        }
                    )
                    if (thoughtOpen.get() && thoughtClosed.compareAndSet(false, true)) {
                        sb.append("</think>\n")
                        onToken?.invoke("</think>\n", currentTps)
                    }
                    // If user tapped "Skip Thinking", immediately re-run with Thinking=OFF so user gets crisp answer
                    if (skipThinkingFlag.compareAndSet(true, false)) {
                        currentlyThinkingFlag.set(false)
                        val fastSb = StringBuilder()
                        val directRes = liteRtEngine.generateChatBlocking(
                            sessionKey = sessionKey,
                            systemPrompt = effectiveSystemPrompt,
                            history = history,
                            maxTokens = maxTokens,
                            temperature = temperature,
                            topP = topP,
                            topK = topK,
                            repeatPenalty = effectiveRepPen,
                            thinkingMode = ThinkingBudgetMode.OFF,
                            visionBudget = visionBudget,
                            imageBitmap = imageBitmap,
                            audioWavBytes = audioWavBytes,
                            onThoughtChunk = {},
                            onAnswerChunk = { piece ->
                                fastSb.append(piece)
                                onToken?.invoke(piece, currentTps)
                            }
                        )
                        val directOut = directRes.getOrElse { fastSb.toString() }
                        publish(
                            snapshot.copy(
                                status = if (isModelLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.IDLE,
                                tokensPerSec = currentTps,
                                estimatedUsedTokens = (estPromptTokens + decodeCount).coerceAtMost(snapshot.effectiveContext),
                                freeOsRamMb = readAvailableRamMb()
                            )
                        )
                        return@withLock Result.success(directOut to currentTps)
                    }

                    res.fold(
                        onSuccess = { finalText ->
                            val outStr = if (sb.isNotEmpty()) sb.toString() else finalText
                            publish(
                                snapshot.copy(
                                    status = if (isModelLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.IDLE,
                                    tokensPerSec = currentTps,
                                    estimatedUsedTokens = (estPromptTokens + decodeCount).coerceAtMost(snapshot.effectiveContext),
                                    backendLabel = "${liteRtEngine.backendLabel} · ${snapshot.effectiveContext} ctx",
                                    freeOsRamMb = readAvailableRamMb()
                                )
                            )
                            Result.success(outStr to currentTps)
                        },
                        onFailure = { err ->
                            publish(
                                snapshot.copy(
                                    status = if (isModelLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.ERROR,
                                    lastError = err.message
                                )
                            )
                            Result.failure(err)
                        }
                    )
                } else {
                    val rgbTriple = if (imageBitmap != null && !imageBitmap.isRecycled && ggufEngine.hasVisionSupport()) {
                        LlmAsmEngineImpl.bitmapToRgbBytes(imageBitmap, visionBudget.maxEdgePx)
                    } else null

                    val ggufSystemPrompt = if (
                        thinkingMode == ThinkingBudgetMode.OFF &&
                        !effectiveSystemPrompt.contains("/no_think")
                    ) {
                        effectiveSystemPrompt.replace("<think>", "").trim() + "\n/no_think"
                    } else {
                        effectiveSystemPrompt
                    }

                    ggufEngine.generateChatBlocking(
                        systemPrompt = ggufSystemPrompt,
                        history = history,
                        maxTokens = maxTokens,
                        temperature = temperature,
                        topP = topP,
                        topK = topK,
                        presencePenalty = presencePenalty,
                        repeatPenalty = repeatPenalty,
                        imageRgb = rgbTriple?.first,
                        imageWidth = rgbTriple?.second ?: 0,
                        imageHeight = rgbTriple?.third ?: 0
                    ) { piece ->
                        val now = System.nanoTime()
                        if (firstTokenNs == 0L) firstTokenNs = now
                        decodeCount++
                        if (decodeCount >= 2) {
                            val sec = ((now - firstTokenNs) / 1_000_000_000f).coerceAtLeast(0.08f)
                            currentTps = (decodeCount - 1) / sec
                        }
                        sb.append(piece)
                        if (sb.contains("</think>")) currentlyThinkingFlag.set(false)
                        onToken?.invoke(piece, currentTps)
                    }

                    // Skip Thinking immediate direct retry on GGUF (/no_think)
                    if (skipThinkingFlag.compareAndSet(true, false)) {
                        currentlyThinkingFlag.set(false)
                        val fastSb = StringBuilder()
                        val directSys = effectiveSystemPrompt.replace("<think>", "") + "\n/no_think"
                        ggufEngine.generateChatBlocking(
                            systemPrompt = directSys,
                            history = history,
                            maxTokens = maxTokens,
                            temperature = temperature,
                            topP = topP,
                            topK = topK,
                            presencePenalty = presencePenalty,
                            repeatPenalty = repeatPenalty,
                            imageRgb = rgbTriple?.first,
                            imageWidth = rgbTriple?.second ?: 0,
                            imageHeight = rgbTriple?.third ?: 0
                        ) { piece ->
                            fastSb.append(piece)
                            onToken?.invoke(piece, currentTps)
                        }
                        publish(
                            snapshot.copy(
                                status = if (isModelLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.IDLE,
                                tokensPerSec = currentTps,
                                estimatedUsedTokens = (estPromptTokens + decodeCount).coerceAtMost(snapshot.effectiveContext),
                                freeOsRamMb = readAvailableRamMb()
                            )
                        )
                        return@withLock Result.success(fastSb.toString() to currentTps)
                    }

                    publish(
                        snapshot.copy(
                            status = if (isModelLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.IDLE,
                            tokensPerSec = currentTps,
                            estimatedUsedTokens = (estPromptTokens + decodeCount).coerceAtMost(snapshot.effectiveContext),
                            freeOsRamMb = readAvailableRamMb()
                        )
                    )
                    Result.success(sb.toString() to currentTps)
                }
            } catch (t: Throwable) {
                val msg = t.message.orEmpty()
                if (t is OutOfMemoryError || msg.contains("OOM", ignoreCase = true) || msg.contains("memory", ignoreCase = true) || !isModelLoaded()) {
                    evictedOrOomFlag.set(true)
                }
                publish(
                    snapshot.copy(
                        status = if (isModelLoaded()) AsmRuntimeStatus.READY else AsmRuntimeStatus.ERROR,
                        lastError = t.message
                    )
                )
                Result.failure(t)
            } finally {
                currentlyThinkingFlag.set(false)
                touchModelActivityAndScheduleIdleUnload()
            }
        }
    }

    fun runQuickBenchmarkAsync(
        spec: LocalModelManager.ModelPreset,
        modelFile: File,
        onComplete: (Result<AsmBenchmarkResult>) -> Unit
    ) {
        worker.execute {
            val res = runCatching {
                val ramBefore = readAvailableRamMb()
                if (snapshot.activeModelId != spec.id || !isModelLoaded()) {
                    val mmproj = LocalModelManager(appContext).getMmprojFile(spec)
                    loadModelBlocking(spec, modelFile, mmproj).getOrThrow()
                }
                val startNs = System.nanoTime()
                var firstTokNs = 0L
                var genTokens = 0
                val benchPrompt = "Summarize in exactly three crisp bullet points why local on-device AI protects mobile privacy and works offline."
                val promptEstTokens = 48
                generateChatBlocking(
                    sessionKey = "bench_${System.currentTimeMillis()}",
                    systemPrompt = "Be concise.",
                    history = listOf("user" to benchPrompt),
                    maxTokens = 64,
                    temperature = 0.2f,
                    topP = 0.9f,
                    topK = 20,
                    presencePenalty = 0.0f,
                    repeatPenalty = 1.05f,
                    thinkingMode = ThinkingBudgetMode.OFF,
                    visionBudget = VisionTokenBudget.FAST_140,
                    imageBitmap = null,
                    audioWavBytes = null
                ) { _, _ ->
                    if (firstTokNs == 0L) firstTokNs = System.nanoTime()
                    genTokens++
                }.getOrThrow()

                val endNs = System.nanoTime()
                val prefillSec = (((if (firstTokNs > 0L) firstTokNs else endNs) - startNs) / 1_000_000_000f).coerceAtLeast(0.05f)
                val decodeSec = ((endNs - (if (firstTokNs > 0L) firstTokNs else startNs)) / 1_000_000_000f).coerceAtLeast(0.05f)
                val prefillTps = promptEstTokens / prefillSec
                val decodeTps = (genTokens.coerceAtLeast(1)) / decodeSec
                val ramAfter = readAvailableRamMb()
                val deltaMb = (ramBefore - ramAfter).coerceAtLeast(spec.estimatedRamMb / 4)

                val bench = AsmBenchmarkResult(
                    modelId = spec.id,
                    prefillTokPerSec = prefillTps,
                    decodeTokPerSec = decodeTps,
                    peakRamDeltaMb = deltaMb,
                    timestampMs = System.currentTimeMillis()
                )
                saveBenchmark(bench)
                bench
            }
            mainHandler.post { onComplete(res) }
        }
    }

    fun cancelGeneration() {
        ggufEngine.cancelGeneration()
        liteRtEngine.cancelGeneration()
    }

    fun unloadIdleForVoice() {
        val st = snapshot.status
        if (st == AsmRuntimeStatus.GENERATING || st == AsmRuntimeStatus.LOADING) return
        if (st == AsmRuntimeStatus.READY || snapshot.activeModelId != null) {
            unloadModelAsync("Released idle LLM for Voice Lab")
        }
    }

    fun unloadModelAsync(reason: String? = null, onDone: (() -> Unit)? = null) {
        cancelGeneration()
        worker.execute {
            unloadModelBlocking(reason)
            if (onDone != null) {
                mainHandler.post { onDone() }
            }
        }
    }

    fun unloadModelBlocking(reason: String? = null) {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        slotLock.withLock {
            ggufEngine.close()
            liteRtEngine.close()
            activeRoute = null
            activeSpec = null
            lastAutoFitSummary = "standby"
            publish(
                AsmRuntimeSnapshot(
                    status = AsmRuntimeStatus.IDLE,
                    activeModelId = null,
                    activeModelName = null,
                    activeFileName = null,
                    activeRoleTag = null,
                    activeEngineRoute = null,
                    activeMmprojFileName = null,
                    hasVision = false,
                    hasNativeAudio = false,
                    isDeltaNetLocked = false,
                    isLfm3Active = false,
                    embedderReady = embeddingEngine.isReady(),
                    activeEmbedderName = embeddingEngine.activeModelName,
                    embedderHasVision = embeddingEngine.supportsImageEmbedding,
                    backendLabel = "Standby · Triple-Engine v6.0.1",
                    ramUsedMb = 64,
                    ramCeilingMb = 3968,
                    freeOsRamMb = readAvailableRamMb(),
                    totalOsRamMb = readTotalRamMb(),
                    effectiveContext = configuredContext,
                    estimatedUsedTokens = 0,
                    threadCount = configuredThreads,
                    tokensPerSec = 0f,
                    workspaceProfile = workspaceProfile,
                    delegateMode = delegateMode,
                    thermalMode = thermalMode,
                    kvPrecision = kvPrecision,
                    lastError = reason
                )
            )
        }
    }

    fun onTrimMemory(level: Int) {
        val decision = MemoryPressureAndroidHelper.evaluate(appContext, level)
        if ((decision.unloadHeavyModels || TrimMemoryCompat.shouldUnloadHeavyModels(level)) && isModelLoaded()) {
            evictedOrOomFlag.set(true)
            unloadModelAsync("Evicted weights under memory pressure (level=$level, reason=${decision.reason})")
        }
    }

    fun buildDiagnosticsReport(): String {
        val snap = getSnapshot()
        val abi = Build.SUPPORTED_ABIS.joinToString(",")
        return buildString {
            appendLine("=== Ferrite v6.0.1 · Triple-Engine AI Diagnostics ===")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: $abi | libllm_asm_jni loaded=${LlmAsmEngineImpl.nativeLibLoaded}")
            appendLine("Workspace: ${snap.workspaceProfile} | Delegate: ${snap.delegateMode} | Thermal: ${snap.thermalMode} | KV: ${snap.kvPrecision}")
            appendLine("Status: ${snap.status} | Active: ${snap.activeModelName ?: "None"} [${snap.activeRoleTag ?: "-"}] (${snap.activeFileName ?: "-"})")
            appendLine("Route: ${snap.activeEngineRoute ?: "Standby"} | Vision=${snap.hasVision} | NativeAudio=${snap.hasNativeAudio} | DeltaNetLock=${snap.isDeltaNetLocked} | LFM3Guard=${snap.isLfm3Active}")
            appendLine("RAG Embedder (Slot 2): ${if (snap.embedderReady) "UniversalEmbedder (${snap.activeEmbedderName})" else "BM25 Fallback"}")
            appendLine("RAM: ~${snap.ramUsedMb} MB est | OS Free: ${snap.freeOsRamMb} MB / Total: ${snap.totalOsRamMb} MB")
            if (!snap.lastError.isNullOrBlank()) {
                appendLine("Last Error: ${snap.lastError}")
            }
            appendLine("--- Active Engine Details ---")
            when (activeRoute) {
                EngineRoute.LITERT_CHAT -> append(liteRtEngine.getDiagnostics())
                EngineRoute.LLAMACPP_GGUF -> append(ggufEngine.getNativeDiagnostics())
                else -> append("Standby (no chat weights loaded)")
            }
        }
    }

    private fun autoRestoreSavedEmbedderAsync() {
        val savedPath = prefs.getString(ModelProfileRegistry.PREF_ACTIVE_EMBEDDER_PATH, "")?.trim().orEmpty()
        if (savedPath.isBlank()) return
        val file = File(savedPath)
        if (!file.exists() || file.length() < 1024L) return
        worker.execute {
            val res = embeddingEngine.loadModelBlocking(file)
            if (res.isSuccess) {
                publish(
                    snapshot.copy(
                        embedderReady = true,
                        activeEmbedderName = embeddingEngine.activeModelName,
                        embedderHasVision = embeddingEngine.supportsImageEmbedding
                    )
                )
            }
        }
    }

    private fun computeThermalThreads(): Int {
        return when (thermalMode) {
            ModelProfileRegistry.THERMAL_COOL -> 2
            ModelProfileRegistry.THERMAL_FAST -> configuredThreads.coerceAtLeast(6).coerceAtMost(8)
            else -> configuredThreads.coerceIn(2, 6)
        }
    }

    private fun computeAutoFitContext(spec: LocalModelManager.ModelPreset, availMb: Int): Pair<Int, String> {
        val tierCap = when (workspaceProfile) {
            ModelProfileRegistry.WORKSPACE_1GB -> 1536
            ModelProfileRegistry.WORKSPACE_3GB -> 4096
            else -> spec.contextWindow
        }
        val requested = minOf(configuredContext, spec.contextWindow, tierCap).coerceIn(512, 4096)
        if (spec.estimatedRamMb >= 2500) {
            return when {
                availMb <= 0 -> requested.coerceAtMost(2048) to "auto-default"
                availMb >= 4200 -> requested.coerceAtMost(4096) to "auto-high"
                availMb >= 2800 -> requested.coerceAtMost(2048) to "auto-mid"
                else -> 1024 to "auto-tight"
            }
        }
        return if (availMb in 1..1100 && requested > 1536) {
            1536 to "auto-compact"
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

    fun readTotalRamMb(): Int {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return 0
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            (info.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(0)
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

            // Case 1: <think>...</think> (Qwen3.5 / LFM3 / LiteRT thought channel)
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
