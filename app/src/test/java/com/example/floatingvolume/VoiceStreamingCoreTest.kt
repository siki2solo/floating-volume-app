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
 * API 33+ STT routing fallback, BCP-47 mapping, STT error decoding, all-zero PCM detection,
 * download CDN allowlist, and session generation filtering.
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

    @Test
    fun bcp47LanguageMapperAndSttErrorDecoderCoverAllCodes() {
        assertNull(SharedMicFanOutCore.mapToBcp47Language("auto"))
        assertNull(SharedMicFanOutCore.mapToBcp47Language(""))
        assertEquals("en-US", SharedMicFanOutCore.mapToBcp47Language("en"))
        assertEquals("hi-IN", SharedMicFanOutCore.mapToBcp47Language("HI"))
        assertEquals("ta-IN", SharedMicFanOutCore.mapToBcp47Language("ta"))
        assertEquals("bn-IN", SharedMicFanOutCore.mapToBcp47Language("bn"))
        assertEquals("fr-FR", SharedMicFanOutCore.mapToBcp47Language("fr-FR"))

        for (code in 1..13) {
            val msg = SharedMicFanOutCore.describeSpeechRecognizerError(code)
            assertTrue("Missing code $code in '$msg'", msg.contains(code.toString()))
        }
        assertTrue(SharedMicFanOutCore.isOfflineRetryableSttError(2))
        assertTrue(SharedMicFanOutCore.isOfflineRetryableSttError(12))
        assertTrue(SharedMicFanOutCore.isOfflineRetryableSttError(13))
        assertFalse(SharedMicFanOutCore.isOfflineRetryableSttError(6))
        assertFalse(SharedMicFanOutCore.isOfflineRetryableSttError(9))
    }

    @Test
    fun exactAllZeroPcmDetectorIgnoresQuietRoomNoise() {
        assertTrue(SharedMicFanOutCore.isAllZeroPcm16(ShortArray(320) { 0 }))
        assertFalse(SharedMicFanOutCore.isAllZeroPcm16(ShortArray(0)))

        val quietNoise = ShortArray(320) { 0 }
        quietNoise[150] = 1
        assertFalse(SharedMicFanOutCore.isAllZeroPcm16(quietNoise))

        val zeroBytes = ByteArray(640) { 0 }
        assertTrue(SharedMicFanOutCore.isAllZeroPcm16(zeroBytes, zeroBytes.size))
        val nonZeroBytes = ByteArray(640) { 0 }
        nonZeroBytes[639] = 1
        assertFalse(SharedMicFanOutCore.isAllZeroPcm16(nonZeroBytes, nonZeroBytes.size))
        // Trailing odd byte beyond PCM16 sample boundary is ignored
        val oddTrailing = ByteArray(5) { if (it == 4) 7 else 0 }
        assertTrue(SharedMicFanOutCore.isAllZeroPcm16(oddTrailing, oddTrailing.size))
    }

    @Test
    fun downloadAllowlistAndChunkedProgressFormatting() {
        assertTrue(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin"))
        assertTrue(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://cas-bridge.xethub.hf.co/file.bin"))
        assertTrue(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://cdn-lfs-us-1.huggingface.co/repos/abc"))
        assertTrue(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://github.com/k2-fsa/sherpa-onnx/releases/download/v1/model.zip"))
        assertTrue(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123"))
        assertTrue(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"))
        assertFalse(SharedMicFanOutCore.isAllowedAsrDownloadUrl("http://huggingface.co/model.bin"))
        assertFalse(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://evil.example.com/model.bin"))
        assertFalse(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://user:pass@huggingface.co/model.bin"))
        assertFalse(SharedMicFanOutCore.isAllowedAsrDownloadUrl("https://huggingface.co.evil.com/model.bin"))
        assertTrue(
            SharedMicFanOutCore.isAllowedAsrDownloadUrl(
                "https://models.my-host.org/custom.bin",
                extraAllowedHosts = setOf("models.my-host.org")
            )
        )

        assertEquals("50% (2.5 MB/s)", SharedMicFanOutCore.formatDownloadProgressText(50L * 1024L * 1024L, 100L * 1024L * 1024L, 2.5))
        assertEquals("3.0 MB (1.2 MB/s)", SharedMicFanOutCore.formatDownloadProgressText(3L * 1024L * 1024L, 0L, 1.2))
        assertEquals("1.5 MB", SharedMicFanOutCore.formatDownloadProgressText((1.5 * 1024.0 * 1024.0).toLong(), -1L, 0.0))
    }

    @Test
    fun sessionGenerationCounterFiltersStaleCallbacks() {
        assertFalse(SharedMicFanOutCore.isCurrentGeneration(0L, 0L))
        assertTrue(SharedMicFanOutCore.isCurrentGeneration(3L, 3L))
        assertFalse(SharedMicFanOutCore.isCurrentGeneration(2L, 3L))
        assertFalse(SharedMicFanOutCore.isCurrentGeneration(4L, 3L))
    }

    @Test
    fun freeSpacePrecheckEnforcesHeadroomForSingleAndZipBundles() {
        val mb = 1024L * 1024L
        // 100 MB single file -> needs 125 + 150 = 275 MB
        val singleFail = SharedMicFanOutCore.hasEnoughFreeSpace(200L * mb, 100L * mb, isZipBundle = false)
        assertFalse(singleFail.allowed)
        assertTrue(singleFail.message.contains("275 MB"))
        assertTrue(SharedMicFanOutCore.hasEnoughFreeSpace(275L * mb, 100L * mb, isZipBundle = false).allowed)

        // 100 MB zip bundle -> needs 225 + 150 = 375 MB
        val zipFail = SharedMicFanOutCore.hasEnoughFreeSpace(300L * mb, 100L * mb, isZipBundle = true)
        assertFalse(zipFail.allowed)
        assertTrue(zipFail.message.contains("375 MB"))
        assertTrue(SharedMicFanOutCore.hasEnoughFreeSpace(375L * mb, 100L * mb, isZipBundle = true).allowed)

        // Unknown size -> 200 MB minimum floor
        assertFalse(SharedMicFanOutCore.hasEnoughFreeSpace(150L * mb, 0L, isZipBundle = false).allowed)
        assertTrue(SharedMicFanOutCore.hasEnoughFreeSpace(200L * mb, 0L, isZipBundle = false).allowed)

        assertEquals("Retry (Resume from 12.5 MB)", SharedMicFanOutCore.formatRetryFromPartLabel((12.5 * mb).toLong()))
        assertEquals("Retry", SharedMicFanOutCore.formatRetryFromPartLabel(0L))
    }

    @Test
    fun clipRetentionKeepsLastFiveAndProtectsActiveClip() {
        val clips = (1..7).map { i ->
            SharedMicFanOutCore.ClipEntry("/cache/clip_$i.wav", i * 1_000L)
        }
        val toDelete = SharedMicFanOutCore.selectClipsToDelete(clips, maxKeep = 5, activePath = null)
        assertEquals(listOf("/cache/clip_2.wav", "/cache/clip_1.wav"), toDelete)

        // Protecting oldest active clip forces eviction of oldest non-active clips instead
        val protectedDelete = SharedMicFanOutCore.selectClipsToDelete(clips, maxKeep = 5, activePath = "/cache/clip_1.wav")
        assertFalse(protectedDelete.contains("/cache/clip_1.wav"))
        assertEquals(2, protectedDelete.size)
        assertEquals(listOf("/cache/clip_3.wav", "/cache/clip_2.wav"), protectedDelete)

        assertTrue(SharedMicFanOutCore.selectClipsToDelete(clips.take(5), maxKeep = 5).isEmpty())
    }

    @Test
    fun whisperSampleCapClampsNegativeZeroAndOversizedBuffers() {
        assertEquals(0, SharedMicFanOutCore.clampWhisperSampleCount(-100))
        assertEquals(0, SharedMicFanOutCore.clampWhisperSampleCount(0))
        assertEquals(48_000, SharedMicFanOutCore.clampWhisperSampleCount(48_000))
        assertEquals(960_000, SharedMicFanOutCore.clampWhisperSampleCount(960_000))
        assertEquals(960_000, SharedMicFanOutCore.clampWhisperSampleCount(2_000_000))
    }
}
