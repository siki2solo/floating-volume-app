package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Plan A glue invariants:
 * canonical prefs naming, theme sync, and preset priority resolution.
 */
class SketchPrefsSyncTest {

    @Test
    fun canonicalPrefsAndDarkThemeKey_roundTrip() {
        val prefs = InMemorySharedPreferences()
        prefs.edit().putBoolean(FloatingVolumeService.KEY_DARK_THEME, false).apply()
        assertFalse(prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true))
        prefs.edit().putBoolean(FloatingVolumeService.KEY_DARK_THEME, true).apply()
        assertTrue(prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, false))
    }

    @Test
    fun presetPriority_respectsSixTierOrdering() {
        val result = PresetPriorityResolver.resolve(
            PresetPriorityInput(
                nowMs = 1_000L,
                defaultPresetId = "default",
                defaultPresetName = "Default",
                scheduleMatch = PresetRuleCandidate(presetId = "quiet", presetName = "Quiet Hours", reason = "Schedule"),
                perAppMatch = PresetRuleCandidate(presetId = "gaming", presetName = "Gaming", reason = "Per-app"),
                btMatch = PresetRuleCandidate(presetId = "bt_car", presetName = "Car BT", reason = "Bluetooth")
            )
        )
        assertEquals("gaming", result.presetId)
    }
}
