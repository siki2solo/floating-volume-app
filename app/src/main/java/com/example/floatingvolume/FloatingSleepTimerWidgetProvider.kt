package com.example.floatingvolume

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews
import android.widget.Toast

class FloatingSleepTimerWidgetProvider : AppWidgetProvider() {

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
            ACTION_SLEEP_WIDGET_REFRESH -> {
                refreshAllWidgets(context)
            }
            ACTION_SLEEP_WIDGET_TOGGLE -> {
                handleToggleSleepTimer(context, prefs)
                refreshAllWidgets(context)
                FloatingVolumeWidgetProvider.requestRefresh(context)
            }
            ACTION_SLEEP_WIDGET_EXTEND_15M -> {
                handleExtendSleepTimer(context, prefs)
                refreshAllWidgets(context)
                FloatingVolumeWidgetProvider.requestRefresh(context)
            }
        }
    }

    private fun handleToggleSleepTimer(context: Context, prefs: android.content.SharedPreferences) {
        val now = System.currentTimeMillis()
        val endMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        val activeNow = endMs > now
        if (FloatingVolumeService.isInstanceRunning) {
            val action = if (activeNow) {
                FloatingVolumeService.ACTION_CANCEL_SLEEP_TIMER
            } else {
                FloatingVolumeService.ACTION_START_SLEEP_TIMER
            }
            val sent = runCatching {
                context.startService(
                    Intent(context, FloatingVolumeService::class.java).apply {
                        this.action = action
                    }
                )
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
            ).coerceIn(1, 240)
            val nextEnd = now + mins * 60_000L
            prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, nextEnd).apply()
            Toast.makeText(context, "Sleep timer started (${mins}m)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleExtendSleepTimer(context: Context, prefs: android.content.SharedPreferences) {
        if (FloatingVolumeService.isInstanceRunning) {
            val sent = runCatching {
                context.startService(
                    Intent(context, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_EXTEND_SLEEP_TIMER_15M
                    }
                )
            }.isSuccess
            if (sent) return
        }

        val now = System.currentTimeMillis()
        val curEnd = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        val base = if (curEnd > now) curEnd else now
        val nextEnd = (base + 15 * 60_000L).coerceAtMost(now + 240 * 60_000L)
        val totalMins = (((nextEnd - now) + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
        prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, nextEnd).apply()
        Toast.makeText(context, "Sleep timer extended (${totalMins}m left)", Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_SLEEP_WIDGET_REFRESH = "com.example.floatingvolume.ACTION_SLEEP_WIDGET_REFRESH"
        const val ACTION_SLEEP_WIDGET_TOGGLE = "com.example.floatingvolume.ACTION_SLEEP_WIDGET_TOGGLE"
        const val ACTION_SLEEP_WIDGET_EXTEND_15M = "com.example.floatingvolume.ACTION_SLEEP_WIDGET_EXTEND_15M"

        fun requestRefresh(context: Context) {
            refreshAllWidgets(context.applicationContext)
        }

        fun refreshAllWidgets(context: Context) {
            val manager = runCatching { AppWidgetManager.getInstance(context) }.getOrNull() ?: return
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(context, FloatingSleepTimerWidgetProvider::class.java))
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
            val intent = Intent(context, FloatingSleepTimerWidgetProvider::class.java).apply {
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
                310,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun updateWidgetInstance(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = FloatingVolumeService.openCanonicalPrefs(context)
            val isDark = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
            val running = FloatingVolumeService.isInstanceRunning
            val now = System.currentTimeMillis()
            val paused = running && prefs.getLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L) > now
            val stoppedUnexpectedly = !running && FloatingVolumeService.isStoppedUnexpectedly(context, prefs)

            val defaultMins = prefs.getInt(
                FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES,
                FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES
            ).coerceIn(1, 240)
            val sleepEndMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
            val sleepRemMs = sleepEndMs - now
            val sleepActive = sleepRemMs > 0L
            val minsLeft = if (sleepActive) ((sleepRemMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1) else 0

            val statusLabel = when {
                paused -> "⏸ PAUSED"
                running -> "● RUNNING"
                stoppedUnexpectedly -> "⚠ STOPPED"
                else -> "● STOPPED"
            }
            val statusColor = when {
                paused -> Color.parseColor(if (isDark) "#38BDF8" else "#0284C7")
                running -> Color.parseColor(if (isDark) "#10B981" else "#059669")
                stoppedUnexpectedly -> Color.parseColor(if (isDark) "#FBBF24" else "#D97706")
                else -> Color.parseColor(if (isDark) "#94A3B8" else "#64748B")
            }

            val countdownText = if (sleepActive) {
                "${minsLeft}m left · Pause media on end"
            } else {
                "Timer Off · ${defaultMins}m preset"
            }

            val views = RemoteViews(context.packageName, R.layout.widget_sleep_timer)
            views.setInt(
                R.id.sleepWidgetRoot,
                "setBackgroundResource",
                if (isDark) R.drawable.bg_widget_amoled else R.drawable.bg_widget_light
            )
            views.setTextColor(R.id.tvSleepWidgetTitle, Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
            views.setTextColor(
                R.id.tvSleepWidgetCountdown,
                Color.parseColor(
                    when {
                        sleepActive && isDark -> "#FBBF24"
                        sleepActive -> "#D97706"
                        isDark -> "#8A8A98"
                        else -> "#475569"
                    }
                )
            )
            views.setTextViewText(R.id.tvSleepWidgetCountdown, countdownText)
            views.setTextViewText(R.id.tvSleepWidgetStatusBadge, statusLabel)
            views.setTextColor(R.id.tvSleepWidgetStatusBadge, statusColor)

            val chipBgRes = if (isDark) R.drawable.bg_widget_chip_dark else R.drawable.bg_widget_chip_light
            val chipTextColor = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
            val accentColor = Color.parseColor(if (isDark) "#00E5FF" else "#0284C7")
            val warnColor = Color.parseColor(if (isDark) "#FCA5A5" else "#DC2626")

            listOf(R.id.btnSleepWidgetToggle, R.id.btnSleepWidgetExtend, R.id.btnSleepWidgetOpen).forEach { id ->
                views.setInt(id, "setBackgroundResource", chipBgRes)
                views.setTextColor(id, chipTextColor)
            }
            views.setTextViewText(R.id.btnSleepWidgetToggle, if (sleepActive) "Cancel" else "Start ${defaultMins}m")
            views.setTextColor(R.id.btnSleepWidgetToggle, if (sleepActive) warnColor else accentColor)
            views.setTextViewText(R.id.btnSleepWidgetExtend, "+15m")
            views.setTextViewText(R.id.btnSleepWidgetOpen, "Open")

            views.setOnClickPendingIntent(R.id.sleepWidgetHeaderRow, buildAppOpenPendingIntent(context))
            views.setOnClickPendingIntent(
                R.id.btnSleepWidgetToggle,
                buildActionPendingIntent(context, ACTION_SLEEP_WIDGET_TOGGLE, 311)
            )
            views.setOnClickPendingIntent(
                R.id.btnSleepWidgetExtend,
                buildActionPendingIntent(context, ACTION_SLEEP_WIDGET_EXTEND_15M, 312)
            )
            views.setOnClickPendingIntent(R.id.btnSleepWidgetOpen, buildAppOpenPendingIntent(context))

            runCatching { appWidgetManager.updateAppWidget(appWidgetId, views) }
        }
    }
}
