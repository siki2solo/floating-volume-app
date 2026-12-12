package com.example.floatingvolume

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import kotlin.math.roundToInt

class FloatingControlWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, appWidgetId)
        }
    }

    companion object {
        fun requestUpdate(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, FloatingControlWidgetProvider::class.java)
            )
            for (id in ids) {
                updateSingleWidget(context, manager, id)
            }
        }

        private fun buildServicePendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, FloatingVolumeService::class.java).apply {
                this.action = action
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, requestCode, intent, flags)
            } else {
                PendingIntent.getService(context, requestCode, intent, flags)
            }
        }

        private fun resolvePresetName(rawPresets: String?, activeId: String): String {
            if (rawPresets.isNullOrBlank() || activeId.isEmpty() || activeId == "custom") {
                return "Preset ↻"
            }
            return try {
                val arr = JSONArray(rawPresets)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("id") == activeId) {
                        return obj.optString("name", "Preset").ifEmpty { "Preset" } + " ↻"
                    }
                }
                "Preset ↻"
            } catch (_: Exception) {
                "Preset ↻"
            }
        }

        private fun updateSingleWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = context.getSharedPreferences(
                FloatingVolumeService.PREFS_NAME,
                Context.MODE_PRIVATE
            )
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            val widgetEnabled = prefs.getBoolean(
                FloatingVolumeService.KEY_WIDGET_ENABLED,
                FloatingVolumeService.DEFAULT_WIDGET_ENABLED
            )
            val showPresetRow = prefs.getBoolean(
                FloatingVolumeService.KEY_WIDGET_SHOW_PRESET_ROW,
                FloatingVolumeService.DEFAULT_WIDGET_SHOW_PRESET_ROW
            )

            val streamKey = prefs.getString(
                FloatingVolumeService.KEY_AUDIO_STREAM,
                FloatingVolumeService.DEFAULT_STREAM
            ) ?: FloatingVolumeService.STREAM_MUSIC
            val (androidStream, streamLabel) = when (streamKey) {
                FloatingVolumeService.STREAM_RING -> AudioManager.STREAM_RING to "RING"
                FloatingVolumeService.STREAM_ALARM -> AudioManager.STREAM_ALARM to "ALARM"
                FloatingVolumeService.STREAM_VOICE -> AudioManager.STREAM_VOICE_CALL to "CALL"
                else -> AudioManager.STREAM_MUSIC to "MEDIA"
            }

            val maxVol = audioManager.getStreamMaxVolume(androidStream).coerceAtLeast(1)
            val curVol = audioManager.getStreamVolume(androidStream).coerceIn(0, maxVol)
            val muted = curVol == 0 || audioManager.isStreamMute(androidStream)
            val pct = if (muted) 0 else ((curVol.toFloat() / maxVol) * 100f).roundToInt().coerceIn(0, 100)
            val dimOn = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
            val torchOn = prefs.getBoolean(FloatingVolumeService.KEY_FLASHLIGHT_ON, false)
            val activePresetId = prefs.getString("active_preset_id", "") ?: ""
            val presetBtnLabel = resolvePresetName(
                prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, null),
                activePresetId
            )

            val views = RemoteViews(context.packageName, R.layout.widget_floating_control)
            views.setTextViewText(R.id.widgetTitle, context.getString(R.string.app_name))

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPi = PendingIntent.getActivity(
                context,
                100,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetHeaderRow, openAppPi)

            if (!widgetEnabled) {
                views.setTextViewText(R.id.widgetStatus, "Widget disabled in Settings")
                views.setViewVisibility(R.id.widgetControlsRow, View.GONE)
                views.setViewVisibility(R.id.widgetPresetRow, View.GONE)
            } else {
                views.setViewVisibility(R.id.widgetControlsRow, View.VISIBLE)
                views.setViewVisibility(
                    R.id.widgetPresetRow,
                    if (showPresetRow) View.VISIBLE else View.GONE
                )
                views.setTextViewText(
                    R.id.widgetStatus,
                    if (muted) "$streamLabel · MUTED" else "$streamLabel · $pct%"
                )
                views.setTextViewText(R.id.btnWidgetMute, if (muted) "Unmute" else "Mute")
                views.setTextViewText(R.id.btnWidgetDim, if (dimOn) "Dim ON" else "Extra Dim")
                views.setTextViewText(R.id.btnWidgetTorch, if (torchOn) "Torch ON" else "Torch")
                views.setTextViewText(R.id.btnWidgetPreset, presetBtnLabel)

                views.setOnClickPendingIntent(
                    R.id.btnWidgetVolDown,
                    buildServicePendingIntent(context, FloatingVolumeService.ACTION_VOL_DOWN, 201)
                )
                views.setOnClickPendingIntent(
                    R.id.btnWidgetMute,
                    buildServicePendingIntent(context, FloatingVolumeService.ACTION_TOGGLE_MUTE, 202)
                )
                views.setOnClickPendingIntent(
                    R.id.btnWidgetVolUp,
                    buildServicePendingIntent(context, FloatingVolumeService.ACTION_VOL_UP, 203)
                )
                views.setOnClickPendingIntent(
                    R.id.btnWidgetPanel,
                    buildServicePendingIntent(context, FloatingVolumeService.ACTION_OPEN_PANEL, 204)
                )
                views.setOnClickPendingIntent(
                    R.id.btnWidgetDim,
                    buildServicePendingIntent(context, FloatingVolumeService.ACTION_TOGGLE_EXTRA_DIM, 205)
                )
                views.setOnClickPendingIntent(
                    R.id.btnWidgetTorch,
                    buildServicePendingIntent(context, FloatingVolumeService.ACTION_TOGGLE_TORCH, 206)
                )
                views.setOnClickPendingIntent(
                    R.id.btnWidgetPreset,
                    buildServicePendingIntent(context, FloatingVolumeService.ACTION_CYCLE_PRESET, 207)
                )
            }

            try {
                appWidgetManager.updateAppWidget(appWidgetId, views)
            } catch (_: Exception) {
                // Widget host unavailable
            }
        }
    }
}
