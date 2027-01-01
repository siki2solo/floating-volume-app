package com.example.floatingvolume

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val prefs = FloatingVolumeService.openCanonicalPrefs(context)

        if (action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED
        ) {
            ScheduleRuleEngine.scheduleNextInexactWindow(context, prefs)
            if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
                runCatching { SleepTimerActions.reconcileAfterClockChange(context, System.currentTimeMillis()) }
            }
            if (FloatingVolumeService.isInstanceRunning && Settings.canDrawOverlays(context)) {
                runCatching {
                    context.startService(
                        Intent(context, FloatingVolumeService::class.java).apply {
                            this.action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                        }
                    )
                }
            }
            return
        }

        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val nowMs = System.currentTimeMillis()
            val endMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
            if (BootRecoveryState.shouldClearStaleSleepTimer(endMs, nowMs)) {
                prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L).apply()
            }
            prefs.edit().putLong(BootRecoveryState.KEY_LAST_PKG_REPLACED_MS, nowMs).apply()
            runCatching { ScheduleRuleEngine.scheduleNextInexactWindow(context, prefs) }
            runCatching { TileRefreshCompat.requestAllTiles(context) }
            if (prefs.getBoolean(FloatingVolumeService.KEY_IS_SERVICE_RUNNING, false)) {
                postOverlayRecoveryNotification(context)
            }
            return
        }

        if (action != Intent.ACTION_BOOT_COMPLETED) return

        val nowMs = System.currentTimeMillis()
        val staleEndMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        if (staleEndMs > 0L) {
            // Clear stale sleep timers across device reboots so the pill never shows ghost countdowns.
            prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L).apply()
        }

        ScheduleRuleEngine.scheduleNextInexactWindow(context, prefs)
        val autoStart = prefs.getBoolean(FloatingVolumeService.KEY_AUTO_BOOT, false)
        if (!autoStart) {
            runCatching { TileRefreshCompat.requestAllTiles(context) }
            return
        }

        if (!Settings.canDrawOverlays(context)) {
            BootRecoveryState.recordBootBlock(prefs, BootRecoveryState.REASON_OVERLAY_REVOKED, nowMs)
            runCatching { TileRefreshCompat.requestAllTiles(context) }
            return
        }

        val serviceIntent = Intent(context, FloatingVolumeService::class.java)
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
            BootRecoveryState.clearBootBlock(prefs)
        } catch (e: SecurityException) {
            BootRecoveryState.recordBootBlock(prefs, BootRecoveryState.REASON_SECURITY_EXCEPTION, nowMs)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                BootRecoveryState.recordBootBlock(prefs, BootRecoveryState.REASON_FGS_NOT_ALLOWED, nowMs)
            } else {
                android.util.Log.w("FerriteBoot", "Unexpected boot FGS error: ${e.javaClass.simpleName}", e)
                BootRecoveryState.recordBootBlock(prefs, BootRecoveryState.REASON_UNKNOWN, nowMs)
            }
        }
        runCatching { TileRefreshCompat.requestAllTiles(context) }
    }

    private fun postOverlayRecoveryNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
        val chId = "ferrite_recovery_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    chId,
                    "FERRITE Recovery",
                    android.app.NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val pi = android.app.PendingIntent.getActivity(
            context,
            8101,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notif = androidx.core.app.NotificationCompat.Builder(context, chId)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle("Ferrite updated")
            .setContentText("Tap to restore your floating volume overlay")
            .setAutoCancel(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(8101, notif) }
    }
}

class ScheduleWindowTickReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != ScheduleRuleEngine.ACTION_SCHEDULE_WINDOW_TICK &&
            action != "com.example.floatingvolume.ACTION_SCHEDULE_WINDOW_TICK"
        ) return
        val prefs = FloatingVolumeService.openCanonicalPrefs(context)
        ScheduleRuleEngine.scheduleNextInexactWindow(context, prefs)
        if (FloatingVolumeService.isInstanceRunning && Settings.canDrawOverlays(context)) {
            runCatching {
                context.startService(
                    Intent(context, FloatingVolumeService::class.java).apply {
                        this.action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                    }
                )
            }
        }
    }
}
