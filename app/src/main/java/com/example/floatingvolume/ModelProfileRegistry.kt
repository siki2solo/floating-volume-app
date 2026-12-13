package com.example.floatingvolume

import org.json.JSONObject
import java.util.Locale

enum class ModelFamily {
    GEMMA_4,
    QWEN_3_5,
    LFM_3,
    FUNCTION_GEMMA,
    EMBEDDING_GEMMA,
    GENERIC_GGUF,
    GENERIC_LITERT
}

enum class EngineRoute {
    LITERT_CHAT,
    MEDIAPIPE_EMBEDDER,
    LLAMACPP_GGUF
}

enum class ThinkingBudgetMode(val id: String, val label: String, val tokenBudget: Int) {
    OFF("off", "Off", 0),
    SHORT_256("short_256", "Short 256", 256),
    FULL("full", "Full", -1);

    companion object {
        fun fromId(raw: String?): ThinkingBudgetMode {
            return values().firstOrNull { it.id == raw } ?: SHORT_256
        }
    }
}

enum class VisionTokenBudget(val tokens: Int, val maxEdgePx: Int, val label: String) {
    FAST_140(140, 384, "140 tok · Fast"),
    BALANCED_280(280, 560, "280 tok · Balanced"),
    DENSE_560(560, 768, "560 tok · Dense");

    companion object {
        fun fromTokens(tokens: Int): VisionTokenBudget {
            return when {
                tokens <= 180 -> FAST_140
                tokens >= 420 -> DENSE_560
                else -> BALANCED_280
            }
        }
    }
}

data class SamplingProfile(
    val family: ModelFamily,
    val label: String,
    val temperature: Float,
    val topP: Float,
    val topK: Int,
    val presencePenalty: Float,
    val repeatPenalty: Float,
    val defaultContext: Int,
    val defaultThinking: ThinkingBudgetMode,
    val lockKvCacheF16: Boolean = false,
    val recreateEngineOnNewChat: Boolean = false,
    val useNativeThinkingConfig: Boolean = false
)

/**
 * Low-arity (1-2 scalar parameters max) FloatingVolume App Action parsed from any
 * supported on-device model protocol (Gemma 4 DSL, Qwen3.5 JSON <tool_call>, LFM3 XML, FunctionGemma).
 * Every parsed action ALWAYS renders an inline [Apply Action] / [Dismiss] confirmation card.
 */
data class FloatingAppToolCall(
    val id: String,
    val name: String,
    val args: Map<String, String>,
    val summary: String,
    val status: String = STATUS_PENDING
) {
    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_APPLIED = "applied"
        const val STATUS_DISMISSED = "dismissed"
    }
}

object ModelProfileRegistry {

    const val PREF_WORKSPACE_PROFILE = "asm_workspace_profile"
    const val PREF_DELEGATE_MODE = "asm_delegate_mode"
    const val PREF_THERMAL_MODE = "asm_thermal_mode"
    const val PREF_KV_PRECISION = "asm_kv_cache_precision"
    const val PREF_THINKING_BUDGET = "asm_thinking_budget"
    const val PREF_VISION_BUDGET = "asm_vision_token_budget"
    const val PREF_TOP_K = "asm_top_k"
    const val PREF_PRESENCE_PENALTY = "asm_presence_penalty"
    const val PREF_REPEAT_PENALTY = "asm_repeat_penalty"
    const val PREF_AUTO_APPLY_PRESET = "asm_auto_apply_preset"
    const val PREF_PINNED_MODEL_ID = "asm_pinned_default_model_id"
    const val PREF_ACTIVE_EMBEDDER_PATH = "asm_active_embedder_path"
    const val PREF_ACTIVE_EMBEDDER_NAME = "asm_active_embedder_name"
    const val PREF_HF_TOKEN = "asm_hf_bearer_token"

    const val WORKSPACE_AUTO = "auto"
    const val WORKSPACE_1GB = "1gb_compact"
    const val WORKSPACE_3GB = "3gb_standard"
    const val WORKSPACE_1GB_COMPACT = WORKSPACE_1GB
    const val WORKSPACE_3GB_STANDARD = WORKSPACE_3GB

    const val DELEGATE_AUTO = "auto"
    const val DELEGATE_CPU = "cpu"
    const val DELEGATE_GPU = "gpu"

