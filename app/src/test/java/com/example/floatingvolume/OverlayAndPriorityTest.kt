package com.example.floatingvolume

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayAndPriorityTest {

    @Test
    fun presetPriorityResolver_enforcesSixTierHierarchyAndSafetyCap() {
        val now = 1_000_000L
        val res = PresetPriorityResolver.resolve(
            PresetPriorityInput(
                nowMs = now,
                defaultPresetId = "custom",
                defaultPresetName = "Default",
                safetyCapEnabled = true,
                safetyCapMaxVolumePct = 65,
                requestedVolumePct = 95,
                manualOverride = PresetRuleCandidate("gaming", "Gaming", "Manual Override"),
                manualOverrideExpiresAtMs = now + 3_600_000L,
                perAppMatch = PresetRuleCandidate("video", "Video", "Per-App"),
                btMatch = PresetRuleCandidate("buds", "Buds", "Bluetooth"),
                scheduleMatch = PresetRuleCandidate("night", "Night", "Schedule")
            )
        )
        assertEquals("gaming", res.presetId)
        assertEquals(PresetPriorityResolver.TIER_MANUAL_OVERRIDE, res.tier)
        assertEquals(65, res.effectiveVolumePct)
        assertTrue(res.safetyCapApplied)
        assertFalse(res.overrideExpired)
        assertEquals(3, res.suppressedReasons.size)
        assertTrue(res.overrideRemainingMs > 0L)
    }

    @Test
    fun presetPriorityResolver_fallsBackWhenOverrideExpiresByTimeOrBtDisconnect() {
        val now = 2_000_000L
        val expiredTime = PresetPriorityResolver.resolve(
            PresetPriorityInput(
                nowMs = now,
                defaultPresetId = "custom",
                defaultPresetName = "Default",
                manualOverride = PresetRuleCandidate("gaming", "Gaming", "Manual"),
                manualOverrideExpiresAtMs = now - 10L,
                perAppMatch = PresetRuleCandidate("work", "Work", "Per-App")
            )
        )
        assertTrue(expiredTime.overrideExpired)
        assertEquals("work", expiredTime.presetId)
        assertEquals(PresetPriorityResolver.TIER_PER_APP, expiredTime.tier)

        val expiredBt = PresetPriorityResolver.resolve(
            PresetPriorityInput(
                nowMs = now,
                defaultPresetId = "custom",
                defaultPresetName = "Default",
                manualOverride = PresetRuleCandidate("commute", "Commute", "Manual"),
                manualOverrideUntilBtDisconnect = true,
                btConnected = false,
                scheduleMatch = PresetRuleCandidate("sleep", "Sleep", "Schedule")
            )
        )
        assertTrue(expiredBt.overrideExpired)
        assertEquals("sleep", expiredBt.presetId)
        assertEquals(PresetPriorityResolver.TIER_SCHEDULE, expiredBt.tier)
    }

    @Test
    fun presetHeaderAbbreviation_capsToSixChars() {
        assertEquals("AUTO", PresetPriorityResolver.abbreviateForHeader(""))
        assertEquals("GAMING", PresetPriorityResolver.abbreviateForHeader("Gaming Mode"))
        assertEquals("COMMUT", PresetPriorityResolver.abbreviateForHeader("Commuter Pro"))
    }

    @Test
    fun singlePresetCodec_roundTripsAndNeverImportsSafetyCap() {
        val raw = JSONObject().apply {
            put("id", "night_mode")
            put("name", "Night Mode")
            put("colorHex", "#06B6D4")
            put("widthDp", 999)
            put("heightDp", 120)
            put("transparencyPct", 5)
            put("audioStream", "MUSIC")
            put("safetyCapPct", 100)
            put("headphoneSafetyEnabled", false)
            put("maxVolumePct", 100)
        }
        val exported = SinglePresetCodec.exportPreset(raw)
        assertFalse(exported.contains("safetyCapPct"))
        assertFalse(exported.contains("headphoneSafetyEnabled"))

        val injected = JSONObject(exported).apply {
            getJSONObject("preset").put("safetyCapPct", 100)
            getJSONObject("preset").put("headphoneSafetyEnabled", false)
        }
        val imported = SinglePresetCodec.importPreset(injected.toString()).getOrThrow()
        assertEquals("night_mode", imported.getString("id"))
        assertEquals(96, imported.getInt("widthDp"))
        assertEquals(10, imported.getInt("transparencyPct"))
        assertFalse(imported.has("safetyCapPct"))
        assertFalse(imported.has("headphoneSafetyEnabled"))
    }

    @Test
    fun singlePresetCodec_rejectsEmptyOrInvalidJson() {
        assertTrue(SinglePresetCodec.importPreset("").isFailure)
        assertTrue(SinglePresetCodec.importPreset("{not-json").isFailure)
        assertTrue(SinglePresetCodec.importPreset("{\"schema\":\"other\",\"preset\":{\"name\":\"X\"}}").isFailure)
    }

    @Test
    fun bootRecoveryState_validates48HourWindowAndStaleTimers() {
        val now = 10_000_000_000L
        assertTrue(BootRecoveryState.isRecentBootBlock(now - 3600_000L, now))
        assertFalse(BootRecoveryState.isRecentBootBlock(now - 49L * 3600_000L, now))
        assertFalse(BootRecoveryState.isRecentBootBlock(0L, now))
        assertTrue(BootRecoveryState.shouldClearStaleSleepTimer(now - 1000L, now))
        assertFalse(BootRecoveryState.shouldClearStaleSleepTimer(now + 60_000L, now))
        assertTrue(BootRecoveryState.formatReasonLabel(BootRecoveryState.REASON_FGS_NOT_ALLOWED).contains("15/16"))
    }

    @Test
    fun sleepTimerFormatCompact_rendersMinutesAndHours() {
        assertEquals("0:00", SleepTimerActions.formatCompact(0L))
        assertEquals("1:05", SleepTimerActions.formatCompact(65_000L))
        assertEquals("1:01:00", SleepTimerActions.formatCompact(3_660_000L))
    }

    @Test
    fun overlayCoordinator_restoresEvenWhenBlockThrows() {
        var hidden = false
        var restored = false
        var threw = false
        try {
            OverlayCoordinator.withCleanCapture(
                hide = { hidden = true },
                restore = { restored = true }
            ) {
                throw IllegalStateException("capture boom")
            }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(hidden)
        assertTrue(restored)
    }

    @Test
    fun overlayCoordinator_touchLockAutoPauseTriggersOnAllHazards() {
        assertEquals(
            "overlay_revoked",
            OverlayCoordinator.shouldAutoPauseTouchLock(false, false, 0, false)
        )
        assertEquals(
            "screen_off",
            OverlayCoordinator.shouldAutoPauseTouchLock(false, true, 0, true)
        )
        assertEquals(
            "auth_shield",
            OverlayCoordinator.shouldAutoPauseTouchLock(true, false, 0, true)
        )
        assertEquals(
            "incoming_call",
            OverlayCoordinator.shouldAutoPauseTouchLock(false, false, 1, true)
        )
        assertNull(
            OverlayCoordinator.shouldAutoPauseTouchLock(false, false, 0, true)
        )
    }

    @Test
    fun memoryCoordinator_notifiesAndUnregistersCleanly() {
        val events = mutableListOf<String>()
        MemoryCoordinator.registerParticipant("test_canvas") { reason -> events.add(reason) }
        MemoryCoordinator.prepareForHeavyWorkload("model_load")
        assertEquals(listOf("model_load"), events)
        MemoryCoordinator.unregisterParticipant("test_canvas")
        MemoryCoordinator.prepareForHeavyWorkload("second_load")
        assertEquals(listOf("model_load"), events)
    }

    @Test
    fun trimMemoryCompat_thresholdHelpersWork() {
        assertFalse(TrimMemoryCompat.shouldTrimBackgroundCaches(10))
        assertTrue(TrimMemoryCompat.shouldTrimBackgroundCaches(TrimMemoryCompat.LEVEL_BACKGROUND))
        assertFalse(TrimMemoryCompat.shouldUnloadHeavyModels(TrimMemoryCompat.LEVEL_BACKGROUND))
        assertTrue(TrimMemoryCompat.shouldUnloadHeavyModels(TrimMemoryCompat.LEVEL_COMPLETE))
    }
}
