package com.example.floatingvolume

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Homescreen Preset Picker widget (1-tap apply across up to 3 saved presets,
 * respecting App Lock Duress isolation and AMOLED opacity settings).
 */
class PresetPickerWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_PRESET_WIDGET_SELECT -> {
                if (AppLockManager.isDuressSessionActive()) return
                val presetId = intent.getStringExtra(EXTRA_PRESET_ID)?.trim().orEmpty()
                if (presetId.isNotEmpty()) {
                    applyPresetFromWidget(context, presetId)
                }
                requestRefresh(context)
            }
            ACTION_PRESET_WIDGET_REFRESH -> requestRefresh(context)
        }
    }

    private fun applyPresetFromWidget(context: Context, presetId: String) {
        val prefs = FloatingVolumeService.openCanonicalPrefs(context)
        val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        var chosen: JSONObject? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == presetId) {
                chosen = obj
                break
            }
        }
        if (chosen == null) return
        val seq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
        prefs.edit().apply {
            putString("active_preset_id", presetId)
            putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, true)
            putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, seq)
            if (chosen.has("widthDp")) putInt(FloatingVolumeService.KEY_WIDTH_DP, chosen.optInt("widthDp", FloatingVolumeService.DEFAULT_WIDTH_DP))
            if (chosen.has("heightDp")) putInt(FloatingVolumeService.KEY_HEIGHT_DP, chosen.optInt("heightDp", FloatingVolumeService.DEFAULT_HEIGHT_DP))
            if (chosen.has("transparencyPct")) putInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, chosen.optInt("transparencyPct", FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT))
            if (chosen.has("audioStream")) putString(FloatingVolumeService.KEY_AUDIO_STREAM, chosen.optString("audioStream", FloatingVolumeService.DEFAULT_STREAM))
            if (chosen.has("overlayColor")) putInt(FloatingVolumeService.KEY_OVERLAY_COLOR, chosen.optInt("overlayColor", FloatingVolumeService.DEFAULT_COLOR))
        }.apply()

        if (FloatingVolumeService.isInstanceRunning) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                    }
                )
            }
        }
    }

    companion object {
        const val ACTION_PRESET_WIDGET_REFRESH = "com.example.floatingvolume.ACTION_PRESET_WIDGET_REFRESH"
        const val ACTION_PRESET_WIDGET_SELECT = "com.example.floatingvolume.ACTION_PRESET_WIDGET_SELECT"
        const val EXTRA_PRESET_ID = "extra_preset_id"

        fun requestRefresh(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(context, PresetPickerWidgetProvider::class.java))
            if (ids != null && ids.isNotEmpty()) {
                for (id in ids) {
                    updateSingleWidget(context, mgr, id)
                }
            }
        }

        private fun updateSingleWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val prefs = FloatingVolumeService.openCanonicalPrefs(context)
            val duress = AppLockManager.isDuressSessionActive()
            val rv = RemoteViews(context.packageName, R.layout.widget_preset_picker)
            val opacityPct = prefs.getInt(FloatingVolumeService.KEY_WIDGET_OPACITY_PCT, 92).coerceIn(35, 100)
            rv.setInt(R.id.presetWidgetRoot, "setImageAlpha", (opacityPct * 255) / 100)

            val presets = if (duress) emptyList() else parseTopPresets(prefs)
            val activeId = if (duress) "" else (prefs.getString("active_preset_id", "") ?: "")
            val activeName = presets.firstOrNull { it.first == activeId }?.second
                ?: if (duress) "Default" else prefs.getString("active_preset_id", "Custom") ?: "Custom"
            rv.setTextViewText(R.id.tvPresetWidgetActive, "Active: $activeName")

            val slotIds = intArrayOf(R.id.btnPresetSlot1, R.id.btnPresetSlot2, R.id.btnPresetSlot3)
            slotIds.forEachIndexed { idx, viewId ->
                val pair = presets.getOrNull(idx)
                if (pair == null) {
                    rv.setViewVisibility(viewId, View.GONE)
                } else {
                    val (pid, pname) = pair
                    rv.setViewVisibility(viewId, View.VISIBLE)
                    val isAct = pid == activeId
                    rv.setTextViewText(viewId, if (isAct) "$pname · ON" else pname)
                    rv.setTextColor(viewId, if (isAct) 0xFF38BDF8.toInt() else 0xFFE2E8F0.toInt())
                    val selectIntent = Intent(context, PresetPickerWidgetProvider::class.java).apply {
                        action = ACTION_PRESET_WIDGET_SELECT
                        putExtra(EXTRA_PRESET_ID, pid)
                    }
                    val pi = PendingIntent.getBroadcast(
                        context,
                        7200 + widgetId * 10 + idx,
                        selectIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    rv.setOnClickPendingIntent(viewId, pi)
                }
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                7299 + widgetId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            rv.setOnClickPendingIntent(R.id.btnPresetWidgetOpen, openPi)

            runCatching { mgr.updateAppWidget(widgetId, rv) }
        }

        private fun parseTopPresets(prefs: android.content.SharedPreferences): List<Pair<String, String>> {
            val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
            return runCatching {
                val arr = JSONArray(raw)
                val out = mutableListOf<Pair<String, String>>()
                for (i in 0 until minOf(3, arr.length())) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val name = obj.optString("name", id).trim().ifBlank { "Preset ${i + 1}" }
                    if (id.isNotEmpty()) out.add(id to name.take(14))
                }
                out
            }.getOrDefault(emptyList())
        }
    }
}
