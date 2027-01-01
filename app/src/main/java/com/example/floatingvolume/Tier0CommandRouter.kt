package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import java.util.Locale

/**
 * Tier-0 Deterministic Command Fast-Path (<5 ms, zero LLM wake-up).
 *
 * Parses direct utility commands (volume, brightness, extra dim, sleep timer, handle presets)
 * before waking FunctionGemma or any chat LLM, snapshots prior device state, applies immediately
 * (with Settings.System.canWrite() guard before brightness writes), and supports 5-second Undo/Revert.
 */
object Tier0CommandRouter {

    const val FIELD_VOLUME_MUSIC = "volume_music"
    const val FIELD_VOLUME_RING = "volume_ring"
    const val FIELD_VOLUME_ALARM = "volume_alarm"
    const val FIELD_VOLUME_NOTIFICATION = "volume_notification"
    const val FIELD_BRIGHTNESS = "brightness"
    const val FIELD_EXTRA_DIM = "extra_dim"
    const val FIELD_SLEEP_TIMER = "sleep_timer"
    const val FIELD_PRESET = "preset"
    const val FIELD_EQ = "eq"
    const val EXTRA_CHANGED_FIELDS = "snap_changed_fields"

    data class ActionUndoSnapshot(
        val musicVolume: Int,
        val ringVolume: Int,
        val alarmVolume: Int,
        val notificationVolume: Int,
        val brightnessRaw: Int,
        val brightnessMode: Int,
        val extraDimEnabled: Boolean,
        val extraDimOpacityPct: Int,
        val sleepTimerMinutes: Int,
        val sleepTimerEndAtMs: Long,
        val activePresetId: String,
        val eqPresetId: String = "flat",
        val changedFields: Set<String> = emptySet(),
        val capturedAtMs: Long = System.currentTimeMillis()
    )

    data class ParsedCommand(
        val toolName: String,
        val args: Map<String, String>,
        val humanSummary: String
    )

    data class ExecutionResult(
        val matched: Boolean,
        val executed: Boolean,
        val summary: String,
        val snapshot: ActionUndoSnapshot? = null,
        val needsWriteSettingsPermission: Boolean = false
    )

    private val volumeRx = Regex(
        """^(?:set\s+)?(?:(media|music|ring|ringer|alarm|notif|notification)\s+)?(?:vol|volume)(?:\s+to)?\s+(\d{1,3})\s*%?$""",
        RegexOption.IGNORE_CASE
    )
    private val volumeStreamAfterRx = Regex(
        """^(?:set\s+)?(?:vol|volume)\s+(media|music|ring|ringer|alarm|notif|notification)\s+(\d{1,3})\s*%?$""",
        RegexOption.IGNORE_CASE
    )
    private val muteRx = Regex(
        """^(mute|unmute)(?:\s+(media|music|ring|alarm))?$""",
        RegexOption.IGNORE_CASE
    )
    private val brightnessRx = Regex(
        """^(?:set\s+)?(?:screen\s+)?(?:bright|brightness)(?:\s+to)?\s+(\d{1,3})\s*%?$""",
        RegexOption.IGNORE_CASE
    )
    private val extraDimRx = Regex(
        """^(?:turn\s+|set\s+|toggle\s+)?extra\s*dim(?:\s+(on|off|enable|disable|true|false|\d{1,2}%?))?$""",
        RegexOption.IGNORE_CASE
    )
    private val sleepTimerRx = Regex(
        """^(?:set\s+|start\s+)?sleep\s*timer(?:\s+(?:for\s+)?(off|cancel|stop|0|\d{1,3}\s*(?:m|min|mins|minute|minutes)?))?$""",
        RegexOption.IGNORE_CASE
    )
    private val presetRx = Regex(
        """^(?:apply\s+|switch\s+|set\s+)?(?:handle\s+)?preset\s+(night|bedtime|gaming|stealth|custom)$""",
        RegexOption.IGNORE_CASE
    )
    private val eqPresetRx = Regex(
        """^(?:apply\s+|set\s+)?eq(?:\s+preset)?\s+(flat|bass|vocal|treble)$""",
        RegexOption.IGNORE_CASE
    )

