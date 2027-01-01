package com.example.floatingvolume

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

/**
 * Pure-Kotlin v7.2 Scheduled Presets, Rule Conflict Dry-Run Simulator,
 * and Temporary Override state engine. Uses inexact AlarmManager.setWindow()
 * so zero new manifest permissions are required.
 */
object ScheduleRuleEngine {

    const val PREF_SCHEDULED_RULES = "v72_scheduled_preset_rules_json"
    const val PREF_TEMP_OVERRIDE_PRESET = "v72_temp_override_preset_id"
    const val PREF_TEMP_OVERRIDE_UNTIL_MS = "v72_temp_override_until_ms"
    const val PREF_TEMP_OVERRIDE_BT_DISCONNECT = "v72_temp_override_bt_disconnect"
    const val ACTION_SCHEDULE_WINDOW_TICK = "ACTION_SCHEDULE_WINDOW_TICK"
    private const val SCHEDULE_ALARM_REQ_CODE = 72041

    data class ScheduledPresetRule(
        val id: String,
        val label: String,
        val startMinutes: Int,
        val endMinutes: Int,
        val daysMask: Int,
        val presetId: String,
        val enabled: Boolean = true
    )

    data class RuleResolutionReport(
        val winningPresetId: String,
        val winningSource: String,
        val attributionSummary: String,
        val candidates: List<String>
    )

    data class TempOverrideStatus(
        val active: Boolean,
        val presetId: String,
        val remainingMinutes: Int,
        val untilBtDisconnect: Boolean
    )

    fun parseSchedulesJson(raw: String): List<ScheduledPresetRule> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<ScheduledPresetRule>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val presetId = obj.optString("presetId").trim()
                if (id.isEmpty() || presetId.isEmpty()) continue
                list.add(
                    ScheduledPresetRule(
                        id = id,
                        label = obj.optString("label", "Schedule ${i + 1}"),
                        startMinutes = obj.optInt("startMinutes", 540).coerceIn(0, 1439),
                        endMinutes = obj.optInt("endMinutes", 1020).coerceIn(0, 1439),
                        daysMask = obj.optInt("daysMask", 0x7F),
                        presetId = presetId,
                        enabled = obj.optBoolean("enabled", true)
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    fun serializeSchedulesJson(rules: List<ScheduledPresetRule>): String {
        val arr = JSONArray()
        for (r in rules) {
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("label", r.label)
                put("startMinutes", r.startMinutes.coerceIn(0, 1439))
                put("endMinutes", r.endMinutes.coerceIn(0, 1439))
                put("daysMask", r.daysMask)
                put("presetId", r.presetId)
                put("enabled", r.enabled)
            })
        }
        return arr.toString()
    }

    /**
     * Checks whether dayOfWeekBit (0=Sun..6=Sat) & minuteOfDay (0..1439)
     * falls inside the window, handling overnight wrap windows cleanly.
     */
    fun isScheduleActiveAt(rule: ScheduledPresetRule, dayOfWeek0To6: Int, minuteOfDay: Int): Boolean {
        if (!rule.enabled) return false
        val normalizedDay = ((dayOfWeek0To6 % 7) + 7) % 7
        val minute = minuteOfDay.coerceIn(0, 1439)
        if (rule.startMinutes == rule.endMinutes) {
            return (rule.daysMask and (1 shl normalizedDay)) != 0
        }
        return if (rule.startMinutes < rule.endMinutes) {
            val dayMatch = (rule.daysMask and (1 shl normalizedDay)) != 0
            dayMatch && minute in rule.startMinutes until rule.endMinutes
        } else {
            val prevDay = (normalizedDay + 6) % 7
            val inLatePart = ((rule.daysMask and (1 shl normalizedDay)) != 0) && minute >= rule.startMinutes
            val inEarlyMorningPart = ((rule.daysMask and (1 shl prevDay)) != 0) && minute < rule.endMinutes
            inLatePart || inEarlyMorningPart
        }
    }

