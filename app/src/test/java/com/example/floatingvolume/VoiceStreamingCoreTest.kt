package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Zero-Robolectric pure-JVM JUnit 4 suite for SharedMicFanOutCore, RollingWindowSlicer,
 * PrefixStabilizer, manifest/ZIP bundle validation, dual-engine RAM/thermal admission,
 * and API 33+ STT routing fallback.
 */
class VoiceStreamingCoreTest {

    @Test
    fun boundedRingQueueDropsOldestAndCountsDrops() {
        val q = RingFrameQueue(capacityFrames = 3)
        q.push(shortArrayOf(1))
        q.push(shortArrayOf(2))
        q.push(shortArrayOf(3))
        assertEquals(0L, q.droppedFrames)
        assertEquals(3, q.size)

        q.push(shortArrayOf(4))
        q.push(shortArrayOf(5))
        assertEquals(2L, q.droppedFrames)
        assertEquals(3, q.size)

        val drained = q.drainAll()
        assertEquals(3, drained.size)
        assertEquals(3.toShort(), drained[0][0])
        assertEquals(4.toShort(), drained[1][0])
        assertEquals(5.toShort(), drained[2][0])
        assertEquals(0, q.size)

        q.resetCounters()
        assertEquals(0L, q.droppedFrames)
    }

    @Test
    fun rollingWindowSlicerPreservesOverlapAndPrefixStabilizerLocksAgreedWords() {
        val slicer = RollingWindowSlicer(sampleRateHz = 16_000, windowMs = 3_000, overlapMs = 500)
        assertEquals(48_000, slicer.windowSamples)
        assertEquals(8_000, slicer.overlapSamples)
        assertEquals(40_000, slicer.stepSamples)

        val halfStep = ShortArray(20_000) { 100 }
        assertNull(slicer.appendAndTakeWindow(halfStep))

        val secondHalf = ShortArray(20_000) { 200 }
        val win1 = slicer.appendAndTakeWindow(secondHalf)
        assertNotNull(win1)
        assertEquals(40_000, win1!!.size)
        assertEquals(100.toShort(), win1[0])
        assertEquals(200.toShort(), win1[39_999])

        // Next full step rolls window up to 48,000 samples keeping 8,000 overlap
        val third = ShortArray(40_000) { 300 }
        val win2 = slicer.appendAndTakeWindow(third)
        assertNotNull(win2)
        assertEquals(48_000, win2!!.size)
        assertEquals(200.toShort(), win2[0])
        assertEquals(300.toShort(), win2[47_999])

        // Prefix stabilizer commits agreed prefix while keeping live tail mutable
        val step1 = PrefixStabilizer.stabilize(
            committed = "",
            previousHypothesis = "turn volume down now",
            currentHypothesis = "turn volume down please"
        )
        assertEquals("turn volume down", step1.committedPrefix)
        assertEquals("please", step1.liveTail)
        assertEquals("turn volume down please", step1.displayText)

        val step2 = PrefixStabilizer.stabilize(
            committed = step1.committedPrefix,
            previousHypothesis = "turn volume down please",
            currentHypothesis = "volume down please boss"
        )
        assertTrue(step2.displayText.startsWith("turn volume down"))
        assertTrue(step2.displayText.contains("boss"))
    }

    @Test
    fun manifestAndZipBundleValidation() {
        val zipformer = VoiceLabCore.findPreset("sherpa-zipformer-en-20m")!!
        assertEquals(AsrPackageType.MULTI_FILE_MANIFEST, zipformer.packageType)
        assertTrue(zipformer.manifestFiles.size >= 4)

        val partial = VoiceLabCore.validateManifestInstall(
            zipformer,
            mapOf(zipformer.manifestFiles.first().relativePath to 1_024L)
        )
        assertEquals(AsrInstallState.INCOMPLETE, partial.state)
        assertTrue(partial.missingFiles.isNotEmpty())

        val allPresent = zipformer.manifestFiles.associate { it.relativePath to 2_048L }
        val complete = VoiceLabCore.validateManifestInstall(zipformer, allPresent)
        assertEquals(AsrInstallState.READY, complete.state)
        assertTrue(complete.missingFiles.isEmpty())

        val vosk = VoiceLabCore.findPreset("vosk-small-en-in-0.4")!!
        assertEquals(AsrPackageType.ZIP_BUNDLE, vosk.packageType)
        val voskReady = VoiceLabCore.validatePresetInstall(
            vosk,
            mapOf(
                "am/final.mdl" to 5_000L,
                "conf/model.conf" to 500L,
                "graph/HCLr.fst" to 9_000L
            )
        )
        assertEquals(AsrInstallState.READY, voskReady.state)
    }

    @Test
    fun dualEngineAdmissionChecksRamThermalAndScalesThreads() {
        val okSingle = SharedMicFanOutCore.evaluateDualEngineAdmission(
            availRamMb = 1_200,
            ramAMb = 150,
            ramBMb = 220,
            thermalStatus = 0,
            isDualMode = false
        )
        assertTrue(okSingle.allowed)
        assertFalse(okSingle.shouldThrottle)
        assertEquals(4, okSingle.whisperThreads)
        assertEquals(2, okSingle.sherpaThreads)

        val okDual = SharedMicFanOutCore.evaluateDualEngineAdmission(
            availRamMb = 1_400,
            ramAMb = 150,
            ramBMb = 220,
            thermalStatus = 1,
            isDualMode = true
        )
        assertTrue(okDual.allowed)
        assertEquals(2, okDual.whisperThreads)
        assertEquals(1, okDual.sherpaThreads)

        val blockedLowRam = SharedMicFanOutCore.evaluateDualEngineAdmission(
            availRamMb = 700,
            ramAMb = 220,
            ramBMb = 360,
            thermalStatus = 0,
            isDualMode = true
        )
        assertFalse(blockedLowRam.allowed)
        assertTrue(blockedLowRam.shouldThrottle)
        assertTrue(blockedLowRam.reason.contains("RAM"))

        val thermalSevere = SharedMicFanOutCore.evaluateDualEngineAdmission(
            availRamMb = 2_000,
            ramAMb = 150,
            ramBMb = 220,
            thermalStatus = SharedMicFanOutCore.THERMAL_STATUS_SEVERE,
            isDualMode = true
        )
        assertTrue(thermalSevere.shouldThrottle)
        assertEquals(2, thermalSevere.whisperThreads)
        assertEquals(1, thermalSevere.sherpaThreads)
    }

    @Test
    fun sttRoutingUsesPfdPipeOnApi33PlusAndFallsBackBelowOrOnReject() {
        assertEquals(SttRoutingMode.PFD_PIPE_SHARED, SharedMicFanOutCore.decideSttRouting(33, oemPipeRejected = false))
        assertEquals(SttRoutingMode.PFD_PIPE_SHARED, SharedMicFanOutCore.decideSttRouting(35, oemPipeRejected = false))
        assertEquals(SttRoutingMode.SEQUENTIAL_BUFFERED, SharedMicFanOutCore.decideSttRouting(32, oemPipeRejected = false))
        assertEquals(SttRoutingMode.SEQUENTIAL_BUFFERED, SharedMicFanOutCore.decideSttRouting(34, oemPipeRejected = true))
    }

    @Test
    fun pcm16RoundTripMatchesSamples() {
        val src = shortArrayOf(0, 1234, -1234, 32767, -32768, 42)
        val bytes = SharedMicFanOutCore.shortsToPcm16Bytes(src)
        val decoded = SharedMicFanOutCore.pcm16BytesToShorts(bytes)
        assertTrue(src.contentEquals(decoded))
    }
}
