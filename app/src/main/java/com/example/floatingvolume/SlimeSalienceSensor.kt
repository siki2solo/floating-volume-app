package com.example.floatingvolume

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Deterministic Zero-LLM Living Slime Sensor & Privacy-Safe Clipboard Analyzer (v6.0 Wave 1):
 * - Guard #2: Reads ClipboardManager ONLY after floating card focus (onWindowFocusChanged(true)),
 *   checks primaryClipDescription?.timestamp (metadata-only, zero Android 12+ paste toast),
 *   skips ClipDescription.EXTRA_IS_SENSITIVE (API 33+ passwords/OTPs), and touches primaryClip
 *   only when the timestamp changed.
 * - Guard #3: AudioDeviceCallback cleanly registered and unregistered via unregister(context)
 *   in FloatingVolumeService.onDestroy(). Zero background polling timers.
 */
class SlimeSalienceSensor {

    data class HardwareSalienceState(
        val audioGearConnected: Boolean,
        val isWarm: Boolean,
        val isLowBattery: Boolean,
        val suggestionText: String?,
        val batteryPct: Int = 100
    ) {
        val isThermalWarm: Boolean
            get() = isWarm
    }

    enum class ClipboardNudgeKind { MATH, URL, LONG_TEXT, STRUCTURED }

    data class ClipboardNudge(
        val kind: ClipboardNudgeKind,
        val badge: String,
        val preview: String,
        val rawText: String,
        val primaryActionLabel: String,
        val mathAnswer: String?,
        val suggestedPrompt: String
    )

    private var audioCallback: AudioDeviceCallback? = null
    private var lastClipTimestampMs: Long = -1L
    private var lastClipHash: String = ""

