package com.example.floatingvolume

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.json.JSONArray
import kotlin.math.roundToInt

class FloatingVolumeWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateWidgetInstance(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val prefs = FloatingVolumeService.openCanonicalPrefs(context)
        when (intent.action) {
            ACTION_WIDGET_REFRESH -> {
                refreshAllWidgets(context)
            }
            ACTION_WIDGET_TOGGLE_OVERLAY -> {
                if (AppLockManager.isDuressSessionActive()) return
                handleToggleOverlay(context, prefs)
                refreshAllWidgets(context)
            }
            ACTION_WIDGET_CYCLE_PRESET -> {
                if (AppLockManager.isDuressSessionActive()) return
                handleCyclePreset(context, prefs)
                refreshAllWidgets(context)
            }
            ACTION_WIDGET_TOGGLE_TIMER -> {
                if (AppLockManager.isDuressSessionActive()) return
                handleToggleSleepTimer(context, prefs)
                refreshAllWidgets(context)
            }
        }
    }

    private fun handleToggleOverlay(context: Context, prefs: android.content.SharedPreferences) {
        if (!Settings.canDrawOverlays(context)) {
            openMainActivity(context, startOverlay = false)
            return
        }
        if (FloatingVolumeService.isInstanceRunning) {
            val pausedNow = prefs.getLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L) > System.currentTimeMillis()
            if (pausedNow) {
                prefs.edit().putLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L).apply()
            } else {
                // Toggle pause briefly vs stopping cleanly: resume if paused, otherwise pause for 15 min
                val nextPauseUntil = System.currentTimeMillis() + 15 * 60_000L
                prefs.edit().putLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, nextPauseUntil).apply()
            }
            runCatching {
                context.startService(
                    Intent(context, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                    }
                )
            }
            return
        }

        val bootCount = FloatingVolumeService.readDeviceBootCount(context)
        prefs.edit()
            .putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)
            .putLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L)
            .putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, true)
            .putInt(FloatingVolumeService.KEY_USER_WANTED_BOOT_COUNT, bootCount)
            .apply()

        val startAttempted = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FloatingVolumeService::class.java)
            )
        }.isSuccess
        if (!startAttempted) {
            openMainActivity(context, startOverlay = true)
        }
    }

    private fun handleCyclePreset(context: Context, prefs: android.content.SharedPreferences) {
        if (FloatingVolumeService.isInstanceRunning) {
            val sent = runCatching {
                context.startService(
                    Intent(context, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_CYCLE_PRESET
                    }
                )
            }.isSuccess
            if (sent) return
        }

        val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, null) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        if (arr.length() == 0) return

        val curId = prefs.getString("active_preset_id", "") ?: ""
        var curIdx = -1
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("id") == curId) {
                curIdx = i
                break
            }
        }
        val nextObj = arr.optJSONObject((curIdx + 1) % arr.length()) ?: return
        val nextId = nextObj.optString("id", "custom")
        val nextName = nextObj.optString("name", "Preset")
        val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
        val streamKey = nextObj.optString("audioStream", FloatingVolumeService.STREAM_MUSIC)
        val maxCapPct = nextObj.optInt("maxVolumeLimitPct", 100).coerceIn(30, 100)

        prefs.edit()
            .putString("active_preset_id", nextId)
            .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, true)
            .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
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
            val curV = audioManager.getStreamVolume(stream)
            val capV = ((maxV * maxCapPct) / 100f).roundToInt().coerceIn(1, maxV)
            if (curV > capV) {
                runCatching { audioManager.setStreamVolume(stream, capV, 0) }
                VolumeHistoryStore.record(
                    context = context,
                    stream = stream,
                    oldVol = curV,
                    newVol = capV,
                    maxVol = maxV,
                    source = "Widget Preset",
                    detail = nextName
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
        Toast.makeText(context, "Preset: $nextName", Toast.LENGTH_SHORT).show()
    }

    private fun handleToggleSleepTimer(context: Context, prefs: android.content.SharedPreferences) {
        val endMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        val activeNow = endMs > System.currentTimeMillis()
        if (FloatingVolumeService.isInstanceRunning) {
            val action = if (activeNow) {
                FloatingVolumeService.ACTION_CANCEL_SLEEP_TIMER
            } else {
                FloatingVolumeService.ACTION_START_SLEEP_TIMER
            }
            val sent = runCatching {
                context.startService(Intent(context, FloatingVolumeService::class.java).apply {
                    this.action = action
                })
            }.isSuccess
            if (sent) return
        }

        if (activeNow) {
            prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L).apply()
            Toast.makeText(context, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
        } else {
            val mins = prefs.getInt(
                FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES,
                FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES
            ).coerceAtLeast(1)
            val nextEnd = System.currentTimeMillis() + mins * 60_000L
            prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, nextEnd).apply()
            Toast.makeText(context, "Sleep timer started (${mins}m)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openMainActivity(context: Context, startOverlay: Boolean) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (startOverlay) {
                putExtra(EXTRA_WIDGET_START_OVERLAY, true)
            }
        }
        runCatching { context.startActivity(intent) }
    }

    companion object {
        const val ACTION_WIDGET_REFRESH = "com.example.floatingvolume.ACTION_WIDGET_REFRESH"
        const val ACTION_WIDGET_TOGGLE_OVERLAY = "com.example.floatingvolume.ACTION_WIDGET_TOGGLE_OVERLAY"
        const val ACTION_WIDGET_CYCLE_PRESET = "com.example.floatingvolume.ACTION_WIDGET_CYCLE_PRESET"
        const val ACTION_WIDGET_TOGGLE_TIMER = "com.example.floatingvolume.ACTION_WIDGET_TOGGLE_TIMER"
        const val EXTRA_WIDGET_START_OVERLAY = "extra_widget_start_overlay"

        fun requestRefresh(context: Context) {
            val appCtx = context.applicationContext
            refreshAllWidgets(appCtx)
        }

        fun refreshAllWidgets(context: Context) {
            val manager = runCatching { AppWidgetManager.getInstance(context) }.getOrNull() ?: return
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(context, FloatingVolumeWidgetProvider::class.java))
            }.getOrNull() ?: return
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidgetInstance(context, manager, id)
            }
        }

        private fun buildActionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, FloatingVolumeWidgetProvider::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun buildAppOpenPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            return PendingIntent.getActivity(
                context,
                300,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun resolveActivePresetName(prefs: android.content.SharedPreferences): String {
            val activeId = prefs.getString("active_preset_id", "") ?: ""
            if (activeId.isBlank() || activeId == "custom") return "Custom"
            val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, null) ?: return "Custom"
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return "Custom"
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == activeId) {
                    return o.optString("name", "Custom").ifBlank { "Custom" }
                }
            }
            return "Custom"
        }

        fun updateWidgetInstance(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = FloatingVolumeService.openCanonicalPrefs(context)
            val isDark = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
            val running = FloatingVolumeService.isInstanceRunning
            val paused = running && prefs.getLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L) > System.currentTimeMillis()
            val stoppedUnexpectedly = !running && FloatingVolumeService.isStoppedUnexpectedly(context, prefs)

            val presetName = resolveActivePresetName(prefs)
            val sleepEndMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
            val sleepRemMs = sleepEndMs - System.currentTimeMillis()
            val sleepActive = sleepRemMs > 0L
            val sleepMinsLeft = if (sleepActive) ((sleepRemMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1) else 0

            val statusLabel = when {
                paused -> "PAUSED"
                running -> "RUNNING"
                stoppedUnexpectedly -> "STOPPED"
                else -> "STOPPED"
            }
            val statusColor = when {
                paused -> Color.parseColor(if (isDark) "#38BDF8" else "#0284C7")
                running -> Color.parseColor(if (isDark) "#10B981" else "#059669")
                stoppedUnexpectedly -> Color.parseColor(if (isDark) "#FBBF24" else "#D97706")
                else -> Color.parseColor(if (isDark) "#94A3B8" else "#64748B")
            }

            val subLine = buildString {
                append(presetName)
                if (sleepActive) {
                    append(" · Timer ${sleepMinsLeft}m")
                } else if (!running) {
                    append(" · Tap Overlay to start")
                }
                if (HeadphoneSafetyGuard.isEnabled(prefs)) {
                    append(" · Guard ${HeadphoneSafetyGuard.getCeilingPct(prefs)}%")
                }
            }

            val overlayLabel = when {
                paused -> "Resume"
                running -> "Pause 15m"
                else -> "Start Overlay"
            }
            val timerLabel = if (sleepActive) "Timer ${sleepMinsLeft}m" else "Sleep Timer"

            val views = RemoteViews(context.packageName, R.layout.widget_floating_volume)
            views.setInt(
                R.id.widgetRoot,
                "setBackgroundResource",
                if (isDark) R.drawable.bg_widget_amoled else R.drawable.bg_widget_light
            )
            views.setTextColor(R.id.tvWidgetTitle, Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
            views.setTextColor(R.id.tvWidgetSubtitle, Color.parseColor(if (isDark) "#8A8A98" else "#475569"))
            views.setTextViewText(R.id.tvWidgetSubtitle, subLine)
            views.setTextViewText(R.id.tvWidgetStatusBadge, statusLabel)
            views.setTextColor(R.id.tvWidgetStatusBadge, statusColor)

            val chipBgRes = if (isDark) R.drawable.bg_widget_chip_dark else R.drawable.bg_widget_chip_light
            val chipTextColor = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
            val accentColor = Color.parseColor(if (isDark) "#00E5FF" else "#0284C7")

            listOf(R.id.btnWidgetOverlay, R.id.btnWidgetPreset, R.id.btnWidgetTimer).forEach { id ->
                views.setInt(id, "setBackgroundResource", chipBgRes)
                views.setTextColor(id, chipTextColor)
            }
            views.setTextColor(R.id.btnWidgetOverlay, if (running && !paused) accentColor else chipTextColor)
            views.setTextColor(R.id.btnWidgetTimer, if (sleepActive) Color.parseColor(if (isDark) "#FBBF24" else "#D97706") else chipTextColor)

            views.setTextViewText(R.id.btnWidgetOverlay, overlayLabel)
            views.setTextViewText(R.id.btnWidgetPreset, "Preset")
            views.setTextViewText(R.id.btnWidgetTimer, timerLabel)

            views.setOnClickPendingIntent(R.id.widgetHeaderRow, buildAppOpenPendingIntent(context))
            views.setOnClickPendingIntent(
                R.id.btnWidgetOverlay,
                buildActionPendingIntent(context, ACTION_WIDGET_TOGGLE_OVERLAY, 301)
            )
            views.setOnClickPendingIntent(
                R.id.btnWidgetPreset,
                buildActionPendingIntent(context, ACTION_WIDGET_CYCLE_PRESET, 302)
            )
            views.setOnClickPendingIntent(
                R.id.btnWidgetTimer,
                buildActionPendingIntent(context, ACTION_WIDGET_TOGGLE_TIMER, 303)
            )

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
