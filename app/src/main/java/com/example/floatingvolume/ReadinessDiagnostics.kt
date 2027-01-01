package com.example.floatingvolume

/**
 * Pure-Kotlin Readiness Diagnostics JSON builder (v7.7 Pass 1).
 * 100% free of android.*, org.json.*, and AI SDK imports for pure-JVM testing.
 * All text fields are scrubbed through LogScrubber before emission.
 */
object ReadinessDiagnostics {
    const val DIAGNOSTICS_SUBDIR = "diagnostics"
    const val READINESS_FILE_NAME = "readiness.json"

    data class ReadinessSnapshot(
        val timestampMs: Long,
        val versionName: String,
        val versionCode: Int,
        val apiLevel: Int,
        val memoryTier: String,
        val memoryReason: String,
        val availableRamMb: Int,
        val totalRamMb: Int,
        val isLowMemory: Boolean,
        val thermalSevere: Boolean,
        val wifiConnected: Boolean,
        val devOptionsEnabled: Boolean,
        val batteryUnrestricted: Boolean,
        val accessibilityEnabled: Boolean,
        val daemonRunning: Boolean,
        val termuxBridgeActive: Boolean,
        val logScrubberSelfTestOk: Boolean,
        val privacyStampCacheSize: Int,
        val voiceAsrEdition: String = "unknown",
        val voiceInstalledModelCount: Int = 0,
        val voiceActiveSlotA: String = "android_stt",
        val voiceActiveSlotB: String = "none",
        val voiceClipCount: Int = 0,
        val voiceFreeSpaceMb: Long = 0L
    )

    private fun jsonEscape(raw: String): String {
        val scrubbed = LogScrubber.scrub(raw)
        val sb = StringBuilder(scrubbed.length + 16)
        sb.append('"')
        for (c in scrubbed) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append("\\u")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun buildReadinessJson(s: ReadinessSnapshot): String {
        return buildString(640) {
            appendLine("{")
            appendLine("  \"schema\": \"ferrite.readiness.v1\",")
            appendLine("  \"timestampMs\": ${s.timestampMs},")
            appendLine("  \"versionName\": ${jsonEscape(s.versionName)},")
            appendLine("  \"versionCode\": ${s.versionCode},")
            appendLine("  \"apiLevel\": ${s.apiLevel},")
            appendLine("  \"memory\": {")
            appendLine("    \"tier\": ${jsonEscape(s.memoryTier)},")
            appendLine("    \"reason\": ${jsonEscape(s.memoryReason)},")
            appendLine("    \"availableRamMb\": ${s.availableRamMb},")
            appendLine("    \"totalRamMb\": ${s.totalRamMb},")
            appendLine("    \"isLowMemory\": ${s.isLowMemory},")
            appendLine("    \"thermalSevere\": ${s.thermalSevere}")
            appendLine("  },")
            appendLine("  \"readiness\": {")
            appendLine("    \"wifiConnected\": ${s.wifiConnected},")
            appendLine("    \"devOptionsEnabled\": ${s.devOptionsEnabled},")
            appendLine("    \"batteryUnrestricted\": ${s.batteryUnrestricted},")
            appendLine("    \"accessibilityEnabled\": ${s.accessibilityEnabled},")
            appendLine("    \"daemonRunning\": ${s.daemonRunning},")
            appendLine("    \"termuxBridgeActive\": ${s.termuxBridgeActive}")
            appendLine("  },")
            appendLine("  \"voice\": {")
            appendLine("    \"edition\": ${jsonEscape(s.voiceAsrEdition)},")
            appendLine("    \"installedModels\": ${s.voiceInstalledModelCount.coerceAtLeast(0)},")
            appendLine("    \"slotA\": ${jsonEscape(s.voiceActiveSlotA)},")
            appendLine("    \"slotB\": ${jsonEscape(s.voiceActiveSlotB)},")
            appendLine("    \"savedClips\": ${s.voiceClipCount.coerceAtLeast(0)},")
            appendLine("    \"freeSpaceMb\": ${s.voiceFreeSpaceMb.coerceAtLeast(0L)}")
            appendLine("  },")
            appendLine("  \"security\": {")
            appendLine("    \"logScrubberSelfTestOk\": ${s.logScrubberSelfTestOk},")
            appendLine("    \"privacyStampCacheSize\": ${s.privacyStampCacheSize}")
            appendLine("  }")
            append("}")
        }
    }

    /**
     * Pure-Kotlin 5-item deduplicated ring for Quick Shell recent commands.
     * Drops secret/token-bearing lines so credentials never enter history chips.
     */
    const val MAX_SHELL_HISTORY = 5

    private val SECRET_CMD_MARKERS = listOf(
        "bearer ", "authorization:", "voice_asr_token", "termux_bridge_token",
        "hf_token", "hf_", "asm_hf_bearer", "mcp_bearer", "app_lock_secret",
        "duress_secret", "adbkey", "api_key=", "apikey=", "password=", "passwd=", "secret="
    )

    fun pushShellHistory(existing: List<String>, rawCommand: String): List<String> {
        val clean = LogScrubber.scrub(rawCommand.trim())
        if (clean.isEmpty() || clean.length > 256) return existing.take(MAX_SHELL_HISTORY)
        val lower = clean.lowercase(java.util.Locale.ROOT)
        if (SECRET_CMD_MARKERS.any { lower.contains(it) }) return existing.take(MAX_SHELL_HISTORY)
        val dedup = existing.filter { it != clean }
        return (listOf(clean) + dedup).take(MAX_SHELL_HISTORY)
    }

    /**
     * Formats timed temp-unlock remaining duration in compact monospace-friendly form.
     * Returns "Until Screen Off" for screen-off locks, null when expired/inactive.
     */
    fun formatTempUnlockRemaining(
        nowElapsedMs: Long,
        setElapsedMs: Long,
        untilElapsedMs: Long,
        untilScreenOff: Boolean
    ): String? {
        if (untilScreenOff) return "Until Screen Off"
        if (untilElapsedMs <= 0L) return null
        if (setElapsedMs > 0L && nowElapsedMs < setElapsedMs) return null
        val remMs = untilElapsedMs - nowElapsedMs
        if (remMs <= 0L) return null
        val totalSec = (remMs + 999L) / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return if (mins > 0L) {
            "${mins}m ${secs.toString().padStart(2, '0')}s left"
        } else {
            "${secs}s left"
        }
    }
}
