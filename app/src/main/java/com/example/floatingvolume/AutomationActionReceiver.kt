package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Public BroadcastReceiver for Tasker, MacroDroid, and Automate integration.
 * Allows automation apps to trigger existing presets, toggle the overlay handle,
 * start/extend/cancel the sleep timer, or toggle Extra Dim cleanly offline.
 */
class AutomationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (AppLockManager.isDuressSessionActive()) return
        val prefs = FloatingVolumeService.openCanonicalPrefs(context)
        if (!prefs.getBoolean(KEY_EXTERNAL_AUTOMATION_ENABLED, false)) return

        val nowElapsed = SystemClock.elapsedRealtime()
        synchronized(rateLimitLock) {
            val prev = lastActionElapsedMap[action] ?: 0L
            if (nowElapsed >= prev && (nowElapsed - prev) < RATE_LIMIT_MS) {
                return
            }
            lastActionElapsedMap[action] = nowElapsed
        }

        when (action) {
            ACTION_TASKER_APPLY_PRESET -> handleApplyPreset(context, prefs, intent)
            ACTION_TASKER_TOGGLE_OVERLAY -> handleToggleOverlay(context, prefs, intent)
            ACTION_TASKER_SET_SLEEP_TIMER -> handleSetSleepTimer(context, prefs, intent)
            ACTION_TASKER_TOGGLE_EXTRA_DIM -> handleToggleExtraDim(context, prefs, intent)
        }
        FloatingVolumeWidgetProvider.requestRefresh(context)
        FloatingSleepTimerWidgetProvider.requestRefresh(context)
    }

    private fun handleApplyPreset(
        context: Context,
        prefs: android.content.SharedPreferences,
        intent: Intent
    ) {
        val rawId = intent.getStringExtra(EXTRA_PRESET_ID)?.trim().orEmpty()
        val rawName = intent.getStringExtra(EXTRA_PRESET_NAME)?.trim().orEmpty()
        val query = rawId.ifBlank { rawName }
        if (query.isBlank()) return

        val rawPresets = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, null) ?: return
        val arr = runCatching { JSONArray(rawPresets) }.getOrNull() ?: return
        var matched: JSONObject? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            val name = obj.optString("name", "")
            if (id.equals(query, ignoreCase = true) || name.equals(query, ignoreCase = true)) {
                matched = obj
                break
            }
        }
        if (matched == null) return

        val presetId = matched.optString("id", "custom")
        val presetName = matched.optString("name", presetId)
        val colorInt = runCatching { Color.parseColor(matched.optString("colorHex", "#2563EB")) }
            .getOrDefault(FloatingVolumeService.DEFAULT_COLOR)
        val streamKey = matched.optString("audioStream", FloatingVolumeService.STREAM_MUSIC)
        val maxCapPct = matched.optInt("maxVolumeLimitPct", 100).coerceIn(30, 100)
        val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1

        prefs.edit()
            .putString("active_preset_id", presetId)
            .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, true)
            .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
            .putInt(
                FloatingVolumeService.KEY_WIDTH_DP,
                matched.optInt("widthDp", FloatingVolumeService.DEFAULT_WIDTH_DP).coerceIn(12, 48)
            )
            .putInt(
                FloatingVolumeService.KEY_HEIGHT_DP,
                matched.optInt("heightDp", FloatingVolumeService.DEFAULT_HEIGHT_DP).coerceIn(48, 180)
            )
            .putInt(
                FloatingVolumeService.KEY_TRANSPARENCY_PCT,
                matched.optInt("transparencyPct", FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT).coerceIn(0, 100)
            )
            .putInt(FloatingVolumeService.KEY_OVERLAY_COLOR, colorInt)
            .putString(FloatingVolumeService.KEY_AUDIO_STREAM, streamKey)
            .putInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, maxCapPct)
            .apply()

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null) {
            val stream = when (streamKey) {
                FloatingVolumeService.STREAM_RING -> AudioManager.STREAM_RING
                FloatingVolumeService.STREAM_ALARM -> AudioManager.STREAM_ALARM
                FloatingVolumeService.STREAM_VOICE -> AudioManager.STREAM_VOICE_CALL
                else -> AudioManager.STREAM_MUSIC
            }
            val maxV = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
            val oldVol = audioManager.getStreamVolume(stream)
            val capV = ((maxV * maxCapPct) / 100f).roundToInt().coerceIn(1, maxV)
            if (oldVol > capV) {
                runCatching { audioManager.setStreamVolume(stream, capV, 0) }
                val actualVol = audioManager.getStreamVolume(stream)
                VolumeHistoryStore.record(
                    context = context,
                    stream = stream,
                    oldVol = oldVol,
                    newVol = actualVol,
                    maxVol = maxV,
                    source = "Tasker Intent",
                    detail = presetName
                )
            } else {
                VolumeHistoryStore.record(
                    context = context,
                    stream = stream,
                    oldVol = oldVol,
                    newVol = oldVol,
                    maxVol = maxV,
                    source = "Tasker Intent",
                    detail = "Preset: $presetName"
                )
            }
            val headCap = HeadphoneSafetyGuard.enforceCeilingIfHeadphones(
                context = context,
                prefs = prefs,
                audioManager = audioManager,
                stream = stream
            )
            if (headCap.clamped) {
                VolumeHistoryStore.record(
                    context = context,
                    stream = stream,
                    oldVol = headCap.oldVol,
                    newVol = headCap.newVol,
                    maxVol = maxV,
                    source = "Headphone Guard",
                    detail = "Ceiling ${HeadphoneSafetyGuard.getCeilingPct(prefs)}%"
                )
            }
        }

        if (FloatingVolumeService.isInstanceRunning) {
            runCatching {
                context.startService(
                    Intent(context, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                    }
                )
            }
        }
    }

    private fun handleToggleOverlay(
        context: Context,
        prefs: android.content.SharedPreferences,
        intent: Intent
    ) {
        val currentEnabled = FloatingVolumeService.isInstanceRunning &&
            prefs.getLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L) <= System.currentTimeMillis()
        val targetEnable = if (intent.hasExtra(EXTRA_ENABLED)) {
            intent.getBooleanExtra(EXTRA_ENABLED, !currentEnabled)
        } else {
            !currentEnabled
        }

        if (targetEnable) {
            if (!Settings.canDrawOverlays(context)) return
            val bootCount = FloatingVolumeService.readDeviceBootCount(context)
            prefs.edit()
                .putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)
                .putLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L)
                .putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, true)
                .putInt(FloatingVolumeService.KEY_USER_WANTED_BOOT_COUNT, bootCount)
                .apply()
            if (FloatingVolumeService.isInstanceRunning) {
                runCatching {
                    context.startService(
                        Intent(context, FloatingVolumeService::class.java).apply {
                            action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                        }
                    )
                }
            } else {
                runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, FloatingVolumeService::class.java)
                    )
                }
            }
        } else if (FloatingVolumeService.isInstanceRunning) {
            prefs.edit().putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, false).apply()
            runCatching {
                context.stopService(Intent(context, FloatingVolumeService::class.java))
            }
        }
    }

    private fun handleSetSleepTimer(
        context: Context,
        prefs: android.content.SharedPreferences,
        intent: Intent
    ) {
        val mins = if (intent.hasExtra(EXTRA_MINUTES)) {
            intent.getIntExtra(EXTRA_MINUTES, 30).coerceIn(0, 240)
        } else {
            prefs.getInt(
                FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES,
                FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES
            ).coerceIn(1, 240)
        }
        if (mins <= 0) {
            if (FloatingVolumeService.isInstanceRunning) {
                runCatching {
                    context.startService(
                        Intent(context, FloatingVolumeService::class.java).apply {
                            action = FloatingVolumeService.ACTION_CANCEL_SLEEP_TIMER
                        }
                    )
                }
            } else {
                prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L).apply()
            }
        } else {
            prefs.edit().putInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, mins).apply()
            if (FloatingVolumeService.isInstanceRunning) {
                runCatching {
                    context.startService(
                        Intent(context, FloatingVolumeService::class.java).apply {
                            action = FloatingVolumeService.ACTION_START_SLEEP_TIMER
                        }
                    )
                }
            } else {
                val nextEnd = System.currentTimeMillis() + mins * 60_000L
                prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, nextEnd).apply()
            }
        }
    }

    private fun handleToggleExtraDim(
        context: Context,
        prefs: android.content.SharedPreferences,
        intent: Intent
    ) {
        val current = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        val next = if (intent.hasExtra(EXTRA_ENABLED)) {
            intent.getBooleanExtra(EXTRA_ENABLED, !current)
        } else {
            !current
        }
        prefs.edit().putBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, next).apply()
        if (FloatingVolumeService.isInstanceRunning) {
            runCatching {
                context.startService(
                    Intent(context, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                    }
                )
            }
        }
    }

    companion object {
        const val ACTION_TASKER_APPLY_PRESET = "com.example.floatingvolume.ACTION_TASKER_APPLY_PRESET"
        const val ACTION_TASKER_TOGGLE_OVERLAY = "com.example.floatingvolume.ACTION_TASKER_TOGGLE_OVERLAY"
        const val ACTION_TASKER_SET_SLEEP_TIMER = "com.example.floatingvolume.ACTION_TASKER_SET_SLEEP_TIMER"
        const val ACTION_TASKER_TOGGLE_EXTRA_DIM = "com.example.floatingvolume.ACTION_TASKER_TOGGLE_EXTRA_DIM"

        const val EXTRA_PRESET_ID = "preset_id"
        const val EXTRA_PRESET_NAME = "preset_name"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_MINUTES = "minutes"
        const val KEY_EXTERNAL_AUTOMATION_ENABLED = "external_automation_enabled"
        private const val RATE_LIMIT_MS = 500L

        private val rateLimitLock = Any()
        private val lastActionElapsedMap = ConcurrentHashMap<String, Long>()

        fun showTaskerReferenceDialog(activity: Activity, isDark: Boolean): Dialog {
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
            val primaryText = if (isDark) 0xFFF2F2F5.toInt() else 0xFF0F172A.toInt()
            val secondaryText = if (isDark) 0xFF9CA3AF.toInt() else 0xFF475569.toInt()
            val accentCyan = if (isDark) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()

            val specText = buildString {
                appendLine("Package: com.example.floatingvolume")
                appendLine("Target: Broadcast Receiver (Send Intent)")
                appendLine()
                appendLine("1) Apply Preset")
                appendLine("Action: $ACTION_TASKER_APPLY_PRESET")
                appendLine("Extra: preset_id:bedtime  (or preset_name:Bedtime)")
                appendLine()
                appendLine("2) Toggle / Set Overlay")
                appendLine("Action: $ACTION_TASKER_TOGGLE_OVERLAY")
                appendLine("Extra (optional): enabled:true | enabled:false")
                appendLine()
                appendLine("3) Set Sleep Timer")
                appendLine("Action: $ACTION_TASKER_SET_SLEEP_TIMER")
                appendLine("Extra: minutes:30  (use 0 to cancel)")
                appendLine()
                append("4) Toggle / Set Extra Dim")
                appendLine()
                append("Action: $ACTION_TASKER_TOGGLE_EXTRA_DIM")
                appendLine()
                append("Extra (optional): enabled:true | enabled:false")
            }

            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(16))
                background = roundBg(cardBg, border, 18)
            }
            root.addView(TextView(activity).apply {
                text = "Tasker & Automation Intent API"
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.DEFAULT_BOLD
            })
            root.addView(TextView(activity).apply {
                text = "Use 'Send Intent -> Broadcast Receiver' in Tasker, MacroDroid, or Automate. All actions stay 100% offline on-device."
                setTextColor(secondaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, dp(10))
            })

            val prefs = FloatingVolumeService.openCanonicalPrefs(activity)
            val toggleCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg(insetBg, border, 12)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            val toggleLabels = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            toggleLabels.addView(TextView(activity).apply {
                text = "Accept External Broadcasts"
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
            })
            val toggleSub = TextView(activity).apply {
                val en = prefs.getBoolean(KEY_EXTERNAL_AUTOMATION_ENABLED, false)
                text = if (en) "Enabled · 500ms rate limit active" else "Disabled by default for safety"
                setTextColor(secondaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            toggleLabels.addView(toggleSub)
            toggleCard.addView(toggleLabels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            toggleCard.addView(Switch(activity).apply {
                minimumHeight = dp(48)
                minimumWidth = dp(48)
                isChecked = prefs.getBoolean(KEY_EXTERNAL_AUTOMATION_ENABLED, false)
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean(KEY_EXTERNAL_AUTOMATION_ENABLED, checked).apply()
                    toggleSub.text = if (checked) "Enabled · 500ms rate limit active" else "Disabled by default for safety"
                }
            })
            root.addView(toggleCard)

            val specBox = ScrollView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (activity.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(dp(180))
                )
                background = roundBg(insetBg, border, 12)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            specBox.addView(TextView(activity).apply {
                text = specText
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            })
            root.addView(specBox)

            val dialog = Dialog(activity).apply {
                requestWindowFeature(Window.FEATURE_NO_TITLE)
                setCancelable(true)
                setCanceledOnTouchOutside(true)
            }

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            btnRow.addView(TextView(activity).apply {
                text = "Close"
                setTextColor(primaryText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                background = roundBg(insetBg, border, 12)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener { dialog.dismiss() }
            })
            btnRow.addView(TextView(activity).apply {
                text = "Copy Intent Spec"
                setTextColor(if (isDark) 0xFF041218.toInt() else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                background = roundBg(accentCyan, accentCyan, 12)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f)
                setOnClickListener {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Ferrite Tasker Spec", specText))
                    Toast.makeText(activity, "Copied Tasker intent spec", Toast.LENGTH_SHORT).show()
                }
            })
            root.addView(btnRow)

            dialog.setContentView(root)
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(
                    (activity.resources.displayMetrics.widthPixels * 0.92f).toInt(),
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setDimAmount(0.66f)
            }
            runCatching { dialog.show() }
            return dialog
        }
    }
}
