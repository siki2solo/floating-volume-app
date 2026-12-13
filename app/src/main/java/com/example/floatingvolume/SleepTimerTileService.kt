package com.example.floatingvolume

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

class SleepTimerTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        if (!Settings.canDrawOverlays(this)) {
            openAppSettingsScreen()
            return
        }
        val prefs = getSharedPreferences(FloatingVolumeService.PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val endMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        if (endMs > now) {
            prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L).apply()
            if (FloatingVolumeService.isInstanceRunning) {
                val svcIntent = Intent(this, FloatingVolumeService::class.java).apply {
                    action = FloatingVolumeService.ACTION_CANCEL_SLEEP_TIMER
                }
                try { ContextCompat.startForegroundService(this, svcIntent) } catch (_: Exception) {}
            }
        } else {
            val mins = prefs.getInt(
                FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES,
                FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES
            ).coerceAtLeast(1)
            prefs.edit().putLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, now + mins * 60_000L).apply()
            val svcIntent = Intent(this, FloatingVolumeService::class.java).apply {
                action = FloatingVolumeService.ACTION_START_SLEEP_TIMER
            }
            try { ContextCompat.startForegroundService(this, svcIntent) } catch (_: Exception) {}
        }
        refreshTileState()
    }

    private fun refreshTileState() {
        val prefs = getSharedPreferences(FloatingVolumeService.PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val endMs = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        val mins = prefs.getInt(
            FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES,
            FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES
        ).coerceAtLeast(1)
        val active = endMs > now
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) {
                val remMin = (((endMs - now) + 59_999L) / 60_000L).coerceAtLeast(1L)
                "${remMin}m left"
            } else {
                "${mins}m"
            }
        }
        try {
            tile.updateTile()
        } catch (_: Exception) {}
    }

    private fun openAppSettingsScreen() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                3,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