    /**
     * Evaluates Temp Override -> BT Device -> Per-App Rule -> Schedule -> Quiet Hours -> Default.
     */
    fun resolveDryRun(
        tempOverridePresetId: String?,
        btRulePresetId: String?,
        btDeviceName: String?,
        perAppPresetId: String?,
        perAppLabel: String?,
        scheduledRule: ScheduledPresetRule?,
        quietHoursPresetId: String?,
        fallbackPresetId: String
    ): RuleResolutionReport {
        val candidates = mutableListOf<String>()
        if (!tempOverridePresetId.isNullOrBlank()) candidates.add("Temp Override -> $tempOverridePresetId")
        if (!btRulePresetId.isNullOrBlank()) candidates.add("BT (${btDeviceName ?: "Headset"}) -> $btRulePresetId")
        if (!perAppPresetId.isNullOrBlank()) candidates.add("App (${perAppLabel ?: "Foreground"}) -> $perAppPresetId")
        if (scheduledRule != null) candidates.add("Schedule (${scheduledRule.label}) -> ${scheduledRule.presetId}")
        if (!quietHoursPresetId.isNullOrBlank()) candidates.add("Quiet Hours -> $quietHoursPresetId")
        candidates.add("Default -> $fallbackPresetId")

        return when {
            !tempOverridePresetId.isNullOrBlank() -> RuleResolutionReport(
                winningPresetId = tempOverridePresetId,
                winningSource = "OVERRIDE",
                attributionSummary = "Temp Override Active",
                candidates = candidates
            )
            !btRulePresetId.isNullOrBlank() -> RuleResolutionReport(
                winningPresetId = btRulePresetId,
                winningSource = "BT",
                attributionSummary = "Rule: BT (${btDeviceName ?: "Device"})",
                candidates = candidates
            )
            !perAppPresetId.isNullOrBlank() -> RuleResolutionReport(
                winningPresetId = perAppPresetId,
                winningSource = "APP",
                attributionSummary = "Rule: App (${perAppLabel ?: "Active"})",
                candidates = candidates
            )
            scheduledRule != null -> RuleResolutionReport(
                winningPresetId = scheduledRule.presetId,
                winningSource = "SCHEDULE",
                attributionSummary = "Rule: Schedule (${scheduledRule.label})",
                candidates = candidates
            )
            !quietHoursPresetId.isNullOrBlank() -> RuleResolutionReport(
                winningPresetId = quietHoursPresetId,
                winningSource = "QUIET_HOURS",
                attributionSummary = "Rule: Quiet Hours",
                candidates = candidates
            )
            else -> RuleResolutionReport(
                winningPresetId = fallbackPresetId,
                winningSource = "MANUAL",
                attributionSummary = "Manual Profile",
                candidates = candidates
            )
        }
    }

