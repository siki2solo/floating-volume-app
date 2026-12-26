package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Focused JSON settings backup & restore engine extracted from MainActivity.
 * - Enforces 2 MB max file-size guard before parsing so model files (.gguf/.litertlm) never cause OOM.
 * - Validates JSON structure, schema version, and numeric/enum bounds without touching live preferences.
 * - Saves an automatic pre-restore rollback snapshot before applying changes (1-tap Undo Last Restore).
 * - Strictly redacts mcp_bearer_token & private VolumeHistoryStore: NEVER exported and always preserved.
 */
object SettingsBackupManager {

    const val MAX_BACKUP_BYTES = 2L * 1024L * 1024L
    const val CURRENT_SCHEMA_VERSION = 17
    const val KEY_PRE_RESTORE_ROLLBACK_JSON = "backup_pre_restore_rollback_json"
    const val KEY_PRE_RESTORE_ROLLBACK_TS = "backup_pre_restore_rollback_ts"
    const val KEY_BACKUP_HISTORY_JSON = "v72_backup_history_snapshots_json"

    private const val MIN_WIDTH_DP = 12
    private const val MAX_WIDTH_DP = 48
    private const val MIN_HEIGHT_DP = 48
    private const val MAX_HEIGHT_DP = 180
    private const val MIN_ALPHA_PCT = 0
    private const val MAX_ALPHA_PCT = 100

    data class RestoreResult(
        val prevDarkTheme: Boolean,
        val newDarkTheme: Boolean,
        val appliedKeyCount: Int = 0
    )

    data class BackupPreview(
        val rawJsonText: String,
        val fileSizeBytes: Long,
        val schemaVersion: Int,
        val appVersion: String,
        val exportedAtLabel: String,
        val presetCount: Int,
        val perAppRuleCount: Int,
        val btRuleCount: Int,
        val toolboxFavoritesCount: Int = 0,
        val willChangeTheme: Boolean,
        val targetDarkTheme: Boolean,
        val eqSummary: String,
        val validKeyCount: Int,
        val skippedFieldCount: Int,
        val skippedReasons: List<String>,
        val mcpTokenPreservedNote: String,
        val diffRows: List<EncryptedBackupCodec.DiffRow> = emptyList(),
        val wasEncrypted: Boolean = false
    )

    sealed class BackupValidationResult {
        data class Valid(val preview: BackupPreview) : BackupValidationResult()
        data class Encrypted(val envelopeText: String, val fileSizeBytes: Long) : BackupValidationResult()
        data class Invalid(val errorMessage: String) : BackupValidationResult()
    }

