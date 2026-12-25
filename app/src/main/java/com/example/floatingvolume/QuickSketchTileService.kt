package com.example.floatingvolume

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.floatingvolume.sketch.SketchMiniActivity

/**
 * Quick Settings Tile opening Ferrite Sketch directly on unlocked devices,
 * gated by App Lock / Duress isolation.
 */
class QuickSketchTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (AppLockManager.isDuressSessionActive() ||
            AppLockManager.getInstance(this).isModuleLocked(AppLockManager.MOD_SKETCH)
        ) {
            refreshTile()
            return
        }
        val intent = Intent(this, SketchMiniActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                7201,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val blocked = AppLockManager.isDuressSessionActive() ||
            AppLockManager.getInstance(this).isModuleLocked(AppLockManager.MOD_SKETCH)
        tile.state = if (blocked) Tile.STATE_UNAVAILABLE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (blocked) "Locked" else "Sketch"
        }
        runCatching { tile.updateTile() }
    }
}