    const val THERMAL_COOL = "cool"
    const val THERMAL_BALANCED = "balanced"
    const val THERMAL_FAST = "fast"

    const val KV_F16 = "f16"
    const val KV_Q8_0 = "q8_0"
    const val KV_Q4_0 = "q4_0"

    /**
     * Compact low-arity (1-2 parameter max) FloatingVolume App Action schema block
     * designed for high first-try accuracy on 270M-4B edge models.
     */
    const val COMPACT_TOOL_SCHEMA_PROMPT: String =
        "You may optionally invoke FloatingVolume device actions (user must confirm before execution). " +
        "Keep calls strictly to these 6 low-arity tools (1-2 args max):\n" +
        "1. set_volume(stream: music|ring|alarm|voice, percent: 0..100)\n" +
        "2. set_brightness(percent: 5..100)\n" +
        "3. set_extra_dim(enabled: true|false, intensity: 5..85)\n" +
        "4. set_sleep_timer(minutes: 0..120)\n" +
        "5. apply_eq_preset(preset: flat|bass|vocal|treble)\n" +
        "6. apply_handle_preset(preset: gaming|bedtime|onehand|custom)\n" +
        "Emit tool calls as <tool_call>{\"name\":\"...\",\"arguments\":{...}}</tool_call> (or native model tool format)."

