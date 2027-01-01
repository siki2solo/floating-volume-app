package com.example.floatingvolume

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android 15/16 boot-time FGS block & stale sleep-timer recovery helpers.
 * Pure Kotlin so it is directly testable on the JVM.
 */
object BootRecoveryState {
    const val KEY_LAST_BOOT_BLOCKED_MS = "last_boot_fgs_blocked_ms"
    const val KEY_LAST_BOOT_BLOCK_REASON = "last_boot_fgs_block_reason"
    const val KEY_LAST_PKG_REPLACED_MS = "last_pkg_replaced_ms"

    const val REASON_NONE = ""
    const val REASON_FGS_NOT_ALLOWED = "fgs_not_allowed"
    const val REASON_SECURITY_EXCEPTION = "security_exception"
    const val REASON_OVERLAY_REVOKED = "overlay_revoked"
    const val REASON_UNKNOWN = "unknown"

    const val RECOVERY_WINDOW_MS = 48L * 3600_000L

    fun isRecentBootBlock(blockedAtMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (blockedAtMs <= 0L || nowMs < blockedAtMs) return false
        return (nowMs - blockedAtMs) <= RECOVERY_WINDOW_MS
    }

    fun shouldClearStaleSleepTimer(endMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        return endMs > 0L && endMs <= nowMs
    }

    fun formatReasonLabel(reason: String?): String {
        return when (reason?.trim()) {
            REASON_FGS_NOT_ALLOWED -> "Android 15/16 blocked background overlay start on boot"
            REASON_SECURITY_EXCEPTION -> "System denied overlay service start after reboot"
            REASON_OVERLAY_REVOKED -> "Draw-over-apps permission was revoked after reboot"
            REASON_UNKNOWN -> "Overlay could not auto-start (unexpected error)"
            else -> "Overlay could not auto-start after last reboot"
        }
    }

    fun recordBootBlock(prefs: SharedPreferences, reason: String, nowMs: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putLong(KEY_LAST_BOOT_BLOCKED_MS, nowMs)
            .putString(KEY_LAST_BOOT_BLOCK_REASON, reason)
            .apply()
    }

    fun clearBootBlock(prefs: SharedPreferences) {
        if (prefs.getLong(KEY_LAST_BOOT_BLOCKED_MS, 0L) > 0L ||
            !prefs.getString(KEY_LAST_BOOT_BLOCK_REASON, "").isNullOrEmpty()
        ) {
            prefs.edit()
                .putLong(KEY_LAST_BOOT_BLOCKED_MS, 0L)
                .putString(KEY_LAST_BOOT_BLOCK_REASON, REASON_NONE)
                .apply()
        }
    }

    fun hasActiveWarning(prefs: SharedPreferences, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ts = prefs.getLong(KEY_LAST_BOOT_BLOCKED_MS, 0L)
        return isRecentBootBlock(ts, nowMs)
    }

    fun warningBannerText(prefs: SharedPreferences, nowMs: Long = System.currentTimeMillis()): String? {
        val ts = prefs.getLong(KEY_LAST_BOOT_BLOCKED_MS, 0L)
        if (!isRecentBootBlock(ts, nowMs)) return null
        val reason = prefs.getString(KEY_LAST_BOOT_BLOCK_REASON, REASON_NONE)
        return when (reason) {
            REASON_OVERLAY_REVOKED -> "Boot paused · Overlay permission needed (tap)"
            REASON_FGS_NOT_ALLOWED -> "Boot paused · Tap to start overlay or allow Autostart"
            REASON_SECURITY_EXCEPTION -> "Boot paused · Security restriction (tap to recover)"
            REASON_UNKNOWN -> "Boot paused · Unexpected error (tap to recover)"
            else -> "Boot paused · Tap to recover overlay"
        }
    }
}

/**
 * SDK 35-safe ComponentCallbacks2 trim memory thresholds without deprecated
 * TRIM_MEMORY_RUNNING_* constants.
 */
object TrimMemoryCompat {
    const val LEVEL_UI_HIDDEN = 20
    const val LEVEL_BACKGROUND = 40
    const val LEVEL_MODERATE = 60
    const val LEVEL_COMPLETE = 80

    fun shouldTrimSoftCaches(level: Int): Boolean {
        return level >= LEVEL_UI_HIDDEN
    }

    fun shouldTrimBackgroundCaches(level: Int): Boolean {
        return level >= LEVEL_BACKGROUND
    }

    fun shouldUnloadHeavyModels(level: Int): Boolean {
        return level >= LEVEL_COMPLETE
    }
}

