package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Test

class SleepTimerMathTest {

    @Test
    fun computeSleepTimerEnd_clampsToValidMinuteRange() {
        val now = 1_700_000_000_000L
        assertEquals(now + 60_000L, VolumeRulesAndStateEvaluator.computeSleepTimerEndMs(now, 0))
        assertEquals(now + 30 * 60_000L, VolumeRulesAndStateEvaluator.computeSleepTimerEndMs(now, 30))
        assertEquals(now + 240 * 60_000L, VolumeRulesAndStateEvaluator.computeSleepTimerEndMs(now, 999))
    }

    @Test
    fun extendSleepTimerBy15m_stacksOnRemainingAndCapsAt240m() {
        val now = 1_700_000_000_000L
        val currentEnd = now + 20 * 60_000L
        val (extendedEnd, minsLeft) = VolumeRulesAndStateEvaluator.extendSleepTimerByMinutes(now, currentEnd, 15, 240)
        assertEquals(now + 35 * 60_000L, extendedEnd)
        assertEquals(35, minsLeft)

        val nearMax = now + 235 * 60_000L
        val (cappedEnd, cappedMins) = VolumeRulesAndStateEvaluator.extendSleepTimerByMinutes(now, nearMax, 15, 240)
        assertEquals(now + 240 * 60_000L, cappedEnd)
        assertEquals(240, cappedMins)
    }

    @Test
    fun remainingMinutes_roundsUpPartialMinutesUntilZero() {
        val now = 10_000L
        assertEquals(0, VolumeRulesAndStateEvaluator.computeRemainingSleepMinutes(now, now))
        assertEquals(0, VolumeRulesAndStateEvaluator.computeRemainingSleepMinutes(now, now - 5_000L))
        assertEquals(1, VolumeRulesAndStateEvaluator.computeRemainingSleepMinutes(now, now + 1_000L))
        assertEquals(2, VolumeRulesAndStateEvaluator.computeRemainingSleepMinutes(now, now + 61_000L))
    }
}
