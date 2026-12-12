package com.example.floatingvolume

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

class ExtraDimTileService : TileService() {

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
        val next = !prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        prefs.edit().putBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, next).apply()

        if (!FloatingVolumeService.isInstanceRunning && next) {
            val svcIntent = Intent(this, FloatingVolumeService::class.java)
            try {
                ContextCompat.startForegroundService(this, svcIntent)
            } catch (_: Exception) {}
        }
        refreshTileState()
    }

    private fun refreshTileState() {
        val prefs = getSharedPreferences(FloatingVolumeService.PREFS_NAME, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false) && Settings.canDrawOverlays(this)
        val opacity = prefs.getInt(
            FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT,
            FloatingVolumeService.DEFAULT_EXTRA_DIM_OPACITY_PCT
        )
        val tile = qsTile ?: return
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) "On ($opacity%)" else "Off"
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
                2,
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
