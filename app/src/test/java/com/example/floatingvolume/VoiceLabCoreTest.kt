package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class VoiceLabCoreTest {

    private fun makeSinePcm16(durationMs: Int, amplitude: Int = 12_000, freqHz: Double = 440.0): ByteArray {
        val sampleCount = (VoiceLabCore.SAMPLE_RATE_HZ * durationMs) / 1000
        val buf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val v = (sin(2.0 * PI * freqHz * i / VoiceLabCore.SAMPLE_RATE_HZ) * amplitude).toInt()
            buf.putShort(v.toShort())
        }
        return buf.array()
    }

    @Test
    fun wavHeaderRoundTripAndStrip() {
        val pcm = makeSinePcm16(500)
        val wav = VoiceLabCore.buildWav16kMono(pcm)
        assertEquals(VoiceLabCore.WAV_HEADER_BYTES + pcm.size, wav.size)

        val meta = VoiceLabCore.validateWav16kMono(wav)
        assertEquals(16_000, meta.sampleRateHz)
        assertEquals(1, meta.channels)
        assertEquals(16, meta.bitsPerSample)
        assertEquals(pcm.size, meta.dataSizeBytes)
        assertEquals(500L, meta.durationMs)

        val stripped = VoiceLabCore.stripWavHeader(wav)
        assertTrue(pcm.contentEquals(stripped))
    }

    @Test(expected = IllegalArgumentException::class)
    fun wavRejectsOverThirtySeconds() {
        val oversized = ByteArray(VoiceLabCore.MAX_PCM_BYTES + 2)
        VoiceLabCore.buildWav16kMono(oversized)
    }

    @Test(expected = IllegalArgumentException::class)
    fun wavValidatorRejectsCorruptHeader() {
        val bad = ByteArray(64)
        VoiceLabCore.validateWav16kMono(bad)
    }

    @Test
    fun rmsAndVadTrimSilence() {
        val leadSilence = ByteArray((VoiceLabCore.BYTES_PER_SECOND * 0.4).toInt())
        val tone = makeSinePcm16(400, amplitude = 16_000)
        val trailSilence = ByteArray((VoiceLabCore.BYTES_PER_SECOND * 0.4).toInt())
        val combined = leadSilence + tone + trailSilence

        val trimmed = VoiceLabCore.trimSilenceVad(combined, thresholdDb = -40.0, frameMs = 20, padFrames = 2)
        assertFalse(trimmed.isMostlySilence)
        assertTrue(trimmed.trimmedDurationMs < trimmed.originalDurationMs)
        assertTrue(trimmed.trimmedDurationMs >= 380L)
        assertTrue(trimmed.peakAmplitude > 10_000)

        val pureSilence = VoiceLabCore.trimSilenceVad(ByteArray(VoiceLabCore.BYTES_PER_SECOND / 2))
        assertTrue(pureSilence.isMostlySilence)
        assertEquals(0L, pureSilence.trimmedDurationMs)
    }

    @Test
    fun rtfAndHallucinationDetection() {
        assertEquals(0.5, VoiceLabCore.computeRtf(500L, 1_000L), 0.001)
        assertEquals(0.0, VoiceLabCore.computeRtf(500L, 0L), 0.001)

        val rep = VoiceLabCore.detectHallucinations("mute mute mute mute", 1_000L)
        assertTrue(rep.contains("repetition_loop"))

        val ngram = VoiceLabCore.detectHallucinations("open settings open settings open settings", 2_000L)
        assertTrue(ngram.contains("ngram_repetition_loop"))

        val blank = VoiceLabCore.detectHallucinations("[BLANK_AUDIO]", 1_200L)
        assertTrue(blank.contains("phantom_tag"))

        val music = VoiceLabCore.detectHallucinations("(music) ♪♪", 1_500L)
        assertTrue(music.contains("phantom_tag"))

        val emptyVoiced = VoiceLabCore.detectHallucinations("   ", 1_000L, isMostlySilence = false)
        assertTrue(emptyVoiced.contains("empty_voiced_output"))

        val phantomQuiet = VoiceLabCore.detectHallucinations("Thank you for watching!", 1_000L, isMostlySilence = true)
        assertTrue(phantomQuiet.contains("silence_phantom_phrase"))

        val clean = VoiceLabCore.detectHallucinations("volume down", 800L, isMostlySilence = false)
        assertTrue(clean.isEmpty())
    }

    @Test
    fun wordDiffIdenticalAndEdits() {
        val same = VoiceLabCore.diffWords("open settings now", "open settings now")
        assertTrue(same.all { it.kind == DiffKind.SAME })
        assertEquals(3, same.size)

        val diff = VoiceLabCore.diffWords("turn volume down", "volume up")
        assertTrue(diff.any { it.word == "turn" && it.kind == DiffKind.REMOVED })
        assertTrue(diff.any { it.word == "volume" && it.kind == DiffKind.SAME })
        assertTrue(diff.any { it.word == "down" && it.kind == DiffKind.REMOVED })
        assertTrue(diff.any { it.word == "up" && it.kind == DiffKind.ADDED })
    }

    @Test
    fun bilingualCommandScoringCoversEnDevanagariAndHinglish() {
        val en = VoiceLabCore.scoreCommand("Please take a screenshot!")
        assertTrue(en.passed)
        assertEquals("screenshot", en.commandId)

        val hiDeva = VoiceLabCore.scoreCommand("आवाज़ कम करो")
        assertTrue(hiDeva.passed)
        assertEquals("volume_down", hiDeva.commandId)

        val hiDevaSettings = VoiceLabCore.scoreCommand("सेटिंग्स खोलो।")
        assertTrue(hiDevaSettings.passed)
        assertEquals("open_settings", hiDevaSettings.commandId)

        val hinglish = VoiceLabCore.scoreCommand("Volume badhao")
        assertTrue(hinglish.passed)
        assertEquals("volume_up", hinglish.commandId)

        val mute = VoiceLabCore.scoreCommand("aawaz band karo")
        assertTrue(mute.passed)
        assertEquals("mute", mute.commandId)

        val extraDim = VoiceLabCore.scoreCommand("extra dim chalu karo")
        assertTrue(extraDim.passed)
        assertEquals("extra_dim", extraDim.commandId)

        val gaming = VoiceLabCore.scoreCommand("गेमिंग मोड चालू करो")
        assertTrue(gaming.passed)
        assertEquals("gaming_mode", gaming.commandId)

        val none = VoiceLabCore.scoreCommand("weather in tokyo tomorrow")
        assertFalse(none.passed)
        assertNull(none.commandId)
    }

    @Test
    fun presetCatalogAndBundleValidation() {
        val vox = VoiceLabCore.findPreset("voxnexus-asr-en-24m-v1")!!
        assertTrue(vox.importFirst)
        assertEquals(AsrPackageType.SINGLE_FILE, vox.packageType)
        assertEquals(
            AsrInstallState.IMPORT_FIRST,
            VoiceLabCore.validatePresetInstall(vox, emptyMap()).state
        )

        val shruti = VoiceLabCore.findPreset("shruti-indic")!!
        assertTrue(shruti.importFirst)
        assertEquals(AsrPackageType.BUNDLE_ARCHIVE, shruti.packageType)

        val vosk = VoiceLabCore.findPreset("vosk-small-en-in-0.4")!!
        assertEquals(AsrPackageType.BUNDLE_ARCHIVE, vosk.packageType)
        val partial = VoiceLabCore.validatePresetInstall(vosk, mapOf("am/final.mdl" to 10_000L))
        assertEquals(AsrInstallState.INCOMPLETE, partial.state)
        assertEquals(2, partial.missingFiles.size)

        val ready = VoiceLabCore.validatePresetInstall(
            vosk,
            mapOf(
                "am/final.mdl" to 10_000L,
                "conf/model.conf" to 400L,
                "graph/HCLr.fst" to 20_000L
            )
        )
        assertEquals(AsrInstallState.READY, ready.state)
        assertEquals(30_400L, ready.totalBytes)

        val whisper = VoiceLabCore.findPreset("whisper-tiny-q5_1")!!
        assertEquals(
            AsrInstallState.READY,
            VoiceLabCore.validatePresetInstall(whisper, mapOf("ggml-tiny-q5_1.bin" to 32_000_000L)).state
        )
    }

    @Test
    fun zipSlipAndLoopbackSsrfRejection() {
        val base = File(System.getProperty("java.io.tmpdir"), "ferrite_asr_base").canonicalPath
        assertTrue(VoiceLabCore.isSafeZipEntryPath(base, "am/final.mdl"))
        assertFalse(VoiceLabCore.isSafeZipEntryPath(base, "../evil.bin"))
        assertFalse(VoiceLabCore.isSafeZipEntryPath(base, "am/../../evil.bin"))
        assertFalse(VoiceLabCore.isSafeZipEntryPath(base, "/etc/passwd"))
        assertFalse(VoiceLabCore.isSafeZipEntryPath(base, "C:\\windows\\win.ini"))
        assertFalse(VoiceLabCore.isSafeZipEntryPath(base, "good\u0000bad.bin"))

        assertTrue(VoiceLabCore.validateLoopbackEndpoint("http://127.0.0.1:18423/transcribe"))
        assertTrue(VoiceLabCore.validateLoopbackEndpoint("http://127.0.0.1:18423/health"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://127.0.0.1:18422/transcribe"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://localhost:18423/transcribe"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://0.0.0.0:18423/transcribe"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://[::1]:18423/transcribe"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://192.168.1.10:18423/transcribe"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("https://127.0.0.1:18423/transcribe"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://user@127.0.0.1:18423/transcribe"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://127.0.0.1:18423/transcribe/../admin"))
        assertFalse(VoiceLabCore.validateLoopbackEndpoint("http://127.0.0.1:18423/transcribe?x=1"))
    }

    @Test
    fun shellSingleQuotingAndTokenPathConvention() {
        assertEquals("broker_registry/voice_asr_token", VoiceLabCore.VOICE_ASR_TOKEN_REL_PATH)
        assertEquals("Ferrite/asr_models", VoiceLabCore.SHARED_ASR_DIR_REL_PATH)

        val evil = "a'b; ${'$'}(id) `whoami`\u0000"
        val quoted = VoiceLabCore.shellSingleQuote(evil)
        assertEquals("'a'\\''b; ${'$'}(id) `whoami`'", quoted)
        assertFalse(quoted.contains('\u0000'))

        val script = VoiceLabCore.buildTermuxSetupScript(
            modelPresetId = "whisper-tiny-q5_1",
            languageCode = "hi'; rm -rf / #"
        )
        assertTrue(script.contains("127.0.0.1:18423"))
        assertTrue(script.contains("<PASTE_TOKEN_FROM_FERRITE>"))
        assertTrue(script.contains("LANG_CODE='hi'\\''; rm -rf / #'"))
    }
}