/**
 * Pure-Kotlin core volume state helpers (zero android.* deps, directly unit-testable on JVM):
 * - Persisted pre-mute map serialization (streamId:volume CSV)
 * - DND/mute double-write guard
 * - Unplug mute guard decision
 * - 1% fine-step volume scrubbing math
 * - 3-way Ringer Mode helpers (0=SILENT, 1=VIBRATE, 2=NORMAL)
 * - Per-app volume restore state machine respecting manual user overrides
 */
object CoreVolumeStateHelper {
    const val RINGER_SILENT = 0
    const val RINGER_VIBRATE = 1
    const val RINGER_NORMAL = 2

    fun serializePreMuteVolumes(map: Map<Int, Int>): String {
        if (map.isEmpty()) return ""
        return map.entries
            .filter { it.key >= 0 && it.value >= 0 }
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}:${it.value}" }
    }

    fun parsePreMuteVolumes(raw: String?): MutableMap<Int, Int> {
        val out = mutableMapOf<Int, Int>()
        if (raw.isNullOrBlank()) return out
        raw.split(",").forEach { token ->
            val parts = token.trim().split(":")
            if (parts.size == 2) {
                val streamId = parts[0].toIntOrNull()
                val vol = parts[1].toIntOrNull()
                if (streamId != null && vol != null && streamId >= 0 && vol >= 0) {
                    out[streamId] = vol
                }
            }
        }
        return out
    }

    fun shouldAttemptFallbackSetZero(
        adjustSucceeded: Boolean,
        isNowMuted: Boolean,
        currentVolume: Int
    ): Boolean {
        return adjustSucceeded && !isNowMuted && currentVolume > 0
    }

    fun shouldTriggerUnplugMuteGuard(
        guardEnabled: Boolean,
        currentVolume: Int,
        isMuted: Boolean
    ): Boolean {
        return guardEnabled && !isMuted && currentVolume > 0
    }

    fun fineStepPercentToLevel(percent: Int, maxVol: Int, maxAllowed: Int): Int {
        val safeMax = maxVol.coerceAtLeast(1)
        val safeAllowed = maxAllowed.coerceIn(0, safeMax)
        val clampedPct = percent.coerceIn(0, 100)
        return ((clampedPct / 100.0) * safeMax).toInt().let { floorVal ->
            val rounded = kotlin.math.round((clampedPct / 100.0) * safeMax).toInt()
            if (clampedPct == 0) 0 else rounded.coerceAtLeast(if (floorVal > 0) floorVal else 0)
        }.coerceIn(0, safeAllowed)
    }

    fun levelToPercent(level: Int, maxVol: Int): Int {
        val safeMax = maxVol.coerceAtLeast(1)
        return kotlin.math.round((level.coerceIn(0, safeMax).toDouble() / safeMax) * 100.0).toInt().coerceIn(0, 100)
    }

    fun requiresDndPolicyForRingerMode(targetMode: Int, policyAccessGranted: Boolean): Boolean {
        return targetMode == RINGER_SILENT && !policyAccessGranted
    }

    fun ringerModeLabel(mode: Int): String {
        return when (mode) {
            RINGER_SILENT -> "Silent"
            RINGER_VIBRATE -> "Vibrate"
            else -> "Ring"
        }
    }

    fun nextRingerMode(current: Int): Int {
        return when (current) {
            RINGER_NORMAL -> RINGER_VIBRATE
            RINGER_VIBRATE -> RINGER_SILENT
            else -> RINGER_NORMAL
        }
    }

    fun isVolumeFixedLabel(isFixed: Boolean): String {
        return if (isFixed) "Fixed output (use System Panel)" else "Variable output"
    }

    class PerAppVolumeRestoreState {
        var activePackage: String? = null
            private set
        var savedStream: Int? = null
            private set
        var savedVolume: Int? = null
            private set
        var appliedVolume: Int? = null
            private set
        var restoreOnExit: Boolean = false
            private set
        var userOverrodeInApp: Boolean = false
            private set

        fun onEnterApp(
            pkg: String,
            stream: Int,
            currentVolume: Int,
            targetVolume: Int,
            shouldRestoreOnExit: Boolean
        ) {
            if (savedStream == null || savedStream != stream) {
                savedStream = stream
                savedVolume = currentVolume
                userOverrodeInApp = false
                restoreOnExit = shouldRestoreOnExit
            } else {
                restoreOnExit = restoreOnExit || shouldRestoreOnExit
            }
            activePackage = pkg
            appliedVolume = targetVolume
        }

        fun onUserManualChange(stream: Int, newVolume: Int) {
            val s = savedStream ?: return
            val applied = appliedVolume
            if (s == stream && applied != null && newVolume != applied) {
                userOverrodeInApp = true
            }
        }

        fun onLeaveApp(): Pair<Int, Int>? {
            val s = savedStream
            val v = savedVolume
            val shouldRestore = restoreOnExit && !userOverrodeInApp
            activePackage = null
            savedStream = null
            savedVolume = null
            appliedVolume = null
            restoreOnExit = false
            userOverrodeInApp = false
            return if (shouldRestore && s != null && v != null) (s to v) else null
        }
    }

    /**
     * Multi-app volume restore map keyed by package name so switching between
     * multiple ruled apps never drops an earlier app's pre-entry baseline.
     */
    class MultiAppVolumeRestoreMap {
        data class Entry(
            val stream: Int,
            val savedVolume: Int,
            val appliedVolume: Int,
            val restoreOnExit: Boolean,
            var userOverrode: Boolean = false
        )

        private val entries = LinkedHashMap<String, Entry>()

        fun onEnterApp(
            pkg: String,
            stream: Int,
            currentVolume: Int,
            targetVolume: Int,
            restoreOnExit: Boolean
        ) {
            if (pkg.isBlank()) return
            val existing = entries[pkg]
            if (existing == null || existing.stream != stream) {
                entries[pkg] = Entry(
                    stream = stream,
                    savedVolume = currentVolume,
                    appliedVolume = targetVolume,
                    restoreOnExit = restoreOnExit,
                    userOverrode = false
                )
            } else {
                entries[pkg] = existing.copy(
                    appliedVolume = targetVolume,
                    restoreOnExit = existing.restoreOnExit || restoreOnExit
                )
            }
        }

        fun onUserManualChange(pkg: String, stream: Int, newVolume: Int) {
            val e = entries[pkg] ?: return
            if (e.stream == stream && newVolume != e.appliedVolume) {
                e.userOverrode = true
            }
        }

        fun onLeaveApp(pkg: String): Pair<Int, Int>? {
            val e = entries.remove(pkg) ?: return null
            return if (e.restoreOnExit && !e.userOverrode) (e.stream to e.savedVolume) else null
        }

        fun clearAll(): List<Pair<Int, Int>> {
            val restores = entries.values
                .filter { it.restoreOnExit && !it.userOverrode }
                .map { it.stream to it.savedVolume }
            entries.clear()
            return restores
        }

        fun activeCount(): Int = entries.size
    }

    fun shouldSuppressBtAutoRuleForCallMode(audioMode: Int): Boolean {
        return audioMode == 2 /* MODE_IN_CALL */ || audioMode == 3 /* MODE_IN_COMMUNICATION */
    }

    fun shouldClearManualOverride(matchedRulePresetId: String?, wasInMatchedApp: Boolean): Boolean {
        return !matchedRulePresetId.isNullOrBlank() || wasInMatchedApp
    }

    fun shouldNotifyDndCooldown(lastShownMs: Long, nowMs: Long, cooldownMs: Long = 30_000L): Boolean {
        if (lastShownMs <= 0L) return true
        if (nowMs < lastShownMs) return true
        return (nowMs - lastShownMs) >= cooldownMs
    }

    fun normalizedXToPixel(frac: Float, screenW: Int, handleW: Int, edgeAnchor: String): Int {
        val maxX = (screenW - handleW).coerceAtLeast(0)
        return when (edgeAnchor) {
            "left" -> 0
            "right" -> maxX
            else -> (frac.coerceIn(0f, 1f) * maxX).toInt().coerceIn(0, maxX)
        }
    }

    fun pixelXToNormalized(xPx: Int, screenW: Int, handleW: Int): Float {
        val maxX = (screenW - handleW).coerceAtLeast(1)
        return (xPx.coerceIn(0, maxX).toFloat() / maxX.toFloat()).coerceIn(0f, 1f)
    }

    fun hashBtAddress(rawAddress: String): String {
        val trimmed = rawAddress.trim().uppercase(Locale.US)
        if (trimmed.isEmpty()) return ""
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val digest = md.digest(trimmed.toByteArray(Charsets.UTF_8))
            buildString(12) {
                for (i in 0 until minOf(6, digest.size)) {
                    val v = digest[i].toInt() and 0xFF
                    append("0123456789abcdef"[v ushr 4])
                    append("0123456789abcdef"[v and 0x0F])
                }
            }
        } catch (_: Exception) {
            trimmed.hashCode().toUInt().toString(16)
        }
    }
}

