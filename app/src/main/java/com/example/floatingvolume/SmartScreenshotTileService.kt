package com.example.floatingvolume

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

/**
 * Quick Settings Tile triggering Smart Screenshot / Auto-Redact capture overlay.
 */
class SmartScreenshotTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (AppLockManager.isDuressSessionActive()) {
            refreshTile()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            openMainApp()
            return
        }
        val svcIntent = Intent(this, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_SMART_SCREENSHOT
        }
        runCatching { ContextCompat.startForegroundService(this, svcIntent) }
            .onFailure { openMainApp() }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val duress = AppLockManager.isDuressSessionActive()
        val ready = !duress && Settings.canDrawOverlays(this)
        tile.state = when {
            duress -> Tile.STATE_UNAVAILABLE
            ready -> Tile.STATE_INACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                duress -> "Locked"
                ready -> "Capture"
                else -> "Need Overlay"
            }
        }
        runCatching { tile.updateTile() }
    }

    private fun openMainApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                7202,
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
