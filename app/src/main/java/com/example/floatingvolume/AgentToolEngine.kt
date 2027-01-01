package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * FloatingVolume v6.0 Wave 2 Multi-Format ReAct Tool Call & Bounded 4-Step Engine (Guard #2).
 *
 * - Prompts each model using its native syntax from ModelProfileRegistry (Gemma 4 DSL, Qwen3.5 <tool_call>, generic <tool>).
 * - Parses <tool>{...}</tool>, <tool_call>{...}</tool_call>, and Gemma 4 <|tool_call>call:name{...}.
 * - Safety posture: Auto-runs safe read/status/volume/dim/search tools; pauses for 1-tap Confirm on UI taps/typing/intents/MCP calls.
 * - Immediate cancellation via AtomicBoolean [Stop Agent].
 */
data class AgentToolCall(
    val id: String,
    val name: String,
    val args: Map<String, String>,
    val rawFormat: String,
    val requiresConfirmation: Boolean,
    val summary: String
)

data class AgentToolResult(
    val ok: Boolean,
    val toolName: String,
    val observation: String,
    val isMutating: Boolean = false
)

object AgentToolParser {

    private val TOOL_TAG_RX = Regex(
        """<tool>\s*(\{[\s\S]*?\})\s*(?:</tool>|>\s*(?:<tool>["']?)?|$)""",
        RegexOption.IGNORE_CASE
    )
    private val TOOL_CALL_TAG_RX = Regex(
        """<tool_call>\s*(\{[\s\S]*?\})\s*(?:</tool_call>|>\s*(?:<tool[\s_]?call>["']?)?|$)""",
        RegexOption.IGNORE_CASE
    )
    private val GEMMA4_CALL_RX = Regex("""<\|tool_call>\s*call:([a-zA-Z0-9_]+)\s*(\{[\s\S]*?\})(?:\s*<tool_call\|>)?""")
    private val GEMMA_KV_QUOTED_RX = Regex("""([a-zA-Z0-9_]+)\s*:\s*<\|"\|>([\s\S]*?)<\|"\|>""")
    private val GEMMA_KV_PLAIN_RX = Regex("""([a-zA-Z0-9_]+)\s*:\s*([^,}]+)""")

    private val THINK_CLOSED_RX = Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE)
    private val THINK_UNCLOSED_RX = Regex("""<think>[\s\S]*$""", RegexOption.IGNORE_CASE)
    private val THOUGHT_CHANNEL_RX = Regex("""<\|channel>thought[\s\S]*?(?:<channel\|>|$)""", RegexOption.IGNORE_CASE)

    private val STRIP_ALL_TOOLS_RX = Regex(
        """(<tool>[\s\S]*?(?:</tool>|>\s*(?:<tool>["']?)?|$)|<tool_call>[\s\S]*?(?:</tool_call>|>\s*(?:<tool[\s_]?call>["']?)?|$)|<\|tool_call>[\s\S]*?(?:<tool_call\|>|$))""",
        RegexOption.IGNORE_CASE
    )
    private val STRAY_CONTROL_TAGS_RX = Regex(
        """</?think>|</?tool(?:[\s_]?call)?>["']?|/no_think""",
        RegexOption.IGNORE_CASE
    )
    private val EXCESS_NEWLINES_RX = Regex("""\n{3,}""")

    private val CONFIRM_REQUIRED_TOOLS = setOf(
        "ui_tap",
        "ui_type",
        "ui_scroll",
        "intent_alarm",
        "intent_timer",
        "intent_calendar",
        "intent_launch_app",
        "mcp_call"
    )

    fun requiresConfirmation(toolName: String): Boolean {
        return toolName.trim().lowercase(Locale.US) in CONFIRM_REQUIRED_TOOLS
    }

    /**
     * Builds a compact model-native ReAct tool prompt aligned to ModelProfileRegistry.
     */
    fun buildNativeToolSystemPrompt(
        modelIdOrName: String,
        mcpEnabled: Boolean,
        accessibilityConnected: Boolean
    ): String {
        val family = ModelProfileRegistry.detectFamily(modelIdOrName)
        val syntaxHint = when (family) {
            ModelFamily.GEMMA_4, ModelFamily.FUNCTION_GEMMA ->
                """To call a tool emit: <|tool_call>call:TOOL_NAME{arg:<|"|>value<|"|>}<tool_call|>"""
            ModelFamily.QWEN_3_5 ->
                """To call a tool emit: <tool_call>{"name":"TOOL_NAME","arguments":{"arg":"value"}}</tool_call>"""
            else ->
                """To call a tool emit: <tool>{"name":"TOOL_NAME","arguments":{"arg":"value"}}</tool>"""
        }
        val sb = StringBuilder()
        sb.appendLine("You have offline device tools (max 4 steps). Call ONE tool at a time only when needed; otherwise answer directly.")
        sb.appendLine(syntaxHint)
        sb.appendLine("Tools:")
        sb.appendLine("- device_status(): battery, volume, extra dim, headphones")
        sb.appendLine("- rag_search(query): search saved local memories & notes")
        sb.appendLine("- core_fact_save(fact): save a durable personal fact to Core Brain")
        sb.appendLine("- clipboard_vault_list(): list latest structured clips")
        sb.appendLine("- set_volume(percent: 0..100), set_extra_dim(enabled: true|false), set_sleep_timer(minutes: 0..120), apply_eq_preset(preset: flat|bass|vocal|treble)")
        if (accessibilityConnected) {
            sb.appendLine("- ui_inspect(): inspect numbered [1..48] visible UI controls on screen")
            sb.appendLine("- ui_tap(index): tap numbered control from ui_inspect (user confirms)")
            sb.appendLine("- ui_type(index, text): type text into numbered field (user confirms)")
            sb.appendLine("- ui_scroll(direction: down|up): scroll current screen (user confirms)")
        }
        sb.appendLine("- intent_alarm(hour: 0..23, minute: 0..59, label), intent_timer(seconds, label), intent_calendar(title, minutes_from_now), intent_launch_app(app_name)")
        if (mcpEnabled) {
            sb.appendLine("- mcp_list_tools(), mcp_call(tool_name, args_json)")
        }
        return sb.toString().trim()
    }

    /**
     * Parses the first valid tool call from model output supporting:
     * 1) <tool>{...}</tool>
     * 2) <tool_call>{...}</tool_call>
     * 3) Gemma 4 <|tool_call>call:name{...}<tool_call|>
     */
    fun parseFirstToolCall(rawOutput: String): AgentToolCall? {
        if (rawOutput.isBlank()) return null

        // 1. Gemma 4 native DSL: <|tool_call>call:name{...}
        GEMMA4_CALL_RX.find(rawOutput)?.let { m ->
            val name = m.groupValues[1].trim().lowercase(Locale.US)
            val body = m.groupValues[2].trim()
            val args = parseFlexibleArgs(body)
            if (name.isNotBlank()) {
                return buildCall(name, args, "gemma4")
            }
        }

        // 2. Qwen3.5 / standard <tool_call>{...}</tool_call>
        TOOL_CALL_TAG_RX.find(rawOutput)?.let { m ->
            parseJsonToolBlock(m.groupValues[1], "tool_call")?.let { return it }
        }

        // 3. Generic <tool>{...}</tool>
        TOOL_TAG_RX.find(rawOutput)?.let { m ->
            parseJsonToolBlock(m.groupValues[1], "tool")?.let { return it }
        }

        return null
    }

    fun stripToolMarkup(raw: String): String {
        val noTools = STRIP_ALL_TOOLS_RX.replace(raw, "")
        return Regex("""</?tool(?:[\s_]?call)?>["']?""", RegexOption.IGNORE_CASE)
            .replace(noTools, "")
            .trim()
    }

    /**
     * Defense-in-depth display sanitizer for Floating Agent Card, Circle & Explain, and TTS.
     * Strips closed/unclosed <think> and <|channel>thought blocks, closed/unclosed/malformed
     * <tool_call>/<tool>/<|tool_call> fragments, and stray control tags.
     */
    fun sanitizeDisplayOutput(raw: String): String {
        if (raw.isBlank()) return ""
        var cleaned = THINK_CLOSED_RX.replace(raw, "")
        cleaned = THOUGHT_CHANNEL_RX.replace(cleaned, "")
        cleaned = THINK_UNCLOSED_RX.replace(cleaned, "")
        cleaned = STRIP_ALL_TOOLS_RX.replace(cleaned, "")
        cleaned = STRAY_CONTROL_TAGS_RX.replace(cleaned, "")
        cleaned = EXCESS_NEWLINES_RX.replace(cleaned, "\n\n")
        return cleaned.trim()
    }

    private fun parseJsonToolBlock(jsonStr: String, rawFormat: String): AgentToolCall? {
        val obj = runCatching { JSONObject(jsonStr.trim()) }.getOrNull() ?: return null
        val name = (obj.optString("name", "").ifBlank { obj.optString("tool", "") })
            .trim()
            .lowercase(Locale.US)
        if (name.isBlank()) return null

        val args = linkedMapOf<String, String>()
        val argsObj = obj.optJSONObject("arguments") ?: obj.optJSONObject("args")
        if (argsObj != null) {
            val keys = argsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                args[k] = argsObj.opt(k)?.toString()?.trim().orEmpty()
            }
        } else {
            // Support flat JSON tool blocks: {"name":"set_volume","percent":40}
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k != "name" && k != "tool") {
                    args[k] = obj.opt(k)?.toString()?.trim().orEmpty()
                }
            }
        }
        return buildCall(name, args, rawFormat)
    }

    private fun parseFlexibleArgs(body: String): Map<String, String> {
        val args = linkedMapOf<String, String>()
        val trimmed = body.trim()
        if (trimmed == "{}" || trimmed.isBlank()) return args

        // Try standard JSON object first
        val jsonObj = runCatching { JSONObject(trimmed) }.getOrNull()
        if (jsonObj != null) {
            val keys = jsonObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                args[k] = jsonObj.opt(k)?.toString()?.trim().orEmpty()
            }
            return args
        }

        // Fallback: Gemma 4 DSL key:<|"|>value<|"|> or key:value
        val inner = trimmed.removePrefix("{").removeSuffix("}")
        val consumedKeys = mutableSetOf<String>()
        for (m in GEMMA_KV_QUOTED_RX.findAll(inner)) {
            val k = m.groupValues[1].trim()
            val v = m.groupValues[2].trim()
            if (k.isNotBlank()) {
                args[k] = v
                consumedKeys.add(k)
            }
        }
        val stripped = GEMMA_KV_QUOTED_RX.replace(inner, "")
        for (m in GEMMA_KV_PLAIN_RX.findAll(stripped)) {
            val k = m.groupValues[1].trim()
            val v = m.groupValues[2].trim().trim('"', '\'')
            if (k.isNotBlank() && k !in consumedKeys) {
                args[k] = v
            }
        }
        return args
    }

    private fun buildCall(name: String, args: Map<String, String>, rawFormat: String): AgentToolCall {
        val summary = when (name) {
            "ui_inspect" -> "Inspect numbered controls [1..48] on screen"
            "ui_tap" -> "Tap #${args["index"] ?: "?"}"
            "ui_type" -> "Type into #${args["index"] ?: "?"}: \"${(args["text"] ?: "").take(28)}\""
            "ui_scroll" -> "Scroll screen ${args["direction"] ?: "down"}"
            "rag_search" -> "Search local memory: ${(args["query"] ?: "").take(32)}"
            "core_fact_save" -> "Pin Core Fact: ${(args["fact"] ?: "").take(32)}"
            "clipboard_vault_list" -> "Read recent Clipboard Vault clips"
            "device_status" -> "Read device battery, volume & thermal status"
            "set_volume" -> "Set media volume to ${args["percent"] ?: "50"}%"
            "set_extra_dim" -> "Set Extra Dim ${if (args["enabled"] == "false") "OFF" else "ON"}"
            "set_sleep_timer" -> "Set Sleep Timer (${args["minutes"] ?: "20"}m)"
            "apply_eq_preset" -> "Apply ${args["preset"] ?: "flat"} EQ preset"
            "intent_alarm" -> "Set alarm ${(args["hour"] ?: "7").padStart(2, '0')}:${(args["minute"] ?: "0").padStart(2, '0')} ${args["label"].orEmpty()}".trim()
            "intent_timer" -> "Set timer (${args["seconds"] ?: "300"}s) ${args["label"].orEmpty()}".trim()
            "intent_calendar" -> "Add calendar event: ${(args["title"] ?: "Reminder").take(30)}"
            "intent_launch_app" -> "Open app: ${(args["app_name"] ?: args["app"] ?: "").take(28)}"
            "mcp_list_tools" -> "List tools from Local MCP server"
            "mcp_call" -> "Run MCP tool: ${args["tool_name"] ?: args["name"] ?: "?"}"
            else -> "Run $name"
        }
        return AgentToolCall(
            id = "tc_" + UUID.randomUUID().toString().take(8),
            name = name,
            args = args,
            rawFormat = rawFormat,
            requiresConfirmation = requiresConfirmation(name),
            summary = summary
        )
    }
}

