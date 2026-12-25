package com.example.floatingvolume

import org.json.JSONArray
import org.json.JSONObject

enum class StudioPreset(val id: String, val label: String) {
    BALANCED("balanced", "Balanced"),
    CREATIVE("creative", "Creative"),
    CODE_STRICT("code_strict", "Code / Strict"),
    ULTRA_COOL("ultra_cool", "Ultra-Cool"),
    LONG_SUMMARY("long_summary", "Long Summary");

    companion object {
        fun fromId(raw: String?): StudioPreset = values().firstOrNull { it.id == raw } ?: BALANCED
    }
}

enum class CorePinMode(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    EFFICIENCY("efficiency", "Efficiency (LITTLE)"),
    PERFORMANCE("performance", "Performance (big)");

    companion object {
        fun fromId(raw: String?): CorePinMode = values().firstOrNull { it.id == raw } ?: AUTO
    }
}

enum class ModelLoadMode(val id: String, val label: String) {
    MMAP("mmap", "mmap"),
    MLOCK("mlock", "mlock"),
    STANDARD("standard", "Standard");

    companion object {
        fun fromId(raw: String?): ModelLoadMode = values().firstOrNull { it.id == raw } ?: MMAP
    }
}

enum class ChatTemplateMode(val id: String, val label: String) {
    AUTO_JINJA("auto", "Auto Jinja"),
    CHATML("chatml", "ChatML"),
    GEMMA("gemma", "Gemma"),
    LLAMA("llama", "Llama"),
    PHI("phi", "Phi"),
    RAW("raw", "Raw");

    companion object {
        fun fromId(raw: String?): ChatTemplateMode = values().firstOrNull { it.id == raw } ?: AUTO_JINJA
    }
}

enum class KvCachePrecision(val id: String, val label: String) {
    F16("f16", "F16"),
    Q8_0("q8_0", "Q8_0"),
    Q4_0("q4_0", "Q4_0");

    companion object {
        fun fromId(raw: String?): KvCachePrecision = values().firstOrNull { it.id == raw } ?: Q8_0
    }
}

enum class StudioDelegateMode(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    NPU("npu", "NPU"),
    GPU("gpu", "GPU"),
    CPU("cpu", "CPU");

    companion object {
        fun fromId(raw: String?): StudioDelegateMode = values().firstOrNull { it.id == raw } ?: AUTO
    }
}