    fun getTempOverrideStatus(prefs: SharedPreferences, nowMs: Long = System.currentTimeMillis()): TempOverrideStatus {
        val presetId = prefs.getString(PREF_TEMP_OVERRIDE_PRESET, "")?.trim().orEmpty()
        val untilMs = prefs.getLong(PREF_TEMP_OVERRIDE_UNTIL_MS, 0L)
        val untilBt = prefs.getBoolean(PREF_TEMP_OVERRIDE_BT_DISCONNECT, false)
        if (presetId.isEmpty()) {
            return TempOverrideStatus(false, "", 0, false)
        }
        if (!untilBt && untilMs > 0L && nowMs >= untilMs) {
            clearTempOverride(prefs)
            return TempOverrideStatus(false, "", 0, false)
        }
        val remMin = if (untilBt || untilMs <= 0L) 0 else (((untilMs - nowMs) + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
        return TempOverrideStatus(true, presetId, remMin, untilBt)
    }

    fun setTempOverrideForMinutes(
        prefs: SharedPreferences,
        presetId: String,
        minutes: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val clamped = minutes.coerceIn(5, 480)
        prefs.edit()
            .putString(PREF_TEMP_OVERRIDE_PRESET, presetId)
            .putLong(PREF_TEMP_OVERRIDE_UNTIL_MS, nowMs + clamped * 60_000L)
            .putBoolean(PREF_TEMP_OVERRIDE_BT_DISCONNECT, false)
            .apply()
    }

    fun setTempOverrideUntilBtDisconnect(prefs: SharedPreferences, presetId: String) {
        prefs.edit()
            .putString(PREF_TEMP_OVERRIDE_PRESET, presetId)
            .putLong(PREF_TEMP_OVERRIDE_UNTIL_MS, 0L)
            .putBoolean(PREF_TEMP_OVERRIDE_BT_DISCONNECT, true)
            .apply()
    }

    fun clearTempOverride(prefs: SharedPreferences) {
        prefs.edit()
            .remove(PREF_TEMP_OVERRIDE_PRESET)
            .putLong(PREF_TEMP_OVERRIDE_UNTIL_MS, 0L)
            .putBoolean(PREF_TEMP_OVERRIDE_BT_DISCONNECT, false)
            .apply()
    }

    /**
     * Pure-Kotlin DST-safe next schedule boundary calculator honoring daysMask (0=Sun..6=Sat).
     * Walks up to 8 calendar days ahead via Calendar.add(DAY_OF_YEAR, 1) so spring/fall DST
     * transitions never shift wall-clock triggers by an hour.
     */
    fun computeNextScheduleWindowMs(
        rules: List<ScheduledPresetRule>,
        nowMs: Long,
        tz: TimeZone = TimeZone.getDefault()
    ): Long? {
        val enabled = rules.filter { it.enabled && it.daysMask != 0 }
        if (enabled.isEmpty()) return null
        var bestMs: Long? = null
        val baseCal = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        for (dayOffset in 0..7) {
            val dayCal = (baseCal.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, dayOffset)
            }
            val dow = dayCal.get(Calendar.DAY_OF_WEEK) - 1 // 0=Sun..6=Sat
            val prevDow = (dow + 6) % 7
            for (r in enabled) {
                val startDayMatches = (r.daysMask and (1 shl dow)) != 0
                val endDayMatches = if (r.startMinutes < r.endMinutes) {
                    startDayMatches
                } else if (r.startMinutes > r.endMinutes) {
                    // Overnight rule started on previous day and ends on this morning
                    (r.daysMask and (1 shl prevDow)) != 0
                } else {
                    startDayMatches
                }
                if (startDayMatches) {
                    val startCal = (dayCal.clone() as Calendar).apply {
                        set(Calendar.HOUR_OF_DAY, r.startMinutes / 60)
                        set(Calendar.MINUTE, r.startMinutes % 60)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    val t = startCal.timeInMillis
                    if (t > nowMs && (bestMs == null || t < bestMs)) bestMs = t
                }
                if (endDayMatches && r.endMinutes != r.startMinutes) {
                    val endCal = (dayCal.clone() as Calendar).apply {
                        set(Calendar.HOUR_OF_DAY, r.endMinutes / 60)
                        set(Calendar.MINUTE, r.endMinutes % 60)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    val t = endCal.timeInMillis
                    if (t > nowMs && (bestMs == null || t < bestMs)) bestMs = t
                }
            }
            if (bestMs != null && dayOffset >= 1) break
        }
        return bestMs
    }

    fun scheduleNextInexactWindow(context: Context, prefs: SharedPreferences, nowMs: Long = System.currentTimeMillis()) {
        val rules = parseSchedulesJson(prefs.getString(PREF_SCHEDULED_RULES, "") ?: "").filter { it.enabled }
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = PendingIntent.getBroadcast(
            context,
            SCHEDULE_ALARM_REQ_CODE,
            Intent(context, ScheduleWindowTickReceiver::class.java).apply { action = ACTION_SCHEDULE_WINDOW_TICK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
        val triggerAtMs = computeNextScheduleWindowMs(rules, nowMs) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        } else {
            am.setWindow(AlarmManager.RTC_WAKEUP, triggerAtMs, 120_000L, pi)
        }
    }

    fun formatMinutes(minuteOfDay: Int): String {
        val m = minuteOfDay.coerceIn(0, 1439)
        return String.format(java.util.Locale.ROOT, "%02d:%02d", m / 60, m % 60)
    }
}