/**
 * Pure-Kotlin 6-tier preset priority resolver:
 * 1) Headphone Safety Cap (hard ceiling — never overridden)
 * 2) Manual / Gaming Override (with optional time or BT-disconnect expiry)
 * 3) Per-App Rule
 * 4) Bluetooth Device Rule
 * 5) Schedule Window Rule
 * 6) Default Fallback Preset
 */
data class PresetRuleCandidate(
    val presetId: String,
    val presetName: String,
    val reason: String
)

data class PresetPriorityInput(
    val nowMs: Long,
    val defaultPresetId: String,
    val defaultPresetName: String,
    val safetyCapEnabled: Boolean = false,
    val safetyCapMaxVolumePct: Int = 100,
    val requestedVolumePct: Int = 100,
    val manualOverride: PresetRuleCandidate? = null,
    val manualOverrideExpiresAtMs: Long = 0L,
    val manualOverrideUntilBtDisconnect: Boolean = false,
    val btConnected: Boolean = false,
    val perAppMatch: PresetRuleCandidate? = null,
    val btMatch: PresetRuleCandidate? = null,
    val scheduleMatch: PresetRuleCandidate? = null
)

data class ResolvedPresetResult(
    val presetId: String,
    val presetName: String,
    val tier: Int,
    val reasonLabel: String,
    val suppressedReasons: List<String>,
    val effectiveVolumePct: Int,
    val safetyCapApplied: Boolean,
    val overrideExpired: Boolean,
    val overrideRemainingMs: Long
)

