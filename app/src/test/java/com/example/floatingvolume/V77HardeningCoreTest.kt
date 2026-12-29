package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V77HardeningCoreTest {

    @Test
    fun memoryPressureGuard_evaluatesThresholdsLowMemAndThermal() {
        val ok = MemoryPressureGuard.decideActions(
            level = 0,
            availableRamMb = 2400,
            totalRamMb = 6144,
            isLowMemory = false,
            thermalSevere = false
        )
        assertEquals(MemoryPressureGuard.PressureTier.NORMAL, ok.tier)
        assertFalse(ok.unloadHeavyModels)
        assertFalse(ok.throttleCompute)

        val idleTrim = MemoryPressureGuard.decideActions(
            level = 0,
            availableRamMb = 820,
            totalRamMb = 6144,
            isLowMemory = false,
            thermalSevere = false
        )
        assertEquals(MemoryPressureGuard.PressureTier.BACKGROUND, idleTrim.tier)
        assertTrue(idleTrim.trimThumbnails)
        assertTrue(idleTrim.trimIconCache)
        assertTrue(idleTrim.pruneStaging)
        assertFalse(idleTrim.unloadHeavyModels)

        val emergencyRam = MemoryPressureGuard.decideActions(
            level = 0,
            availableRamMb = 520,
            totalRamMb = 6144,
            isLowMemory = false,
            thermalSevere = false
        )
        assertEquals(MemoryPressureGuard.PressureTier.CRITICAL, emergencyRam.tier)
        assertTrue(emergencyRam.unloadHeavyModels)
        assertFalse(MemoryPressureGuard.shouldAllowHeavyLoad(520, 6144))

        val lowMemFlag = MemoryPressureGuard.decideActions(
            level = 0,
            availableRamMb = 1800,
            totalRamMb = 6144,
            isLowMemory = true,
            thermalSevere = false
        )
        assertEquals(MemoryPressureGuard.PressureTier.CRITICAL, lowMemFlag.tier)
        assertTrue(lowMemFlag.unloadHeavyModels)

        val thermal = MemoryPressureGuard.decideActions(
            level = 0,
            availableRamMb = 2400,
            totalRamMb = 6144,
            isLowMemory = false,
            thermalSevere = true
        )
        assertTrue(thermal.throttleCompute)
        assertTrue(thermal.trimThumbnails)

        val soft = MemoryPressureGuard.decideActions(20, 2400, 6144)
        assertEquals(MemoryPressureGuard.PressureTier.SOFT, soft.tier)
        val bg = MemoryPressureGuard.decideActions(40, 2400, 6144)
        assertEquals(MemoryPressureGuard.PressureTier.BACKGROUND, bg.tier)
        val complete = MemoryPressureGuard.decideActions(80, 2400, 6144)
        assertEquals(MemoryPressureGuard.PressureTier.CRITICAL, complete.tier)
        assertTrue(complete.unloadHeavyModels)
    }

    @Test
    fun logScrubber_enforcesLru512BoundariesLuhnPanAndSelfTest() {
        LogScrubber.clearDynamicSecrets()
        assertTrue(LogScrubber.selfTest())

        // Secrets shorter than 3 chars are ignored
        LogScrubber.registerSecret("ab")
        assertEquals(0, LogScrubber.dynamicSecretCount())

        // 3..5 char secret uses word boundary
        LogScrubber.registerSecret("k9x")
        assertEquals("pin [REDACTED] inside k9x9", LogScrubber.scrub("pin k9x inside k9x9"))

        // 512-entry LRU eviction
        LogScrubber.clearDynamicSecrets()
        for (i in 0 until 520) {
            LogScrubber.registerSecret("dyn_secret_$i")
        }
        assertEquals(LogScrubber.MAX_DYNAMIC_SECRETS, LogScrubber.dynamicSecretCount())
        val oldest = "dyn_secret_0"
        val newest = "dyn_secret_519"
        assertTrue(LogScrubber.scrub("old=$oldest").contains(oldest))
        assertFalse(LogScrubber.scrub("new=$newest").contains(newest))

        // Luhn PAN check (constructed dynamically)
        val validPan = "4111" + "1111" + "1111" + "1111"
        val invalidPan = "4111" + "1111" + "1111" + "1112"
        assertTrue(LogScrubber.isValidLuhn(validPan))
        assertFalse(LogScrubber.isValidLuhn(invalidPan))
        assertEquals("pan=[REDACTED_PAN]", LogScrubber.scrub("pan=$validPan"))
        assertEquals("id=$invalidPan", LogScrubber.scrub("id=$invalidPan"))

        // Typed input summary
        assertEquals("[typed 14 chars: email]", LogScrubber.formatTypedSummary(14, "Email!"))
        LogScrubber.clearDynamicSecrets()
    }

    @Test
    fun privacyFrameGuard_enforcesPolicyRectUnionLumaAndStampLru() {
        assertTrue(PrivacyFrameGuard.isSelfCaptureBlockedByFlagSecure(true, true))
        assertFalse(PrivacyFrameGuard.isSelfCaptureBlockedByFlagSecure(true, false))
        assertEquals(
            PrivacyFrameGuard.FrameDecision.BLOCK_FLAG_SECURE,
            PrivacyFrameGuard.evaluateFrame(PrivacyFrameGuard.FramePolicyInput(true, true))
        )
        assertEquals(
            PrivacyFrameGuard.FrameDecision.BLOCK_OFFLINE_POLICY,
            PrivacyFrameGuard.evaluateFrame(
                PrivacyFrameGuard.FramePolicyInput(
                    flagSecureActive = false,
                    targetIsOwnApp = false,
                    allowOutboundUpload = false,
                    isOutboundRequest = true
                )
            )
        )
        assertEquals(
            PrivacyFrameGuard.FrameDecision.BLOCK_SENSITIVE_FIELD,
            PrivacyFrameGuard.evaluateFrame(
                PrivacyFrameGuard.FramePolicyInput(
                    flagSecureActive = false,
                    targetIsOwnApp = false,
                    passwordFieldVisible = true
                )
            )
        )
        assertEquals(
            PrivacyFrameGuard.FrameDecision.ALLOW,
            PrivacyFrameGuard.evaluateFrame(PrivacyFrameGuard.FramePolicyInput(false, false))
        )

        // Rect union & +4dp padding
        val merged = PrivacyFrameGuard.FrameRedactorMath.unionAndPadRects(
            preRects = listOf(PrivacyFrameGuard.SensitiveRect(10, 20, 50, 40)),
            postRects = listOf(PrivacyFrameGuard.SensitiveRect(52, 22, 90, 42)),
            padPx = 8,
            maxWidth = 200,
            maxHeight = 200
        )
        assertEquals(1, merged.size)
        assertEquals(PrivacyFrameGuard.SensitiveRect(2, 12, 98, 50), merged[0])
        assertEquals(0xFFE4E9EF.toInt(), PrivacyFrameGuard.REDACT_COLOR_ARGB)

        // 32x32 strided luma/variance FLAG_SECURE check
        val darkFrame = IntArray(64 * 64) { 0xFF010101.toInt() }
        assertTrue(PrivacyFrameGuard.FlagSecureDetector.isLikelyBlankOrSecure(darkFrame, 64, 64))
        assertTrue(PrivacyFrameGuard.FlagSecureDetector.evaluateTwoSignal(-1, false, null, 64, 64))

        val texturedFrame = IntArray(64 * 64) { idx ->
            if (idx % 2 == 0) 0xFFFAFAFA.toInt() else 0xFF101010.toInt()
        }
        assertFalse(PrivacyFrameGuard.FlagSecureDetector.isLikelyBlankOrSecure(texturedFrame, 64, 64))

        // 64-entry SHA-256 Outbound Frame Stamp LRU
        val cache = PrivacyFrameGuard.OutboundFrameStampCache
        cache.clear()
        val rawUnstamped = "unstamped-frame".encodeToByteArray()
        assertFalse(cache.verifyOutboundFrame(rawUnstamped))

        val frame0 = "frame-0".encodeToByteArray()
        val hash0 = cache.stampOutboundFrame(frame0)
        assertEquals(64, hash0.length)
        assertTrue(cache.verifyOutboundFrame(frame0))

        for (i in 1..64) {
            cache.stampOutboundFrame("frame-$i".encodeToByteArray())
        }
        assertEquals(PrivacyFrameGuard.MAX_OUTBOUND_STAMPS, cache.size())
        assertFalse(cache.verifyOutboundFrame(frame0))
        assertTrue(cache.verifyOutboundFrame("frame-64".encodeToByteArray()))
        cache.clear()
    }

    @Test
    fun readinessDiagnostics_buildsScrubbedJsonWithoutOrgJson() {
        val secret = "tok_readiness_should_not_leak_999"
        val json = ReadinessDiagnostics.buildReadinessJson(
            ReadinessDiagnostics.ReadinessSnapshot(
                timestampMs = 1_735_000_000_000L,
                versionName = "7.6",
                versionCode = 44,
                apiLevel = 35,
                memoryTier = "NORMAL",
                memoryReason = "token=$secret",
                availableRamMb = 2400,
                totalRamMb = 6144,
                isLowMemory = false,
                thermalSevere = false,
                wifiConnected = true,
                devOptionsEnabled = true,
                batteryUnrestricted = true,
                accessibilityEnabled = true,
                daemonRunning = false,
                termuxBridgeActive = false,
                logScrubberSelfTestOk = true,
                privacyStampCacheSize = 2
            )
        )
        assertTrue(json.contains("\"schema\": \"ferrite.readiness.v1\""))
        assertTrue(json.contains("\"versionName\": \"7.6\""))
        assertTrue(json.contains("\"versionCode\": 44"))
        assertTrue(json.contains("\"logScrubberSelfTestOk\": true"))
        assertFalse(json.contains(secret))
        assertTrue(json.contains("[REDACTED]"))
    }
}