    fun registerAudioSensor(
        context: Context,
        handler: Handler,
        onAudioGearChanged: (Boolean) -> Unit
    ) {
        unregisterAudioSensor(context)
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                onAudioGearChanged(isAudioGearConnected(am))
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                onAudioGearChanged(isAudioGearConnected(am))
            }
        }
        audioCallback = cb
        runCatching { am.registerAudioDeviceCallback(cb, handler) }
        onAudioGearChanged(isAudioGearConnected(am))
    }

    fun unregisterAudioSensor(context: Context) {
        val cb = audioCallback ?: return
        audioCallback = null
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { am.unregisterAudioDeviceCallback(cb) }
    }

    fun isAudioGearConnected(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return isAudioGearConnected(am)
    }

    private fun isAudioGearConnected(am: AudioManager): Boolean {
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return false
        return outputs.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
    }

    fun evaluateHardwareState(context: Context, prefs: SharedPreferences): HardwareSalienceState {
        if (!prefs.getBoolean(KEY_PROACTIVE_SENSORS_ENABLED, DEFAULT_PROACTIVE_SENSORS)) {
            return HardwareSalienceState(false, false, false, null)
        }
        val audioGear = isAudioGearConnected(context)
        val isWarm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_MODERATE
            }.getOrDefault(false)
        } else {
            false
        }

        val batteryPct = runCatching {
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
            if (level >= 0) ((level * 100) / scale).coerceIn(0, 100) else 100
        }.getOrDefault(100)

        val isLowBattery = runCatching {
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            !charging && batteryPct <= 15
        }.getOrDefault(false)

        val dimOn = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        val suggestion = when {
            isWarm && !dimOn -> "Phone feels warm · Enable Extra Dim?"
            isLowBattery && !dimOn -> "Battery low · Enable Extra Dim?"
            else -> null
        }
        return HardwareSalienceState(audioGear, isWarm, isLowBattery, suggestion, batteryPct)
    }

    /**
     * Guard #2: MUST ONLY be invoked after the floating card gains focus (onWindowFocusChanged(true)).
     * Checks metadata timestamp & EXTRA_IS_SENSITIVE first so Android 12+ paste toast never fires spuriously
     * and passwords/OTPs are never touched.
     */
    fun inspectClipboardOnWindowFocus(
        context: Context,
        prefs: SharedPreferences
    ): ClipboardNudge? {
        if (!prefs.getBoolean(KEY_CLIPBOARD_NUDGE_ENABLED, DEFAULT_CLIPBOARD_NUDGE)) return null
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        if (!cm.hasPrimaryClip()) return null

        val desc = cm.primaryClipDescription ?: return null

        // Guard #2a: Skip sensitive clipboard content (API 33+ passwords, OTPs, credentials)
        val extras = desc.extras
        val isSensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
        } else {
            extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        }
        if (isSensitive) return null

        val hasTextMime = desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
        if (!hasTextMime) return null

        // Guard #2b: Check metadata-only timestamp BEFORE reading primaryClip
        val ts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) desc.timestamp else 0L
        if (ts > 0L && ts == lastClipTimestampMs) {
            return null
        }

        val raw = runCatching {
            cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
        }.getOrNull().orEmpty()
        if (ts > 0L) {
            lastClipTimestampMs = ts
        }
        if (raw.length < 3 || raw.length > 4000) return null

        val hash = sha256Short(raw)
        if (hash == lastClipHash) return null
        lastClipHash = hash

        val mathAns = evaluateSimpleMath(raw)
        if (mathAns != null) {
            return ClipboardNudge(
                kind = ClipboardNudgeKind.MATH,
                badge = "🧮 Math Clip",
                preview = "${raw.take(36)} = $mathAns",
                rawText = raw,
                primaryActionLabel = "Copy $mathAns",
                mathAnswer = mathAns,
                suggestedPrompt = "Explain the calculation: $raw"
            )
        }

        val extracted = AsmChatRagStore.extractStructuredClip(raw)
        if (extracted.links.isNotEmpty()) {
            return ClipboardNudge(
                kind = ClipboardNudgeKind.URL,
                badge = "🔗 Link Clip",
                preview = extracted.links.first().take(48),
                rawText = raw,
                primaryActionLabel = "Save Vault",
                mathAnswer = null,
                suggestedPrompt = "Summarize or explain what this copied link/text is about:\n${raw.take(800)}"
            )
        }

        if (raw.length >= 90) {
            return ClipboardNudge(
                kind = ClipboardNudgeKind.LONG_TEXT,
                badge = "📋 Copied Note",
                preview = raw.replace("\n", " ").take(54) + "…",
                rawText = raw,
                primaryActionLabel = "Summarize",
                mathAnswer = null,
                suggestedPrompt = "Summarize this copied text in 3 concise bullets:\n${raw.take(1200)}"
            )
        }

        if (extracted.numbers.isNotEmpty() || extracted.emails.isNotEmpty()) {
            return ClipboardNudge(
                kind = ClipboardNudgeKind.STRUCTURED,
                badge = "📌 ${extracted.summaryLine}",
                preview = raw.replace("\n", " ").take(48),
                rawText = raw,
                primaryActionLabel = "Save Vault",
                mathAnswer = null,
                suggestedPrompt = "Help me organize these copied details:\n${raw.take(600)}"
            )
        }
        return null
    }

    private fun sha256Short(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    }

    private class MathExprParser(private val tokens: String) {
        private var pos = 0

        fun parseAll(): Double {
            val v = parseExpr()
            return if (pos == tokens.length) v else Double.NaN
        }

        private fun parseExpr(): Double {
            var value = parseTerm()
            while (pos < tokens.length) {
                when (tokens[pos]) {
                    '+' -> { pos++; value += parseTerm() }
                    '-' -> { pos++; value -= parseTerm() }
                    else -> break
                }
            }
            return value
        }

        private fun parseTerm(): Double {
            var value = parseFactor()
            while (pos < tokens.length) {
                when (tokens[pos]) {
                    '*' -> { pos++; value *= parseFactor() }
                    '/' -> {
                        pos++
                        val d = parseFactor()
                        if (abs(d) < 1e-12) return Double.NaN
                        value /= d
                    }
                    '%' -> { pos++; value /= 100.0 }
                    else -> break
                }
            }
            return value
        }

        private fun parseFactor(): Double {
            if (pos >= tokens.length) return Double.NaN
            if (tokens[pos] == '+') { pos++; return parseFactor() }
            if (tokens[pos] == '-') { pos++; return -parseFactor() }
            if (tokens[pos] == '(') {
                pos++
                val inner = parseExpr()
                if (pos >= tokens.length || tokens[pos] != ')') return Double.NaN
                pos++
                return inner
            }
            val start = pos
            var dotSeen = false
            while (pos < tokens.length && (tokens[pos].isDigit() || (tokens[pos] == '.' && !dotSeen))) {
                if (tokens[pos] == '.') dotSeen = true
                pos++
            }
            if (pos == start) return Double.NaN
            return tokens.substring(start, pos).toDoubleOrNull() ?: Double.NaN
        }
    }

    companion object {
        const val KEY_PROACTIVE_SENSORS_ENABLED = "v60_proactive_sensors_enabled"
        const val KEY_CLIPBOARD_NUDGE_ENABLED = "v60_clipboard_nudge_enabled"
        const val DEFAULT_PROACTIVE_SENSORS = true
        const val DEFAULT_CLIPBOARD_NUDGE = true

        fun isProactiveSensorsEnabled(prefs: SharedPreferences): Boolean =
            prefs.getBoolean(KEY_PROACTIVE_SENSORS_ENABLED, DEFAULT_PROACTIVE_SENSORS)

        fun isClipboardNudgeEnabled(prefs: SharedPreferences): Boolean =
            prefs.getBoolean(KEY_CLIPBOARD_NUDGE_ENABLED, DEFAULT_CLIPBOARD_NUDGE)

        private val MATH_CHARS_RX = Regex("""^[0-9.+\-*/()%\s]{3,48}$""")
        private val HAS_OP_RX = Regex("""[+\-*/]""")

        /**
         * Safe zero-eval recursive-descent arithmetic evaluator for simple copied expressions.
         */
        fun evaluateSimpleMath(raw: String): String? {
            val s = raw.trim().replace("×", "*").replace("÷", "/")
            if (!MATH_CHARS_RX.matches(s) || !HAS_OP_RX.containsMatchIn(s)) return null
            // Avoid mistaking phone numbers/dates like 2026-12-14 for subtraction unless clean spaces/ops
            if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(s)) return null
            val tokens = s.replace(" ", "")
            val result = runCatching { MathExprParser(tokens).parseAll() }.getOrDefault(Double.NaN)
            if (result.isNaN() || result.isInfinite()) return null
            val rounded = result.roundToLong()
            return if (abs(result - rounded.toDouble()) < 1e-6) {
                rounded.toString()
            } else {
                String.format(Locale.US, "%.4f", result).trimEnd('0').trimEnd('.')
            }
        }
    }
}