object PresetPriorityResolver {
    const val TIER_SAFETY_CAP = 1
    const val TIER_MANUAL_OVERRIDE = 2
    const val TIER_PER_APP = 3
    const val TIER_BLUETOOTH = 4
    const val TIER_SCHEDULE = 5
    const val TIER_DEFAULT = 6

    const val KEY_OVERRIDE_EXPIRES_MS = "manual_override_expires_ms"
    const val KEY_OVERRIDE_UNTIL_BT_DISCONNECT = "manual_override_until_bt_disconnect"

    fun resolve(input: PresetPriorityInput): ResolvedPresetResult {
        val suppressed = mutableListOf<String>()
        val safeMax = if (input.safetyCapEnabled) {
            input.safetyCapMaxVolumePct.coerceIn(10, 100)
        } else {
            100
        }
        val cappedVolume = input.requestedVolumePct.coerceIn(0, safeMax)
        val capApplied = input.safetyCapEnabled && input.requestedVolumePct > safeMax

        val overridePresent = input.manualOverride != null
        val expiredByTime = overridePresent &&
            input.manualOverrideExpiresAtMs > 0L &&
            input.nowMs >= input.manualOverrideExpiresAtMs
        val expiredByBt = overridePresent &&
            input.manualOverrideUntilBtDisconnect &&
            !input.btConnected
        val overrideExpired = expiredByTime || expiredByBt
        val activeOverride = if (overridePresent && !overrideExpired) input.manualOverride else null

        val overrideRemainingMs = if (activeOverride != null && input.manualOverrideExpiresAtMs > input.nowMs) {
            input.manualOverrideExpiresAtMs - input.nowMs
        } else {
            0L
        }

        val winner: PresetRuleCandidate
        val tier: Int
        when {
            activeOverride != null -> {
                winner = activeOverride
                tier = TIER_MANUAL_OVERRIDE
                input.perAppMatch?.let { suppressed.add("Per-App: ${it.presetName}") }
                input.btMatch?.let { suppressed.add("BT: ${it.presetName}") }
                input.scheduleMatch?.let { suppressed.add("Schedule: ${it.presetName}") }
            }
            input.perAppMatch != null -> {
                winner = input.perAppMatch
                tier = TIER_PER_APP
                input.btMatch?.let { suppressed.add("BT: ${it.presetName}") }
                input.scheduleMatch?.let { suppressed.add("Schedule: ${it.presetName}") }
            }
            input.btMatch != null -> {
                winner = input.btMatch
                tier = TIER_BLUETOOTH
                input.scheduleMatch?.let { suppressed.add("Schedule: ${it.presetName}") }
            }
            input.scheduleMatch != null -> {
                winner = input.scheduleMatch
                tier = TIER_SCHEDULE
            }
            else -> {
                winner = PresetRuleCandidate(
                    presetId = input.defaultPresetId.ifBlank { "custom" },
                    presetName = input.defaultPresetName.ifBlank { "Default" },
                    reason = "Default"
                )
                tier = TIER_DEFAULT
            }
        }

        return ResolvedPresetResult(
            presetId = winner.presetId,
            presetName = winner.presetName,
            tier = tier,
            reasonLabel = if (capApplied) "${winner.reason} · Cap ${safeMax}%" else winner.reason,
            suppressedReasons = suppressed,
            effectiveVolumePct = cappedVolume,
            safetyCapApplied = capApplied,
            overrideExpired = overrideExpired,
            overrideRemainingMs = overrideRemainingMs
        )
    }