    fun parse(rawInput: String, hasAttachment: Boolean = false): ParsedCommand? {
        if (hasAttachment) return null
        if (rawInput.contains('\n') || rawInput.contains('\r')) return null
        val text = rawInput.trim().replace(Regex("""\s+"""), " ")
        if (text.isEmpty() || text.length >= 40) return null

        // 1. Volume
        volumeRx.matchEntire(text)?.let { m ->
            val stream = normalizeStream(m.groupValues[1])
            val pct = m.groupValues[2].toIntOrNull()?.coerceIn(0, 100) ?: return null
            return ParsedCommand(
                toolName = "set_volume",
                args = mapOf("stream" to stream, "percent" to pct.toString()),
                humanSummary = "Set ${stream.replaceFirstChar { it.uppercase() }} volume to ${pct}%"
            )
        }
        volumeStreamAfterRx.matchEntire(text)?.let { m ->
            val stream = normalizeStream(m.groupValues[1])
            val pct = m.groupValues[2].toIntOrNull()?.coerceIn(0, 100) ?: return null
            return ParsedCommand(
                toolName = "set_volume",
                args = mapOf("stream" to stream, "percent" to pct.toString()),
                humanSummary = "Set ${stream.replaceFirstChar { it.uppercase() }} volume to ${pct}%"
            )
        }
        muteRx.matchEntire(text)?.let { m ->
            val isMute = m.groupValues[1].equals("mute", ignoreCase = true)
            val stream = normalizeStream(m.groupValues[2])
            val pct = if (isMute) 0 else 45
            return ParsedCommand(
                toolName = "set_volume",
                args = mapOf("stream" to stream, "percent" to pct.toString()),
                humanSummary = if (isMute) "Muted ${stream} audio" else "Unmuted ${stream} audio to 45%"
            )
        }

        // 2. Brightness
        brightnessRx.matchEntire(text)?.let { m ->
            val pct = m.groupValues[1].toIntOrNull()?.coerceIn(5, 100) ?: return null
            return ParsedCommand(
                toolName = "set_brightness",
                args = mapOf("percent" to pct.toString()),
                humanSummary = "Set screen brightness to ${pct}%"
            )
        }

        // 3. Extra Dim
        extraDimRx.matchEntire(text)?.let { m ->
            val arg = m.groupValues[1].trim().lowercase(Locale.US).removeSuffix("%")
            val pct = arg.toIntOrNull()?.coerceIn(5, 85)
            val enabled = when {
                pct != null -> true
                arg == "off" || arg == "disable" || arg == "false" -> false
                else -> true
            }
            val map = LinkedHashMap<String, String>()
            map["enabled"] = enabled.toString()
            if (pct != null) map["intensity"] = pct.toString()
            val label = when {
                !enabled -> "Disabled Extra Dim"
                pct != null -> "Enabled Extra Dim (${pct}%)"
                else -> "Enabled Extra Dim"
            }
            return ParsedCommand("set_extra_dim", map, label)
        }

        // 4. Sleep Timer
        sleepTimerRx.matchEntire(text)?.let { m ->
            val rawVal = m.groupValues[1].trim().lowercase(Locale.US)
            val mins = when {
                rawVal.isEmpty() -> 20
                rawVal == "off" || rawVal == "cancel" || rawVal == "stop" || rawVal == "0" -> 0
                else -> Regex("""\d+""").find(rawVal)?.value?.toIntOrNull()?.coerceIn(0, 120) ?: 20
            }
            return ParsedCommand(
                toolName = "set_sleep_timer",
                args = mapOf("minutes" to mins.toString()),
                humanSummary = if (mins <= 0) "Cancelled Sleep Timer" else "Started Sleep Timer for ${mins}m"
            )
        }

        // 5. Handle Preset (night -> bedtime alias)
        presetRx.matchEntire(text)?.let { m ->
            val raw = m.groupValues[1].lowercase(Locale.US)
            val preset = if (raw == "night") "bedtime" else raw
            return ParsedCommand(
                toolName = "apply_handle_preset",
                args = mapOf("preset" to preset),
                humanSummary = "Switched preset to ${preset.replaceFirstChar { it.uppercase() }}"
            )
        }

        // 6. EQ Preset
        eqPresetRx.matchEntire(text)?.let { m ->
            val preset = m.groupValues[1].lowercase(Locale.US)
            return ParsedCommand(
                toolName = "apply_eq_preset",
                args = mapOf("preset" to preset),
                humanSummary = "Applied EQ preset: ${preset.replaceFirstChar { it.uppercase() }}"
            )
        }

        return null
    }

    fun fieldsForTool(toolName: String, args: Map<String, String>): Set<String> {
        return when (toolName) {
            "set_volume" -> when (normalizeStream(args["stream"].orEmpty())) {
                "ring" -> setOf(FIELD_VOLUME_RING)
                "alarm" -> setOf(FIELD_VOLUME_ALARM)
                "notification" -> setOf(FIELD_VOLUME_NOTIFICATION)
                else -> setOf(FIELD_VOLUME_MUSIC)
            }
            "set_brightness" -> setOf(FIELD_BRIGHTNESS)
            "set_extra_dim" -> setOf(FIELD_EXTRA_DIM)
            "set_sleep_timer" -> setOf(FIELD_SLEEP_TIMER)
            "apply_handle_preset" -> setOf(FIELD_PRESET)
            "apply_eq_preset" -> setOf(FIELD_EQ)
            else -> emptySet()
        }
    }

