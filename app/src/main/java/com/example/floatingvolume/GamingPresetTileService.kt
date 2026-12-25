package com.example.floatingvolume

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.floatingvolume.gamehub.GameHubActivity

/**
 * Quick Settings Tile toggling Ferrite's Gaming Preset cleanly,
 * gated by App Lock / Duress decoy isolation.
 */
class GamingPresetTileService : TileService() {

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
        val mgr = AppLockManager.getInstance(this)
        if (mgr.isModuleLocked(AppLockManager.MOD_GAME_HUB)) {
            refreshTile()
            return
        }
        GameHubActivity.toggleGamingPreset(this)
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val locked = AppLockManager.isDuressSessionActive() ||
            AppLockManager.getInstance(this).isModuleLocked(AppLockManager.MOD_GAME_HUB)
        val active = !locked && GameHubActivity.isGamingPresetActive(this)
        tile.state = when {
            locked -> Tile.STATE_UNAVAILABLE
            active -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                locked -> "Locked"
                active -> "Gaming On"
                else -> "Off"
            }
        }
        runCatching { tile.updateTile() }
    }
}