    fun abbreviateForHeader(name: String, maxLen: Int = 6): String {
        val clean = name.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return "AUTO"
        val firstWord = clean.substringBefore(" ")
        return when {
            firstWord.length <= maxLen -> firstWord.uppercase(Locale.US)
            else -> firstWord.take(maxLen).uppercase(Locale.US)
        }
    }
}

/**
 * Validated single-preset JSON codec for per-preset backup/restore.
 * Strictly refuses to import or override Headphone Safety Cap fields.
 */
object SinglePresetCodec {
    const val SCHEMA_VERSION = 1
    const val MAX_JSON_BYTES = 16_384

    private val FORBIDDEN_SAFETY_KEYS = listOf(
        "safetyCapPct",
        "headphoneSafetyEnabled",
        "headphone_safety_enabled",
        "headphone_max_pct",
        "maxVolumePct",
        "safety_cap_pct"
    )

    fun exportPreset(preset: JSONObject): String {
        val out = JSONObject()
        out.put("schema", "ferrite_single_preset")
        out.put("version", SCHEMA_VERSION)
        val sanitized = JSONObject()
        val id = preset.optString("id", "").trim().ifBlank { "imported" }
        val name = preset.optString("name", "Preset").trim().ifBlank { "Preset" }.take(32)
        sanitized.put("id", id)
        sanitized.put("name", name)
        if (preset.has("colorHex")) {
            val hex = preset.optString("colorHex", "#06B6D4").trim()
            if (isValidHexColor(hex)) sanitized.put("colorHex", hex)
        }
        if (preset.has("overlayColor")) sanitized.put("overlayColor", preset.optInt("overlayColor", 0))
        if (preset.has("widthDp")) sanitized.put("widthDp", preset.optInt("widthDp", 36).coerceIn(18, 96))
        if (preset.has("heightDp")) sanitized.put("heightDp", preset.optInt("heightDp", 140).coerceIn(60, 320))
        if (preset.has("transparencyPct")) sanitized.put("transparencyPct", preset.optInt("transparencyPct", 65).coerceIn(10, 100))
        if (preset.has("autoDimSeconds")) sanitized.put("autoDimSeconds", preset.optInt("autoDimSeconds", 5).coerceIn(0, 120))
        if (preset.has("volumeStep")) sanitized.put("volumeStep", preset.optInt("volumeStep", 1).coerceIn(1, 15))
        if (preset.has("hideInFullscreen")) sanitized.put("hideInFullscreen", preset.optBoolean("hideInFullscreen", false))
        if (preset.has("audioStream")) {
            val st = preset.optString("audioStream", "MUSIC").trim().uppercase(Locale.US)
            if (st in setOf("MUSIC", "RING", "ALARM", "NOTIFICATION", "VOICE_CALL")) {
                sanitized.put("audioStream", st)
            }
        }
        if (preset.has("handleIconStyle")) {
            sanitized.put("handleIconStyle", preset.optString("handleIconStyle", "bars").trim().take(20))
        }
        out.put("preset", sanitized)
        return out.toString(2)
    }

