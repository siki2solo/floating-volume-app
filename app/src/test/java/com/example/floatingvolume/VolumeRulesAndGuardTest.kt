package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeRulesAndGuardTest {

    @Test
    fun headphoneSafetyGuard_clampsSoftwareCeilingAndReminderSchedule() {
        val prefs = InMemorySharedPreferences()
        assertEquals(HeadphoneSafetyGuard.DEFAULT_CEILING_PCT, HeadphoneSafetyGuard.getCeilingPct(prefs))

        prefs.edit()
            .putInt(HeadphoneSafetyGuard.KEY_CEILING_PCT, 10) // below min 30
            .putInt(HeadphoneSafetyGuard.KEY_REMINDER_MINUTES, 90)
            .commit()
        assertEquals(30, HeadphoneSafetyGuard.getCeilingPct(prefs))
        assertEquals(90, HeadphoneSafetyGuard.getReminderMinutes(prefs))

        // Ceiling math against 15-step Android music stream
        assertEquals(11, HeadphoneSafetyGuard.computeCeilingIndex(maxVol = 15, ceilingPct = 70))
        assertEquals(15, HeadphoneSafetyGuard.computeCeilingIndex(maxVol = 15, ceilingPct = 100))
        assertEquals(5, HeadphoneSafetyGuard.computeCeilingIndex(maxVol = 15, ceilingPct = 30))

        // Listening break reminder gating + snooze
        assertFalse(
            HeadphoneSafetyGuard.shouldTriggerReminder(
                reminderMins = 60,
                activeListeningMs = 59 * 60_000L,
                alreadySent = false,
                nowElapsedMs = 1_000_000L,
                snoozeUntilElapsedMs = 0L
            )
        )
        assertTrue(
            HeadphoneSafetyGuard.shouldTriggerReminder(
                reminderMins = 60,
                activeListeningMs = 60 * 60_000L,
                alreadySent = false,
                nowElapsedMs = 1_000_000L,
                snoozeUntilElapsedMs = 0L
            )
        )
        assertFalse(
            HeadphoneSafetyGuard.shouldTriggerReminder(
                reminderMins = 60,
                activeListeningMs = 90 * 60_000L,
                alreadySent = false,
                nowElapsedMs = 1_000_000L,
                snoozeUntilElapsedMs = 2_000_000L
            )
        )
    }

    @Test
    fun placementPreview_detectsStatusBarAndNavigationOverlap() {
        val topOverlap = PlacementPreviewSheet.evaluatePlacementSafety(
            edgeLeft = false,
            yPercent = 0,
            heightDp = 96,
            navMode3Button = false,
            screenHeightDp = 800f,
            statusTopDp = 32f,
            navBottomDp = 24f
        )
        assertFalse(topOverlap.isSafe)
        assertTrue(topOverlap.summary.contains("status bar"))

        val bottomOverlap = PlacementPreviewSheet.evaluatePlacementSafety(
            edgeLeft = true,
            yPercent = 100,
            heightDp = 96,
            navMode3Button = true,
            screenHeightDp = 800f,
            statusTopDp = 32f,
            navBottomDp = 48f
        )
        assertFalse(bottomOverlap.isSafe)
        assertTrue(bottomOverlap.summary.contains("3-button"))

        val safeSpot = PlacementPreviewSheet.evaluatePlacementSafety(
            edgeLeft = false,
            yPercent = 24,
            heightDp = 96,
            navMode3Button = true,
            screenHeightDp = 800f,
            statusTopDp = 32f,
            navBottomDp = 48f
        )
        assertTrue(safeSpot.isSafe)
    }
}