data class ModelStudioProfile(
    val modelKey: String,
    val preset: StudioPreset = StudioPreset.BALANCED,
    val systemPrompt: String = "You are Ferrite, a concise offline assistant.",
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val topK: Int = 40,
    val minP: Float = 0.05f,
    val repeatPenalty: Float = 1.08f,
    val presencePenalty: Float = 0.0f,
    val seed: Int = -1,
    val maxOutputTokens: Int = 512,
    val contextWindow: Int = 4096,
    val stopSequences: List<String> = emptyList(),
    val thinkingEnabled: Boolean = true,
    val thinkingBudgetTokens: Int = 256,
    val collapseThinkTrace: Boolean = true,
    val visionMaxEdgePx: Int = 560,
    val nativeAudioEnabled: Boolean = true,
    val pairedMmprojPath: String = "",
    val delegateMode: StudioDelegateMode = StudioDelegateMode.AUTO,
    val ynnpackExperimental: Boolean = false,
    val recreateEngineOnNewChat: Boolean = false,
    val gpuOomSafetyCapMb: Int = 2048,
    val nThreads: Int = 4,
    val corePinMode: CorePinMode = CorePinMode.AUTO,
    val kvCachePrecision: KvCachePrecision = KvCachePrecision.Q8_0,
    val flashAttention: Boolean = true,
    val loadMode: ModelLoadMode = ModelLoadMode.MMAP,
    val nBatch: Int = 512,
    val nUbatch: Int = 256,
    val chatTemplateMode: ChatTemplateMode = ChatTemplateMode.AUTO_JINJA,
    val loraAdapterPath: String = "",
    val draftModelPath: String = ""
) {
    fun clamped(maxAllowedContext: Int = 32768): ModelStudioProfile {
        val ctx = contextWindow.coerceIn(512, maxAllowedContext.coerceAtLeast(512))
        val batch = nBatch.coerceIn(32, 2048)
        return copy(
            temperature = temperature.coerceIn(0f, 2f),
            topP = topP.coerceIn(0.05f, 1f),
            topK = topK.coerceIn(1, 200),
            minP = minP.coerceIn(0f, 1f),
            repeatPenalty = repeatPenalty.coerceIn(0.8f, 2f),
            presencePenalty = presencePenalty.coerceIn(-2f, 2f),
            seed = if (seed < 0) -1 else seed,
            maxOutputTokens = maxOutputTokens.coerceIn(32, 8192),
            contextWindow = ctx,
            thinkingBudgetTokens = thinkingBudgetTokens.coerceIn(0, 4096),
            visionMaxEdgePx = visionMaxEdgePx.coerceIn(224, 1024),
            gpuOomSafetyCapMb = gpuOomSafetyCapMb.coerceIn(512, 8192),
            nThreads = nThreads.coerceIn(1, 16),
            nBatch = batch,
            nUbatch = nUbatch.coerceIn(16, batch),
            stopSequences = stopSequences.map { it.trim() }.filter { it.isNotEmpty() }.take(8)
        )
    }

    fun estimateKvRamMb(): Int {
        val bytesPerToken = when (kvCachePrecision) {
            KvCachePrecision.F16 -> 131072L
            KvCachePrecision.Q8_0 -> 69632L
            KvCachePrecision.Q4_0 -> 40960L
        }
        return ((contextWindow.toLong() * bytesPerToken) / (1024L * 1024L)).toInt().coerceAtLeast(8)
    }

    fun toJson(): JSONObject {
        val stops = JSONArray()
        stopSequences.forEach { stops.put(it) }
        return JSONObject()
            .put("modelKey", modelKey)
            .put("preset", preset.id)
            .put("systemPrompt", systemPrompt)
            .put("temperature", temperature.toDouble())
            .put("topP", topP.toDouble())
            .put("topK", topK)
            .put("minP", minP.toDouble())
            .put("repeatPenalty", repeatPenalty.toDouble())
            .put("presencePenalty", presencePenalty.toDouble())
            .put("seed", seed)
            .put("maxOutputTokens", maxOutputTokens)
            .put("contextWindow", contextWindow)
            .put("stopSequences", stops)
            .put("thinkingEnabled", thinkingEnabled)
            .put("thinkingBudgetTokens", thinkingBudgetTokens)
            .put("collapseThinkTrace", collapseThinkTrace)
            .put("visionMaxEdgePx", visionMaxEdgePx)
            .put("nativeAudioEnabled", nativeAudioEnabled)
            .put("pairedMmprojPath", pairedMmprojPath)
            .put("delegateMode", delegateMode.id)
            .put("ynnpackExperimental", ynnpackExperimental)
            .put("recreateEngineOnNewChat", recreateEngineOnNewChat)
            .put("gpuOomSafetyCapMb", gpuOomSafetyCapMb)
            .put("nThreads", nThreads)
            .put("corePinMode", corePinMode.id)
            .put("kvCachePrecision", kvCachePrecision.id)
            .put("flashAttention", flashAttention)
            .put("loadMode", loadMode.id)
            .put("nBatch", nBatch)
            .put("nUbatch", nUbatch)
            .put("chatTemplateMode", chatTemplateMode.id)
            .put("loraAdapterPath", loraAdapterPath)
            .put("draftModelPath", draftModelPath)
    }

    companion object {
        fun fromJson(modelKey: String, obj: JSONObject): ModelStudioProfile {
            val stopArr = obj.optJSONArray("stopSequences")
            val stops = mutableListOf<String>()
            if (stopArr != null) {
                for (i in 0 until stopArr.length()) {
                    val s = stopArr.optString(i, "").trim()
                    if (s.isNotEmpty()) stops.add(s)
                }
            }
            return ModelStudioProfile(
                modelKey = obj.optString("modelKey", modelKey).ifBlank { modelKey },
                preset = StudioPreset.fromId(obj.optString("preset", StudioPreset.BALANCED.id)),
                systemPrompt = obj.optString("systemPrompt", "You are Ferrite, a concise offline assistant."),
                temperature = obj.optDouble("temperature", 0.7).toFloat(),
                topP = obj.optDouble("topP", 0.9).toFloat(),
                topK = obj.optInt("topK", 40),
                minP = obj.optDouble("minP", 0.05).toFloat(),
                repeatPenalty = obj.optDouble("repeatPenalty", 1.08).toFloat(),
                presencePenalty = obj.optDouble("presencePenalty", 0.0).toFloat(),
                seed = obj.optInt("seed", -1),
                maxOutputTokens = obj.optInt("maxOutputTokens", 512),
                contextWindow = obj.optInt("contextWindow", 4096),
                stopSequences = stops,
                thinkingEnabled = obj.optBoolean("thinkingEnabled", true),
                thinkingBudgetTokens = obj.optInt("thinkingBudgetTokens", 256),
                collapseThinkTrace = obj.optBoolean("collapseThinkTrace", true),
                visionMaxEdgePx = obj.optInt("visionMaxEdgePx", 560),
                nativeAudioEnabled = obj.optBoolean("nativeAudioEnabled", true),
                pairedMmprojPath = obj.optString("pairedMmprojPath", ""),
                delegateMode = StudioDelegateMode.fromId(obj.optString("delegateMode", StudioDelegateMode.AUTO.id)),
                ynnpackExperimental = obj.optBoolean("ynnpackExperimental", false),
                recreateEngineOnNewChat = obj.optBoolean("recreateEngineOnNewChat", false),
                gpuOomSafetyCapMb = obj.optInt("gpuOomSafetyCapMb", 2048),
                nThreads = obj.optInt("nThreads", 4),
                corePinMode = CorePinMode.fromId(obj.optString("corePinMode", CorePinMode.AUTO.id)),
                kvCachePrecision = KvCachePrecision.fromId(obj.optString("kvCachePrecision", KvCachePrecision.Q8_0.id)),
                flashAttention = obj.optBoolean("flashAttention", true),
                loadMode = ModelLoadMode.fromId(obj.optString("loadMode", ModelLoadMode.MMAP.id)),
                nBatch = obj.optInt("nBatch", 512),
                nUbatch = obj.optInt("nUbatch", 256),
                chatTemplateMode = ChatTemplateMode.fromId(obj.optString("chatTemplateMode", ChatTemplateMode.AUTO_JINJA.id)),
                loraAdapterPath = obj.optString("loraAdapterPath", ""),
                draftModelPath = obj.optString("draftModelPath", "")
            ).clamped()
        }
    }
}