    fun importPreset(rawJson: String): Result<JSONObject> {
        if (rawJson.isBlank()) return Result.failure(IllegalArgumentException("Empty JSON"))
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) {
            return Result.failure(IllegalArgumentException("Preset JSON too large"))
        }
        return runCatching {
            val root = JSONObject(rawJson)
            val schema = root.optString("schema", "")
            if (schema.isNotEmpty() && schema != "ferrite_single_preset") {
                throw IllegalArgumentException("Unsupported preset schema")
            }
            val src = if (root.has("preset")) root.getJSONObject("preset") else root
            val name = src.optString("name", "").trim().take(32)
            if (name.isEmpty()) throw IllegalArgumentException("Preset name is required")
            val out = JSONObject()
            val rawId = src.optString("id", "").trim().lowercase(Locale.US)
                .replace(Regex("[^a-z0-9_-]"), "_")
                .take(40)
            out.put("id", rawId.ifBlank { "preset_${System.currentTimeMillis() % 100000}" })
            out.put("name", name)
            if (src.has("colorHex")) {
                val hex = src.optString("colorHex", "#06B6D4").trim()
                if (isValidHexColor(hex)) out.put("colorHex", hex)
            }
            if (src.has("overlayColor")) out.put("overlayColor", src.optInt("overlayColor", 0))
            if (src.has("widthDp")) out.put("widthDp", src.optInt("widthDp", 36).coerceIn(18, 96))
            if (src.has("heightDp")) out.put("heightDp", src.optInt("heightDp", 140).coerceIn(60, 320))
            if (src.has("transparencyPct")) out.put("transparencyPct", src.optInt("transparencyPct", 65).coerceIn(10, 100))
            if (src.has("autoDimSeconds")) out.put("autoDimSeconds", src.optInt("autoDimSeconds", 5).coerceIn(0, 120))
            if (src.has("volumeStep")) out.put("volumeStep", src.optInt("volumeStep", 1).coerceIn(1, 15))
            if (src.has("hideInFullscreen")) out.put("hideInFullscreen", src.optBoolean("hideInFullscreen", false))
            if (src.has("audioStream")) {
                val st = src.optString("audioStream", "MUSIC").trim().uppercase(Locale.US)
                if (st in setOf("MUSIC", "RING", "ALARM", "NOTIFICATION", "VOICE_CALL")) {
                    out.put("audioStream", st)
                }
            }
            if (src.has("handleIconStyle")) {
                out.put("handleIconStyle", src.optString("handleIconStyle", "bars").trim().take(20))
            }
            // Strip any forbidden Headphone Safety Cap fields defensively
            for (k in FORBIDDEN_SAFETY_KEYS) out.remove(k)
            out
        }
    }

    private fun isValidHexColor(hex: String): Boolean {
        return Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$").matches(hex)
    }
}

/**
 * Refreshes all 6 Quick Settings tiles safely via requestListeningState.
 */
object TileRefreshCompat {
    fun requestAllTiles(context: Context) {
        val appCtx = context.applicationContext
        val classes = listOf(
            FloatingVolumeTileService::class.java,
            ExtraDimTileService::class.java,
            SleepTimerTileService::class.java,
            GamingPresetTileService::class.java,
            QuickSketchTileService::class.java,
            SmartScreenshotTileService::class.java
        )
        for (cls in classes) {
            runCatching {
                TileService.requestListeningState(appCtx, ComponentName(appCtx, cls))
            }
        }
    }

    fun requestTile(context: Context, cls: Class<*>) {
        val appCtx = context.applicationContext
        runCatching {
            TileService.requestListeningState(appCtx, ComponentName(appCtx, cls))
        }
    }
}

/**
 * Single source of truth for Sleep Timer mutations across Home, Header,
 * FloatingVolumeService, Quick Settings Tiles, Widgets, and Automation intents.
 */
object SleepTimerActions {
    const val MAX_MINUTES = 240

    fun getRemainingMs(prefs: SharedPreferences, nowMs: Long = System.currentTimeMillis()): Long {
        val endMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        return if (endMs > nowMs) endMs - nowMs else 0L
    }

