package com.example.floatingvolume

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupManagerTest {

    private val gestureIds = listOf("none", "mute", "play_pause", "mini_slider")
    private val shotIds = listOf("rect", "oval")
    private val skinIds = listOf("classic", "slime")
    private val colorModeIds = listOf("single", "rgb")
    private val reactivityIds = listOf("calm", "balanced", "lively")
    private val tapModeIds = listOf("tool_dock", "circle_search", "chat_card")
    private val assistiveIds = listOf("flashlight", "mute", "lock_screen")

    @Test
    fun validateBackupJsonText_rejectsCorruptAndNonSettingsJson() {
        val prefs = InMemorySharedPreferences()

        val emptyRes = SettingsBackupManager.validateBackupJsonText(
            prefs = prefs,
            jsonText = "   ",
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds
        )
        assertTrue(emptyRes is SettingsBackupManager.BackupValidationResult.Invalid)

        val corruptRes = SettingsBackupManager.validateBackupJsonText(
            prefs = prefs,
            jsonText = "{not valid json",
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds
        )
        assertTrue(corruptRes is SettingsBackupManager.BackupValidationResult.Invalid)

        val unrelatedRes = SettingsBackupManager.validateBackupJsonText(
            prefs = prefs,
            jsonText = """{"foo":"bar"}""",
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds
        )
        assertTrue(unrelatedRes is SettingsBackupManager.BackupValidationResult.Invalid)
    }

    @Test
    fun validateAndRestoreBackup_preservesMcpToken_andSupportsPreRestoreUndoRollback() {
        val prefs = InMemorySharedPreferences()
        prefs.edit()
            .putInt(FloatingVolumeService.KEY_WIDTH_DP, 22)
            .putBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
            .putBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, false)
            .putString(LocalMcpBridgeClient.KEY_MCP_BEARER_TOKEN, "secret_local_token_123")
            .commit()

        val incomingJson = JSONObject().apply {
            put("schemaVersion", 16)
            put("appVersion", "6.3")
            put("settings", JSONObject().apply {
                put("widthDp", 34)
                put("darkTheme", false)
                put("dndSyncEnabled", true)
                put("dndPresetId", "stealth")
                put("mcp_bearer_token", "attacker_injected_token")
            })
        }.toString()

        val validation = SettingsBackupManager.validateBackupJsonText(
            prefs = prefs,
            jsonText = incomingJson,
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds
        )
        assertTrue(validation is SettingsBackupManager.BackupValidationResult.Valid)
        val preview = (validation as SettingsBackupManager.BackupValidationResult.Valid).preview
        assertTrue(preview.willChangeTheme)
        assertFalse(preview.targetDarkTheme)
        assertTrue(preview.skippedReasons.any { it.contains("mcp_bearer_token") })

        val result = SettingsBackupManager.restoreBackupJson(
            prefs = prefs,
            jsonText = incomingJson,
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds,
            assistiveCatalogIds = assistiveIds,
            activePresetKey = "active_preset_id",
            saveRollbackSnapshot = true
        )
        assertTrue(result.prevDarkTheme)
        assertFalse(result.newDarkTheme)
        assertEquals(34, prefs.getInt(FloatingVolumeService.KEY_WIDTH_DP, 0))
        assertTrue(prefs.getBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, false))
        assertEquals("stealth", prefs.getString(FloatingVolumeService.KEY_DND_PRESET_ID, ""))
        // Secret token MUST remain untouched
        assertEquals("secret_local_token_123", prefs.getString(LocalMcpBridgeClient.KEY_MCP_BEARER_TOKEN, ""))
        assertTrue(SettingsBackupManager.hasUndoRestoreSnapshot(prefs))

        // Undo restore must bring back original widthDp=22, darkTheme=true, dndSyncEnabled=false
        val rollback = SettingsBackupManager.restorePreImportRollback(
            prefs = prefs,
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds,
            assistiveCatalogIds = assistiveIds,
            activePresetKey = "active_preset_id"
        )
        assertNotNull(rollback)
        assertEquals(22, prefs.getInt(FloatingVolumeService.KEY_WIDTH_DP, 0))
        assertTrue(prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, false))
        assertFalse(prefs.getBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, true))
        assertFalse(SettingsBackupManager.hasUndoRestoreSnapshot(prefs))
        assertNull(SettingsBackupManager.getUndoRestoreLabel(prefs))
    }

    @Test
    fun validateAndRestoreBackup_syncsToolboxFavorites_andSupportsRollback() {
        val prefs = InMemorySharedPreferences()
        prefs.edit()
            .putString(
                AndroidToolboxController.KEY_TOOLBOX_FAVORITES_JSON,
                """["com.example.original"]"""
            )
            .commit()

        val favArr = org.json.JSONArray().apply {
            put("com.spotify.music")
            put("invalid entry with space")
            put("com.spotify.music")
            put("org.mozilla.firefox")
        }
        val incomingJson = JSONObject().apply {
            put("schemaVersion", 16)
            put("appVersion", "6.2")
            put("settings", JSONObject().apply {
                put("darkTheme", true)
                put("toolboxFavoritePackages", favArr)
            })
        }.toString()

        val validation = SettingsBackupManager.validateBackupJsonText(
            prefs = prefs,
            jsonText = incomingJson,
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds
        )
        assertTrue(validation is SettingsBackupManager.BackupValidationResult.Valid)
        val preview = (validation as SettingsBackupManager.BackupValidationResult.Valid).preview
        assertEquals(2, preview.toolboxFavoritesCount)
        assertTrue(preview.skippedReasons.any { it.contains("toolboxFavoritePackages") })

        SettingsBackupManager.restoreBackupJson(
            prefs = prefs,
            jsonText = incomingJson,
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds,
            assistiveCatalogIds = assistiveIds,
            activePresetKey = "active_preset_id",
            saveRollbackSnapshot = true
        )
        val restored = AndroidToolboxController.parseFavoritesFromPrefs(prefs)
        assertEquals(listOf("com.spotify.music", "org.mozilla.firefox"), restored)

        val rollback = SettingsBackupManager.restorePreImportRollback(
            prefs = prefs,
            gestureActionIds = gestureIds,
            smartShotModeIds = shotIds,
            aiOrbSkinIds = skinIds,
            aiOrbColorModeIds = colorModeIds,
            aiOrbReactivityIds = reactivityIds,
            aiOrbTapModeIds = tapModeIds,
            assistiveCatalogIds = assistiveIds,
            activePresetKey = "active_preset_id"
        )
        assertNotNull(rollback)
        assertEquals(listOf("com.example.original"), AndroidToolboxController.parseFavoritesFromPrefs(prefs))
    }
}