    fun buildBackupJson(
        context: Context,
        prefs: SharedPreferences,
        maxPortraitBounds: Pair<Int, Int>,
        maxLandscapeBounds: Pair<Int, Int>,
        perAppRules: JSONArray,
        btDeviceRules: JSONArray,
        presets: JSONArray,
        assistiveActions: List<String>,
        activePresetKey: String
    ): JSONObject {
        // Device-local keys & directories intentionally excluded from backups via SecretBoundaryGuard:
        // - zarchive_saf_bookmarks_json (SAF tree URI grants are device-local and non-portable)
        // - local_adb_last_host / local_adb_last_port (device-local Wireless Debugging endpoint)
        // - noBackupFilesDir/adb_identity/ (private RSA-2048 ADB key material — NEVER exported)
        // - noBackupFilesDir/broker_registry/ (authorized_apps.json + termux_bridge_token — NEVER exported)
        // - noBackupFilesDir/app_lock/ (PBKDF2 hashes, salts, duress secret & attempt logs — NEVER exported)
        val _guardCheck = SecretBoundaryGuard.EXCLUDED_DIRS.isNotEmpty()
        if (!_guardCheck) return JSONObject()
        val colorInt = prefs.getInt(FloatingVolumeService.KEY_OVERLAY_COLOR, FloatingVolumeService.DEFAULT_COLOR)
        val colorHex = String.format("#%06X", 0xFFFFFF and colorInt)
        val brightInt = prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_COLOR, FloatingVolumeService.DEFAULT_BRIGHTNESS_COLOR)
        val brightHex = String.format("#%06X", 0xFFFFFF and brightInt)
        val (maxPX, maxPY) = maxPortraitBounds
        val (maxLX, maxLY) = maxLandscapeBounds
        val (screenW, screenH) = context.resources.displayMetrics.let {
            min(it.widthPixels, it.heightPixels) to max(it.widthPixels, it.heightPixels)
        }
        val gesturesObj = JSONObject().apply {
            put("doubleTap", prefs.getString(FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP, FloatingVolumeService.DEFAULT_GESTURE_DOUBLE_TAP))
            put("tripleTap", prefs.getString(FloatingVolumeService.KEY_GESTURE_TRIPLE_TAP, FloatingVolumeService.DEFAULT_GESTURE_TRIPLE_TAP))
            put("inwardFlick", prefs.getString(FloatingVolumeService.KEY_GESTURE_INWARD_FLICK, FloatingVolumeService.DEFAULT_GESTURE_INWARD_FLICK))
            put("lockedLongPress", prefs.getString(FloatingVolumeService.KEY_GESTURE_LOCKED_LONG_PRESS, FloatingVolumeService.DEFAULT_GESTURE_LOCKED_LONG_PRESS))
            put("swipeUpDiagonal", prefs.getString(FloatingVolumeService.KEY_GESTURE_SWIPE_UP_DIAGONAL, FloatingVolumeService.DEFAULT_GESTURE_SWIPE_UP_DIAGONAL))
            put("swipeDownDiagonal", prefs.getString(FloatingVolumeService.KEY_GESTURE_SWIPE_DOWN_DIAGONAL, FloatingVolumeService.DEFAULT_GESTURE_SWIPE_DOWN_DIAGONAL))
        }
        val quietObj = JSONObject().apply {
            put("enabled", prefs.getBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, false))
            put("startTime", prefs.getString(FloatingVolumeService.KEY_QUIET_START, "22:30"))
            put("endTime", prefs.getString(FloatingVolumeService.KEY_QUIET_END, "07:00"))
            put("presetId", prefs.getString(FloatingVolumeService.KEY_QUIET_PRESET_ID, "bedtime"))
        }
        val settingsObj = JSONObject().apply {
            put("appName", "Floating Volume")
            put("widthDp", prefs.getInt(FloatingVolumeService.KEY_WIDTH_DP, FloatingVolumeService.DEFAULT_WIDTH_DP).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP))
            put("heightDp", prefs.getInt(FloatingVolumeService.KEY_HEIGHT_DP, FloatingVolumeService.DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP))
            put("transparencyPct", prefs.getInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT))
            put("colorHex", colorHex)
            put("audioStream", prefs.getString(FloatingVolumeService.KEY_AUDIO_STREAM, FloatingVolumeService.DEFAULT_STREAM))
            put("darkTheme", prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true))
            put("hapticStrength", prefs.getString(FloatingVolumeService.KEY_HAPTIC_STRENGTH, FloatingVolumeService.DEFAULT_HAPTIC_STRENGTH))
            put("holdToRepeat", prefs.getBoolean(FloatingVolumeService.KEY_HOLD_TO_REPEAT, true))
            put("autoStartBoot", prefs.getBoolean(FloatingVolumeService.KEY_AUTO_BOOT, false))
            put("positionLocked", prefs.getBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, false))
            put("rotateToast", prefs.getBoolean(FloatingVolumeService.KEY_ROTATE_TOAST, true))
            put("autoDimSeconds", prefs.getInt(FloatingVolumeService.KEY_AUTO_DIM_SEC, 0))
            put("dimOpacityPct", prefs.getInt(FloatingVolumeService.KEY_DIM_OPACITY_PCT, 15))
            put("volumeStep", prefs.getInt(FloatingVolumeService.KEY_VOLUME_STEP, 1))
            put("maxVolumeLimitPct", prefs.getInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, 100))
            put("swipeScrub", prefs.getBoolean(FloatingVolumeService.KEY_SWIPE_SCRUB, true))
            put("singleTapBehavior", prefs.getString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, FloatingVolumeService.DEFAULT_SINGLE_TAP_BEHAVIOR))
            put("overlayDisplayMode", prefs.getString(FloatingVolumeService.KEY_DISPLAY_MODE, FloatingVolumeService.DISPLAY_MINIMAL))
            put("handleIconStyle", prefs.getString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE))
            put("smoothFadeAnimation", prefs.getBoolean(FloatingVolumeService.KEY_SMOOTH_FADE, true))
            put("hideInFullscreen", prefs.getBoolean(FloatingVolumeService.KEY_HIDE_FULLSCREEN, false))
            put("pauseInProtectedApps", prefs.getBoolean(FloatingVolumeService.KEY_PAUSE_IN_PROTECTED_APPS, FloatingVolumeService.DEFAULT_PAUSE_IN_PROTECTED_APPS))
            put("oledPixelShift", prefs.getBoolean(FloatingVolumeService.KEY_OLED_PIXEL_SHIFT, false))
            put("avoidSafeZones", prefs.getBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, FloatingVolumeService.DEFAULT_AVOID_SAFE_ZONES))
            put("brightnessHandleEnabled", prefs.getBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, false))
            put("brightnessColorHex", brightHex)
            put("brightnessWidthDp", prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_WIDTH_DP, FloatingVolumeService.DEFAULT_BRIGHTNESS_WIDTH_DP).coerceIn(12, 40))
            put("brightnessHeightDp", prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_HEIGHT_DP, FloatingVolumeService.DEFAULT_BRIGHTNESS_HEIGHT_DP).coerceIn(48, 160))
            put("showBrightnessInSlider", prefs.getBoolean(FloatingVolumeService.KEY_SHOW_BRIGHTNESS_IN_SLIDER, true))
            put("activePreset", prefs.getString(activePresetKey, "custom"))
            put("portraitPos", JSONObject().apply {
                put("x", prefs.getInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, maxPX))
                put("y", prefs.getInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, (maxPY * 0.38f).toInt()))
            })
            put("landscapePos", JSONObject().apply {
                put("x", prefs.getInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, 0))
                put("y", prefs.getInt(FloatingVolumeService.KEY_POS_Y_LANDSCAPE, (maxLY * 0.25f).toInt()))
            })
            put("brightnessPortraitPos", JSONObject().apply {
                put("x", prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, 0))
                put("y", prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_PORTRAIT, (screenH * 0.56f).toInt()))
            })
            put("brightnessLandscapePos", JSONObject().apply {
                put("x", prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, screenH))
                put("y", prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_LANDSCAPE, (screenW * 0.30f).toInt()))
            })
            put("gestureActions", gesturesObj)
            put("quietHours", quietObj)
            put("perAppRulesEnabled", prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false))
            put("perAppRules", perAppRules)
            put("audioDeviceMode", prefs.getString(FloatingVolumeService.KEY_AUDIO_DEVICE_MODE, FloatingVolumeService.DEFAULT_AUDIO_DEVICE_MODE))
            put("headphonePresetId", prefs.getString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, "bedtime"))
            put("speakerPresetId", prefs.getString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, "gaming"))
            put("btDeviceRulesEnabled", prefs.getBoolean(FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED, true))
            put("btDeviceRules", btDeviceRules)
            put("presets", presets)
            put("volumePanelSkin", prefs.getString(FloatingVolumeService.KEY_VOLUME_PANEL_SKIN, FloatingVolumeService.DEFAULT_VOLUME_PANEL_SKIN))
            put("showAllStreamsInPanel", prefs.getBoolean(FloatingVolumeService.KEY_SHOW_ALL_STREAMS, true))
            put("extraDimEnabled", prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false))
            put("extraDimOpacityPct", prefs.getInt(FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT, FloatingVolumeService.DEFAULT_EXTRA_DIM_OPACITY_PCT))
            put("extraDimWarmthPct", prefs.getInt(FloatingVolumeService.KEY_EXTRA_DIM_WARMTH_PCT, FloatingVolumeService.DEFAULT_EXTRA_DIM_WARMTH_PCT))
            put("eqEnabled", prefs.getBoolean(FloatingVolumeService.KEY_EQ_ENABLED, true))
            put("eqPresetId", prefs.getString(FloatingVolumeService.KEY_EQ_PRESET_ID, "flat"))
            put("eqBandsCsv", prefs.getString(FloatingVolumeService.KEY_EQ_BANDS_CSV, "0,0,0,0,0"))
            put("bassBoostPct", prefs.getInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, 20))
            put("clipboardVaultEnabled", prefs.getBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, true))
            put("edgeGesturesEnabled", prefs.getBoolean(FloatingVolumeService.KEY_EDGE_GESTURES_ENABLED, true))
            put("assistiveMenuEnabled", prefs.getBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, true))
            put("assistiveActions", JSONArray(assistiveActions))
            put("sleepTimerMinutes", prefs.getInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES))
            put("sleepTimerFadeAudio", prefs.getBoolean(FloatingVolumeService.KEY_SLEEP_TIMER_FADE_AUDIO, true))
            put("smartScreenshotEnabled", prefs.getBoolean(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, SmartScreenshotController.DEFAULT_ENABLED))
            put("screenshotOrbAutoFade", prefs.getBoolean(SmartScreenshotController.KEY_ORB_AUTO_FADE, SmartScreenshotController.DEFAULT_ORB_AUTO_FADE))
            put("screenshotMagnifierEnabled", prefs.getBoolean(SmartScreenshotController.KEY_MAGNIFIER_ENABLED, SmartScreenshotController.DEFAULT_MAGNIFIER_ENABLED))
            put("screenshotDefaultCornerRadiusDp", prefs.getInt(SmartScreenshotController.KEY_DEFAULT_CORNER_RADIUS_DP, SmartScreenshotController.DEFAULT_CORNER_RADIUS_DP))
            put("screenshotOrbSizeDp", prefs.getInt(SmartScreenshotController.KEY_ORB_SIZE_DP, SmartScreenshotController.DEFAULT_ORB_SIZE_DP))
            put("screenshotOrbOpacityPct", prefs.getInt(SmartScreenshotController.KEY_ORB_OPACITY, SmartScreenshotController.DEFAULT_ORB_OPACITY))
            put("screenshotOrbColorHex", prefs.getString(SmartScreenshotController.KEY_ORB_COLOR, SmartScreenshotController.DEFAULT_ORB_COLOR))
            put("screenshotDefaultMode", prefs.getString(SmartScreenshotController.KEY_DEFAULT_MODE, SmartScreenshotController.DEFAULT_MODE))
            put("screenshotDefaultBorderWidthDp", prefs.getInt(SmartScreenshotController.KEY_DEFAULT_BORDER_DP, SmartScreenshotController.DEFAULT_BORDER_WIDTH_DP))
            put("screenshotSaveFormat", prefs.getString(SmartScreenshotController.KEY_SAVE_FORMAT, SmartScreenshotController.DEFAULT_SAVE_FORMAT))
            put("aiAgentOrbEnabled", prefs.getBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, LocalAiAgentController.DEFAULT_ORB_ENABLED))
            put("aiAgentOrbSkin", prefs.getString(LocalAiAgentController.KEY_AI_ORB_SKIN, LocalAiAgentController.DEFAULT_ORB_SKIN))
            put("aiAgentOrbColorMode", prefs.getString(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, LocalAiAgentController.DEFAULT_ORB_COLOR_MODE))
            put("aiAgentOrbColorHex", prefs.getString(LocalAiAgentController.KEY_AI_ORB_COLOR, LocalAiAgentController.DEFAULT_ORB_COLOR))
            put("aiAgentOrbAnimWhileAwake", prefs.getBoolean(LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE, LocalAiAgentController.DEFAULT_ORB_ANIM_AWAKE))
            put("aiAgentOrbReactivity", prefs.getString(LocalAiAgentController.KEY_AI_ORB_REACTIVITY, LocalAiAgentController.DEFAULT_ORB_REACTIVITY))
            put("aiAgentOrbAutoFade", prefs.getBoolean(LocalAiAgentController.KEY_AI_ORB_AUTO_FADE, LocalAiAgentController.DEFAULT_ORB_AUTO_FADE))
            put("aiAgentOrbFadeDelayMin", prefs.getInt(LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN, LocalAiAgentController.DEFAULT_ORB_FADE_DELAY_MIN))
            put("aiAgentOrbShrinkPct", prefs.getInt(LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT, LocalAiAgentController.DEFAULT_ORB_SHRINK_PCT))
            put("aiAgentTapMode", prefs.getString(LocalAiAgentController.KEY_AI_TAP_MODE, LocalAiAgentController.DEFAULT_TAP_MODE))
            put("ai_agent_auto_read_screen", prefs.getBoolean(LocalAiAgentController.KEY_AUTO_READ_SCREEN, LocalAiAgentController.DEFAULT_AUTO_READ_SCREEN))
            put("slime_active_seconds", prefs.getLong(SlimeEvolutionManager.KEY_ACTIVE_SECONDS, 0L))
            put("slime_xp_points", prefs.getInt(SlimeEvolutionManager.KEY_XP_POINTS, 0))
            put("slime_personality_form", prefs.getString(SlimeEvolutionManager.KEY_ACTIVE_FORM, SlimeEvolutionManager.SlimeForm.PLAYFUL_L1.id))
            put("slime_unlock_all", prefs.getBoolean(SlimeEvolutionManager.KEY_UNLOCK_ALL, false))
            put("slime_poke_quips_enabled", prefs.getBoolean(SlimeEvolutionManager.KEY_POKE_QUIPS_ENABLED, true))
            put("ai_agent_long_press_mode", prefs.getString(AgentCompanionRegistry.KEY_PERSONALITY_LONG_PRESS, AgentCompanionRegistry.LONG_PRESS_SLIME_POKE))
            put("v60_proactive_sensors_enabled", prefs.getBoolean(SlimeSalienceSensor.KEY_PROACTIVE_SENSORS_ENABLED, SlimeSalienceSensor.DEFAULT_PROACTIVE_SENSORS))
            put("v60_clipboard_nudge_enabled", prefs.getBoolean(SlimeSalienceSensor.KEY_CLIPBOARD_NUDGE_ENABLED, SlimeSalienceSensor.DEFAULT_CLIPBOARD_NUDGE))
            put("v60_skill_packs_json", SkillPackRepository.exportJson(prefs))
            put("voice_loop_auto_continue", prefs.getBoolean(AgentVoiceLoopController.KEY_VOICE_AUTO_CONTINUE, AgentVoiceLoopController.DEFAULT_VOICE_AUTO_CONTINUE))
            put("v60_mcp_enabled", prefs.getBoolean(LocalMcpBridgeClient.KEY_MCP_ENABLED, false))
            put("v60_mcp_endpoint", prefs.getString(LocalMcpBridgeClient.KEY_MCP_ENDPOINT, LocalMcpBridgeClient.DEFAULT_MCP_ENDPOINT))
            // Strict redaction guard: mcp_bearer_token is NEVER exported in JSON backups.
            put("edge_handle_enabled", prefs.getBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true))
            put("custom_panel_enabled", prefs.getBoolean(FloatingVolumeService.KEY_CUSTOM_PANEL_ENABLED, true))
            put("oem_autostart_confirmed", prefs.getBoolean(FloatingVolumeService.KEY_OEM_AUTOSTART_CONFIRMED, false))
            put("headphoneGuardEnabled", prefs.getBoolean(HeadphoneSafetyGuard.KEY_GUARD_ENABLED, false))
            put("headphoneCeilingPct", HeadphoneSafetyGuard.getCeilingPct(prefs))
            put("headphoneReminderMinutes", HeadphoneSafetyGuard.getReminderMinutes(prefs))
            put("volumeHistoryEnabled", VolumeHistoryStore.isEnabled(prefs))
            put("dndSyncEnabled", prefs.getBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, false))
            put("dndPresetId", prefs.getString(FloatingVolumeService.KEY_DND_PRESET_ID, "bedtime"))
            put("toolboxFavoritePackages", JSONArray(AndroidToolboxController.parseFavoritesFromPrefs(prefs)))
            // Privacy guard: private VolumeHistoryStore entries are NEVER exported in JSON backups.
        }
        val versionName = runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            info.versionName ?: "6.3"
        }.getOrDefault("6.3")
        return JSONObject().apply {
            put("schemaVersion", CURRENT_SCHEMA_VERSION)
            put("appVersion", versionName)
            put("exportedAtMs", System.currentTimeMillis())
            put("packageName", context.packageName)
            put("settings", settingsObj)
        }
    }

    /**
     * Captures a compact JSON snapshot from live SharedPreferences without requiring Activity/Context,
     * stored right before applying an imported backup so the user can Undo Last Restore.
     */
    fun buildSnapshotFromPrefs(
        prefs: SharedPreferences,
        activePresetKey: String = "active_preset_id"
    ): JSONObject {
        val colorInt = prefs.getInt(FloatingVolumeService.KEY_OVERLAY_COLOR, 0xFF2563EB.toInt())
        val colorHex = String.format(Locale.US, "#%06X", 0xFFFFFF and colorInt)
        val brightInt = prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_COLOR, 0xFFF59E0B.toInt())
        val brightHex = String.format(Locale.US, "#%06X", 0xFFFFFF and brightInt)
        val perAppArr = runCatching {
            JSONArray(prefs.getString(FloatingVolumeService.KEY_PER_APP_RULES_JSON, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val btArr = runCatching {
            JSONArray(prefs.getString(FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val presetsArr = runCatching {
            JSONArray(prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val assistiveCsv = prefs.getString(FloatingVolumeService.KEY_ASSISTIVE_ACTIONS, "") ?: ""
        val assistiveArr = JSONArray(assistiveCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() })

        val settingsObj = JSONObject().apply {
            put("widthDp", prefs.getInt(FloatingVolumeService.KEY_WIDTH_DP, FloatingVolumeService.DEFAULT_WIDTH_DP).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP))
            put("heightDp", prefs.getInt(FloatingVolumeService.KEY_HEIGHT_DP, FloatingVolumeService.DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP))
            put("transparencyPct", prefs.getInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT))
            put("colorHex", colorHex)
            put("brightnessColorHex", brightHex)
            put("audioStream", prefs.getString(FloatingVolumeService.KEY_AUDIO_STREAM, FloatingVolumeService.DEFAULT_STREAM))
            put("darkTheme", prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true))
            put("hapticStrength", prefs.getString(FloatingVolumeService.KEY_HAPTIC_STRENGTH, FloatingVolumeService.DEFAULT_HAPTIC_STRENGTH))
            put("holdToRepeat", prefs.getBoolean(FloatingVolumeService.KEY_HOLD_TO_REPEAT, true))
            put("autoStartBoot", prefs.getBoolean(FloatingVolumeService.KEY_AUTO_BOOT, false))
            put("positionLocked", prefs.getBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, false))
            put("rotateToast", prefs.getBoolean(FloatingVolumeService.KEY_ROTATE_TOAST, true))
            put("autoDimSeconds", prefs.getInt(FloatingVolumeService.KEY_AUTO_DIM_SEC, 0))
            put("dimOpacityPct", prefs.getInt(FloatingVolumeService.KEY_DIM_OPACITY_PCT, 15))
            put("volumeStep", prefs.getInt(FloatingVolumeService.KEY_VOLUME_STEP, 1))
            put("maxVolumeLimitPct", prefs.getInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, 100))
            put("swipeScrub", prefs.getBoolean(FloatingVolumeService.KEY_SWIPE_SCRUB, true))
            put("singleTapBehavior", prefs.getString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, FloatingVolumeService.DEFAULT_SINGLE_TAP_BEHAVIOR))
            put("overlayDisplayMode", prefs.getString(FloatingVolumeService.KEY_DISPLAY_MODE, FloatingVolumeService.DISPLAY_MINIMAL))
            put("handleIconStyle", prefs.getString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE))
            put("smoothFadeAnimation", prefs.getBoolean(FloatingVolumeService.KEY_SMOOTH_FADE, true))
            put("hideInFullscreen", prefs.getBoolean(FloatingVolumeService.KEY_HIDE_FULLSCREEN, false))
            put("pauseInProtectedApps", prefs.getBoolean(FloatingVolumeService.KEY_PAUSE_IN_PROTECTED_APPS, FloatingVolumeService.DEFAULT_PAUSE_IN_PROTECTED_APPS))
            put("oledPixelShift", prefs.getBoolean(FloatingVolumeService.KEY_OLED_PIXEL_SHIFT, false))
            put("avoidSafeZones", prefs.getBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, FloatingVolumeService.DEFAULT_AVOID_SAFE_ZONES))
            put("brightnessHandleEnabled", prefs.getBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, false))
            put("showBrightnessInSlider", prefs.getBoolean(FloatingVolumeService.KEY_SHOW_BRIGHTNESS_IN_SLIDER, true))
            put("activePreset", prefs.getString(activePresetKey, "custom"))
            put("quietHours", JSONObject().apply {
                put("enabled", prefs.getBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, false))
                put("startTime", prefs.getString(FloatingVolumeService.KEY_QUIET_START, "22:30"))
                put("endTime", prefs.getString(FloatingVolumeService.KEY_QUIET_END, "07:00"))
                put("presetId", prefs.getString(FloatingVolumeService.KEY_QUIET_PRESET_ID, "bedtime"))
            })
            put("dndSyncEnabled", prefs.getBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, false))
            put("dndPresetId", prefs.getString(FloatingVolumeService.KEY_DND_PRESET_ID, "bedtime"))
            put("perAppRulesEnabled", prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false))
            put("perAppRules", perAppArr)
            put("audioDeviceMode", prefs.getString(FloatingVolumeService.KEY_AUDIO_DEVICE_MODE, FloatingVolumeService.DEFAULT_AUDIO_DEVICE_MODE))
            put("headphonePresetId", prefs.getString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, "bedtime"))
            put("speakerPresetId", prefs.getString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, "gaming"))
            put("btDeviceRulesEnabled", prefs.getBoolean(FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED, true))
            put("btDeviceRules", btArr)
            put("presets", presetsArr)
            put("volumePanelSkin", prefs.getString(FloatingVolumeService.KEY_VOLUME_PANEL_SKIN, FloatingVolumeService.DEFAULT_VOLUME_PANEL_SKIN))
            put("showAllStreamsInPanel", prefs.getBoolean(FloatingVolumeService.KEY_SHOW_ALL_STREAMS, true))
            put("extraDimEnabled", prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false))
            put("extraDimOpacityPct", prefs.getInt(FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT, FloatingVolumeService.DEFAULT_EXTRA_DIM_OPACITY_PCT))
            put("extraDimWarmthPct", prefs.getInt(FloatingVolumeService.KEY_EXTRA_DIM_WARMTH_PCT, FloatingVolumeService.DEFAULT_EXTRA_DIM_WARMTH_PCT))
            put("eqEnabled", prefs.getBoolean(FloatingVolumeService.KEY_EQ_ENABLED, true))
            put("eqPresetId", prefs.getString(FloatingVolumeService.KEY_EQ_PRESET_ID, "flat"))
            put("eqBandsCsv", prefs.getString(FloatingVolumeService.KEY_EQ_BANDS_CSV, "0,0,0,0,0"))
            put("bassBoostPct", prefs.getInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, 20))
            put("clipboardVaultEnabled", prefs.getBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, true))
            put("edgeGesturesEnabled", prefs.getBoolean(FloatingVolumeService.KEY_EDGE_GESTURES_ENABLED, true))
            put("assistiveMenuEnabled", prefs.getBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, true))
            put("assistiveActions", assistiveArr)
            put("sleepTimerMinutes", prefs.getInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES))
            put("sleepTimerFadeAudio", prefs.getBoolean(FloatingVolumeService.KEY_SLEEP_TIMER_FADE_AUDIO, true))
            put("edge_handle_enabled", prefs.getBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true))
            put("custom_panel_enabled", prefs.getBoolean(FloatingVolumeService.KEY_CUSTOM_PANEL_ENABLED, true))
            put("headphoneGuardEnabled", prefs.getBoolean(HeadphoneSafetyGuard.KEY_GUARD_ENABLED, false))
            put("headphoneCeilingPct", HeadphoneSafetyGuard.getCeilingPct(prefs))
            put("headphoneReminderMinutes", HeadphoneSafetyGuard.getReminderMinutes(prefs))
            put("volumeHistoryEnabled", VolumeHistoryStore.isEnabled(prefs))
            put("toolboxFavoritePackages", JSONArray(AndroidToolboxController.parseFavoritesFromPrefs(prefs)))
        }
        return JSONObject().apply {
            put("schemaVersion", CURRENT_SCHEMA_VERSION)
            put("appVersion", "rollback")
            put("exportedAtMs", System.currentTimeMillis())
            put("settings", settingsObj)
        }
    }

    fun hasUndoRestoreSnapshot(prefs: SharedPreferences): Boolean {
        return !prefs.getString(KEY_PRE_RESTORE_ROLLBACK_JSON, "").isNullOrBlank()
    }

    fun getUndoRestoreLabel(prefs: SharedPreferences): String? {
        if (!hasUndoRestoreSnapshot(prefs)) return null
        val ts = prefs.getLong(KEY_PRE_RESTORE_ROLLBACK_TS, 0L)
        return if (ts > 0L) {
            val stamp = runCatching {
                SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()).format(Date(ts))
            }.getOrDefault("Saved")
            "Pre-restore snapshot ($stamp)"
        } else {
            "Pre-restore snapshot available"
        }
    }

    fun parseHexColorSafe(rawHex: String?): Int? {
        val clean = rawHex?.trim().orEmpty()
        if (!clean.startsWith("#")) return null
        val digits = clean.substring(1)
        if (digits.length != 6 && digits.length != 8) return null
        val parsed = digits.toLongOrNull(16) ?: return null
        return if (digits.length == 6) {
            (0xFF000000L or parsed).toInt()
        } else {
            parsed.toInt()
        }
    }

    /**
     * Reads & validates a backup Uri strictly OFF the main thread without modifying SharedPreferences.
     * Enforces a 2 MB hard cap so accidentally picking a .gguf / .litertlm model fails safely.
     */
    fun readAndValidateBackupUri(
        context: Context,
        prefs: SharedPreferences,
        uri: Uri,
        gestureActionIds: List<String>,
        smartShotModeIds: List<String>,
        aiOrbSkinIds: List<String>,
        aiOrbColorModeIds: List<String>,
        aiOrbReactivityIds: List<String>,
        aiOrbTapModeIds: List<String>
    ): BackupValidationResult {
        val reportedLen = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
        if (reportedLen > MAX_BACKUP_BYTES) {
            val mb = reportedLen / (1024.0 * 1024.0)
            return BackupValidationResult.Invalid(
                String.format(Locale.US, "Backup file too large (%.1f MB, max 2 MB). Select a JSON settings backup.", mb)
            )
        }

        val rawBytes = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BACKUP_BYTES) {
                        return BackupValidationResult.Invalid(
                            "Backup file exceeds 2 MB limit. Select a JSON settings backup, not a model file."
                        )
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: return BackupValidationResult.Invalid("Unable to open selected backup file.")
        } catch (e: Exception) {
            return BackupValidationResult.Invalid("Could not read backup file: ${e.message ?: "I/O error"}")
        }

        if (rawBytes.isEmpty()) {
            return BackupValidationResult.Invalid("Selected backup file is empty.")
        }
        // Reject GGUF / binary headers immediately before UTF-8 decode
        if (rawBytes.size >= 4 &&
            rawBytes[0] == 0x47.toByte() && rawBytes[1] == 0x47.toByte() &&
            rawBytes[2] == 0x55.toByte() && rawBytes[3] == 0x46.toByte()
        ) {
            return BackupValidationResult.Invalid("This is a GGUF model file, not a JSON settings backup.")
        }

        val jsonText = rawBytes.toString(Charsets.UTF_8)
        if (EncryptedBackupCodec.isEncryptedBackupEnvelope(jsonText)) {
            return BackupValidationResult.Encrypted(
                envelopeText = jsonText,
                fileSizeBytes = rawBytes.size.toLong()
            )
        }
        return validateBackupJsonText(
            prefs = prefs,
            jsonText = jsonText,
            fileSizeBytes = rawBytes.size.toLong(),
            gestureActionIds = gestureActionIds,
            smartShotModeIds = smartShotModeIds,
            aiOrbSkinIds = aiOrbSkinIds,
            aiOrbColorModeIds = aiOrbColorModeIds,
            aiOrbReactivityIds = aiOrbReactivityIds,
            aiOrbTapModeIds = aiOrbTapModeIds
        )
    }

    /**
     * Pure JSON validator that does not require Android Context (safe for unit tests and background threads).
     */
    fun validateBackupJsonText(
        prefs: SharedPreferences,
        jsonText: String,
        fileSizeBytes: Long = jsonText.toByteArray(Charsets.UTF_8).size.toLong(),
        gestureActionIds: List<String>,
        smartShotModeIds: List<String>,
        aiOrbSkinIds: List<String>,
        aiOrbColorModeIds: List<String>,
        aiOrbReactivityIds: List<String>,
        aiOrbTapModeIds: List<String>
    ): BackupValidationResult {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty()) {
            return BackupValidationResult.Invalid("Backup file is empty. Select a valid JSON backup exported from Ferrite.")
        }
        if (!trimmed.startsWith("{")) {
            return BackupValidationResult.Invalid("Invalid backup format: file must contain a JSON object starting with '{'.")
        }

        val root = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            return BackupValidationResult.Invalid("Corrupt JSON backup (${e.message ?: "parse error"}). Choose an uncorrupted .json export.")
        }

        val schemaVersion = root.optInt("schemaVersion", 0)
        if (schemaVersion < 0 || schemaVersion > 99) {
            return BackupValidationResult.Invalid("Unsupported backup schema version ($schemaVersion). Export a fresh backup from this app.")
        }
        val s = root.optJSONObject("settings") ?: root
        val recognizedProbeKeys = listOf(
            "widthDp", "heightDp", "transparencyPct", "darkTheme", "dark_theme",
            "audioStream", "presets", "perAppRules", "btDeviceRules",
            "edge_handle_enabled", "edgeHandleEnabled", "aiAgentOrbEnabled", "eqEnabled",
            "toolboxFavoritePackages"
        )
        if (recognizedProbeKeys.none { s.has(it) }) {
            return BackupValidationResult.Invalid("Unrecognized JSON file: no Ferrite / FloatingVolume settings found.")
        }

        val validStreams = setOf(
            FloatingVolumeService.STREAM_MUSIC, FloatingVolumeService.STREAM_RING,
            FloatingVolumeService.STREAM_ALARM, FloatingVolumeService.STREAM_VOICE
        )
        val validDisplayModes = setOf(
            FloatingVolumeService.DISPLAY_MINIMAL, FloatingVolumeService.DISPLAY_PERCENT_BADGE, "slider_focus"
        )
        val validHaptics = setOf(
            FloatingVolumeService.HAPTIC_OFF, FloatingVolumeService.HAPTIC_LIGHT,
            FloatingVolumeService.HAPTIC_MEDIUM, FloatingVolumeService.HAPTIC_STRONG
        )
        val skippedReasons = mutableListOf<String>()
        var validKeys = 0

        fun checkIntBound(key: String, minV: Int, maxV: Int) {
            if (!s.has(key)) return
            val rawVal = s.opt(key)
            val parsed = (rawVal as? Number)?.toInt()
            if (parsed == null) {
                skippedReasons.add("$key (not a number)")
            } else if (parsed !in minV..maxV) {
                skippedReasons.add("$key ($parsed clamped to $minV..$maxV)")
                validKeys++
            } else {
                validKeys++
            }
        }

        checkIntBound("widthDp", MIN_WIDTH_DP, MAX_WIDTH_DP)
        checkIntBound("heightDp", MIN_HEIGHT_DP, MAX_HEIGHT_DP)
        checkIntBound("transparencyPct", MIN_ALPHA_PCT, MAX_ALPHA_PCT)
        checkIntBound("maxVolumeLimitPct", 30, 100)
        checkIntBound("bassBoostPct", 0, 100)
        checkIntBound("extraDimOpacityPct", 5, 85)
        checkIntBound("extraDimWarmthPct", 0, 100)

        if (s.has("colorHex")) {
            if (parseHexColorSafe(s.optString("colorHex")) != null) validKeys++ else skippedReasons.add("colorHex (invalid color)")
        }
        if (s.has("brightnessColorHex")) {
            if (parseHexColorSafe(s.optString("brightnessColorHex")) != null) validKeys++ else skippedReasons.add("brightnessColorHex (invalid color)")
        }
        if (s.has("audioStream")) {
            if (s.optString("audioStream") in validStreams) validKeys++ else skippedReasons.add("audioStream (unsupported)")
        }
        if (s.has("overlayDisplayMode")) {
            if (s.optString("overlayDisplayMode") in validDisplayModes) validKeys++ else skippedReasons.add("overlayDisplayMode (unsupported)")
        }
        if (s.has("hapticStrength")) {
            if (s.optString("hapticStrength") in validHaptics) validKeys++ else skippedReasons.add("hapticStrength (unsupported)")
        }
        if (s.has("screenshotDefaultMode")) {
            if (s.optString("screenshotDefaultMode") in smartShotModeIds) validKeys++ else skippedReasons.add("screenshotDefaultMode (unsupported)")
        }
        if (s.has("aiAgentOrbSkin")) {
            if (s.optString("aiAgentOrbSkin") in aiOrbSkinIds) validKeys++ else skippedReasons.add("aiAgentOrbSkin (unsupported)")
        }
        if (s.has("aiAgentOrbColorMode")) {
            if (s.optString("aiAgentOrbColorMode") in aiOrbColorModeIds) validKeys++ else skippedReasons.add("aiAgentOrbColorMode (unsupported)")
        }
        if (s.has("aiAgentOrbReactivity")) {
            if (s.optString("aiAgentOrbReactivity") in aiOrbReactivityIds) validKeys++ else skippedReasons.add("aiAgentOrbReactivity (unsupported)")
        }
        if (s.has("aiAgentTapMode")) {
            if (s.optString("aiAgentTapMode") in aiOrbTapModeIds) validKeys++ else skippedReasons.add("aiAgentTapMode (unsupported)")
        }
        if (s.has("v60_mcp_endpoint")) {
            val ep = s.optString("v60_mcp_endpoint", "").trim()
            if (ep.startsWith("http://") || ep.startsWith("https://")) validKeys++ else skippedReasons.add("v60_mcp_endpoint (invalid URL)")
        }
        if (s.has("mcp_bearer_token") || s.has("v60_mcp_bearer_token")) {
            skippedReasons.add("mcp_bearer_token (ignored for security)")
        }
        s.optJSONObject("gestureActions")?.let { g ->
            val validAct = gestureActionIds.toSet()
            listOf("doubleTap", "tripleTap", "inwardFlick", "lockedLongPress", "swipeUpDiagonal", "swipeDownDiagonal").forEach { gk ->
                if (g.has(gk)) {
                    if (g.optString(gk) in validAct) validKeys++ else skippedReasons.add("gesture.$gk (unknown action)")
                }
            }
        }

        // Count remaining valid recognized top-level settings
        val totalKeys = s.length()
        val presetCount = s.optJSONArray("presets")?.length() ?: 0
        val perAppCount = s.optJSONArray("perAppRules")?.length() ?: 0
        val btCount = s.optJSONArray("btDeviceRules")?.length() ?: 0

        var validatedFavCount = 0
        if (s.has("toolboxFavoritePackages")) {
            val favArr = s.opt("toolboxFavoritePackages") as? JSONArray
            if (favArr == null) {
                skippedReasons.add("toolboxFavoritePackages (not an array)")
            } else {
                val rawFavs = mutableListOf<String>()
                var invalidFavs = 0
                for (i in 0 until favArr.length()) {
                    val item = favArr.optString(i, "").trim()
                    if (item.isEmpty() || item.length > 200 || item.contains(" ") || !item.contains(".")) {
                        invalidFavs++
                    } else {
                        rawFavs.add(item)
                    }
                }
                val sanitizedFavs = AndroidToolboxController.sanitizeFavoritePackageList(rawFavs)
                validatedFavCount = sanitizedFavs.size
                if (rawFavs.size > AndroidToolboxController.MAX_FAVORITE_PACKAGES) {
                    skippedReasons.add("toolboxFavoritePackages (capped at ${AndroidToolboxController.MAX_FAVORITE_PACKAGES})")
                }
                if (invalidFavs > 0) {
                    skippedReasons.add("toolboxFavoritePackages ($invalidFavs invalid item(s) ignored)")
                }
                validKeys++
            }
        }

        val currentDark = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        val targetDark = when {
            s.has("darkTheme") -> s.optBoolean("darkTheme", currentDark)
            s.has("dark_theme") -> s.optBoolean("dark_theme", currentDark)
            else -> currentDark
        }
        val eqOn = s.optBoolean("eqEnabled", prefs.getBoolean(FloatingVolumeService.KEY_EQ_ENABLED, false))
        val eqPreset = s.optString("eqPresetId", "flat").replaceFirstChar { it.uppercase() }
        val bassPct = s.optInt("bassBoostPct", 0).coerceIn(0, 100)
        val eqSummary = if (eqOn) "ON ($eqPreset · Bass $bassPct%)" else "OFF"

        val appVer = root.optString("appVersion", "").ifBlank {
            if (schemaVersion > 0) "Schema v$schemaVersion" else "Legacy"
        }
        val exportedAtMs = root.optLong("exportedAtMs", 0L)
        val exportedAtLabel = if (exportedAtMs > 0L) {
            runCatching {
                SimpleDateFormat("MMM d, yyyy · HH:mm", Locale.getDefault()).format(Date(exportedAtMs))
            }.getOrDefault("Recorded")
        } else {
            "Not recorded"
        }

        val currentSettingsStr = buildSnapshotFromPrefs(prefs).optJSONObject("settings")?.toString() ?: "{}"
        val diffRows = EncryptedBackupCodec.computeImportDiff(currentSettingsStr, s.toString(), limit = 12)
        val effectiveValidCount = max(validKeys, (totalKeys - skippedReasons.size).coerceAtLeast(1))
        return BackupValidationResult.Valid(
            BackupPreview(
                rawJsonText = trimmed,
                fileSizeBytes = fileSizeBytes,
                schemaVersion = if (schemaVersion > 0) schemaVersion else CURRENT_SCHEMA_VERSION,
                appVersion = appVer,
                exportedAtLabel = exportedAtLabel,
                presetCount = presetCount,
                perAppRuleCount = perAppCount,
                btRuleCount = btCount,
                toolboxFavoritesCount = validatedFavCount,
                willChangeTheme = targetDark != currentDark,
                targetDarkTheme = targetDark,
                eqSummary = eqSummary,
                validKeyCount = effectiveValidCount,
                skippedFieldCount = skippedReasons.size,
                skippedReasons = skippedReasons.take(5),
                mcpTokenPreservedNote = "Security & Rollback: mcp_bearer_token is preserved, history stays private, and your current config is saved for 1-tap Undo.",
                diffRows = diffRows
            )
        )
    }

    /**
     * Builds an AMOLED / Light Mode themed Restore Preview Dialog so users inspect exact counts
     * before applying any changes. Caller registers the returned Dialog in activeDialogs for detach() cleanup.
     */
    fun buildRestorePreviewDialog(
        activity: Activity,
        preview: BackupPreview,
        isDark: Boolean,
        onConfirmApply: () -> Unit
    ): Dialog {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun roundBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
            cornerRadius = radiusDp * d
            setColor(fill)
            setStroke(dp(1), stroke)
        }

        val cardBg = if (isDark) 0xFF0E0E12.toInt() else 0xFFFFFFFF.toInt()
        val insetBg = if (isDark) 0xFF16161D.toInt() else 0xFFF1F5F9.toInt()
        val border = if (isDark) 0xFF1E1E26.toInt() else 0xFFCBD5E1.toInt()
        val textPrimary = if (isDark) 0xFFF2F2F5.toInt() else 0xFF121318.toInt()
        val textSecondary = if (isDark) 0xFF9CA3AF.toInt() else 0xFF475569.toInt()
        val accentCyan = if (isDark) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()
        val accentAmber = if (isDark) 0xFFFBBF24.toInt() else 0xFFB45309.toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = roundBg(cardBg, border, 18)
        }

        root.addView(TextView(activity).apply {
            text = "Restore Backup Preview"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val sizeKb = (preview.fileSizeBytes / 1024.0).coerceAtLeast(0.1)
        root.addView(TextView(activity).apply {
            text = String.format(
                Locale.US,
                "App %s · Schema v%d · %.1f KB · Exported: %s",
                preview.appVersion,
                preview.schemaVersion,
                sizeKb,
                preview.exportedAtLabel
            )
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(12))
        })

        val summaryCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundBg(insetBg, border, 12)
        }
        val themeDesc = if (preview.willChangeTheme) {
            if (preview.targetDarkTheme) "Switches to AMOLED Dark" else "Switches to Light Mode"
        } else {
            if (preview.targetDarkTheme) "Keeps AMOLED Dark" else "Keeps Light Mode"
        }
        val rows = listOf(
            "Presets" to "${preview.presetCount}",
            "Per-App Rules" to "${preview.perAppRuleCount}",
            "Bluetooth Rules" to "${preview.btRuleCount}",
            "Toolbox Favorites" to "${preview.toolboxFavoritesCount}",
            "Equalizer" to preview.eqSummary,
            "Theme" to themeDesc,
            "Validated Settings" to "${preview.validKeyCount} fields"
        )
        rows.forEachIndexed { idx, (label, value) ->
            val r = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, if (idx == 0) 0 else dp(5), 0, 0)
            }
            r.addView(TextView(activity).apply {
                text = label
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            r.addView(TextView(activity).apply {
                text = value
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            })
            summaryCard.addView(r)
        }
        root.addView(summaryCard)

        if (preview.diffRows.isNotEmpty()) {
            val diffCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundBg(insetBg, border, 10)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                }
            }
            diffCard.addView(TextView(activity).apply {
                text = "Diff Preview (${preview.diffRows.size} changed)"
                setTextColor(accentCyan)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            preview.diffRows.take(6).forEach { dr ->
                diffCard.addView(TextView(activity).apply {
                    text = "• ${dr.key}: ${dr.currentValue} -> ${dr.incomingValue}"
                    setTextColor(textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(2), 0, 0)
                })
            }
            root.addView(diffCard)
        }

        if (preview.skippedFieldCount > 0) {
            val warnBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundBg(if (isDark) 0xFF1F170B.toInt() else 0xFFFFFBEB.toInt(), accentAmber, 10)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                }
            }
            warnBox.addView(TextView(activity).apply {
                text = "⚠ ${preview.skippedFieldCount} field(s) skipped or clamped:"
                setTextColor(accentAmber)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            warnBox.addView(TextView(activity).apply {
                text = preview.skippedReasons.joinToString("\n") { "• $it" }
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(3), 0, 0)
            })
            root.addView(warnBox)
        }

        // Explicit mcp_bearer_token preservation notice
        root.addView(TextView(activity).apply {
            text = "🔒 ${preview.mcpTokenPreservedNote}"
            setTextColor(accentCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundBg(if (isDark) 0xFF0A161F.toInt() else 0xFFE0F2FE.toInt(), accentCyan, 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        }
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
            setCanceledOnTouchOutside(true)
        }
        val btnCancel = TextView(activity).apply {
            text = "Cancel"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = roundBg(insetBg, border, 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { dialog.dismiss() }
        }
        val btnApply = TextView(activity).apply {
            text = "Apply Restore"
            setTextColor(if (isDark) 0xFF041218.toInt() else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = roundBg(accentCyan, accentCyan, 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f)
            setOnClickListener {
                isEnabled = false
                alpha = 0.5f
                dialog.dismiss()
                onConfirmApply()
            }
        }
        btnRow.addView(btnCancel)
        btnRow.addView(btnApply)
        root.addView(btnRow)

        val scroller = ScrollView(activity).apply {
            addView(root)
        }
        dialog.setContentView(scroller)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.92f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setDimAmount(0.66f)
        }
        return dialog
    }

    fun restoreBackupJson(
        prefs: SharedPreferences,
        jsonText: String,
        gestureActionIds: List<String>,
        smartShotModeIds: List<String>,
        aiOrbSkinIds: List<String>,
        aiOrbColorModeIds: List<String>,
        aiOrbReactivityIds: List<String>,
        aiOrbTapModeIds: List<String>,
        assistiveCatalogIds: List<String>,
        activePresetKey: String,
        saveRollbackSnapshot: Boolean = true
    ): RestoreResult {
        if (saveRollbackSnapshot) {
            val rollbackJson = buildSnapshotFromPrefs(prefs, activePresetKey).toString()
            val histArr = runCatching {
                JSONArray(prefs.getString(KEY_BACKUP_HISTORY_JSON, "[]") ?: "[]")
            }.getOrDefault(JSONArray())
            val nextHist = JSONArray()
            nextHist.put(JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("json", rollbackJson)
            })
            for (i in 0 until min(2, histArr.length())) {
                histArr.optJSONObject(i)?.let { nextHist.put(it) }
            }
            prefs.edit()
                .putString(KEY_PRE_RESTORE_ROLLBACK_JSON, rollbackJson)
                .putLong(KEY_PRE_RESTORE_ROLLBACK_TS, System.currentTimeMillis())
                .putString(KEY_BACKUP_HISTORY_JSON, nextHist.toString())
                .apply()
        }
        val root = JSONObject(jsonText)
        val s = root.optJSONObject("settings") ?: root
        val editor = prefs.edit()
        val prevDark = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

        val validStreams = setOf(FloatingVolumeService.STREAM_MUSIC, FloatingVolumeService.STREAM_RING, FloatingVolumeService.STREAM_ALARM, FloatingVolumeService.STREAM_VOICE)
        val validDisplayModes = setOf(FloatingVolumeService.DISPLAY_MINIMAL, FloatingVolumeService.DISPLAY_PERCENT_BADGE)
        val validIconStyles = setOf(FloatingVolumeService.ICON_STYLE_ARROWS, FloatingVolumeService.ICON_STYLE_SPEAKER, FloatingVolumeService.ICON_STYLE_BARS, FloatingVolumeService.ICON_STYLE_DOT, FloatingVolumeService.ICON_STYLE_NONE)
        val validHaptics = setOf(FloatingVolumeService.HAPTIC_OFF, FloatingVolumeService.HAPTIC_LIGHT, FloatingVolumeService.HAPTIC_MEDIUM, FloatingVolumeService.HAPTIC_STRONG)
        val validSingleTaps = setOf(FloatingVolumeService.SINGLE_TAP_STEP, FloatingVolumeService.SINGLE_TAP_OPEN_PANEL)
        val validDeviceModes = setOf(FloatingVolumeService.DEVICE_MODE_OFF, FloatingVolumeService.DEVICE_MODE_AUTO, FloatingVolumeService.DEVICE_MODE_TOAST)
        val validActions = gestureActionIds.toSet()

        fun optBoolAlias(primary: String, alias: String, defaultVal: Boolean): Boolean? {
            return when {
                s.has(primary) -> s.optBoolean(primary, defaultVal)
                s.has(alias) -> s.optBoolean(alias, defaultVal)
                else -> null
            }
        }

        fun optStringAlias(primary: String, alias: String, defaultVal: String = ""): String? {
            return when {
                s.has(primary) -> s.optString(primary, defaultVal)
                s.has(alias) -> s.optString(alias, defaultVal)
                else -> null
            }
        }

        if (s.has("widthDp")) editor.putInt(FloatingVolumeService.KEY_WIDTH_DP, s.optInt("widthDp", FloatingVolumeService.DEFAULT_WIDTH_DP).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP))
        if (s.has("heightDp")) editor.putInt(FloatingVolumeService.KEY_HEIGHT_DP, s.optInt("heightDp", FloatingVolumeService.DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP))
        if (s.has("transparencyPct")) editor.putInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, s.optInt("transparencyPct", FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT).coerceIn(MIN_ALPHA_PCT, MAX_ALPHA_PCT))
        if (s.has("colorHex")) {
            parseHexColorSafe(s.optString("colorHex"))?.let {
                editor.putInt(FloatingVolumeService.KEY_OVERLAY_COLOR, it)
            }
        }
        if (s.has("brightnessColorHex")) {
            parseHexColorSafe(s.optString("brightnessColorHex"))?.let {
                editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_COLOR, it)
            }
        }
        if (s.has("audioStream")) {
            val streamVal = s.optString("audioStream")
            if (streamVal in validStreams) editor.putString(FloatingVolumeService.KEY_AUDIO_STREAM, streamVal)
        }
        optBoolAlias("darkTheme", "dark_theme", true)?.let {
            // Dark-only theme: accept legacy v7.x backups cleanly as a harmless no-op.
            editor.putBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        }
        val edgeHandleEnabled = optBoolAlias("edge_handle_enabled", "edgeHandleEnabled", true) ?: true
        val customPanelEnabled = optBoolAlias("custom_panel_enabled", "customPanelEnabled", true) ?: true
        editor.putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, edgeHandleEnabled)
        editor.putBoolean(FloatingVolumeService.KEY_CUSTOM_PANEL_ENABLED, customPanelEnabled)
        optBoolAlias("oem_autostart_confirmed", "oemAutostartConfirmed", false)?.let {
            editor.putBoolean(FloatingVolumeService.KEY_OEM_AUTOSTART_CONFIRMED, it)
        }
        if (s.has("smartScreenshotEnabled")) editor.putBoolean(SmartScreenshotController.KEY_SMART_SHOT_ENABLED, s.optBoolean("smartScreenshotEnabled"))
        if (s.has("screenshotOrbAutoFade")) editor.putBoolean(SmartScreenshotController.KEY_ORB_AUTO_FADE, s.optBoolean("screenshotOrbAutoFade"))
        if (s.has("screenshotMagnifierEnabled")) editor.putBoolean(SmartScreenshotController.KEY_MAGNIFIER_ENABLED, s.optBoolean("screenshotMagnifierEnabled"))
        if (s.has("screenshotDefaultCornerRadiusDp")) editor.putInt(SmartScreenshotController.KEY_DEFAULT_CORNER_RADIUS_DP, s.optInt("screenshotDefaultCornerRadiusDp", SmartScreenshotController.DEFAULT_CORNER_RADIUS_DP).coerceIn(0, 48))
        if (s.has("screenshotOrbSizeDp")) editor.putInt(SmartScreenshotController.KEY_ORB_SIZE_DP, s.optInt("screenshotOrbSizeDp", SmartScreenshotController.DEFAULT_ORB_SIZE_DP).coerceIn(40, 60))
        if (s.has("screenshotOrbOpacityPct")) editor.putInt(SmartScreenshotController.KEY_ORB_OPACITY, s.optInt("screenshotOrbOpacityPct", SmartScreenshotController.DEFAULT_ORB_OPACITY).coerceIn(25, 100))
        if (s.has("screenshotOrbColorHex")) editor.putString(SmartScreenshotController.KEY_ORB_COLOR, s.optString("screenshotOrbColorHex", SmartScreenshotController.DEFAULT_ORB_COLOR))
        if (s.has("screenshotDefaultMode")) {
            val modeVal = s.optString("screenshotDefaultMode")
            if (modeVal in smartShotModeIds) editor.putString(SmartScreenshotController.KEY_DEFAULT_MODE, modeVal)
        }
        if (s.has("screenshotDefaultBorderWidthDp")) editor.putInt(SmartScreenshotController.KEY_DEFAULT_BORDER_DP, s.optInt("screenshotDefaultBorderWidthDp", SmartScreenshotController.DEFAULT_BORDER_WIDTH_DP).coerceIn(0, 16))
        if (s.has("screenshotSaveFormat")) {
            val fmtVal = s.optString("screenshotSaveFormat")
            if (fmtVal == SmartScreenshotController.FORMAT_PNG_SOLID || fmtVal == SmartScreenshotController.FORMAT_PNG_TRANSPARENT) {
                editor.putString(SmartScreenshotController.KEY_SAVE_FORMAT, fmtVal)
            }
        }
        if (s.has("aiAgentOrbEnabled")) {
            editor.putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, s.optBoolean("aiAgentOrbEnabled", LocalAiAgentController.DEFAULT_ORB_ENABLED))
        }
        if (s.has("aiAgentOrbSkin")) {
            val skinVal = s.optString("aiAgentOrbSkin")
            if (skinVal in aiOrbSkinIds) editor.putString(LocalAiAgentController.KEY_AI_ORB_SKIN, skinVal)
        }
        if (s.has("aiAgentOrbColorMode")) {
            val cmVal = s.optString("aiAgentOrbColorMode")
            if (cmVal in aiOrbColorModeIds) editor.putString(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, cmVal)
        }
        if (s.has("aiAgentOrbColorHex")) editor.putString(LocalAiAgentController.KEY_AI_ORB_COLOR, s.optString("aiAgentOrbColorHex", LocalAiAgentController.DEFAULT_ORB_COLOR))
        if (s.has("aiAgentOrbAnimWhileAwake")) editor.putBoolean(LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE, s.optBoolean("aiAgentOrbAnimWhileAwake", LocalAiAgentController.DEFAULT_ORB_ANIM_AWAKE))
        optStringAlias("aiAgentOrbReactivity", "ai_agent_orb_reactivity")?.let { reactVal ->
            if (reactVal in aiOrbReactivityIds) editor.putString(LocalAiAgentController.KEY_AI_ORB_REACTIVITY, reactVal)
        }
        if (s.has("aiAgentOrbAutoFade")) editor.putBoolean(LocalAiAgentController.KEY_AI_ORB_AUTO_FADE, s.optBoolean("aiAgentOrbAutoFade", LocalAiAgentController.DEFAULT_ORB_AUTO_FADE))
        if (s.has("aiAgentOrbFadeDelayMin")) {
            val delayVal = s.optInt("aiAgentOrbFadeDelayMin", LocalAiAgentController.DEFAULT_ORB_FADE_DELAY_MIN).let { if (it in listOf(2, 5, 10)) it else 2 }
            editor.putInt(LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN, delayVal)
        }
        if (s.has("aiAgentOrbShrinkPct")) {
            val shrinkVal = s.optInt("aiAgentOrbShrinkPct", LocalAiAgentController.DEFAULT_ORB_SHRINK_PCT).let { if (it in listOf(5, 10, 15)) it else 10 }
            editor.putInt(LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT, shrinkVal)
        }
        if (s.has("aiAgentTapMode")) {
            val tapVal = s.optString("aiAgentTapMode")
            if (tapVal in aiOrbTapModeIds) {
                editor.putString(LocalAiAgentController.KEY_AI_TAP_MODE, tapVal)
                editor.putBoolean(LocalAiAgentController.KEY_CIRCLE_TO_SEARCH_DEFAULT, tapVal == LocalAiAgentController.TAP_MODE_CIRCLE_SEARCH)
            }
        } else if (s.has("aiAgentCircleToSearchDefault")) {
            val cts = s.optBoolean("aiAgentCircleToSearchDefault")
            editor.putBoolean(LocalAiAgentController.KEY_CIRCLE_TO_SEARCH_DEFAULT, cts)
            editor.putString(
                LocalAiAgentController.KEY_AI_TAP_MODE,
                if (cts) LocalAiAgentController.TAP_MODE_CIRCLE_SEARCH else LocalAiAgentController.TAP_MODE_TOOL_DOCK
            )
        }
        // v5.5-v6.0 Slime Evolution, Proactive Sensors, Skill Packs, Voice & MCP prefs (safe opt* fallbacks)
        if (s.has("ai_agent_auto_read_screen")) {
            editor.putBoolean(LocalAiAgentController.KEY_AUTO_READ_SCREEN, s.optBoolean("ai_agent_auto_read_screen", LocalAiAgentController.DEFAULT_AUTO_READ_SCREEN))
        }
        if (s.has("slime_active_seconds")) {
            editor.putLong(SlimeEvolutionManager.KEY_ACTIVE_SECONDS, s.optLong("slime_active_seconds", 0L).coerceAtLeast(0L))
        }
        if (s.has("slime_xp_points")) {
            editor.putInt(SlimeEvolutionManager.KEY_XP_POINTS, s.optInt("slime_xp_points", 0).coerceAtLeast(0))
        }
        if (s.has("slime_personality_form")) {
            val formRaw = s.optString("slime_personality_form", SlimeEvolutionManager.SlimeForm.PLAYFUL_L1.id)
            editor.putString(SlimeEvolutionManager.KEY_ACTIVE_FORM, SlimeEvolutionManager.SlimeForm.fromId(formRaw).id)
        }
        if (s.has("slime_unlock_all")) {
            editor.putBoolean(SlimeEvolutionManager.KEY_UNLOCK_ALL, s.optBoolean("slime_unlock_all", false))
        }
        if (s.has("slime_poke_quips_enabled")) {
            editor.putBoolean(SlimeEvolutionManager.KEY_POKE_QUIPS_ENABLED, s.optBoolean("slime_poke_quips_enabled", true))
        }
        if (s.has("ai_agent_long_press_mode")) {
            val lp = s.optString("ai_agent_long_press_mode", AgentCompanionRegistry.LONG_PRESS_SLIME_POKE)
            if (lp == AgentCompanionRegistry.LONG_PRESS_CHAT_CARD || lp == AgentCompanionRegistry.LONG_PRESS_SLIME_POKE) {
                editor.putString(AgentCompanionRegistry.KEY_PERSONALITY_LONG_PRESS, lp)
            }
        }
        if (s.has("v60_proactive_sensors_enabled")) {
            editor.putBoolean(SlimeSalienceSensor.KEY_PROACTIVE_SENSORS_ENABLED, s.optBoolean("v60_proactive_sensors_enabled", true))
        }
        if (s.has("v60_clipboard_nudge_enabled")) {
            editor.putBoolean(SlimeSalienceSensor.KEY_CLIPBOARD_NUDGE_ENABLED, s.optBoolean("v60_clipboard_nudge_enabled", true))
        }
        if (s.has("v60_skill_packs_json")) {
            val spJson = s.optString("v60_skill_packs_json", "").trim()
            if (spJson.isNotBlank() && runCatching { JSONArray(spJson) }.isSuccess) {
                // Included in the same atomic SharedPreferences.Editor commit
                editor.putString(SkillPackRepository.KEY_SKILL_PACKS_JSON, spJson)
            }
        }
        if (s.has("voice_loop_auto_continue")) {
            editor.putBoolean(AgentVoiceLoopController.KEY_VOICE_AUTO_CONTINUE, s.optBoolean("voice_loop_auto_continue", true))
        }
        if (s.has("v60_mcp_enabled")) {
            editor.putBoolean(LocalMcpBridgeClient.KEY_MCP_ENABLED, s.optBoolean("v60_mcp_enabled", false))
        }
        if (s.has("v60_mcp_endpoint")) {
            val ep = s.optString("v60_mcp_endpoint", LocalMcpBridgeClient.DEFAULT_MCP_ENDPOINT).trim()
            if (ep.startsWith("http://") || ep.startsWith("https://")) {
                editor.putString(LocalMcpBridgeClient.KEY_MCP_ENDPOINT, ep)
            }
        }
        if (s.has("hapticStrength")) {
            val strength = s.optString("hapticStrength")
            if (strength in validHaptics) editor.putString(FloatingVolumeService.KEY_HAPTIC_STRENGTH, strength)
        } else if (s.has("hapticTap")) {
            val tap = s.optBoolean("hapticTap")
            editor.putString(FloatingVolumeService.KEY_HAPTIC_STRENGTH, if (tap) FloatingVolumeService.HAPTIC_MEDIUM else FloatingVolumeService.HAPTIC_OFF)
        }
        if (s.has("doubleTapMute")) {
            val legacyDouble = s.optBoolean("doubleTapMute")
            editor.putString(FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP, if (legacyDouble) FloatingVolumeService.ACTION_ID_MUTE else FloatingVolumeService.ACTION_ID_NONE)
        }
        if (s.has("tripleTapPlayPause")) {
            val legacyTriple = s.optBoolean("tripleTapPlayPause")
            editor.putString(FloatingVolumeService.KEY_GESTURE_TRIPLE_TAP, if (legacyTriple) FloatingVolumeService.ACTION_ID_PLAY_PAUSE else FloatingVolumeService.ACTION_ID_NONE)
        }
        if (s.has("holdToRepeat")) editor.putBoolean(FloatingVolumeService.KEY_HOLD_TO_REPEAT, s.optBoolean("holdToRepeat"))
        if (s.has("autoStartBoot")) editor.putBoolean(FloatingVolumeService.KEY_AUTO_BOOT, s.optBoolean("autoStartBoot"))
        if (s.has("positionLocked")) editor.putBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, s.optBoolean("positionLocked"))
        if (s.has("rotateToast")) editor.putBoolean(FloatingVolumeService.KEY_ROTATE_TOAST, s.optBoolean("rotateToast"))
        if (s.has("autoDimSeconds")) {
            val dimSec = s.optInt("autoDimSeconds", 0).let { if (it in listOf(0, 3, 5, 10)) it else 0 }
            editor.putInt(FloatingVolumeService.KEY_AUTO_DIM_SEC, dimSec)
        }
        if (s.has("dimOpacityPct")) editor.putInt(FloatingVolumeService.KEY_DIM_OPACITY_PCT, s.optInt("dimOpacityPct", 15).coerceIn(0, 50))
        if (s.has("volumeStep")) {
            val step = s.optInt("volumeStep", 1).let { if (it in listOf(1, 2, 3, 5)) it else 1 }
            editor.putInt(FloatingVolumeService.KEY_VOLUME_STEP, step)
        }
        if (s.has("maxVolumeLimitPct")) editor.putInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, s.optInt("maxVolumeLimitPct", 100).coerceIn(30, 100))
        if (s.has("swipeScrub")) editor.putBoolean(FloatingVolumeService.KEY_SWIPE_SCRUB, s.optBoolean("swipeScrub"))
        val legacySliderFocus = s.optString("overlayDisplayMode", "") == "slider_focus"
        if (s.has("singleTapBehavior")) {
            val tapVal = s.optString("singleTapBehavior")
            if (tapVal in validSingleTaps) editor.putString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, tapVal)
        } else if (s.has("popoutSliderMode") || legacySliderFocus) {
            val openPanel = s.optString("popoutSliderMode", "") == "single_tap" || legacySliderFocus
            editor.putString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, if (openPanel) FloatingVolumeService.SINGLE_TAP_OPEN_PANEL else FloatingVolumeService.SINGLE_TAP_STEP)
        }
        if (s.has("overlayDisplayMode")) {
            val dmVal = s.optString("overlayDisplayMode")
            if (dmVal in validDisplayModes) {
                editor.putString(FloatingVolumeService.KEY_DISPLAY_MODE, dmVal)
            } else if (dmVal == "slider_focus") {
                editor.putString(FloatingVolumeService.KEY_DISPLAY_MODE, FloatingVolumeService.DISPLAY_MINIMAL)
            }
        }
        if (s.has("handleIconStyle")) {
            val iconVal = s.optString("handleIconStyle")
            if (iconVal in validIconStyles) editor.putString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, iconVal)
        }
        if (s.has("smoothFadeAnimation")) editor.putBoolean(FloatingVolumeService.KEY_SMOOTH_FADE, s.optBoolean("smoothFadeAnimation"))
        if (s.has("hideInFullscreen")) editor.putBoolean(FloatingVolumeService.KEY_HIDE_FULLSCREEN, s.optBoolean("hideInFullscreen"))
        if (s.has("pauseInProtectedApps")) editor.putBoolean(FloatingVolumeService.KEY_PAUSE_IN_PROTECTED_APPS, s.optBoolean("pauseInProtectedApps"))
        if (s.has("oledPixelShift")) editor.putBoolean(FloatingVolumeService.KEY_OLED_PIXEL_SHIFT, s.optBoolean("oledPixelShift"))
        if (s.has("avoidSafeZones")) editor.putBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, s.optBoolean("avoidSafeZones"))
        if (s.has("brightnessHandleEnabled")) editor.putBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, s.optBoolean("brightnessHandleEnabled"))
        if (s.has("brightnessWidthDp")) editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_WIDTH_DP, s.optInt("brightnessWidthDp", FloatingVolumeService.DEFAULT_BRIGHTNESS_WIDTH_DP).coerceIn(12, 40))
        if (s.has("brightnessHeightDp")) editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_HEIGHT_DP, s.optInt("brightnessHeightDp", FloatingVolumeService.DEFAULT_BRIGHTNESS_HEIGHT_DP).coerceIn(48, 160))
        if (s.has("showBrightnessInSlider")) editor.putBoolean(FloatingVolumeService.KEY_SHOW_BRIGHTNESS_IN_SLIDER, s.optBoolean("showBrightnessInSlider"))
        if (s.has("activePreset")) {
            editor.putString(activePresetKey, s.optString("activePreset", "custom").ifEmpty { "custom" })
        }
        s.optJSONObject("portraitPos")?.let { pos ->
            if (pos.has("x")) editor.putInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, pos.optInt("x", 0).coerceAtLeast(0))
            if (pos.has("y")) editor.putInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, pos.optInt("y", 0).coerceAtLeast(0))
        }
        s.optJSONObject("landscapePos")?.let { pos ->
            if (pos.has("x")) editor.putInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, pos.optInt("x", 0).coerceAtLeast(0))
            if (pos.has("y")) editor.putInt(FloatingVolumeService.KEY_POS_Y_LANDSCAPE, pos.optInt("y", 0).coerceAtLeast(0))
        }
        s.optJSONObject("brightnessPortraitPos")?.let { pos ->
            if (pos.has("x")) editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, pos.optInt("x", 0).coerceAtLeast(0))
            if (pos.has("y")) editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_PORTRAIT, pos.optInt("y", 0).coerceAtLeast(0))
        }
        s.optJSONObject("brightnessLandscapePos")?.let { pos ->
            if (pos.has("x")) editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, pos.optInt("x", 0).coerceAtLeast(0))
            if (pos.has("y")) editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_LANDSCAPE, pos.optInt("y", 0).coerceAtLeast(0))
        }
        s.optJSONObject("gestureActions")?.let { g ->
            if (g.has("doubleTap")) {
                val act = g.optString("doubleTap")
                if (act in validActions) editor.putString(FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP, act)
            }
            if (g.has("tripleTap")) {
                val act = g.optString("tripleTap")
                if (act in validActions) editor.putString(FloatingVolumeService.KEY_GESTURE_TRIPLE_TAP, act)
            }
            if (g.has("inwardFlick")) {
                val act = g.optString("inwardFlick")
                if (act in validActions) editor.putString(FloatingVolumeService.KEY_GESTURE_INWARD_FLICK, act)
            }
            if (g.has("lockedLongPress")) {
                val act = g.optString("lockedLongPress")
                if (act in validActions) editor.putString(FloatingVolumeService.KEY_GESTURE_LOCKED_LONG_PRESS, act)
            }
            if (g.has("swipeUpDiagonal")) {
                val act = g.optString("swipeUpDiagonal")
                if (act in validActions) editor.putString(FloatingVolumeService.KEY_GESTURE_SWIPE_UP_DIAGONAL, act)
            }
            if (g.has("swipeDownDiagonal")) {
                val act = g.optString("swipeDownDiagonal")
                if (act in validActions) editor.putString(FloatingVolumeService.KEY_GESTURE_SWIPE_DOWN_DIAGONAL, act)
            }
        }
        s.optJSONObject("quietHours")?.let { q ->
            if (q.has("enabled")) editor.putBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, q.optBoolean("enabled"))
            if (q.has("startTime")) editor.putString(FloatingVolumeService.KEY_QUIET_START, q.optString("startTime"))
            if (q.has("endTime")) editor.putString(FloatingVolumeService.KEY_QUIET_END, q.optString("endTime"))
            if (q.has("presetId")) editor.putString(FloatingVolumeService.KEY_QUIET_PRESET_ID, q.optString("presetId"))
        }
        if (s.has("perAppRulesEnabled")) editor.putBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, s.optBoolean("perAppRulesEnabled"))
        s.optJSONArray("perAppRules")?.let { rArr ->
            editor.putString(FloatingVolumeService.KEY_PER_APP_RULES_JSON, rArr.toString())
        }
        if (s.has("audioDeviceMode")) {
            val devMode = s.optString("audioDeviceMode")
            if (devMode in validDeviceModes) editor.putString(FloatingVolumeService.KEY_AUDIO_DEVICE_MODE, devMode)
        }
        if (s.has("headphonePresetId")) editor.putString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, s.optString("headphonePresetId"))
        if (s.has("speakerPresetId")) editor.putString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, s.optString("speakerPresetId"))
        if (s.has("btDeviceRulesEnabled")) editor.putBoolean(FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED, s.optBoolean("btDeviceRulesEnabled"))
        s.optJSONArray("btDeviceRules")?.let { btArr ->
            editor.putString(FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON, btArr.toString())
        }
        val validSkins = setOf(
            FloatingVolumeService.SKIN_ANDROID14,
            FloatingVolumeService.SKIN_IOS,
            FloatingVolumeService.SKIN_MIUI,
            FloatingVolumeService.SKIN_ONEUI,
            FloatingVolumeService.SKIN_WAVE,
            FloatingVolumeService.SKIN_LIQUID_GLASS,
            FloatingVolumeService.SKIN_NOTHING_DOT
        )
        if (s.has("volumePanelSkin")) {
            val skinVal = s.optString("volumePanelSkin")
            if (skinVal in validSkins) editor.putString(FloatingVolumeService.KEY_VOLUME_PANEL_SKIN, skinVal)
        }
        if (s.has("showAllStreamsInPanel")) editor.putBoolean(FloatingVolumeService.KEY_SHOW_ALL_STREAMS, s.optBoolean("showAllStreamsInPanel"))
        if (s.has("extraDimEnabled")) editor.putBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, s.optBoolean("extraDimEnabled"))
        if (s.has("extraDimOpacityPct")) editor.putInt(FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT, s.optInt("extraDimOpacityPct", FloatingVolumeService.DEFAULT_EXTRA_DIM_OPACITY_PCT).coerceIn(5, 85))
        if (s.has("extraDimWarmthPct")) editor.putInt(FloatingVolumeService.KEY_EXTRA_DIM_WARMTH_PCT, s.optInt("extraDimWarmthPct", FloatingVolumeService.DEFAULT_EXTRA_DIM_WARMTH_PCT).coerceIn(0, 100))
        if (s.has("eqEnabled")) editor.putBoolean(FloatingVolumeService.KEY_EQ_ENABLED, s.optBoolean("eqEnabled"))
        if (s.has("eqPresetId")) editor.putString(FloatingVolumeService.KEY_EQ_PRESET_ID, s.optString("eqPresetId", "flat"))
        if (s.has("eqBandsCsv")) editor.putString(FloatingVolumeService.KEY_EQ_BANDS_CSV, s.optString("eqBandsCsv", "0,0,0,0,0"))
        if (s.has("bassBoostPct")) editor.putInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, s.optInt("bassBoostPct", 0).coerceIn(0, 100))
        if (s.has("clipboardVaultEnabled")) editor.putBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, s.optBoolean("clipboardVaultEnabled"))
        if (s.has("edgeGesturesEnabled")) editor.putBoolean(FloatingVolumeService.KEY_EDGE_GESTURES_ENABLED, s.optBoolean("edgeGesturesEnabled"))
        if (s.has("assistiveMenuEnabled")) editor.putBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, s.optBoolean("assistiveMenuEnabled"))
        s.optJSONArray("assistiveActions")?.let { actArr ->
            val list = mutableListOf<String>()
            for (i in 0 until actArr.length()) {
                val item = actArr.optString(i).trim()
                if (item in assistiveCatalogIds && item !in list) list.add(item)
            }
            if (list.isNotEmpty()) {
                editor.putString(FloatingVolumeService.KEY_ASSISTIVE_ACTIONS, list.joinToString(","))
            }
        } ?: run {
            if (s.has("assistiveActions")) {
                val csv = s.optString("assistiveActions")
                    .split(",")
                    .map { it.trim() }
                    .filter { it in assistiveCatalogIds }
                    .distinct()
                if (csv.isNotEmpty()) {
                    editor.putString(FloatingVolumeService.KEY_ASSISTIVE_ACTIONS, csv.joinToString(","))
                }
            }
        }
        if (s.has("sleepTimerMinutes")) {
            val mins = s.optInt("sleepTimerMinutes", 30).let { if (it in listOf(15, 30, 45, 60)) it else 30 }
            editor.putInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, mins)
        }
        if (s.has("sleepTimerFadeAudio")) editor.putBoolean(FloatingVolumeService.KEY_SLEEP_TIMER_FADE_AUDIO, s.optBoolean("sleepTimerFadeAudio"))
        if (s.has("headphoneGuardEnabled")) editor.putBoolean(HeadphoneSafetyGuard.KEY_GUARD_ENABLED, s.optBoolean("headphoneGuardEnabled"))
        if (s.has("headphoneCeilingPct")) {
            editor.putInt(
                HeadphoneSafetyGuard.KEY_CEILING_PCT,
                s.optInt("headphoneCeilingPct", HeadphoneSafetyGuard.DEFAULT_CEILING_PCT).coerceIn(30, 100)
            )
        }
        if (s.has("headphoneReminderMinutes")) {
            val rm = s.optInt("headphoneReminderMinutes", HeadphoneSafetyGuard.DEFAULT_REMINDER_MINUTES)
            editor.putInt(
                HeadphoneSafetyGuard.KEY_REMINDER_MINUTES,
                if (rm in listOf(0, 60, 90, 120)) rm else HeadphoneSafetyGuard.DEFAULT_REMINDER_MINUTES
            )
        }
        if (s.has("volumeHistoryEnabled")) {
            editor.putBoolean(VolumeHistoryStore.KEY_VOLUME_HISTORY_ENABLED, s.optBoolean("volumeHistoryEnabled"))
        }
        if (s.has("dndSyncEnabled")) {
            editor.putBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, s.optBoolean("dndSyncEnabled"))
        }
        if (s.has("dndPresetId")) {
            editor.putString(FloatingVolumeService.KEY_DND_PRESET_ID, s.optString("dndPresetId", "bedtime"))
        }
        val presetsArr = s.optJSONArray("presets")
        if (presetsArr != null && presetsArr.length() > 0) {
            editor.putString(FloatingVolumeService.KEY_PRESETS_JSON, presetsArr.toString())
        }
        s.optJSONArray("toolboxFavoritePackages")?.let { favArr ->
            val rawFavs = mutableListOf<String>()
            for (i in 0 until favArr.length()) {
                val item = favArr.optString(i, "").trim()
                if (item.isNotEmpty()) rawFavs.add(item)
            }
            val sanitizedFavs = AndroidToolboxController.sanitizeFavoritePackageList(rawFavs)
            editor.putString(
                AndroidToolboxController.KEY_TOOLBOX_FAVORITES_JSON,
                JSONArray(sanitizedFavs).toString()
            )
        }
        val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
        editor.putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
        // Atomic commit so all restored preferences land together before full settings resync
        editor.apply()
        runCatching { AppStateBus.notify("backup_restored") }

        val newDark = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        return RestoreResult(
            prevDarkTheme = prevDark,
            newDarkTheme = newDark,
            appliedKeyCount = s.length()
        )
    }

    fun restorePreImportRollback(
        prefs: SharedPreferences,
        gestureActionIds: List<String>,
        smartShotModeIds: List<String>,
        aiOrbSkinIds: List<String>,
        aiOrbColorModeIds: List<String>,
        aiOrbReactivityIds: List<String>,
        aiOrbTapModeIds: List<String>,
        assistiveCatalogIds: List<String>,
        activePresetKey: String
    ): RestoreResult? {
        val raw = prefs.getString(KEY_PRE_RESTORE_ROLLBACK_JSON, null)?.trim() ?: return null
        if (raw.isEmpty()) return null
        val res = restoreBackupJson(
            prefs = prefs,
            jsonText = raw,
            gestureActionIds = gestureActionIds,
            smartShotModeIds = smartShotModeIds,
            aiOrbSkinIds = aiOrbSkinIds,
            aiOrbColorModeIds = aiOrbColorModeIds,
            aiOrbReactivityIds = aiOrbReactivityIds,
            aiOrbTapModeIds = aiOrbTapModeIds,
            assistiveCatalogIds = assistiveCatalogIds,
            activePresetKey = activePresetKey,
            saveRollbackSnapshot = false
        )
        prefs.edit()
            .remove(KEY_PRE_RESTORE_ROLLBACK_JSON)
            .remove(KEY_PRE_RESTORE_ROLLBACK_TS)
            .apply()
        return res
    }
}