    fun formatCompact(remainingMs: Long): String {
        if (remainingMs <= 0L) return "0:00"
        val totalSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%d:%02d", mins, secs)
        }
    }

    fun start(context: Context, minutes: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (AppLockManager.isDuressSessionActive()) return false
        val appCtx = context.applicationContext
        val prefs = FloatingVolumeService.openCanonicalPrefs(appCtx)
        val mins = minutes.coerceIn(1, MAX_MINUTES)
        val nextEnd = nowMs + mins * 60_000L
        prefs.edit()
            .putInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, mins)
            .putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, nextEnd)
            .apply()
        val dispatched = dispatchServiceAction(appCtx, FloatingVolumeService.ACTION_START_SLEEP_TIMER)
        notifyAllSurfaces(appCtx)
        return dispatched
    }

    fun extend(context: Context, addMinutes: Int, nowMs: Long = System.currentTimeMillis()): Long {
        if (AppLockManager.isDuressSessionActive()) return 0L
        val appCtx = context.applicationContext
        val prefs = FloatingVolumeService.openCanonicalPrefs(appCtx)
        val curEnd = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        val base = if (curEnd > nowMs) curEnd else nowMs
        val maxEnd = nowMs + MAX_MINUTES * 60_000L
        val nextEnd = (base + addMinutes.coerceAtLeast(1) * 60_000L).coerceAtMost(maxEnd)
        prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, nextEnd).apply()
        if (FloatingVolumeService.isInstanceRunning) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_START_SLEEP_TIMER
                        putExtra("target_end_ms", nextEnd)
                    }
                )
            }
        }
        notifyAllSurfaces(appCtx)
        return (nextEnd - nowMs).coerceAtLeast(0L)
    }

    fun cancel(context: Context) {
        val appCtx = context.applicationContext
        val prefs = FloatingVolumeService.openCanonicalPrefs(appCtx)
        prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L).apply()
        if (FloatingVolumeService.isInstanceRunning) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_CANCEL_SLEEP_TIMER
                    }
                )
            }
        }
        notifyAllSurfaces(appCtx)
    }

    /** Clears expired or implausible (>12h remaining) Sleep Timer deadlines after clock/timezone jumps. */
    fun reconcileAfterClockChange(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val appCtx = context.applicationContext
        val prefs = FloatingVolumeService.openCanonicalPrefs(appCtx)
        val endMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        if (endMs <= 0L) return false
        val maxRemainingMs = 12L * 60L * 60L * 1000L
        val remaining = endMs - nowMs
        return if (remaining <= 0L || remaining > maxRemainingMs) {
            cancel(appCtx)
            true
        } else {
            false
        }
    }

    fun notifyAllSurfaces(context: Context) {
        val appCtx = context.applicationContext
        runCatching { FloatingSleepTimerWidgetProvider.requestRefresh(appCtx) }
        runCatching { FloatingVolumeWidgetProvider.requestRefresh(appCtx) }
        TileRefreshCompat.requestTile(appCtx, SleepTimerTileService::class.java)
        AppStateBus.notify("sleep_timer")
    }

    fun refreshAllSurfaces(context: Context) = notifyAllSurfaces(context)

    private fun dispatchServiceAction(context: Context, action: String): Boolean {
        val svcIntent = Intent(context, FloatingVolumeService::class.java).apply {
            this.action = action
        }
        return if (FloatingVolumeService.isInstanceRunning) {
            runCatching { context.startService(svcIntent) }.isSuccess
        } else if (Settings.canDrawOverlays(context)) {
            try {
                ContextCompat.startForegroundService(context, svcIntent)
                true
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
    }
}

/**
 * Single source of truth for Extra Dim mutations across Home, Service,
 * Quick Settings Tile, Widgets, and Automation intents.
 */
object ExtraDimActions {
    fun isEnabled(context: Context): Boolean {
        if (AppLockManager.isDuressSessionActive()) return false
        val prefs = FloatingVolumeService.openCanonicalPrefs(context.applicationContext)
        return prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
    }

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        if (AppLockManager.isDuressSessionActive() && enabled) return false
        val appCtx = context.applicationContext
        val prefs = FloatingVolumeService.openCanonicalPrefs(appCtx)
        prefs.edit().putBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, enabled).apply()
        val svcIntent = Intent(appCtx, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
        }
        var ok = true
        if (FloatingVolumeService.isInstanceRunning) {
            runCatching { appCtx.startService(svcIntent) }
        } else if (enabled && Settings.canDrawOverlays(appCtx)) {
            ok = try {
                ContextCompat.startForegroundService(appCtx, svcIntent)
                true
            } catch (_: Exception) {
                false
            }
        }
        TileRefreshCompat.requestTile(appCtx, ExtraDimTileService::class.java)
        runCatching { FloatingVolumeWidgetProvider.requestRefresh(appCtx) }
        return ok
    }

    fun toggle(context: Context): Boolean {
        val next = !isEnabled(context)
        setEnabled(context, next)
        return next
    }

    fun refreshAllSurfaces(context: Context) {
        val appCtx = context.applicationContext
        TileRefreshCompat.requestTile(appCtx, ExtraDimTileService::class.java)
        runCatching { FloatingVolumeWidgetProvider.requestRefresh(appCtx) }
        AppStateBus.notify("extra_dim")
    }
}

/**
 * Lightweight zero-dependency change bus keeping Home, Storage, More, Sketch,
 * and Header badges synced after model unloads, backup restores, or theme flips.
 */
