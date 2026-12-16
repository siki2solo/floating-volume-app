package com.example.floatingvolume

/**
 * Pure Kotlin domain evaluator shared by GuidedSetupSheetController, FloatingVolumeService,
 * FloatingSleepTimerWidgetProvider, and JVM unit tests (no Android framework dependencies).
 */
object VolumeRulesAndStateEvaluator {

    data class GuidedSetupProgress(
        val requiredReady: Boolean,
        val requiredDone: Int,
        val readyCount: Int,
        val totalCount: Int,
        val percent: Int
    )

    fun evaluateGuidedSetupProgress(
        overlayGranted: Boolean,
        notificationsGranted: Boolean,
        batteryUnrestricted: Boolean,
        writeSettingsGranted: Boolean,
        accessibilityEnabled: Boolean,
        notificationsRequired: Boolean = true
    ): GuidedSetupProgress {
        val effectiveNotif = if (notificationsRequired) notificationsGranted else true
        val requiredDone = (if (overlayGranted) 1 else 0) + (if (effectiveNotif) 1 else 0)
        val requiredReady = overlayGranted && effectiveNotif
        val readyCount = listOf(
            overlayGranted,
            effectiveNotif,
            batteryUnrestricted,
            writeSettingsGranted,
            accessibilityEnabled
        ).count { it }
        val totalCount = 5
        val percent = (readyCount * 100) / totalCount
        return GuidedSetupProgress(
            requiredReady = requiredReady,
            requiredDone = requiredDone,
            readyCount = readyCount,
            totalCount = totalCount,
            percent = percent
        )
    }

    fun parseMinutesOfDaySafe(hhMm: String?, fallbackMinutes: Int): Int {
        val clean = hhMm?.trim().orEmpty()
        val parts = clean.split(":")
        if (parts.size != 2) return fallbackMinutes.coerceIn(0, 23 * 60 + 59)
        val hh = parts[0].toIntOrNull() ?: return fallbackMinutes.coerceIn(0, 23 * 60 + 59)
        val mm = parts[1].toIntOrNull() ?: return fallbackMinutes.coerceIn(0, 23 * 60 + 59)
        if (hh !in 0..23 || mm !in 0..59) return fallbackMinutes.coerceIn(0, 23 * 60 + 59)
        return hh * 60 + mm
    }

    fun isWithinQuietHours(
        enabled: Boolean,
        startHhMm: String?,
        endHhMm: String?,
        currentMinuteOfDay: Int
    ): Boolean {
        if (!enabled) return false
        val nowMin = currentMinuteOfDay.coerceIn(0, 23 * 60 + 59)
        val startMin = parseMinutesOfDaySafe(startHhMm, 22 * 60 + 30)
        val endMin = parseMinutesOfDaySafe(endHhMm, 7 * 60)
        return if (startMin <= endMin) {
            nowMin in startMin until endMin
        } else {
            nowMin >= startMin || nowMin < endMin
        }
    }

    fun resolveWinningRuleRank(
        protectedHidden: Boolean,
        manualOverride: Boolean,
        quietHoursActive: Boolean,
        hasPerAppRule: Boolean,
        hasBtRule: Boolean,
        headphonesActive: Boolean
    ): Int = when {
        protectedHidden -> 0
        manualOverride -> 1
        quietHoursActive -> 2
        hasPerAppRule -> 3
        hasBtRule -> 4
        headphonesActive -> 5
        else -> 6
    }

    fun computeSleepTimerEndMs(
        nowMs: Long,
        durationMinutes: Int,
        maxMinutes: Int = 240
    ): Long {
        val safeMins = durationMinutes.coerceIn(1, maxMinutes)
        return nowMs + safeMins * 60_000L
    }

    fun extendSleepTimerByMinutes(
        nowMs: Long,
        currentEndMs: Long,
        addMinutes: Int = 15,
        maxMinutes: Int = 240
    ): Pair<Long, Int> {
        val base = if (currentEndMs > nowMs) currentEndMs else nowMs
        val cappedEnd = (base + addMinutes * 60_000L).coerceAtMost(nowMs + maxMinutes * 60_000L)
        val minsLeft = computeRemainingSleepMinutes(nowMs, cappedEnd).coerceAtLeast(1)
        return cappedEnd to minsLeft
    }

    fun computeRemainingSleepMinutes(nowMs: Long, endMs: Long): Int {
        val rem = endMs - nowMs
        if (rem <= 0L) return 0
        return ((rem + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
    }
}
