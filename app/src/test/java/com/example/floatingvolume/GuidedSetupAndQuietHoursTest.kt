package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidedSetupAndQuietHoursTest {

    @Test
    fun guidedSetup_requiresOverlayAndNotifications_onAndroid13Plus() {
        val none = VolumeRulesAndStateEvaluator.evaluateGuidedSetupProgress(
            overlayGranted = false,
            notificationsGranted = false,
            batteryUnrestricted = false,
            writeSettingsGranted = false,
            accessibilityEnabled = false,
            notificationsRequired = true
        )
        assertFalse(none.requiredReady)
        assertEquals(0, none.requiredDone)
        assertEquals(0, none.percent)

        val overlayOnly = VolumeRulesAndStateEvaluator.evaluateGuidedSetupProgress(
            overlayGranted = true,
            notificationsGranted = false,
            batteryUnrestricted = true,
            writeSettingsGranted = true,
            accessibilityEnabled = true,
            notificationsRequired = true
        )
        assertFalse(overlayOnly.requiredReady)
        assertEquals(1, overlayOnly.requiredDone)
        assertEquals(80, overlayOnly.percent)

        val bothRequired = VolumeRulesAndStateEvaluator.evaluateGuidedSetupProgress(
            overlayGranted = true,
            notificationsGranted = true,
            batteryUnrestricted = false,
            writeSettingsGranted = false,
            accessibilityEnabled = false,
            notificationsRequired = true
        )
        assertTrue(bothRequired.requiredReady)
        assertEquals(2, bothRequired.requiredDone)
        assertEquals(40, bothRequired.percent)
    }

    @Test
    fun guidedSetup_treatsNotificationsAutoGranted_belowAndroid13() {
        val preTiramisu = VolumeRulesAndStateEvaluator.evaluateGuidedSetupProgress(
            overlayGranted = true,
            notificationsGranted = false,
            batteryUnrestricted = false,
            writeSettingsGranted = false,
            accessibilityEnabled = false,
            notificationsRequired = false
        )
        assertTrue(preTiramisu.requiredReady)
        assertEquals(2, preTiramisu.requiredDone)
        assertEquals(40, preTiramisu.percent)
    }

    @Test
    fun quietHours_handlesOvernightAndSameDayWindows() {
        // Overnight 22:30 -> 07:00
        assertTrue(VolumeRulesAndStateEvaluator.isWithinQuietHours(true, "22:30", "07:00", 23 * 60))
        assertTrue(VolumeRulesAndStateEvaluator.isWithinQuietHours(true, "22:30", "07:00", 6 * 60 + 59))
        assertFalse(VolumeRulesAndStateEvaluator.isWithinQuietHours(true, "22:30", "07:00", 7 * 60))
        assertFalse(VolumeRulesAndStateEvaluator.isWithinQuietHours(true, "22:30", "07:00", 14 * 60))

        // Disabled should never activate
        assertFalse(VolumeRulesAndStateEvaluator.isWithinQuietHours(false, "22:30", "07:00", 23 * 60))

        // Same-day 13:00 -> 15:00
        assertTrue(VolumeRulesAndStateEvaluator.isWithinQuietHours(true, "13:00", "15:00", 13 * 60 + 30))
        assertFalse(VolumeRulesAndStateEvaluator.isWithinQuietHours(true, "13:00", "15:00", 15 * 60))
    }

    @Test
    fun rulePrecedence_ordersProtectedManualQuietAppBtHeadphones() {
        assertEquals(0, VolumeRulesAndStateEvaluator.resolveWinningRuleRank(true, true, true, true, true, true))
        assertEquals(1, VolumeRulesAndStateEvaluator.resolveWinningRuleRank(false, true, true, true, true, true))
        assertEquals(2, VolumeRulesAndStateEvaluator.resolveWinningRuleRank(false, false, true, true, true, true))
        assertEquals(3, VolumeRulesAndStateEvaluator.resolveWinningRuleRank(false, false, false, true, true, true))
        assertEquals(4, VolumeRulesAndStateEvaluator.resolveWinningRuleRank(false, false, false, false, true, true))
        assertEquals(5, VolumeRulesAndStateEvaluator.resolveWinningRuleRank(false, false, false, false, false, true))
        assertEquals(6, VolumeRulesAndStateEvaluator.resolveWinningRuleRank(false, false, false, false, false, false))
    }
}