    fun detectEngineRoute(fileName: String, presetRoute: EngineRoute? = null): EngineRoute {
        if (presetRoute != null) return presetRoute
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.contains("embeddinggemma") || lower.contains("embed") && lower.endsWith(".litertlm") ->
                EngineRoute.MEDIAPIPE_EMBEDDER
            lower.endsWith(".litertlm") || lower.endsWith(".task") ->
                EngineRoute.LITERT_CHAT
            else ->
                EngineRoute.LLAMACPP_GGUF
        }
    }

    fun detectFamily(modelIdOrFileName: String): ModelFamily {
        val lower = modelIdOrFileName.lowercase(Locale.US)
        return when {
            lower.contains("embeddinggemma") -> ModelFamily.EMBEDDING_GEMMA
            lower.contains("functiongemma") -> ModelFamily.FUNCTION_GEMMA
            lower.contains("gemma-4") || lower.contains("gemma_4") || lower.contains("gemma4") -> ModelFamily.GEMMA_4
            lower.contains("lfm3") || lower.contains("lfm-3") || lower.contains("lfm_3") -> ModelFamily.LFM_3
            lower.contains("qwen3.5") || lower.contains("qwen3_5") || lower.contains("qwen-3.5") -> ModelFamily.QWEN_3_5
            lower.endsWith(".litertlm") || lower.endsWith(".task") -> ModelFamily.GENERIC_LITERT
            else -> ModelFamily.GENERIC_GGUF
        }
    }

    fun isDeltaNetModel(modelIdOrFileName: String): Boolean {
        val lower = modelIdOrFileName.lowercase(Locale.US)
        return lower.contains("qwen3.5") || lower.contains("qwen3_5") || lower.contains("deltanet")
    }

    fun isLfm3Model(modelIdOrFileName: String): Boolean {
        return detectFamily(modelIdOrFileName) == ModelFamily.LFM_3
    }

    fun supportsNativeAudio(modelIdOrFileName: String): Boolean {
        return detectFamily(modelIdOrFileName) == ModelFamily.GEMMA_4
    }

    fun resolveProfile(
        modelIdOrFileName: String,
        thinkingMode: ThinkingBudgetMode,
        hasVisionOrTools: Boolean = false,
        workspaceProfile: String = WORKSPACE_AUTO
    ): SamplingProfile {
        val family = detectFamily(modelIdOrFileName)
        return when (family) {
            ModelFamily.GEMMA_4 -> SamplingProfile(
                family = family,
                label = "Gemma 4 Native",
                temperature = 1.00f,
                topP = 0.95f,
                topK = 64,
                presencePenalty = 0.0f,
                repeatPenalty = 1.00f,
                defaultContext = if (workspaceProfile == WORKSPACE_1GB) 2048 else 4096,
                defaultThinking = ThinkingBudgetMode.SHORT_256,
                lockKvCacheF16 = false,
                recreateEngineOnNewChat = false,
                useNativeThinkingConfig = true
            )
            ModelFamily.LFM_3 -> SamplingProfile(
                family = family,
                label = "LFM3 Fast Reasoning",
                temperature = 0.60f,
                topP = 0.90f,
                topK = 40,
                presencePenalty = 0.0f,
                repeatPenalty = 1.10f,
                defaultContext = 2048,
                defaultThinking = ThinkingBudgetMode.SHORT_256,
                lockKvCacheF16 = false,
                recreateEngineOnNewChat = true,
                useNativeThinkingConfig = true
            )
            ModelFamily.QWEN_3_5 -> {
                val isThinkingOn = thinkingMode != ThinkingBudgetMode.OFF
                val ctx = if (workspaceProfile == WORKSPACE_1GB || modelIdOrFileName.contains("0.8b", ignoreCase = true)) {
                    1536
                } else {
                    2048
                }
                when {
                    hasVisionOrTools -> SamplingProfile(
                        family = family,
                        label = "Qwen3.5 Vision/Tools",
                        temperature = 0.60f,
                        topP = 0.95f,
                        topK = 20,
                        presencePenalty = 0.0f,
                        repeatPenalty = 1.00f,
                        defaultContext = ctx,
                        defaultThinking = ThinkingBudgetMode.OFF,
                        lockKvCacheF16 = true,
                        recreateEngineOnNewChat = false,
                        useNativeThinkingConfig = false
                    )
                    isThinkingOn -> SamplingProfile(
                        family = family,
                        label = "Qwen3.5 Thinking",
                        temperature = 1.00f,
                        topP = 0.95f,
                        topK = 20,
                        presencePenalty = 1.50f,
                        repeatPenalty = 1.00f,
                        defaultContext = ctx,
                        defaultThinking = ThinkingBudgetMode.SHORT_256,
                        lockKvCacheF16 = true,
                        recreateEngineOnNewChat = false,
                        useNativeThinkingConfig = false
                    )
                    else -> SamplingProfile(
                        family = family,
                        label = "Qwen3.5 Fast",
                        temperature = 0.70f,
                        topP = 0.80f,
                        topK = 20,
                        presencePenalty = 1.50f,
                        repeatPenalty = 1.00f,
                        defaultContext = ctx,
                        defaultThinking = ThinkingBudgetMode.OFF,
                        lockKvCacheF16 = true,
                        recreateEngineOnNewChat = false,
                        useNativeThinkingConfig = false
                    )
                }
            }
            ModelFamily.FUNCTION_GEMMA -> SamplingProfile(
                family = family,
                label = "FunctionGemma Router",
                temperature = 0.10f,
                topP = 0.85f,
                topK = 16,
                presencePenalty = 0.0f,
                repeatPenalty = 1.00f,
                defaultContext = 1024,
                defaultThinking = ThinkingBudgetMode.OFF,
                lockKvCacheF16 = false,
                recreateEngineOnNewChat = false,
                useNativeThinkingConfig = true
            )
            ModelFamily.EMBEDDING_GEMMA -> SamplingProfile(
                family = family,
                label = "EmbeddingGemma 2 RAG",
                temperature = 0.0f,
                topP = 1.0f,
                topK = 1,
                presencePenalty = 0.0f,
                repeatPenalty = 1.0f,
                defaultContext = 2048,
                defaultThinking = ThinkingBudgetMode.OFF
            )
            ModelFamily.GENERIC_LITERT -> SamplingProfile(
                family = family,
                label = "LiteRT Default",
                temperature = 0.70f,
                topP = 0.92f,
                topK = 40,
                presencePenalty = 0.0f,
                repeatPenalty = 1.05f,
                defaultContext = 2048,
                defaultThinking = ThinkingBudgetMode.OFF,
                useNativeThinkingConfig = true
            )
            ModelFamily.GENERIC_GGUF -> SamplingProfile(
                family = family,
                label = "GGUF Balanced",
                temperature = 0.65f,
                topP = 0.90f,
                topK = 40,
                presencePenalty = 0.0f,
                repeatPenalty = 1.05f,
                defaultContext = 2048,
                defaultThinking = ThinkingBudgetMode.OFF
            )
        }
    }

    /**
     * Auto-detects the default workspace profile on first launch from total/available device RAM.
     * Devices with < 6.5 GB total RAM (or < 2.8 GB free) default to 1GB Compact (Qwen3.5-0.8B);
     * higher-RAM devices default to 3GB Standard (Gemma 4 E2B All-in-One).
     */
    fun detectDefaultWorkspaceProfile(totalRamMb: Int, availRamMb: Int): String {
        return if (totalRamMb in 1..6400 || (totalRamMb == 0 && availRamMb in 1..2800)) {
            WORKSPACE_1GB
        } else {
            WORKSPACE_3GB
        }
    }

    /**
     * Enforces DeltaNet KV cache F16 guard (returns 0=F16, 1=Q8_0, 2=Q4_0).
     */
    fun resolveKvPrecisionInt(requestedKv: String, modelIdOrFileName: String): Int {
        if (isDeltaNetModel(modelIdOrFileName)) return 0 // Always F16 on Gated DeltaNet
        return when (requestedKv) {
            KV_Q8_0 -> 1
            KV_Q4_0 -> 2
            else -> 0
        }
    }

    /**
     * Applies manual thinking prompt control ONLY for .gguf models.
     * .litertlm models MUST use LiteRT-LM's native ThinkingConfig instead of manual <|think|> injection.
     */
    fun decorateSystemPromptForEngine(
        baseSystemPrompt: String,
        route: EngineRoute,
        thinkingMode: ThinkingBudgetMode,
        includeAppTools: Boolean,
        slimePersonaPrompt: String = "",
        isToolRoutingPass: Boolean = false
    ): String {
        val sb = StringBuilder(baseSystemPrompt.trim())
        // Token-safe personality rule: inject compact (<35 tok) Slime persona ONLY for human-facing replies.
        // Strip personality completely during FunctionGemma or structured tool-calling passes.
        if (!isToolRoutingPass && slimePersonaPrompt.isNotBlank()) {
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append(slimePersonaPrompt.trim())
        }
        if (includeAppTools) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append(COMPACT_TOOL_SCHEMA_PROMPT)
        }
        if (route == EngineRoute.LLAMACPP_GGUF) {
            if (thinkingMode == ThinkingBudgetMode.OFF) {
                sb.append("\n/no_think")
            } else if (thinkingMode == ThinkingBudgetMode.SHORT_256) {
                sb.append("\nThink concisely inside <think>...</think> (under 256 tokens), then give the final answer.")
            } else {
                sb.append("\nReason step-by-step inside <think>...</think>, then give the final answer.")
            }
        }
        return sb.toString().trim()
    }

    /**
     * Multi-protocol tool-call extractor supporting:
     * 1. Gemma 4 DSL: <|tool_call>call:set_volume{stream:<|"|>music<|"|>,percent:50}<tool_call|>
     * 2. Qwen3.5 / FunctionGemma JSON: <tool_call>{"name":"set_volume","arguments":{"stream":"music","percent":50}}</tool_call>
     * 3. LFM3 XML: <tool_call><name>set_volume</name><stream>music</stream><percent>50</percent></tool_call>
     * 4. Direct FloatingVolume action syntax fallback
     */
    fun extractAppToolCalls(rawAnswer: String): List<FloatingAppToolCall> {
        val calls = mutableListOf<FloatingAppToolCall>()
        val seenKeys = HashSet<String>()

        fun registerCall(rawName: String, args: Map<String, String>) {
            val normalizedName = normalizeToolName(rawName) ?: return
            val sig = "$normalizedName:${args.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}"
            if (!seenKeys.add(sig)) return
            val summary = formatToolSummary(normalizedName, args)
            calls.add(
                FloatingAppToolCall(
                    id = "tc_${calls.size + 1}_${System.currentTimeMillis()}",
                    name = normalizedName,
                    args = args,
                    summary = summary
                )
            )
        }

        // 1. Gemma 4 DSL: <|tool_call>call:name{k:v,k2:<|"|>v2<|"|>}<tool_call|>
        val gemmaDslRegex = Regex("""<\|tool_call>\s*(?:call:)?([a-zA-Z0-9_]+)\s*\{([^}]*)\}\s*(?:<tool_call\|>)?""")
        gemmaDslRegex.findAll(rawAnswer).forEach { m ->
            val name = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            val args = parseLooseKeyValues(body)
            registerCall(name, args)
        }

        // 2. JSON <tool_call>{...}</tool_call> (Qwen3.5 / FunctionGemma)
        val jsonTagRegex = Regex("""<tool_call>\s*(\{[\s\S]*?\})\s*</tool_call>""")
        jsonTagRegex.findAll(rawAnswer).forEach { m ->
            runCatching {
                val obj = JSONObject(m.groupValues[1].trim())
                val name = obj.optString("name", obj.optString("function", "")).trim()
                val argObj = obj.optJSONObject("arguments") ?: obj.optJSONObject("args") ?: obj.optJSONObject("parameters")
                val args = LinkedHashMap<String, String>()
                if (argObj != null) {
                    val keys = argObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        args[k.lowercase(Locale.US)] = argObj.opt(k)?.toString()?.trim().orEmpty()
                    }
                }
                registerCall(name, args)
            }
        }

        // 3. LFM3 XML <tool_call><name>...</name>...</tool_call> or <call:name .../>
        val xmlTagRegex = Regex("""<tool_call>\s*<name>([a-zA-Z0-9_]+)</name>([\s\S]*?)</tool_call>""")
        xmlTagRegex.findAll(rawAnswer).forEach { m ->
            val name = m.groupValues[1].trim()
            val inner = m.groupValues[2]
            val args = LinkedHashMap<String, String>()
            Regex("""<([a-zA-Z0-9_]+)>([^<]*)</\1>""").findAll(inner).forEach { p ->
                args[p.groupValues[1].lowercase(Locale.US)] = p.groupValues[2].trim()
            }
            registerCall(name, args)
        }

        return calls
    }

    fun stripToolCallMarkup(rawAnswer: String): String {
        return rawAnswer
            .replace(Regex("""<\|tool_call>[\s\S]*?(?:<tool_call\|>|$)"""), "")
            .replace(Regex("""<tool_call>[\s\S]*?</tool_call>"""), "")
            .trim()
    }

    private fun parseLooseKeyValues(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val cleaned = raw.replace("<|\"|>", "\"").replace("<|\'|>", "\"")
        val pairRegex = Regex("""([a-zA-Z0-9_]+)\s*:\s*(?:"([^"]*)"|'([^']*)'|([^,}]+))""")
        pairRegex.findAll(cleaned).forEach { m ->
            val k = m.groupValues[1].lowercase(Locale.US)
            val v = (m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                out[k] = v
            }
        }
        return out
    }

    private fun normalizeToolName(raw: String): String? {
        return when (raw.lowercase(Locale.US).trim()) {
            "set_volume", "volume", "adjust_volume" -> "set_volume"
            "set_brightness", "brightness" -> "set_brightness"
            "set_extra_dim", "extra_dim", "toggle_extra_dim" -> "set_extra_dim"
            "set_sleep_timer", "sleep_timer" -> "set_sleep_timer"
            "apply_eq_preset", "eq_preset", "set_eq" -> "apply_eq_preset"
            "apply_handle_preset", "handle_preset", "set_preset" -> "apply_handle_preset"
            else -> null
        }
    }

    private fun formatToolSummary(name: String, args: Map<String, String>): String {
        return when (name) {
            "set_volume" -> {
                val stream = args["stream"]?.ifBlank { "music" } ?: "music"
                val pct = args["percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: 50
                "Set ${stream.replaceFirstChar { it.uppercase() }} volume to ${pct}%"
            }
            "set_brightness" -> {
                val pct = args["percent"]?.toIntOrNull()?.coerceIn(5, 100) ?: 50
                "Set screen brightness to ${pct}%"
            }
            "set_extra_dim" -> {
                val on = args["enabled"]?.lowercase(Locale.US) != "false"
                val intensity = args["intensity"]?.toIntOrNull()?.coerceIn(5, 85)
                if (on && intensity != null) "Enable Extra Dim (${intensity}%)"
                else if (on) "Enable Extra Dim filter"
                else "Disable Extra Dim filter"
            }
            "set_sleep_timer" -> {
                val mins = args["minutes"]?.toIntOrNull()?.coerceIn(0, 120) ?: 30
                if (mins <= 0) "Cancel active Sleep Timer" else "Start Sleep Timer for ${mins} min"
            }
            "apply_eq_preset" -> {
                val preset = args["preset"]?.lowercase(Locale.US)?.ifBlank { "flat" } ?: "flat"
                "Apply 5-Band EQ preset: ${preset.replaceFirstChar { it.uppercase() }}"
            }
            "apply_handle_preset" -> {
                val preset = args["preset"]?.lowercase(Locale.US)?.ifBlank { "custom" } ?: "custom"
                "Switch handle preset to: ${preset.replaceFirstChar { it.uppercase() }}"
            }
            else -> name
        }
    }
}