class AgentToolEngine(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val ragStore: AsmChatRagStore,
    private val salienceSensor: SlimeSalienceSensor,
    private val mcpClient: LocalMcpBridgeClient
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)

    private val activeConfirmLatch = AtomicReference<CountDownLatch?>(null)

    // Guard #1: Store ONLY lightweight metadata snapshots, NEVER raw AccessibilityNodeInfo instances!
    @Volatile
    private var lastIndexedSnapshot: List<FloatingAccessibilityService.Companion.IndexedUiNode> = emptyList()

    @Volatile
    private var lastUiMarks: List<AgentGroundingCore.UiMarkNode> = emptyList()

    @Volatile
    private var lastUiFingerprint: AgentGroundingCore.TreeFingerprint? = null

    private val dispatchGuard = AgentGroundingCore.DispatchStateGuard()

    fun resetCancellation() {
        cancelled.set(false)
        activeConfirmLatch.getAndSet(null)?.countDown()
    }

    fun cancel() {
        cancelled.set(true)
        activeConfirmLatch.getAndSet(null)?.countDown()
    }

    fun isCancelled(): Boolean = cancelled.get()

    private fun tryActiveTurboClient(): DaemonTransportClient? {
        if (!prefs.getBoolean(AgentTurboBackend.KEY_AGENT_TURBO_ENABLED, false)) return null
        val client = DaemonTransportClient(context.applicationContext, prefs) { null }
        client.probeSessionBlocking()
        return if (client.isDaemonAlive()) client else {
            client.detach()
            null
        }
    }

    /**
     * Executes a single parsed AgentToolCall.
     * For UI automation (ui_tap / ui_type / ui_scroll), temporarily hides the floating card (~150ms)
     * via hideOverlayBeforeGesture so our own floating window never intercepts the dispatched gesture (Guard #1).
     */
    fun executeTool(
        call: AgentToolCall,
        hideOverlayBeforeGesture: (actionAfterHide: () -> Boolean) -> Boolean
    ): AgentToolResult {
        if (cancelled.get()) {
            return AgentToolResult(false, call.name, "Cancelled by user.")
        }
        return when (call.name) {
            "device_status" -> {
                val hw = salienceSensor.evaluateHardwareState(context, prefs)
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val volPct = if (am != null) {
                    val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / maxV
                } else -1
                val dimOn = prefs.getBoolean("extra_dim_enabled", false)
                val obs = "MediaVol=$volPct%, ExtraDim=$dimOn, Battery=${hw.batteryPct}%, Warm=${hw.isThermalWarm}, AudioGear=${hw.audioGearConnected}, Mode=${ragStore.getFtsEngineLabel()}"
                AgentToolResult(true, call.name, obs, isMutating = false)
            }

            "rag_search" -> {
                val q = call.args["query"].orEmpty().trim()
                val chunks = ragStore.searchTopChunks(q, 3)
                val facts = ragStore.buildWorkingMemoryBlock(q)
                val body = buildString {
                    if (facts.isNotBlank()) appendLine(facts)
                    if (chunks.isEmpty()) {
                        append("No matching local memories found.")
                    } else {
                        chunks.forEachIndexed { idx, c ->
                            appendLine("[${idx + 1}] ${c.docTitle}: ${c.chunkText.take(220)}")
                        }
                    }
                }.trim()
                AgentToolResult(true, call.name, body, isMutating = false)
            }

            "core_fact_save" -> {
                val fact = call.args["fact"].orEmpty().trim()
                if (fact.length < 3) {
                    AgentToolResult(false, call.name, "Fact text was empty.")
                } else {
                    val saved = ragStore.upsertCoreFact(fact, category = "agent", pinned = true)
                    AgentToolResult(saved != null, call.name, if (saved != null) "Pinned fact to Core Brain: $fact" else "Could not save fact.", isMutating = true)
                }
            }

            "clipboard_vault_list" -> {
                val clips = ragStore.listClipboardVault(5)
                if (clips.isEmpty()) {
                    AgentToolResult(true, call.name, "Clipboard Vault is currently empty.")
                } else {
                    val text = clips.mapIndexed { idx, c ->
                        "[${idx + 1}] (${c.kind}) ${c.summary}: ${c.rawText.take(120)}"
                    }.joinToString("\n")
                    AgentToolResult(true, call.name, text)
                }
            }

            "set_volume" -> {
                val pct = call.args["percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: 50
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null) {
                    if (am.isVolumeFixed) {
                        AgentToolResult(false, call.name, "Audio output has fixed volume.")
                    } else {
                        val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val ok = runCatching {
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, (pct * maxV) / 100, 0)
                        }.isSuccess
                        if (ok) {
                            AgentToolResult(true, call.name, "Set media volume to $pct%.", isMutating = true)
                        } else {
                            AgentToolResult(false, call.name, "Do Not Disturb or system policy blocked volume change.")
                        }
                    }
                } else {
                    AgentToolResult(false, call.name, "AudioManager unavailable.")
                }
            }

            "set_extra_dim" -> {
                val enabled = call.args["enabled"]?.lowercase(Locale.US) != "false"
                prefs.edit().putBoolean("extra_dim_enabled", enabled).apply()
                AgentToolResult(true, call.name, "Extra Dim set to ${if (enabled) "ON" else "OFF"}.", isMutating = true)
            }

            "set_sleep_timer" -> {
                val mins = call.args["minutes"]?.toIntOrNull()?.coerceIn(0, 180) ?: 20
                val endMs = if (mins > 0) System.currentTimeMillis() + mins * 60_000L else 0L
                prefs.edit().putLong("sleep_timer_end_ms", endMs).apply()
                AgentToolResult(true, call.name, if (mins > 0) "Sleep timer armed for ${mins}m." else "Sleep timer cancelled.", isMutating = true)
            }

            "apply_eq_preset" -> {
                val preset = call.args["preset"]?.trim()?.lowercase(Locale.US)
                    ?.takeIf { it in setOf("flat", "bass", "vocal", "treble") } ?: "flat"
                prefs.edit().putString("eq_preset", preset).apply()
                AgentToolResult(true, call.name, "Applied $preset EQ preset.", isMutating = true)
            }

            "ui_inspect" -> {
                if (!FloatingAccessibilityService.isConnected()) {
                    AgentToolResult(false, call.name, "Accessibility Service is not enabled. Enable FloatingVolume Accessibility first.")
                } else {
                    val nodes = FloatingAccessibilityService.inspectInteractiveNodes(context.packageName, AgentGroundingCore.MAX_MARKS)
                    val resolved = if (nodes.isNotEmpty()) {
                        nodes
                    } else {
                        FloatingAccessibilityService.getLastNonFerriteSnapshot().first
                    }
                    lastIndexedSnapshot = resolved
                    val rawMarks = resolved.map { n ->
                        AgentGroundingCore.UiMarkNode(
                            index = n.index,
                            role = n.role,
                            label = n.label,
                            left = n.left,
                            top = n.top,
                            right = n.right,
                            bottom = n.bottom,
                            isClickable = n.isClickable,
                            isEditable = n.isEditable,
                            isScrollable = n.isScrollable,
                            isPassword = n.role == "PasswordField",
                            viewIdResName = n.viewIdResName,
                            packageName = n.packageName
                        )
                    }
                    val curMarks = AgentGroundingCore.SetOfMarkFormatter.buildMarks(rawMarks, AgentGroundingCore.MAX_MARKS)
                    val prevMarks = lastUiMarks
                    lastUiMarks = curMarks
                    lastUiFingerprint = FloatingAccessibilityService.buildTreeFingerprint(
                        pkgName = curMarks.firstOrNull()?.packageName.orEmpty(),
                        marks = curMarks,
                        target = null
                    )
                    if (curMarks.isEmpty()) {
                        AgentToolResult(true, call.name, "No external app UI controls cached or visible (Ferrite itself is foregrounded).")
                    } else {
                        val rendered = AgentGroundingCore.UiTreeDeltaBuilder.buildDeltaOrFull(
                            previous = prevMarks,
                            current = curMarks,
                            maxChars = AgentGroundingCore.MAX_OUTPUT_CHARS
                        )
                        val headerNote = if (nodes.isEmpty()) {
                            val cachedPkg = FloatingAccessibilityService.getLastNonFerriteSnapshot().second.ifBlank { "previous app" }
                            "Cached snapshot from $cachedPkg (${curMarks.size} marks, passwords redacted):"
                        } else {
                            "Grounded ${curMarks.size} marks (passwords redacted):"
                        }
                        AgentToolResult(true, call.name, "$headerNote\n$rendered")
                    }
                }
            }

            "ui_tap" -> {
                val idx = call.args["index"]?.toIntOrNull()
                val target = lastIndexedSnapshot.firstOrNull { it.index == idx }
                val markTarget = lastUiMarks.firstOrNull { it.index == idx }
                if (!FloatingAccessibilityService.isConnected()) {
                    AgentToolResult(false, call.name, "Accessibility Service is not enabled.")
                } else if (target == null) {
                    AgentToolResult(false, call.name, "UI index #$idx not found. Run ui_inspect first.")
                } else {
                    val actionKey = "tap_${target.index}_${call.id}"
                    if (!dispatchGuard.canDispatchOrRetry(actionKey)) {
                        AgentToolResult(false, call.name, "Action already dispatched; automatic retry blocked.")
                    } else {
                        val expectedFp = lastUiFingerprint
                        if (expectedFp != null) {
                            runCatching { Thread.sleep(AgentGroundingCore.SETTLE_DELAY_MS) }
                            val currentNodes = FloatingAccessibilityService.inspectInteractiveNodes(context.packageName, AgentGroundingCore.MAX_MARKS)
                            val curMarks = AgentGroundingCore.SetOfMarkFormatter.buildMarks(
                                currentNodes.map { n ->
                                    AgentGroundingCore.UiMarkNode(
                                        n.index, n.role, n.label, n.left, n.top, n.right, n.bottom,
                                        n.isClickable, n.isEditable, n.isScrollable, n.role == "PasswordField",
                                        n.viewIdResName, n.packageName
                                    )
                                }
                            )
                            val curMarkMatch = curMarks.firstOrNull { it.viewIdResName.isNotBlank() && it.viewIdResName == target.viewIdResName }
                                ?: curMarks.firstOrNull { it.index == target.index }
                            val curFp = FloatingAccessibilityService.buildTreeFingerprint(
                                pkgName = curMarks.firstOrNull()?.packageName.orEmpty(),
                                marks = curMarks,
                                target = curMarkMatch
                            ).copy(sequenceToken = expectedFp.sequenceToken)
                            val verify = AgentGroundingCore.StaleTreeVerifier.verifyPreDispatch(
                                expected = expectedFp,
                                current = curFp,
                                expectedBounds = markTarget?.toRect(),
                                currentBounds = curMarkMatch?.toRect(),
                                density = FloatingAccessibilityService.getActiveDisplayDensity()
                            )
                            if (verify != AgentGroundingCore.VerifyResult.OK) {
                                dispatchGuard.markFailed(actionKey)
                                AgentToolResult(false, call.name, "Aborted stale ui_tap ($verify). Run ui_inspect again.")
                            } else {
                                if (!dispatchGuard.markDispatched(actionKey)) {
                                    AgentToolResult(false, call.name, "Action already dispatched; automatic retry blocked.")
                                } else {
                                    val ok = hideOverlayBeforeGesture {
                                        val a11yOk = FloatingAccessibilityService.tapIndexedNodeFresh(target)
                                        if (a11yOk) true else {
                                            val turbo = tryActiveTurboClient()
                                            if (turbo != null) {
                                                try {
                                                    val cx = (target.left + target.right) / 2
                                                    val cy = (target.top + target.bottom) / 2
                                                    AgentTurboBackend.tap(turbo, cx, cy)
                                                } finally {
                                                    turbo.detach()
                                                }
                                            } else false
                                        }
                                    }
                                    if (ok) dispatchGuard.markConfirmed(actionKey) else dispatchGuard.markFailed(actionKey)
                                    AgentToolResult(ok, call.name, if (ok) "Tapped [${target.index}] '${target.label}'." else "Failed to tap [${target.index}].", isMutating = true)
                                }
                            }
                        } else {
                            if (!dispatchGuard.markDispatched(actionKey)) {
                                AgentToolResult(false, call.name, "Action already dispatched; automatic retry blocked.")
                            } else {
                                val ok = hideOverlayBeforeGesture {
                                    val a11yOk = FloatingAccessibilityService.tapIndexedNodeFresh(target)
                                    if (a11yOk) true else {
                                        val turbo = tryActiveTurboClient()
                                        if (turbo != null) {
                                            try {
                                                val cx = (target.left + target.right) / 2
                                                val cy = (target.top + target.bottom) / 2
                                                AgentTurboBackend.tap(turbo, cx, cy)
                                            } finally {
                                                turbo.detach()
                                            }
                                        } else false
                                    }
                                }
                                if (ok) dispatchGuard.markConfirmed(actionKey) else dispatchGuard.markFailed(actionKey)
                                AgentToolResult(ok, call.name, if (ok) "Tapped [${target.index}] '${target.label}'." else "Failed to tap [${target.index}].", isMutating = true)
                            }
                        }
                    }
                }
            }

            "ui_type" -> {
                val idx = call.args["index"]?.toIntOrNull()
                val text = call.args["text"].orEmpty()
                val target = lastIndexedSnapshot.firstOrNull { it.index == idx }
                val isPasswordTarget = target?.role == "PasswordField"
                if (!FloatingAccessibilityService.isConnected()) {
                    AgentToolResult(false, call.name, "Accessibility Service is not enabled.")
                } else if (target == null) {
                    AgentToolResult(false, call.name, "UI index #$idx not found. Run ui_inspect first.")
                } else {
                    val actionKey = "type_${target.index}_${call.id}"
                    if (!dispatchGuard.markDispatched(actionKey)) {
                        AgentToolResult(false, call.name, "Action already dispatched; automatic retry blocked.")
                    } else {
                        val summary = TypingCascadePolicy.summarizeAttempt(text, isPassword = isPasswordTarget)
                        val ok = hideOverlayBeforeGesture {
                            // Levels 1..3 inside FloatingAccessibilityService (SET_TEXT -> IME_COMMIT -> CLIPBOARD_PASTE banned on secrets/passwords)
                            val a11yTyped = FloatingAccessibilityService.typeIntoIndexedNodeFresh(target, text)
                            if (a11yTyped) {
                                true
                            } else if (TypingCascadePolicy.isSingleLinePrintableAscii(text)) {
                                // Level 4: Shell input text fallback (printable single-line ASCII only)
                                val plan = AgentTurboBackend.classifyInputText(text)
                                val turbo = if (plan.useShellInput) tryActiveTurboClient() else null
                                if (turbo != null) {
                                    try {
                                        val cx = (target.left + target.right) / 2
                                        val cy = (target.top + target.bottom) / 2
                                        AgentTurboBackend.tap(turbo, cx, cy) && AgentTurboBackend.typeSimpleAscii(turbo, text)
                                    } finally {
                                        turbo.detach()
                                    }
                                } else false
                            } else {
                                false
                            }
                        }
                        if (ok) dispatchGuard.markConfirmed(actionKey) else dispatchGuard.markFailed(actionKey)
                        AgentToolResult(
                            ok,
                            call.name,
                            if (ok) "Entered $summary into [${target.index}] '${target.label}'." else "Could not type $summary into [${target.index}].",
                            isMutating = true
                        )
                    }
                }
            }

            "ui_scroll" -> {
                val dir = call.args["direction"]?.lowercase(Locale.US)?.ifBlank { "down" } ?: "down"
                if (!FloatingAccessibilityService.isConnected()) {
                    AgentToolResult(false, call.name, "Accessibility Service is not enabled.")
                } else {
                    val ok = hideOverlayBeforeGesture {
                        FloatingAccessibilityService.scrollScreen(dir)
                    }
                    AgentToolResult(ok, call.name, if (ok) "Scrolled $dir." else "Could not scroll $dir.", isMutating = true)
                }
            }

            "intent_alarm" -> {
                val hour = call.args["hour"]?.toIntOrNull()?.coerceIn(0, 23) ?: 7
                val min = call.args["minute"]?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                val label = call.args["label"].orEmpty().ifBlank { "FloatingVolume Alarm" }
                val res = AndroidIntentActionRunner.setAlarm(context, hour, min, label)
                AgentToolResult(res.first, call.name, res.second, isMutating = true)
            }

            "intent_timer" -> {
                val secs = call.args["seconds"]?.toIntOrNull()?.coerceIn(5, 86400) ?: 300
                val label = call.args["label"].orEmpty().ifBlank { "FloatingVolume Timer" }
                val res = AndroidIntentActionRunner.setTimer(context, secs, label)
                AgentToolResult(res.first, call.name, res.second, isMutating = true)
            }

            "intent_calendar" -> {
                val title = call.args["title"].orEmpty().ifBlank { "Reminder" }
                val offsetMin = call.args["minutes_from_now"]?.toIntOrNull()?.coerceIn(0, 43200) ?: 60
                val res = AndroidIntentActionRunner.addCalendarEvent(context, title, offsetMin, 30)
                AgentToolResult(res.first, call.name, res.second, isMutating = true)
            }

            "intent_launch_app" -> {
                val query = (call.args["app_name"] ?: call.args["app"]).orEmpty()
                val res = AndroidIntentActionRunner.launchAppByName(context, query)
                AgentToolResult(res.first, call.name, res.second, isMutating = true)
            }

            "mcp_list_tools" -> {
                if (!LocalMcpBridgeClient.isEnabled(prefs)) {
                    AgentToolResult(false, call.name, "Local MCP Bridge is OFF. Enable it in Customize -> Agent -> Advanced.")
                } else {
                    val res = mcpClient.listToolsSync(prefs)
                    AgentToolResult(res.ok, call.name, res.summary)
                }
            }

            "mcp_call" -> {
                if (!LocalMcpBridgeClient.isEnabled(prefs)) {
                    AgentToolResult(false, call.name, "Local MCP Bridge is OFF.")
                } else {
                    val tName = (call.args["tool_name"] ?: call.args["name"]).orEmpty().trim()
                    val argsJson = call.args["args_json"].orEmpty().ifBlank { "{}" }
                    val res = mcpClient.callToolSync(prefs, tName, argsJson)
                    AgentToolResult(res.ok, call.name, res.summary, isMutating = true)
                }
            }

            else -> AgentToolResult(false, call.name, "Unknown tool: ${call.name}")
        }
    }

    /**
     * Runs a bounded ReAct loop (max 4 tool calls) off the UI thread.
     * Supports immediate cancellation via cancel() ([Stop Agent]) and synchronous user confirmation latch
     * when a confirm-required tool is parsed.
     */
    fun runBoundedReActLoop(
        initialPrompt: String,
        modelIdOrName: String,
        generateStep: (stepPrompt: String, stepIndex: Int, onChunk: (String) -> Unit) -> String,
        onStepStatus: (String) -> Unit,
        onStreamChunk: (String) -> Unit,
        onRequestConfirm: (call: AgentToolCall, respond: (Boolean) -> Unit) -> Unit,
        hideOverlayBeforeGesture: (actionAfterHide: () -> Boolean) -> Boolean,
        isFullScreenChatForeground: Boolean = false,
        onToolTraceRecorded: ((toolName: String, ok: Boolean, durationMs: Long, observation: String) -> Unit)? = null,
        onRequestOrbHandoff: ((call: AgentToolCall) -> Unit)? = null,
        onConfirmTimedOut: ((call: AgentToolCall) -> Unit)? = null
    ): String {
        resetCancellation()
        val mcpEnabled = LocalMcpBridgeClient.isEnabled(prefs)
        val a11yConnected = FloatingAccessibilityService.isConnected()
        val toolHeader = AgentToolParser.buildNativeToolSystemPrompt(modelIdOrName, mcpEnabled, a11yConnected)

        val transcript = StringBuilder()
        transcript.appendLine(toolHeader)
        if (isFullScreenChatForeground) {
            transcript.appendLine("Note: You are currently inside Ferrite's full-screen Chat UI. Do NOT tap or type into Ferrite's own UI; interactive UI actions require handing off to the Floating Orb.")
        }
        transcript.appendLine()
        transcript.appendLine("User request: $initialPrompt")

        var finalAnswer = ""
        for (step in 1..MAX_REACT_STEPS) {
            if (cancelled.get()) {
                return if (finalAnswer.isNotBlank()) finalAnswer else "Stopped by user."
            }
            mainHandler.post { onStepStatus("Step $step/$MAX_REACT_STEPS · Thinking…") }

            val rawReply = generateStep(transcript.toString(), step) { chunk ->
                if (!cancelled.get()) {
                    onStreamChunk(chunk)
                }
            }
            if (cancelled.get()) {
                return AgentToolParser.sanitizeDisplayOutput(rawReply).ifBlank { "Stopped by user." }
            }

            val parsedCall = AgentToolParser.parseFirstToolCall(rawReply)
            if (parsedCall == null) {
                finalAnswer = AgentToolParser.sanitizeDisplayOutput(rawReply)
                break
            }

            if (step == MAX_REACT_STEPS) {
                finalAnswer = AgentToolParser.sanitizeDisplayOutput(rawReply)
                    .ifBlank { "Reached 4-step tool limit before executing ${parsedCall.name}." }
                break
            }

            // Full-Chat UI Automation Guard (Upgrade #2):
            // Never tap/type/scroll Ferrite's own Chat UI; offer 1-tap Hand Off to Floating Orb instead.
            if (isFullScreenChatForeground && parsedCall.name in setOf("ui_tap", "ui_type", "ui_scroll")) {
                val t0 = System.currentTimeMillis()
                mainHandler.post {
                    onStepStatus("Step $step/$MAX_REACT_STEPS · Floating Orb handoff required")
                    onRequestOrbHandoff?.invoke(parsedCall)
                }
                val obs = "Blocked self-targeting UI gesture (${parsedCall.name}) while Ferrite full-screen Chat is foregrounded. Shown 1-tap 'Hand Off to Floating Orb' button to run this on the target app."
                onToolTraceRecorded?.invoke(parsedCall.name, false, System.currentTimeMillis() - t0, obs)
                transcript.appendLine("Assistant called: ${parsedCall.name}(${parsedCall.args})")
                transcript.appendLine("Tool observation (${parsedCall.name}): $obs")
                transcript.appendLine("Tell the user concisely to tap 'Hand Off to Floating Orb' to execute this action over their target app.")
                finalAnswer = obs
                continue
            }

            // Full-Chat Read-Only UI Inspect Guard: use cached non-Ferrite snapshot instead of scanning Ferrite itself
            if (isFullScreenChatForeground && parsedCall.name == "ui_inspect") {
                val t0 = System.currentTimeMillis()
                mainHandler.post { onStepStatus("Step $step/$MAX_REACT_STEPS · Reading cached app snapshot…") }
                val (cachedNodes, cachedPkg, cachedMs) = FloatingAccessibilityService.getLastNonFerriteSnapshot()
                lastIndexedSnapshot = cachedNodes
                val ageSec = if (cachedMs > 0L) ((System.currentTimeMillis() - cachedMs) / 1000L).coerceAtLeast(0L) else -1L
                val obs = if (cachedNodes.isEmpty()) {
                    "No prior non-Ferrite foreground app snapshot is cached yet. Switch to your target app and use the Floating Orb to inspect live UI controls."
                } else {
                    val mapText = cachedNodes.joinToString("\n") { n ->
                        val tags = buildList {
                            if (n.isClickable) add("tap")
                            if (n.isEditable) add("edit")
                            if (n.isScrollable) add("scroll")
                        }.joinToString("/")
                        "[${n.index}] ${n.role} '${n.label}' ($tags)"
                    }
                    "Cached snapshot from ${cachedPkg.ifBlank { "previous app" }} (${ageSec}s ago, ${cachedNodes.size} controls, passwords redacted):\n$mapText"
                }
                val ok = cachedNodes.isNotEmpty()
                onToolTraceRecorded?.invoke(parsedCall.name, ok, System.currentTimeMillis() - t0, obs)
                transcript.appendLine("Assistant called: ui_inspect()")
                transcript.appendLine("Tool observation (ui_inspect): ${obs.take(1200)}")
                transcript.appendLine("Continue with the next tool if needed, or give the concise final answer.")
                finalAnswer = obs
                continue
            }

            // Safety gate: Auto-run safe tools; confirm mutating UI/Intent/MCP actions with monotonic 90s auto-decline timeout (v6.1)
            val displayCall = when (parsedCall.name) {
                "ui_tap" -> {
                    val idx = parsedCall.args["index"]?.toIntOrNull()
                    val node = lastIndexedSnapshot.firstOrNull { it.index == idx }
                    if (node != null && node.label.isNotBlank()) {
                        parsedCall.copy(summary = "Tap #${node.index} \"${node.label.take(28)}\"")
                    } else parsedCall
                }
                "ui_type" -> {
                    val idx = parsedCall.args["index"]?.toIntOrNull()
                    val node = lastIndexedSnapshot.firstOrNull { it.index == idx }
                    val typed = (parsedCall.args["text"] ?: "").take(24)
                    if (node != null && node.label.isNotBlank()) {
                        parsedCall.copy(summary = "Type into #${node.index} \"${node.label.take(20)}\": \"$typed\"")
                    } else parsedCall
                }
                else -> parsedCall
            }
            var approved = !displayCall.requiresConfirmation
            var timedOut = false
            if (displayCall.requiresConfirmation) {
                mainHandler.post { onStepStatus("Step $step/$MAX_REACT_STEPS · Awaiting confirm: ${displayCall.summary}") }
                val latch = CountDownLatch(1)
                activeConfirmLatch.set(latch)
                val decision = AtomicBoolean(false)
                val deadlineElapsedMs = SystemClock.elapsedRealtime() + CONFIRM_TIMEOUT_MS
                mainHandler.post {
                    onRequestConfirm(displayCall) { ok ->
                        decision.set(ok)
                        latch.countDown()
                    }
                }
                while (!cancelled.get()) {
                    if (latch.await(200L, TimeUnit.MILLISECONDS)) break
                    if (SystemClock.elapsedRealtime() >= deadlineElapsedMs) {
                        timedOut = true
                        latch.countDown()
                        break
                    }
                }
                activeConfirmLatch.compareAndSet(latch, null)
                if (cancelled.get()) {
                    mainHandler.post { onStepStatus("Cancelled by user") }
                    return "Cancelled by user."
                }
                approved = !timedOut && decision.get()
            }

            if (!approved) {
                val reason = if (timedOut) {
                    mainHandler.post {
                        onStepStatus("⏱ Confirmation timed out after 90s (auto-declined)")
                        onConfirmTimedOut?.invoke(displayCall)
                    }
                    "⏱ Confirmation timed out after 90s (auto-declined)."
                } else {
                    mainHandler.post { onStepStatus("Cancelled by user") }
                    "Cancelled by user."
                }
                onToolTraceRecorded?.invoke(displayCall.name, false, 0L, reason)
                transcript.appendLine("Assistant called: ${displayCall.name}")
                transcript.appendLine("Tool observation (${displayCall.name}): $reason")
                transcript.appendLine("Briefly acknowledge and finish without retrying the declined action.")
                continue
            }

            mainHandler.post { onStepStatus("Step $step/$MAX_REACT_STEPS · Running ${parsedCall.name}…") }
            val stepStartMs = System.currentTimeMillis()
            val result = executeTool(parsedCall, hideOverlayBeforeGesture)
            val elapsedMs = (System.currentTimeMillis() - stepStartMs).coerceAtLeast(1L)
            onToolTraceRecorded?.invoke(parsedCall.name, result.ok, elapsedMs, result.observation)
            transcript.appendLine("Assistant called: ${parsedCall.name}(${parsedCall.args})")
            transcript.appendLine("Tool observation (${parsedCall.name}): ${result.observation.take(1200)}")
            transcript.appendLine("Continue with the next tool if needed, or give the concise final answer.")
            finalAnswer = result.observation
        }
        return finalAnswer.trim()
    }

    companion object {
        const val MAX_REACT_STEPS = 4
        const val CONFIRM_TIMEOUT_MS = 90_000L
    }
}