class ModelStudioProfileStore(
    private val loadJson: () -> String,
    private val saveJson: (String) -> Unit
) {
    private val profiles = linkedMapOf<String, ModelStudioProfile>()
    private var loaded = false

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val raw = runCatching { loadJson() }.getOrDefault("")
        if (raw.isBlank()) return
        runCatching {
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = root.optJSONObject(key) ?: continue
                profiles[key] = ModelStudioProfile.fromJson(key, obj)
            }
        }.onFailure {
            // Corrupt JSON recovery: clear in-memory map cleanly without crashing.
            profiles.clear()
        }
    }

    @Synchronized
    private fun persistLocked() {
        val root = JSONObject()
        profiles.forEach { (key, profile) ->
            root.put(key, profile.toJson())
        }
        saveJson(root.toString())
    }

    @Synchronized
    fun getProfile(modelKey: String, recommendedThreads: Int = 4): ModelStudioProfile {
        ensureLoaded()
        return profiles[modelKey] ?: recommendedFor(modelKey, recommendedThreads)
    }

    @Synchronized
    fun saveProfile(profile: ModelStudioProfile, maxAllowedContext: Int = 32768): ModelStudioProfile {
        ensureLoaded()
        val safe = profile.clamped(maxAllowedContext)
        profiles[safe.modelKey] = safe
        persistLocked()
        return safe
    }

    @Synchronized
    fun applyPreset(modelKey: String, preset: StudioPreset, baseThreads: Int = 4): ModelStudioProfile {
        ensureLoaded()
        val current = getProfile(modelKey, baseThreads)
        val updated = when (preset) {
            StudioPreset.BALANCED -> current.copy(
                preset = preset, temperature = 0.7f, topP = 0.9f, topK = 40, minP = 0.05f,
                repeatPenalty = 1.08f, presencePenalty = 0.0f, maxOutputTokens = 512,
                thinkingEnabled = true, thinkingBudgetTokens = 256, corePinMode = CorePinMode.AUTO
            )
            StudioPreset.CREATIVE -> current.copy(
                preset = preset, temperature = 1.05f, topP = 0.95f, topK = 64, minP = 0.03f,
                repeatPenalty = 1.12f, presencePenalty = 0.35f, maxOutputTokens = 1024,
                thinkingEnabled = true, thinkingBudgetTokens = 512, corePinMode = CorePinMode.AUTO
            )
            StudioPreset.CODE_STRICT -> current.copy(
                preset = preset, temperature = 0.15f, topP = 0.8f, topK = 20, minP = 0.08f,
                repeatPenalty = 1.02f, presencePenalty = 0.0f, maxOutputTokens = 1024,
                thinkingEnabled = true, thinkingBudgetTokens = 512, corePinMode = CorePinMode.PERFORMANCE
            )
            StudioPreset.ULTRA_COOL -> current.copy(
                preset = preset, temperature = 0.6f, topP = 0.85f, topK = 32, minP = 0.06f,
                maxOutputTokens = 256, contextWindow = minOf(current.contextWindow, 2048),
                thinkingEnabled = false, thinkingBudgetTokens = 0,
                nThreads = (baseThreads / 2).coerceAtLeast(1), corePinMode = CorePinMode.EFFICIENCY,
                kvCachePrecision = KvCachePrecision.Q4_0, delegateMode = StudioDelegateMode.CPU
            )
            StudioPreset.LONG_SUMMARY -> current.copy(
                preset = preset, temperature = 0.3f, topP = 0.85f, topK = 30, minP = 0.06f,
                maxOutputTokens = 768, contextWindow = maxOf(current.contextWindow, 4096).coerceAtMost(8192),
                thinkingEnabled = false, thinkingBudgetTokens = 0,
                kvCachePrecision = KvCachePrecision.Q8_0, flashAttention = true
            )
        }
        return saveProfile(updated)
    }

    @Synchronized
    fun resetToRecommended(modelKey: String, recommendedThreads: Int = 4): ModelStudioProfile {
        ensureLoaded()
        val rec = recommendedFor(modelKey, recommendedThreads)
        profiles.remove(modelKey)
        persistLocked()
        return rec
    }

    @Synchronized
    fun allKeys(): Set<String> {
        ensureLoaded()
        return profiles.keys.toSet()
    }

    companion object {
        const val PREF_STUDIO_PROFILES_JSON = "ferrite_v73_model_studio_profiles_json"

        fun recommendedFor(modelKey: String, recommendedThreads: Int = 4): ModelStudioProfile {
            val lower = modelKey.lowercase(java.util.Locale.US)
            val isFunction = lower.contains("functiongemma")
            val isGemma4 = lower.contains("gemma-4") || lower.contains("gemma4")
            val isLfm3 = lower.contains("lfm3")
            val isQwen = lower.contains("qwen")
            return ModelStudioProfile(
                modelKey = modelKey,
                temperature = when {
                    isFunction -> 0.1f
                    isGemma4 -> 0.85f
                    isQwen -> 0.6f
                    else -> 0.7f
                },
                topP = if (isGemma4) 0.95f else 0.9f,
                topK = if (isGemma4) 64 else 40,
                minP = 0.05f,
                contextWindow = if (isFunction) 1024 else 4096,
                thinkingEnabled = isGemma4 || isLfm3 || isQwen,
                thinkingBudgetTokens = if (isFunction) 0 else 256,
                recreateEngineOnNewChat = isLfm3,
                nThreads = recommendedThreads.coerceIn(1, 16),
                chatTemplateMode = when {
                    isGemma4 || isFunction -> ChatTemplateMode.GEMMA
                    isQwen || isLfm3 -> ChatTemplateMode.CHATML
                    else -> ChatTemplateMode.AUTO_JINJA
                }
            ).clamped()
        }
    }
}