object AppStateBus {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun subscribe(listener: (String) -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun unsubscribe(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    fun notify(topic: String) {
        for (cb in listeners) {
            runCatching { cb(topic) }
        }
    }
}

/**
 * Coordinates overlay visibility during clean screenshot captures and
 * pure-Kotlin Touch-Lock auto-pause rules.
 */
object OverlayCoordinator {
    private val captureDepth = AtomicInteger(0)
    private val captureListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addCaptureHideListener(listener: (Boolean) -> Unit) {
        if (!captureListeners.contains(listener)) captureListeners.add(listener)
    }

    fun removeCaptureHideListener(listener: (Boolean) -> Unit) {
        captureListeners.remove(listener)
    }

    fun isHiddenForCapture(): Boolean = captureDepth.get() > 0

    fun beginCaptureHide() {
        if (captureDepth.incrementAndGet() == 1) {
            captureListeners.forEach { runCatching { it(true) } }
        }
    }

    fun endCaptureRestore() {
        while (true) {
            val cur = captureDepth.get()
            if (cur <= 0) return
            if (captureDepth.compareAndSet(cur, cur - 1)) {
                if (cur - 1 == 0) {
                    captureListeners.forEach { runCatching { it(false) } }
                }
                return
            }
        }
    }

    inline fun <T> withCleanCapture(
        hide: () -> Unit = { beginCaptureHide() },
        restore: () -> Unit = { endCaptureRestore() },
        block: () -> T
    ): T {
        hide()
        return try {
            block()
        } finally {
            restore()
        }
    }

    fun shouldAutoPauseTouchLock(
        isAuthOrShieldActive: Boolean,
        isScreenOff: Boolean,
        audioMode: Int,
        canDrawOverlays: Boolean
    ): String? {
        return when {
            !canDrawOverlays -> "overlay_revoked"
            isScreenOff -> "screen_off"
            isAuthOrShieldActive -> "auth_shield"
            audioMode == AudioManager.MODE_RINGTONE || audioMode == AudioManager.MODE_IN_CALL -> "incoming_call"
            else -> null
        }
    }
}

/**
 * Coordinates memory pressure cleanup between heavy AI model loads and
 * rich canvases like Ferrite Sketch.
 */
object MemoryCoordinator {
    private val participants = java.util.concurrent.ConcurrentHashMap<String, (String) -> Unit>()

    fun registerParticipant(id: String, onReleaseCaches: (String) -> Unit) {
        participants[id] = onReleaseCaches
    }

    fun unregisterParticipant(id: String) {
        participants.remove(id)
    }

    fun participantCount(): Int = participants.size

    fun prepareForHeavyWorkload(reason: String) {
        val snapshot = participants.values.toList()
        for (cb in snapshot) {
            runCatching { cb(reason) }
        }
    }

    fun availableRamMb(context: Context): Long {
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.availMem / (1024L * 1024L)
        }.getOrDefault(0L)
    }

    fun idleAiModelRamGb(context: Context): Float {
        if (!BuildConfig.IS_FULL_EDITION) return 0f
        return runCatching {
            val snap = AsmModelOrchestrator.getInstance(context.applicationContext).getSnapshot()
            if (snap.status == AsmRuntimeStatus.READY && snap.ramUsedMb >= 256) {
                snap.ramUsedMb / 1024f
            } else {
                0f
            }
        }.getOrDefault(0f)
    }
}

/**
 * Dynamic launcher shortcuts synced with saved presets and stripped completely in duress.
 */
object DynamicShortcutCompat {
    const val EXTRA_SHORTCUT_PRESET_ID = "extra_shortcut_preset_id"

    fun syncShortcuts(context: Context, prefs: SharedPreferences) {
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return
        if (AppLockManager.isDuressSessionActive()) {
            runCatching { sm.removeAllDynamicShortcuts() }
            return
        }
        val maxCount = sm.maxShortcutCountPerActivity.coerceIn(1, 4)
        val shortcuts = mutableListOf<ShortcutInfo>()
        val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: JSONArray()
        for (i in 0 until arr.length()) {
            if (shortcuts.size >= maxCount) break
            val obj = arr.optJSONObject(i) ?: continue
            val pid = obj.optString("id", "").trim()
            val pname = obj.optString("name", pid).trim().take(24)
            if (pid.isEmpty() || pname.isEmpty()) continue
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_SHORTCUT_PRESET_ID, pid)
            }
            val sc = ShortcutInfo.Builder(context, "preset_$pid")
                .setShortLabel(pname.take(12))
                .setLongLabel("Apply $pname")
                .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher_foreground))
                .setIntent(intent)
                .build()
            shortcuts.add(sc)
        }
        runCatching { sm.dynamicShortcuts = shortcuts }
    }

    fun clearForDuress(context: Context) {
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return
        runCatching { sm.removeAllDynamicShortcuts() }
    }
}