    fun captureSnapshot(
        context: Context,
        prefs: SharedPreferences,
        changedFields: Set<String> = emptySet()
    ): ActionUndoSnapshot {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val music = runCatching { am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0 }.getOrDefault(0)
        val ring = runCatching { am?.getStreamVolume(AudioManager.STREAM_RING) ?: 0 }.getOrDefault(0)
        val alarm = runCatching { am?.getStreamVolume(AudioManager.STREAM_ALARM) ?: 0 }.getOrDefault(0)
        val notif = runCatching { am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 0 }.getOrDefault(0)
        val briRaw = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        }.getOrDefault(128)
        val briMode = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        }.getOrDefault(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)

        return ActionUndoSnapshot(
            musicVolume = music,
            ringVolume = ring,
            alarmVolume = alarm,
            notificationVolume = notif,
            brightnessRaw = briRaw,
            brightnessMode = briMode,
            extraDimEnabled = prefs.getBoolean("extra_dim_enabled", false),
            extraDimOpacityPct = prefs.getInt("extra_dim_opacity_pct", 49),
            sleepTimerMinutes = prefs.getInt("sleep_timer_minutes", 15),
            sleepTimerEndAtMs = prefs.getLong("sleep_timer_end_ms", 0L),
            activePresetId = prefs.getString("active_preset_id", "custom") ?: "custom",
            eqPresetId = prefs.getString("eq_preset_id", "vocal") ?: "vocal",
            changedFields = changedFields
        )
    }

    fun executeIfMatched(
        context: Context,
        prefs: SharedPreferences,
        rawInput: String,
        hasAttachment: Boolean = false
    ): ExecutionResult {
        if (hasAttachment) return ExecutionResult(matched = false, executed = false, summary = "")
        val parsed = parse(rawInput, hasAttachment = false)
            ?: return ExecutionResult(matched = false, executed = false, summary = "")
        return executeToolWithSnapshot(context, prefs, parsed.toolName, parsed.args, parsed.humanSummary)
    }

    fun executeToolWithSnapshot(
        context: Context,
        prefs: SharedPreferences,
        toolName: String,
        args: Map<String, String>,
        customSummary: String = ""
    ): ExecutionResult {
        // Android 14+ safety rule #2: guard Settings.System.canWrite() before brightness writes
        if (toolName == "set_brightness" && !Settings.System.canWrite(context)) {
            return ExecutionResult(
                matched = true,
                executed = false,
                summary = "Grant Modify System Settings permission to adjust brightness.",
                snapshot = null,
                needsWriteSettingsPermission = true
            )
        }

        val touchedFields = fieldsForTool(toolName, args)
        val snapshot = captureSnapshot(context, prefs, touchedFields)
        val intent = Intent(context, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_APPLY_AI_TOOL
            putExtra(FloatingVolumeService.EXTRA_AI_TOOL_NAME, toolName)
            args.forEach { (k, v) -> putExtra("arg_$k", v) }
        }
        runCatching { context.startService(intent) }

        val summary = customSummary.ifBlank {
            when (toolName) {
                "set_volume" -> "Volume set to ${args["percent"] ?: "50"}%"
                "set_brightness" -> "Brightness set to ${args["percent"] ?: "50"}%"
                "set_extra_dim" -> if (args["enabled"] == "false") "Extra Dim OFF" else "Extra Dim ON"
                "set_sleep_timer" -> {
                    val mins = args["minutes"]?.toIntOrNull() ?: 0
                    if (mins <= 0) "Sleep Timer cancelled" else "Sleep Timer: ${mins}m"
                }
                "apply_handle_preset" -> "Preset: ${args["preset"] ?: "custom"}"
                "apply_eq_preset" -> "EQ: ${args["preset"] ?: "flat"}"
                else -> "Applied $toolName"
            }
        }
        return ExecutionResult(
            matched = true,
            executed = true,
            summary = summary,
            snapshot = snapshot
        )
    }

    /**
     * Compound Tier-0 Night Study routine (<5ms, zero LLM call):
     * Applies Extra Dim 45% + Media Volume 25% + Bedtime preset atomically with surgical 3-field Undo.
     * Guard #3: if existingSnapshot is passed (double-tap within 5s Undo window), preserve original snapshot.
     */
    fun executeNightStudyRoutine(
        context: Context,
        prefs: SharedPreferences,
        existingSnapshot: ActionUndoSnapshot? = null
    ): ExecutionResult {
        val touchedFields = setOf(FIELD_EXTRA_DIM, FIELD_VOLUME_MUSIC, FIELD_PRESET)
        val snapshot = existingSnapshot ?: captureSnapshot(context, prefs, touchedFields)

        // 1. Set Media Volume to 25% immediately
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val targetMusic = kotlin.math.round((25 / 100f) * maxMusic).toInt().coerceIn(0, maxMusic)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetMusic, 0) }
        }

        // 2. Persist Extra Dim 45% + Bedtime preset directly so UI & cold-start stay in sync
        prefs.edit()
            .putBoolean("extra_dim_enabled", true)
            .putInt("extra_dim_opacity_pct", 45)
            .putString("active_preset_id", "bedtime")
            .apply()

        // 3. Notify FloatingVolumeService for immediate live overlay update if running
        if (FloatingVolumeService.isInstanceRunning) {
            val dimIntent = Intent(context, FloatingVolumeService::class.java).apply {
                action = FloatingVolumeService.ACTION_APPLY_AI_TOOL
                putExtra(FloatingVolumeService.EXTRA_AI_TOOL_NAME, "set_extra_dim")
                putExtra("arg_enabled", "true")
                putExtra("arg_intensity", "45")
            }
            val presetIntent = Intent(context, FloatingVolumeService::class.java).apply {
                action = FloatingVolumeService.ACTION_APPLY_AI_TOOL
                putExtra(FloatingVolumeService.EXTRA_AI_TOOL_NAME, "apply_handle_preset")
                putExtra("arg_preset", "bedtime")
            }
            runCatching { context.startService(dimIntent) }
            runCatching { context.startService(presetIntent) }
        }

        return ExecutionResult(
            matched = true,
            executed = true,
            summary = "Night Study: Dim 45% · Vol 25% · Bedtime",
            snapshot = snapshot
        )
    }

    fun revertSnapshot(context: Context, prefs: SharedPreferences, snapshot: ActionUndoSnapshot) {
        val fields = snapshot.changedFields
        if (fields.isEmpty()) return

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            if (FIELD_VOLUME_MUSIC in fields) {
                runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, snapshot.musicVolume, 0) }
            }
            if (FIELD_VOLUME_RING in fields) {
                runCatching { am.setStreamVolume(AudioManager.STREAM_RING, snapshot.ringVolume, 0) }
            }
            if (FIELD_VOLUME_ALARM in fields) {
                runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, snapshot.alarmVolume, 0) }
            }
            if (FIELD_VOLUME_NOTIFICATION in fields) {
                runCatching { am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, snapshot.notificationVolume, 0) }
            }
        }
        if (FIELD_BRIGHTNESS in fields && Settings.System.canWrite(context)) {
            runCatching {
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, snapshot.brightnessMode)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, snapshot.brightnessRaw.coerceIn(1, 255))
            }
        }
        val serviceFields = fields.filter {
            it == FIELD_EXTRA_DIM || it == FIELD_SLEEP_TIMER || it == FIELD_PRESET || it == FIELD_EQ
        }
        if (serviceFields.isNotEmpty()) {
            val editor = prefs.edit()
            if (FIELD_EXTRA_DIM in serviceFields) {
                editor.putBoolean("extra_dim_enabled", snapshot.extraDimEnabled)
                editor.putInt("extra_dim_opacity_pct", snapshot.extraDimOpacityPct)
            }
            if (FIELD_SLEEP_TIMER in serviceFields) {
                editor.putInt("sleep_timer_minutes", snapshot.sleepTimerMinutes)
                editor.putLong("sleep_timer_end_ms", snapshot.sleepTimerEndAtMs)
            }
            if (FIELD_PRESET in serviceFields) {
                editor.putString("active_preset_id", snapshot.activePresetId)
            }
            if (FIELD_EQ in serviceFields) {
                editor.putString("eq_preset_id", snapshot.eqPresetId)
            }
            editor.apply()

            if (FloatingVolumeService.isInstanceRunning) {
                val intent = Intent(context, FloatingVolumeService::class.java).apply {
                    action = FloatingVolumeService.ACTION_REVERT_AI_TOOL
                    putStringArrayListExtra(EXTRA_CHANGED_FIELDS, ArrayList(serviceFields))
                    putExtra("snap_extra_dim", snapshot.extraDimEnabled)
                    putExtra("snap_extra_dim_opacity", snapshot.extraDimOpacityPct)
                    putExtra("snap_sleep_min", snapshot.sleepTimerMinutes)
                    putExtra("snap_sleep_end", snapshot.sleepTimerEndAtMs)
                    putExtra("snap_preset", snapshot.activePresetId)
                    putExtra("snap_eq_preset", snapshot.eqPresetId)
                }
                runCatching { context.startService(intent) }
            }
        }
    }

    fun openWriteSettingsPermission(context: Context) {
        runCatching {
            val i = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        }
    }

    private fun normalizeStream(raw: String): String {
        return when (raw.lowercase(Locale.US).trim()) {
            "ring", "ringer" -> "ring"
            "alarm" -> "alarm"
            "notif", "notification" -> "notification"
            else -> "music"
        }
    }
}
