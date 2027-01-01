package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class CoreReliabilityV81Test {

    @Test
    fun bootRecoveryReasonUnknownFormatsClearly() {
        assertEquals("unknown", BootRecoveryState.REASON_UNKNOWN)
        assertTrue(BootRecoveryState.formatReasonLabel(BootRecoveryState.REASON_UNKNOWN).contains("unexpected", ignoreCase = true))
    }

    @Test
    fun preMuteVolumesRoundTrip() {
        val original = mapOf(3 to 9, 2 to 5, 5 to 7, 4 to 11)
        val raw = CoreVolumeStateHelper.serializePreMuteVolumes(original)
        val parsed = CoreVolumeStateHelper.parsePreMuteVolumes(raw)
        assertEquals(original, parsed)
        assertTrue(CoreVolumeStateHelper.parsePreMuteVolumes("").isEmpty())
        assertTrue(CoreVolumeStateHelper.parsePreMuteVolumes("bad:val,-1:5,2:abc").isEmpty())
    }

    @Test
    fun muteDoubleWriteGuardOnlyFallsBackAfterAdjustSuccess() {
        assertFalse(CoreVolumeStateHelper.shouldAttemptFallbackSetZero(false, false, 5))
        assertFalse(CoreVolumeStateHelper.shouldAttemptFallbackSetZero(true, true, 5))
        assertFalse(CoreVolumeStateHelper.shouldAttemptFallbackSetZero(true, false, 0))
        assertTrue(CoreVolumeStateHelper.shouldAttemptFallbackSetZero(true, false, 5))
    }

    @Test
    fun unplugMuteGuardRespectsFlagAndCurrentState() {
        assertFalse(CoreVolumeStateHelper.shouldTriggerUnplugMuteGuard(false, 8, false))
        assertFalse(CoreVolumeStateHelper.shouldTriggerUnplugMuteGuard(true, 0, false))
        assertFalse(CoreVolumeStateHelper.shouldTriggerUnplugMuteGuard(true, 8, true))
        assertTrue(CoreVolumeStateHelper.shouldTriggerUnplugMuteGuard(true, 8, false))
    }

    @Test
    fun fineStepPercentAndRingerModeHelpersWork() {
        assertEquals(0, CoreVolumeStateHelper.fineStepPercentToLevel(0, 15, 15))
        assertEquals(8, CoreVolumeStateHelper.fineStepPercentToLevel(50, 15, 15))
        assertEquals(10, CoreVolumeStateHelper.fineStepPercentToLevel(100, 15, 10))
        assertEquals(53, CoreVolumeStateHelper.levelToPercent(8, 15))
        assertTrue(CoreVolumeStateHelper.requiresDndPolicyForRingerMode(CoreVolumeStateHelper.RINGER_SILENT, false))
        assertFalse(CoreVolumeStateHelper.requiresDndPolicyForRingerMode(CoreVolumeStateHelper.RINGER_SILENT, true))
        assertFalse(CoreVolumeStateHelper.requiresDndPolicyForRingerMode(CoreVolumeStateHelper.RINGER_VIBRATE, false))
        assertEquals(CoreVolumeStateHelper.RINGER_VIBRATE, CoreVolumeStateHelper.nextRingerMode(CoreVolumeStateHelper.RINGER_NORMAL))
        assertEquals(CoreVolumeStateHelper.RINGER_SILENT, CoreVolumeStateHelper.nextRingerMode(CoreVolumeStateHelper.RINGER_VIBRATE))
        assertEquals(CoreVolumeStateHelper.RINGER_NORMAL, CoreVolumeStateHelper.nextRingerMode(CoreVolumeStateHelper.RINGER_SILENT))
    }

    @Test
    fun multiAppRestoreMapPreservesEntriesAndHonorsManualOverride() {
        val map = CoreVolumeStateHelper.MultiAppVolumeRestoreMap()
        map.onEnterApp("com.video", 3, 10, 4, true)
        map.onEnterApp("com.music", 3, 4, 8, true)
        assertEquals(2, map.activeCount())
        map.onUserManualChange("com.music", 3, 12)
        assertNull(map.onLeaveApp("com.music"))
        assertEquals(3 to 10, map.onLeaveApp("com.video"))
        assertEquals(0, map.activeCount())
    }

    @Test
    fun callModeManualOverrideAndDndCooldownGuards() {
        assertTrue(CoreVolumeStateHelper.shouldSuppressBtAutoRuleForCallMode(2))
        assertTrue(CoreVolumeStateHelper.shouldSuppressBtAutoRuleForCallMode(3))
        assertFalse(CoreVolumeStateHelper.shouldSuppressBtAutoRuleForCallMode(0))
        assertFalse(CoreVolumeStateHelper.shouldClearManualOverride(null, false))
        assertTrue(CoreVolumeStateHelper.shouldClearManualOverride("gaming", false))
        assertTrue(CoreVolumeStateHelper.shouldClearManualOverride(null, true))
        assertTrue(CoreVolumeStateHelper.shouldNotifyDndCooldown(0L, 1000L))
        assertFalse(CoreVolumeStateHelper.shouldNotifyDndCooldown(1000L, 15_000L))
        assertTrue(CoreVolumeStateHelper.shouldNotifyDndCooldown(1000L, 31_000L))
    }

    @Test
    fun normalizedCoordsAndBtHashAreStable() {
        assertEquals(0, CoreVolumeStateHelper.normalizedXToPixel(0.5f, 1080, 48, "left"))
        assertEquals(1032, CoreVolumeStateHelper.normalizedXToPixel(0.2f, 1080, 48, "right"))
        assertEquals(0.5f, CoreVolumeStateHelper.pixelXToNormalized(516, 1080, 48), 0.01f)
        val h1 = CoreVolumeStateHelper.hashBtAddress("aa:bb:cc:dd:ee:ff")
        val h2 = CoreVolumeStateHelper.hashBtAddress("AA:BB:CC:DD:EE:FF")
        val h3 = CoreVolumeStateHelper.hashBtAddress("11:22:33:44:55:66")
        assertEquals(12, h1.length)
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
    }

    @Test
    fun scheduleComputeNextWindowHonorsDaysMaskAndSkipsWeekend() {
        val tz = TimeZone.getTimeZone("UTC")
        // Friday 2026-01-02 18:00 UTC -> weekday rule (Mon-Fri = 0b0111110) at 09:00..17:00
        val nowCal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.JANUARY, 2, 18, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val weekdayRule = ScheduleRuleEngine.ScheduledPresetRule(
            id = "work",
            label = "Work",
            startMinutes = 9 * 60,
            endMinutes = 17 * 60,
            daysMask = 0b0111110,
            presetId = "office",
            enabled = true
        )
        val nextMs = ScheduleRuleEngine.computeNextScheduleWindowMs(listOf(weekdayRule), nowCal.timeInMillis, tz)
        assertNotNull(nextMs)
        val nextCal = Calendar.getInstance(tz).apply { timeInMillis = checkNotNull(nextMs) }
        assertEquals(Calendar.MONDAY, nextCal.get(Calendar.DAY_OF_WEEK))
        assertEquals(9, nextCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, nextCal.get(Calendar.MINUTE))
    }
}
