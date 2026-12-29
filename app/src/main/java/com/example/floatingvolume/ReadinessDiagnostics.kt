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
        val privacyStampCacheSize: Int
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
        return buildString(512) {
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
            appendLine("  \"security\": {")
            appendLine("    \"logScrubberSelfTestOk\": ${s.logScrubberSelfTestOk},")
            appendLine("    \"privacyStampCacheSize\": ${s.privacyStampCacheSize}")
            appendLine("  }")
            append("}")
        }
    }
}
