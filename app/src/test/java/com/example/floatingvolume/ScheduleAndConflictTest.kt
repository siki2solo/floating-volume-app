package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests (zero Robolectric) verifying ScheduleRuleEngine JSON round-trip,
 * overnight wrap windows, conflict resolution precedence, and temporary overrides.
 */
class ScheduleAndConflictTest {

    @Test
    fun scheduleRule_roundTripsJsonAndHandlesOvernightWindows() {
        val rule = ScheduleRuleEngine.ScheduledPresetRule(
            id = "night_1",
            label = "Night Study",
            startMinutes = 22 * 60,
            endMinutes = 6 * 60,
            daysMask = (1 shl 1), // Monday only
            presetId = "quiet_preset",
            enabled = true
        )
        val json = ScheduleRuleEngine.serializeSchedulesJson(listOf(rule))
        val parsed = ScheduleRuleEngine.parseSchedulesJson(json)
        assertEquals(1, parsed.size)
        assertEquals("night_1", parsed[0].id)
        assertEquals("quiet_preset", parsed[0].presetId)

        assertTrue(ScheduleRuleEngine.isScheduleActiveAt(parsed[0], dayOfWeek0To6 = 1, minuteOfDay = 23 * 60))
        assertTrue(ScheduleRuleEngine.isScheduleActiveAt(parsed[0], dayOfWeek0To6 = 2, minuteOfDay = 5 * 60 + 30))
        assertFalse(ScheduleRuleEngine.isScheduleActiveAt(parsed[0], dayOfWeek0To6 = 2, minuteOfDay = 6 * 60))
        assertFalse(ScheduleRuleEngine.isScheduleActiveAt(parsed[0], dayOfWeek0To6 = 3, minuteOfDay = 2 * 60))
        assertFalse(ScheduleRuleEngine.isScheduleActiveAt(rule.copy(enabled = false), 1, 23 * 60))
    }

    @Test
    fun resolveDryRun_enforcesStrictPrecedenceChain() {
        val sched = ScheduleRuleEngine.ScheduledPresetRule("s1", "Work", 540, 1020, 0x7F, "preset_work")
        val rOverride = ScheduleRuleEngine.resolveDryRun("p_ovr", "p_bt", "Buds", "p_app", "YouTube", sched, "p_qh", "p_def")
        assertEquals("OVERRIDE", rOverride.winningSource)
        assertEquals("p_ovr", rOverride.winningPresetId)

        val rBt = ScheduleRuleEngine.resolveDryRun(null, "p_bt", "Buds", "p_app", "YouTube", sched, "p_qh", "p_def")
        assertEquals("BT", rBt.winningSource)

        val rApp = ScheduleRuleEngine.resolveDryRun(null, null, null, "p_app", "YouTube", sched, "p_qh", "p_def")
        assertEquals("APP", rApp.winningSource)

        val rSched = ScheduleRuleEngine.resolveDryRun(null, null, null, null, null, sched, "p_qh", "p_def")
        assertEquals("SCHEDULE", rSched.winningSource)

        val rDefault = ScheduleRuleEngine.resolveDryRun(null, null, null, null, null, null, null, "p_def")
        assertEquals("MANUAL", rDefault.winningSource)
    }

    @Test
    fun tempOverride_respectsDurationAndBtDisconnect() {
        val prefs = InMemorySharedPreferences()
        ScheduleRuleEngine.setTempOverrideForMinutes(prefs, "focus", 30, nowMs = 1_000_000L)
        val active = ScheduleRuleEngine.getTempOverrideStatus(prefs, nowMs = 1_000_000L + 10 * 60_000L)
        assertTrue(active.active)
        assertEquals("focus", active.presetId)
        assertEquals(20, active.remainingMinutes)

        val expired = ScheduleRuleEngine.getTempOverrideStatus(prefs, nowMs = 1_000_000L + 31 * 60_000L)
        assertFalse(expired.active)

        ScheduleRuleEngine.setTempOverrideUntilBtDisconnect(prefs, "car_mode")
        val btSt = ScheduleRuleEngine.getTempOverrideStatus(prefs)
        assertTrue(btSt.active && btSt.untilBtDisconnect)
        ScheduleRuleEngine.clearTempOverride(prefs)
        assertFalse(ScheduleRuleEngine.getTempOverrideStatus(prefs).active)
    }
}
