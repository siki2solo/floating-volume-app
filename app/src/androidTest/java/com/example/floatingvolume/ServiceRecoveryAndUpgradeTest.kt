package com.example.floatingvolume

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServiceRecoveryAndUpgradeTest {

    private lateinit var appContext: Context

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        appContext.getSharedPreferences(FloatingVolumeService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        appContext.getSharedPreferences("floating_volume_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun openCanonicalPrefs_migratesLegacyPrefsWithoutOverwritingNewKeys() {
        val legacy = appContext.getSharedPreferences("floating_volume_prefs", Context.MODE_PRIVATE)
        legacy.edit()
            .putInt(FloatingVolumeService.KEY_WIDTH_DP, 30)
            .putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, true)
            .commit()

        val canonical = FloatingVolumeService.openCanonicalPrefs(appContext)
        assertEquals(30, canonical.getInt(FloatingVolumeService.KEY_WIDTH_DP, 0))
        assertTrue(canonical.getBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, false))
    }

    @Test
    fun restoreBackup_handlesOlderV14SchemaAndSavesPreRestoreRollback() {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putInt(FloatingVolumeService.KEY_HEIGHT_DP, 90).commit()

        val legacyV14 = JSONObject().apply {
            put("schemaVersion", 14)
            put("settings", JSONObject().apply {
                put("heightDp", 132)
                put("dark_theme", false)
                put("sleepTimerMinutes", 45)
            })
        }.toString()

        val result = SettingsBackupManager.restoreBackupJson(
            prefs = prefs,
            jsonText = legacyV14,
            gestureActionIds = listOf("none", "mute", "mini_slider"),
            smartShotModeIds = listOf("rect", "oval"),
            aiOrbSkinIds = listOf("classic", "slime"),
            aiOrbColorModeIds = listOf("single", "rgb"),
            aiOrbReactivityIds = listOf("calm", "balanced", "lively"),
            aiOrbTapModeIds = listOf("tool_dock", "circle_search", "chat_card"),
            assistiveCatalogIds = listOf("flashlight", "mute"),
            activePresetKey = "active_preset_id",
            saveRollbackSnapshot = true
        )
        assertFalse(result.newDarkTheme)
        assertEquals(132, prefs.getInt(FloatingVolumeService.KEY_HEIGHT_DP, 0))
        assertEquals(45, prefs.getInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, 0))
        assertTrue(SettingsBackupManager.hasUndoRestoreSnapshot(prefs))
    }
}
