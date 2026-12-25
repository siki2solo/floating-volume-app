package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests (zero Robolectric) verifying AutomationActionReceiver contract constants
 * and sleep-timer/quiet-hours helpers invoked by Tasker broadcasts.
 */
class AutomationActionReceiverTest {

    @Test
    fun taskerContractConstants_areScopedToPackage() {
        val actions = listOf(
            AutomationActionReceiver.ACTION_TASKER_APPLY_PRESET,
            AutomationActionReceiver.ACTION_TASKER_TOGGLE_OVERLAY,
            AutomationActionReceiver.ACTION_TASKER_SET_SLEEP_TIMER,
            AutomationActionReceiver.ACTION_TASKER_TOGGLE_EXTRA_DIM
        )
        assertEquals(4, actions.toSet().size)
        for (a in actions) {
            assertTrue(a.startsWith("com.example.floatingvolume."))
        }
        assertEquals("preset_id", AutomationActionReceiver.EXTRA_PRESET_ID)
        assertEquals("preset_name", AutomationActionReceiver.EXTRA_PRESET_NAME)
        assertEquals("enabled", AutomationActionReceiver.EXTRA_ENABLED)
        assertEquals("minutes", AutomationActionReceiver.EXTRA_MINUTES)
    }

    @Test
    fun sleepTimerMath_clampsDurationAndExtendsCleanly() {
        val now = 1_000_000L
        val end = VolumeRulesAndStateEvaluator.computeSleepTimerEndMs(now, 999, maxMinutes = 240)
        assertEquals(now + 240 * 60_000L, end)

        val baseEnd = VolumeRulesAndStateEvaluator.computeSleepTimerEndMs(now, 30)
        val (extEnd, minsLeft) = VolumeRulesAndStateEvaluator.extendSleepTimerByMinutes(now, baseEnd, addMinutes = 15)
        assertEquals(now + 45 * 60_000L, extEnd)
        assertEquals(45, minsLeft)
        assertEquals(0, VolumeRulesAndStateEvaluator.computeRemainingSleepMinutes(now + 60_000L, now))
    }
}
