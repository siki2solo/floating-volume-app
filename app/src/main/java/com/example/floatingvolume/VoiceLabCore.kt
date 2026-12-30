package com.example.floatingvolume

import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

enum class AsrModelFamily(val label: String) {
    WHISPER("whisper.cpp"),
    VOXNEXUS("VoxNexus"),
    VOSK("Vosk"),
    ZIPFORMER("Zipformer"),
    MOONSHINE("Moonshine"),
    INDIC("Indic"),
    SENSEVOICE("SenseVoice"),
    SYSTEM("System")
}

enum class AsrPackageType {
    SINGLE_FILE,
    ZIP_BUNDLE,
    MULTI_FILE_MANIFEST
}

enum class EngineKind(val label: String) {
    WHISPER_CPP("whisper.cpp"),
    VOSK("Vosk"),
    SHERPA_STREAMING("sherpa-onnx stream"),
    SHERPA_OFFLINE("sherpa-onnx offline"),
    ANDROID_STT("Android STT"),
    LOOPBACK("Loopback 18423")
}

data class AsrManifestFile(
    val relativePath: String,
    val url: String,
    val expectedBytes: Long = 0L,
    val sha256: String? = null
)

enum class AsrBackendKind {
    ANDROID_STT,
    NATIVE_IN_APP,
    LOOPBACK_WORKER
}

enum class AsrInstallState(val label: String) {
    NOT_INSTALLED("Not installed"),
    INCOMPLETE("Incomplete"),
    READY("Ready"),
    IMPORT_FIRST("Import first")
}

data class AsrModelPreset(
    val id: String,
    val title: String,
    val family: AsrModelFamily,
    val packageType: AsrPackageType,
    val engineKind: EngineKind,
    val sizeLabel: String,
    val estimatedRamMb: Int,
    val languages: List<String>,
    val downloadUrl: String?,
    val localEntryName: String,
    val requiredFiles: List<String>,
    val manifestFiles: List<AsrManifestFile> = emptyList(),
    val importFirst: Boolean,
    val nativeOnly: Boolean = true,
    val recommendedBackend: AsrBackendKind,
    val notes: String
)

data class AsrTranscribeRequest(
    val wavBytes: ByteArray,
    val modelPresetId: String,
    val languageCode: String = "auto",
    val timeoutMs: Int = 15_000
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AsrTranscribeRequest) return false
        return wavBytes.contentEquals(other.wavBytes) &&
            modelPresetId == other.modelPresetId &&
            languageCode == other.languageCode &&
            timeoutMs == other.timeoutMs
    }

    override fun hashCode(): Int {
        var result = wavBytes.contentHashCode()
        result = 31 * result + modelPresetId.hashCode()
        result = 31 * result + languageCode.hashCode()
        result = 31 * result + timeoutMs
        return result
    }
}

data class AsrTranscribeResult(
    val transcript: String,
    val latencyMs: Long,
    val rtf: Double,
    val backend: String,
    val error: String? = null,
    val isHallucination: Boolean = false,
    val hallucinationReasons: List<String> = emptyList()
)

/**
 * Single canonical Voice ASR backend interface shared across `full` and `core` flavors.
 * Do NOT duplicate this interface in flavor-specific NeuralVoiceFacade files.
 */
interface VoiceAsrBackend {
    val id: String
    val displayName: String
    val kind: AsrBackendKind
    fun isAvailable(): Boolean
    fun transcribe(request: AsrTranscribeRequest): AsrTranscribeResult
}

data class WavMetadata(
    val sampleRateHz: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataSizeBytes: Int,
    val durationMs: Long
)

data class VadTrimResult(
    val pcmBytes: ByteArray,
    val originalDurationMs: Long,
    val trimmedDurationMs: Long,
    val rmsDb: Double,
    val peakAmplitude: Int,
    val isMostlySilence: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VadTrimResult) return false
        return pcmBytes.contentEquals(other.pcmBytes) &&
            originalDurationMs == other.originalDurationMs &&
            trimmedDurationMs == other.trimmedDurationMs &&
            rmsDb == other.rmsDb &&
            peakAmplitude == other.peakAmplitude &&
            isMostlySilence == other.isMostlySilence
    }

    override fun hashCode(): Int {
        var result = pcmBytes.contentHashCode()
        result = 31 * result + originalDurationMs.hashCode()
        result = 31 * result + trimmedDurationMs.hashCode()
        result = 31 * result + rmsDb.hashCode()
        result = 31 * result + peakAmplitude
        result = 31 * result + isMostlySilence.hashCode()
        return result
    }
}

enum class DiffKind {
    SAME,
    REMOVED,
    ADDED
}

data class WordDiffToken(
    val word: String,
    val kind: DiffKind
)

data class FerriteVoiceCommand(
    val id: String,
    val label: String,
    val phrasesEn: List<String>,
    val phrasesDevanagari: List<String>,
    val phrasesHinglish: List<String>
)

data class CommandMatchResult(
    val commandId: String?,
    val label: String?,
    val matchedPhrase: String?,
    val languageHint: String?,
    val confidence: Double,
    val passed: Boolean
)

data class AsrBundleValidation(
    val state: AsrInstallState,
    val presentFiles: List<String>,
    val missingFiles: List<String>,
    val totalBytes: Long
)

object VoiceLabCore {
    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val BYTES_PER_SAMPLE = BITS_PER_SAMPLE / 8
    const val BYTES_PER_SECOND = SAMPLE_RATE_HZ * CHANNELS * BYTES_PER_SAMPLE
    const val WAV_HEADER_BYTES = 44
    const val MAX_DURATION_SEC = 30
    const val MAX_PCM_BYTES = BYTES_PER_SECOND * MAX_DURATION_SEC // 960,000 bytes
    const val MAX_WAV_BYTES = MAX_PCM_BYTES + WAV_HEADER_BYTES   // 960,044 bytes

    const val LOOPBACK_HOST = "127.0.0.1"
    const val LOOPBACK_PORT = 18423
    const val LOOPBACK_BASE_URL = "http://127.0.0.1:18423"
    const val LOOPBACK_TRANSCRIBE_URL = "http://127.0.0.1:18423/transcribe"

    /**
     * Relative path under `context.noBackupFilesDir`.
     * Inherits all 5 existing SecretBoundaryGuard / backup_rules.xml /
     * data_extraction_rules.xml exclusions for `broker_registry/`.
     */
    const val VOICE_ASR_TOKEN_REL_PATH = "broker_registry/voice_asr_token"

    /**
     * Shared external model directory relative to `Environment.getExternalStorageDirectory()`.
     * Never hardcode "/sdcard/..." in Android controllers.
     */
    const val SHARED_ASR_DIR_REL_PATH = "Ferrite/asr_models"

    const val MAX_ARCHIVE_ENTRY_BYTES = 1_024L * 1_024L * 1_024L // 1 GB safety cap
    const val MAX_ARCHIVE_FILES = 2_000

    private val ALLOWED_LOOPBACK_PATHS = setOf("", "/", "/transcribe", "/health")

    val CURATED_PRESETS: List<AsrModelPreset> = listOf(
        AsrModelPreset(
            id = "voxnexus-asr-en-24m-v1",
            title = "VoxNexus-ASR-en-24M-v1",
            family = AsrModelFamily.VOXNEXUS,
            packageType = AsrPackageType.SINGLE_FILE,
            engineKind = EngineKind.LOOPBACK,
            sizeLabel = "~24M params",
            estimatedRamMb = 120,
            languages = listOf("en"),
            downloadUrl = null,
            localEntryName = "VoxNexus-ASR-en-24M-v1.bin",
            requiredFiles = listOf("VoxNexus-ASR-en-24M-v1.bin"),
            importFirst = true,
            nativeOnly = false,
            recommendedBackend = AsrBackendKind.LOOPBACK_WORKER,
            notes = "Import-first local weights; run via external runner or import into Ferrite/asr_models."
        ),
        AsrModelPreset(
            id = "whisper-tiny-en-q5_1",
            title = "ggml-tiny.en-q5_1.bin",
            family = AsrModelFamily.WHISPER,
            packageType = AsrPackageType.SINGLE_FILE,
            engineKind = EngineKind.WHISPER_CPP,
            sizeLabel = "32 MB",
            estimatedRamMb = 140,
            languages = listOf("en"),
            downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en-q5_1.bin",
            localEntryName = "ggml-tiny.en-q5_1.bin",
            requiredFiles = listOf("ggml-tiny.en-q5_1.bin"),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Fastest English-only whisper.cpp quantized build running in-app on Full edition."
        ),
        AsrModelPreset(
            id = "whisper-tiny-q5_1",
            title = "ggml-tiny-q5_1.bin",
            family = AsrModelFamily.WHISPER,
            packageType = AsrPackageType.SINGLE_FILE,
            engineKind = EngineKind.WHISPER_CPP,
            sizeLabel = "32 MB",
            estimatedRamMb = 150,
            languages = listOf("auto", "en", "hi", "ta", "bn"),
            downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin",
            localEntryName = "ggml-tiny-q5_1.bin",
            requiredFiles = listOf("ggml-tiny-q5_1.bin"),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Tiny multilingual whisper.cpp build; force hi or en for short commands."
        ),
        AsrModelPreset(
            id = "whisper-base-q5_1",
            title = "ggml-base-q5_1.bin",
            family = AsrModelFamily.WHISPER,
            packageType = AsrPackageType.SINGLE_FILE,
            engineKind = EngineKind.WHISPER_CPP,
            sizeLabel = "60 MB",
            estimatedRamMb = 220,
            languages = listOf("auto", "en", "hi", "ta", "bn"),
            downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin",
            localEntryName = "ggml-base-q5_1.bin",
            requiredFiles = listOf("ggml-base-q5_1.bin"),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Higher accuracy than tiny for Hinglish/Hindi commands on 4-core phones."
        ),
        AsrModelPreset(
            id = "vosk-small-en-in-0.4",
            title = "vosk-model-small-en-in-0.4",
            family = AsrModelFamily.VOSK,
            packageType = AsrPackageType.ZIP_BUNDLE,
            engineKind = EngineKind.VOSK,
            sizeLabel = "36 MB",
            estimatedRamMb = 130,
            languages = listOf("en-IN", "en"),
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip",
            localEntryName = "vosk-model-small-en-in-0.4",
            requiredFiles = listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst"),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Indian-English Vosk ZIP bundle with real-time word-by-word streaming."
        ),
        AsrModelPreset(
            id = "vosk-small-en-us-0.15",
            title = "vosk-model-small-en-us-0.15",
            family = AsrModelFamily.VOSK,
            packageType = AsrPackageType.ZIP_BUNDLE,
            engineKind = EngineKind.VOSK,
            sizeLabel = "40 MB",
            estimatedRamMb = 135,
            languages = listOf("en-US", "en"),
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
            localEntryName = "vosk-model-small-en-us-0.15",
            requiredFiles = listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst"),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Lightweight US-English Vosk ZIP bundle for low-latency live typing."
        ),
        AsrModelPreset(
            id = "sherpa-zipformer-en-20m",
            title = "sherpa-onnx-streaming-zipformer-en-20M",
            family = AsrModelFamily.ZIPFORMER,
            packageType = AsrPackageType.MULTI_FILE_MANIFEST,
            engineKind = EngineKind.SHERPA_STREAMING,
            sizeLabel = "42 MB",
            estimatedRamMb = 160,
            languages = listOf("en"),
            downloadUrl = null,
            localEntryName = "sherpa-onnx-streaming-zipformer-en-20M",
            requiredFiles = listOf(
                "encoder-epoch-99-avg-1.int8.onnx",
                "decoder-epoch-99-avg-1.int8.onnx",
                "joiner-epoch-99-avg-1.int8.onnx",
                "tokens.txt"
            ),
            manifestFiles = listOf(
                AsrManifestFile(
                    "encoder-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/main/encoder-epoch-99-avg-1.int8.onnx",
                    expectedBytes = 25_000_000L
                ),
                AsrManifestFile(
                    "decoder-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/main/decoder-epoch-99-avg-1.int8.onnx",
                    expectedBytes = 1_400_000L
                ),
                AsrManifestFile(
                    "joiner-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/main/joiner-epoch-99-avg-1.int8.onnx",
                    expectedBytes = 350_000L
                ),
                AsrManifestFile(
                    "tokens.txt",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/main/tokens.txt",
                    expectedBytes = 6_000L
                )
            ),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Streaming Zipformer ONNX manifest; downloads individual files directly (no .tar.bz2)."
        ),
        AsrModelPreset(
            id = "moonshine-tiny-v2",
            title = "Moonshine Tiny v2 (int8)",
            family = AsrModelFamily.MOONSHINE,
            packageType = AsrPackageType.MULTI_FILE_MANIFEST,
            engineKind = EngineKind.SHERPA_OFFLINE,
            sizeLabel = "~30 MB",
            estimatedRamMb = 175,
            languages = listOf("en"),
            downloadUrl = null,
            localEntryName = "moonshine-tiny-en-int8",
            requiredFiles = listOf(
                "preprocess.onnx",
                "encode.int8.onnx",
                "uncached_decode.int8.onnx",
                "cached_decode.int8.onnx",
                "tokens.txt"
            ),
            manifestFiles = listOf(
                AsrManifestFile(
                    "preprocess.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8/resolve/main/preprocess.onnx",
                    expectedBytes = 180_000L
                ),
                AsrManifestFile(
                    "encode.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8/resolve/main/encode.int8.onnx",
                    expectedBytes = 8_000_000L
                ),
                AsrManifestFile(
                    "uncached_decode.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8/resolve/main/uncached_decode.int8.onnx",
                    expectedBytes = 10_000_000L
                ),
                AsrManifestFile(
                    "cached_decode.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8/resolve/main/cached_decode.int8.onnx",
                    expectedBytes = 10_000_000L
                ),
                AsrManifestFile(
                    "tokens.txt",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-tiny-en-int8/resolve/main/tokens.txt",
                    expectedBytes = 400_000L
                )
            ),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Short-utterance edge ASR via sherpa-onnx sliding window."
        ),
        AsrModelPreset(
            id = "shruti-indic",
            title = "Shruti Indic",
            family = AsrModelFamily.INDIC,
            packageType = AsrPackageType.ZIP_BUNDLE,
            engineKind = EngineKind.LOOPBACK,
            sizeLabel = "Variable",
            estimatedRamMb = 240,
            languages = listOf("hi", "en", "ta", "bn"),
            downloadUrl = null,
            localEntryName = "shruti-indic",
            requiredFiles = listOf("model.onnx", "tokens.txt"),
            importFirst = true,
            nativeOnly = false,
            recommendedBackend = AsrBackendKind.LOOPBACK_WORKER,
            notes = "Import-first Indic ASR bundle; supply local ZIP containing model.onnx + tokens.txt."
        ),
        AsrModelPreset(
            id = "zipformer-bilingual-zh-en",
            title = "zipformer-bilingual-zh-en",
            family = AsrModelFamily.ZIPFORMER,
            packageType = AsrPackageType.MULTI_FILE_MANIFEST,
            engineKind = EngineKind.SHERPA_STREAMING,
            sizeLabel = "~85 MB",
            estimatedRamMb = 210,
            languages = listOf("zh", "en"),
            downloadUrl = null,
            localEntryName = "zipformer-bilingual-zh-en",
            requiredFiles = listOf(
                "encoder-epoch-99-avg-1.int8.onnx",
                "decoder-epoch-99-avg-1.int8.onnx",
                "joiner-epoch-99-avg-1.int8.onnx",
                "tokens.txt"
            ),
            manifestFiles = listOf(
                AsrManifestFile(
                    "encoder-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/encoder-epoch-99-avg-1.int8.onnx",
                    expectedBytes = 75_000_000L
                ),
                AsrManifestFile(
                    "decoder-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/decoder-epoch-99-avg-1.int8.onnx",
                    expectedBytes = 2_000_000L
                ),
                AsrManifestFile(
                    "joiner-epoch-99-avg-1.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/joiner-epoch-99-avg-1.int8.onnx",
                    expectedBytes = 1_000_000L
                ),
                AsrManifestFile(
                    "tokens.txt",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/tokens.txt",
                    expectedBytes = 80_000L
                )
            ),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Bilingual Zipformer ONNX streaming manifest for mixed English/Chinese speech."
        ),
        AsrModelPreset(
            id = "sensevoice-small",
            title = "SenseVoice-small (int8)",
            family = AsrModelFamily.SENSEVOICE,
            packageType = AsrPackageType.MULTI_FILE_MANIFEST,
            engineKind = EngineKind.SHERPA_OFFLINE,
            sizeLabel = "~230 MB",
            estimatedRamMb = 360,
            languages = listOf("auto", "en", "zh", "ja", "ko", "yue"),
            downloadUrl = null,
            localEntryName = "sensevoice-small",
            requiredFiles = listOf("model.int8.onnx", "tokens.txt"),
            manifestFiles = listOf(
                AsrManifestFile(
                    "model.int8.onnx",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
                    expectedBytes = 228_000_000L
                ),
                AsrManifestFile(
                    "tokens.txt",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
                    expectedBytes = 320_000L
                )
            ),
            importFirst = false,
            nativeOnly = true,
            recommendedBackend = AsrBackendKind.NATIVE_IN_APP,
            notes = "Fast non-autoregressive ONNX manifest; keep RAM headroom above 512 MB."
        )
    )

    val FERRITE_COMMANDS: List<FerriteVoiceCommand> = listOf(
        FerriteVoiceCommand(
            id = "open_settings",
            label = "Open Settings",
            phrasesEn = listOf("open settings", "go to settings", "show settings", "settings"),
            phrasesDevanagari = listOf("सेटिंग्स खोलो", "सेटिंग खोलो", "सेटिंग्स दिखाओ", "सेटिंग्स ओपन करो", "सेटिंग"),
            phrasesHinglish = listOf("settings kholo", "setting kholo", "settings dikhao", "settings open karo")
        ),
        FerriteVoiceCommand(
            id = "volume_down",
            label = "Volume Down",
            phrasesEn = listOf("volume down", "lower volume", "decrease volume", "turn down volume", "quieter"),
            phrasesDevanagari = listOf("वॉल्यूम कम करो", "आवाज कम करो", "आवाज़ कम करो", "वॉल्यूम घटाओ", "साउंड कम करो"),
            phrasesHinglish = listOf("volume kam karo", "aawaz kam karo", "awaz kam karo", "volume ghatado", "sound kam karo")
        ),
        FerriteVoiceCommand(
            id = "volume_up",
            label = "Volume Up",
            phrasesEn = listOf("volume up", "raise volume", "increase volume", "turn up volume", "louder"),
            phrasesDevanagari = listOf("वॉल्यूम बढ़ाओ", "आवाज बढ़ाओ", "आवाज़ बढ़ाओ", "वॉल्यूम तेज करो", "साउंड बढ़ाओ"),
            phrasesHinglish = listOf("volume badhao", "aawaz badhao", "awaz badhao", "volume tez karo", "sound badhao")
        ),
        FerriteVoiceCommand(
            id = "mute",
            label = "Mute Audio",
            phrasesEn = listOf("mute", "mute audio", "mute volume", "silence audio", "turn off sound"),
            phrasesDevanagari = listOf("म्यूट करो", "म्यूट", "आवाज बंद करो", "आवाज़ बंद करो", "साउंड बंद करो"),
            phrasesHinglish = listOf("mute karo", "mute", "aawaz band karo", "awaz band karo", "sound band karo")
        ),
        FerriteVoiceCommand(
            id = "screenshot",
            label = "Take Screenshot",
            phrasesEn = listOf("screenshot", "take screenshot", "take a screenshot", "capture screen"),
            phrasesDevanagari = listOf("स्क्रीनशॉट लो", "स्क्रीनशॉट", "स्क्रीन कैप्चर करो", "स्क्रीन शॉट लो"),
            phrasesHinglish = listOf("screenshot lo", "screen shot lo", "screen capture karo", "screenshot")
        ),
        FerriteVoiceCommand(
            id = "extra_dim",
            label = "Extra Dim",
            phrasesEn = listOf("extra dim", "dim screen", "toggle extra dim", "lower brightness extra dim"),
            phrasesDevanagari = listOf("एक्स्ट्रा डिम", "स्क्रीन डिम करो", "एक्स्ट्रा डिम चालू करो", "रोशनी बहुत कम करो"),
            phrasesHinglish = listOf("extra dim", "screen dim karo", "extra dim chalu karo", "extra dim on")
        ),
        FerriteVoiceCommand(
            id = "gaming_mode",
            label = "Gaming Mode",
            phrasesEn = listOf("gaming mode", "enable gaming mode", "turn on gaming mode", "game mode"),
            phrasesDevanagari = listOf("गेमिंग मोड", "गेम मोड", "गेमिंग मोड चालू करो", "गेम मोड ऑन करो"),
            phrasesHinglish = listOf("gaming mode", "game mode", "gaming mode chalu karo", "gaming mode on")
        )
    )

    private val PHANTOM_TAG_REGEX = Regex(
        pattern = """(\[(blank_audio|music|applause|laughter|silence|noise|inaudible)\]|\((music|applause|silence|laughter)\)|♪+)""",
        option = RegexOption.IGNORE_CASE
    )

    private val QUIET_HALLUCINATIONS = listOf(
        "thank you for watching",
        "thanks for watching",
        "subscribe to my channel",
        "subtitles by",
        "amara org",
        "www ",
        "please subscribe"
    )

    fun findPreset(id: String?): AsrModelPreset? {
        if (id.isNullOrBlank()) return null
        return CURATED_PRESETS.firstOrNull { it.id == id }
    }

    /**
     * Wraps raw 16 kHz, 16-bit, mono PCM16 bytes in a canonical 44-byte RIFF/WAVE header.
     */
    fun buildWav16kMono(pcm16Bytes: ByteArray): ByteArray {
        require(pcm16Bytes.size <= MAX_PCM_BYTES) {
            "PCM clip exceeds ${MAX_DURATION_SEC}s cap (${pcm16Bytes.size} > $MAX_PCM_BYTES bytes)"
        }
        require(pcm16Bytes.size % BYTES_PER_SAMPLE == 0) {
            "PCM16 byte length must be even (${pcm16Bytes.size})"
        }
        val dataLen = pcm16Bytes.size
        val riffChunkSize = 36 + dataLen
        val out = ByteBuffer.allocate(WAV_HEADER_BYTES + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        out.put('R'.code.toByte())
        out.put('I'.code.toByte())
        out.put('F'.code.toByte())
        out.put('F'.code.toByte())
        out.putInt(riffChunkSize)
        out.put('W'.code.toByte())
        out.put('A'.code.toByte())
        out.put('V'.code.toByte())
        out.put('E'.code.toByte())
        out.put('f'.code.toByte())
        out.put('m'.code.toByte())
        out.put('t'.code.toByte())
        out.put(' '.code.toByte())
        out.putInt(16) // PCM subchunk size
        out.putShort(1.toShort()) // AudioFormat = PCM (1)
        out.putShort(CHANNELS.toShort())
        out.putInt(SAMPLE_RATE_HZ)
        out.putInt(BYTES_PER_SECOND)
        out.putShort((CHANNELS * BYTES_PER_SAMPLE).toShort()) // BlockAlign
        out.putShort(BITS_PER_SAMPLE.toShort())
        out.put('d'.code.toByte())
        out.put('a'.code.toByte())
        out.put('t'.code.toByte())
        out.put('a'.code.toByte())
        out.putInt(dataLen)
        out.put(pcm16Bytes)
        return out.array()
    }

    /**
     * Validates a 44-byte canonical 16 kHz / 16-bit / mono PCM16 WAV clip and enforces <= 30 s cap.
     */
    fun validateWav16kMono(wavBytes: ByteArray): WavMetadata {
        require(wavBytes.size >= WAV_HEADER_BYTES) {
            "WAV too short (${wavBytes.size} bytes < $WAV_HEADER_BYTES)"
        }
        require(wavBytes.size <= MAX_WAV_BYTES) {
            "WAV exceeds ${MAX_DURATION_SEC}s cap (${wavBytes.size} > $MAX_WAV_BYTES bytes)"
        }
        val buf = ByteBuffer.wrap(wavBytes, 0, WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val riff = String(wavBytes, 0, 4, Charsets.US_ASCII)
        val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
        val fmt = String(wavBytes, 12, 4, Charsets.US_ASCII)
        val dataTag = String(wavBytes, 36, 4, Charsets.US_ASCII)
        require(riff == "RIFF" && wave == "WAVE" && fmt == "fmt ") {
            "Invalid RIFF/WAVE header"
        }
        val fmtSize = buf.getInt(16)
        val audioFormat = buf.getShort(20).toInt()
        val channels = buf.getShort(22).toInt()
        val sampleRate = buf.getInt(24)
        val bitsPerSample = buf.getShort(34).toInt()
        require(fmtSize == 16 && audioFormat == 1) {
            "Only canonical uncompressed PCM16 WAV is supported"
        }
        require(sampleRate == SAMPLE_RATE_HZ && channels == CHANNELS && bitsPerSample == BITS_PER_SAMPLE) {
            "Expected 16kHz mono PCM16, got ${sampleRate}Hz ${channels}ch ${bitsPerSample}-bit"
        }
        require(dataTag == "data") {
            "Expected data chunk at offset 36"
        }
        val dataSize = buf.getInt(40)
        require(dataSize >= 0 && dataSize <= MAX_PCM_BYTES) {
            "WAV data size out of range: $dataSize"
        }
        require(dataSize % BYTES_PER_SAMPLE == 0) {
            "WAV data size is not aligned to 16-bit samples: $dataSize"
        }
        require(WAV_HEADER_BYTES + dataSize <= wavBytes.size) {
            "WAV payload truncated: expected $dataSize bytes"
        }
        val durationMs = (dataSize.toLong() * 1000L) / BYTES_PER_SECOND.toLong()
        return WavMetadata(
            sampleRateHz = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            dataSizeBytes = dataSize,
            durationMs = durationMs
        )
    }

    /**
     * Validates and strips the 44-byte WAV header, returning raw 16 kHz mono PCM16 bytes.
     */
    fun stripWavHeader(wavBytes: ByteArray): ByteArray {
        val meta = validateWav16kMono(wavBytes)
        return wavBytes.copyOfRange(WAV_HEADER_BYTES, WAV_HEADER_BYTES + meta.dataSizeBytes)
    }

    /**
     * Returns (rmsDb, peakAmplitude) for little-endian PCM16 samples.
     */
    fun computeRmsAndPeak(pcm16Bytes: ByteArray): Pair<Double, Int> {
        val sampleCount = pcm16Bytes.size / BYTES_PER_SAMPLE
        if (sampleCount <= 0) return -96.0 to 0
        var sumSq = 0.0
        var peak = 0
        val buf = ByteBuffer.wrap(pcm16Bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val s = buf.getShort(i * 2).toInt()
            val a = abs(s)
            if (a > peak) peak = a
            val norm = s / 32768.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / sampleCount.toDouble())
        val db = if (rms <= 1e-6) -96.0 else (20.0 * log10(rms)).coerceIn(-96.0, 0.0)
        return db to peak
    }

    /**
     * Frame-energy VAD silence trimmer with configurable lead/trail padding.
     */
    fun trimSilenceVad(
        pcm16Bytes: ByteArray,
        thresholdDb: Double = -42.0,
        frameMs: Int = 20,
        padFrames: Int = 4
    ): VadTrimResult {
        val originalDurationMs = (pcm16Bytes.size.toLong() * 1000L) / BYTES_PER_SECOND.toLong()
        val (overallDb, peak) = computeRmsAndPeak(pcm16Bytes)
        val frameSamples = ((SAMPLE_RATE_HZ * frameMs) / 1000).coerceAtLeast(1)
        val frameBytes = frameSamples * BYTES_PER_SAMPLE
        val totalFrames = pcm16Bytes.size / frameBytes
        if (totalFrames <= 0) {
            return VadTrimResult(
                pcmBytes = ByteArray(0),
                originalDurationMs = originalDurationMs,
                trimmedDurationMs = 0L,
                rmsDb = overallDb,
                peakAmplitude = peak,
                isMostlySilence = true
            )
        }
        var firstActive = -1
        var lastActive = -1
        var activeFrames = 0
        for (f in 0 until totalFrames) {
            val start = f * frameBytes
            val slice = pcm16Bytes.copyOfRange(start, start + frameBytes)
            val (frameDb, _) = computeRmsAndPeak(slice)
            if (frameDb >= thresholdDb) {
                if (firstActive == -1) firstActive = f
                lastActive = f
                activeFrames++
            }
        }
        if (firstActive == -1 || lastActive == -1) {
            return VadTrimResult(
                pcmBytes = ByteArray(0),
                originalDurationMs = originalDurationMs,
                trimmedDurationMs = 0L,
                rmsDb = overallDb,
                peakAmplitude = peak,
                isMostlySilence = true
            )
        }
        val trimStartByte = ((firstActive - padFrames).coerceAtLeast(0)) * frameBytes
        val trimEndByte = ((lastActive + padFrames + 1).coerceAtMost(totalFrames)) * frameBytes
        val trimmed = pcm16Bytes.copyOfRange(trimStartByte, trimEndByte)
        val trimmedDurationMs = (trimmed.size.toLong() * 1000L) / BYTES_PER_SECOND.toLong()
        val mostlySilence = activeFrames == 0 || (activeFrames.toDouble() / totalFrames.toDouble()) < 0.03
        return VadTrimResult(
            pcmBytes = trimmed,
            originalDurationMs = originalDurationMs,
            trimmedDurationMs = trimmedDurationMs,
            rmsDb = overallDb,
            peakAmplitude = peak,
            isMostlySilence = mostlySilence
        )
    }

    /**
     * Real-Time Factor = inferenceMs / audioDurationMs. Lower is faster (< 1.0 = faster than real time).
     */
    fun computeRtf(latencyMs: Long, audioDurationMs: Long): Double {
        if (audioDurationMs <= 0L || latencyMs < 0L) return 0.0
        return latencyMs.toDouble() / audioDurationMs.toDouble()
    }

    fun formatRtf(rtf: Double): String = String.format(Locale.US, "%.2fx", rtf)

    fun formatDurationSec(durationMs: Long): String =
        String.format(Locale.US, "%.1fs", durationMs.coerceAtLeast(0L) / 1000.0)

    /**
     * Flags common on-device ASR hallucinations: phantom tags, empty noise hits,
     * repetition loops, and classic Whisper silence phantoms.
     */
    fun detectHallucinations(
        transcript: String,
        audioDurationMs: Long,
        isMostlySilence: Boolean = false
    ): List<String> {
        val reasons = mutableListOf<String>()
        val raw = transcript.trim()
        if (PHANTOM_TAG_REGEX.containsMatchIn(raw)) {
            reasons.add("phantom_tag")
        }
        val normalized = normalizeText(raw)
        if (normalized.isEmpty()) {
            if (!isMostlySilence && audioDurationMs >= 300L) {
                reasons.add("empty_voiced_output")
            } else if (raw.isNotEmpty() && reasons.isEmpty()) {
                reasons.add("non_speech_noise")
            }
            return reasons
        }
        if (isMostlySilence && QUIET_HALLUCINATIONS.any { normalized.contains(it) }) {
            reasons.add("silence_phantom_phrase")
        }
        val tokens = normalized.split(' ').filter { it.isNotEmpty() }
        // Single-token repetition loop (>= 3 consecutive identical words)
        var streak = 1
        for (i in 1 until tokens.size) {
            if (tokens[i] == tokens[i - 1]) {
                streak++
                if (streak >= 3) {
                    reasons.add("repetition_loop")
                    break
                }
            } else {
                streak = 1
            }
        }
        // Short n-gram loop (2..4 word phrase repeated >= 3 times consecutively)
        if (!reasons.contains("repetition_loop")) {
            outer@ for (n in 2..4) {
                if (tokens.size < n * 3) continue
                for (i in 0..(tokens.size - n * 3)) {
                    val a = tokens.subList(i, i + n)
                    val b = tokens.subList(i + n, i + 2 * n)
                    val c = tokens.subList(i + 2 * n, i + 3 * n)
                    if (a == b && b == c) {
                        reasons.add("ngram_repetition_loop")
                        break@outer
                    }
                }
            }
        }
        return reasons
    }

    /**
     * Pure-Kotlin LCS word-level diff for comparing Model A vs Model B transcripts.
     */
    fun diffWords(reference: String, hypothesis: String): List<WordDiffToken> {
        val a = normalizeText(reference).split(' ').filter { it.isNotEmpty() }
        val b = normalizeText(hypothesis).split(' ').filter { it.isNotEmpty() }
        if (a.isEmpty() && b.isEmpty()) return emptyList()
        if (a.isEmpty()) return b.map { WordDiffToken(it, DiffKind.ADDED) }
        if (b.isEmpty()) return a.map { WordDiffToken(it, DiffKind.REMOVED) }

        val m = a.size
        val n = b.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (a[i] == b[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        val result = mutableListOf<WordDiffToken>()
        var i = 0
        var j = 0
        while (i < m && j < n) {
            when {
                a[i] == b[j] -> {
                    result.add(WordDiffToken(a[i], DiffKind.SAME))
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    result.add(WordDiffToken(a[i], DiffKind.REMOVED))
                    i++
                }
                else -> {
                    result.add(WordDiffToken(b[j], DiffKind.ADDED))
                    j++
                }
            }
        }
        while (i < m) result.add(WordDiffToken(a[i++], DiffKind.REMOVED))
        while (j < n) result.add(WordDiffToken(b[j++], DiffKind.ADDED))
        return result
    }

    /**
     * Unicode NFC normalization + lowercase + punctuation folding.
     * Preserves Devanagari block (U+0900..U+097F), combining marks needed for Hindi matras,
     * ASCII letters/digits, and spaces.
     */
    fun normalizeText(raw: String): String {
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        val sb = StringBuilder(nfc.length)
        for (ch in nfc) {
            val isDevanagari = ch in '\u0900'..'\u097F'
            val isAsciiAlnum = ch in 'a'..'z' || ch in '0'..'9'
            when {
                isAsciiAlnum || isDevanagari -> sb.append(ch)
                ch.isLetterOrDigit() && ch.code < 128 -> sb.append(ch)
                else -> sb.append(' ')
            }
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    /**
     * Scores a transcript against Ferrite's English + Devanagari Hindi + Romanized Hinglish commands.
     */
    fun scoreCommand(transcript: String, expectedCommandId: String? = null): CommandMatchResult {
        val norm = normalizeText(transcript)
        if (norm.isEmpty()) {
            return CommandMatchResult(null, null, null, null, 0.0, false)
        }
        val inputTokens = norm.split(' ').filter { it.isNotEmpty() }.toSet()
        var best: CommandMatchResult = CommandMatchResult(null, null, null, null, 0.0, false)

        val candidates = if (expectedCommandId != null) {
            FERRITE_COMMANDS.filter { it.id == expectedCommandId }
        } else {
            FERRITE_COMMANDS
        }

        for (cmd in candidates) {
            val buckets = listOf(
                "en" to cmd.phrasesEn,
                "hi-Deva" to cmd.phrasesDevanagari,
                "hi-Latn" to cmd.phrasesHinglish
            )
            for ((lang, phrases) in buckets) {
                for (rawPhrase in phrases) {
                    val pNorm = normalizeText(rawPhrase)
                    if (pNorm.isEmpty()) continue
                    val score = when {
                        norm == pNorm -> 1.0
                        norm.contains(pNorm) -> 0.92
                        else -> {
                            val pTokens = pNorm.split(' ').filter { it.isNotEmpty() }.toSet()
                            if (pTokens.isEmpty()) {
                                0.0
                            } else {
                                val overlap = pTokens.count { it in inputTokens }
                                val recall = overlap.toDouble() / pTokens.size.toDouble()
                                if (recall >= 0.6) recall * 0.85 else 0.0
                            }
                        }
                    }
                    if (score > best.confidence) {
                        best = CommandMatchResult(
                            commandId = cmd.id,
                            label = cmd.label,
                            matchedPhrase = rawPhrase,
                            languageHint = lang,
                            confidence = score,
                            passed = score >= 0.6
                        )
                    }
                }
            }
        }
        return best
    }

    /**
     * Pure-JVM validation for SINGLE_FILE, ZIP_BUNDLE, and MULTI_FILE_MANIFEST presets.
     * Keys in [relativeFileSizes] are forward-slash relative paths inside the preset's
     * target file or bundle directory (e.g. "am/final.mdl" or "ggml-tiny-q5_1.bin").
     */
    fun validatePresetInstall(
        preset: AsrModelPreset,
        relativeFileSizes: Map<String, Long>
    ): AsrBundleValidation {
        if (preset.packageType == AsrPackageType.MULTI_FILE_MANIFEST && preset.manifestFiles.isNotEmpty()) {
            return validateManifestInstall(preset, relativeFileSizes)
        }
        val cleanMap = relativeFileSizes.entries.associate { (k, v) ->
            k.replace('\\', '/').trimStart('/') to v
        }
        val present = mutableListOf<String>()
        val missing = mutableListOf<String>()
        var totalBytes = 0L
        for (req in preset.requiredFiles) {
            val reqNorm = req.replace('\\', '/').trimStart('/')
            val sz = cleanMap[reqNorm]
            if (sz != null && sz > 0L) {
                present.add(reqNorm)
                totalBytes += sz
            } else {
                missing.add(reqNorm)
            }
        }
        if (present.isEmpty()) {
            return AsrBundleValidation(
                state = if (preset.importFirst) AsrInstallState.IMPORT_FIRST else AsrInstallState.NOT_INSTALLED,
                presentFiles = emptyList(),
                missingFiles = missing,
                totalBytes = 0L
            )
        }
        val state = if (missing.isEmpty()) AsrInstallState.READY else AsrInstallState.INCOMPLETE
        return AsrBundleValidation(
            state = state,
            presentFiles = present,
            missingFiles = missing,
            totalBytes = totalBytes
        )
    }

    /**
     * Pure-JVM manifest validation ensuring every declared AsrManifestFile exists with size > 0.
     */
    fun validateManifestInstall(
        preset: AsrModelPreset,
        relativeFileSizes: Map<String, Long>
    ): AsrBundleValidation {
        val cleanMap = relativeFileSizes.entries.associate { (k, v) ->
            k.replace('\\', '/').trimStart('/') to v
        }
        val required = if (preset.manifestFiles.isNotEmpty()) {
            preset.manifestFiles.map { it.relativePath }
        } else {
            preset.requiredFiles
        }
        val present = mutableListOf<String>()
        val missing = mutableListOf<String>()
        var totalBytes = 0L
        for (req in required) {
            val reqNorm = req.replace('\\', '/').trimStart('/')
            val sz = cleanMap[reqNorm]
            if (sz != null && sz > 0L) {
                present.add(reqNorm)
                totalBytes += sz
            } else {
                missing.add(reqNorm)
            }
        }
        if (present.isEmpty()) {
            return AsrBundleValidation(
                state = if (preset.importFirst) AsrInstallState.IMPORT_FIRST else AsrInstallState.NOT_INSTALLED,
                presentFiles = emptyList(),
                missingFiles = missing,
                totalBytes = 0L
            )
        }
        val state = if (missing.isEmpty()) AsrInstallState.READY else AsrInstallState.INCOMPLETE
        return AsrBundleValidation(
            state = state,
            presentFiles = present,
            missingFiles = missing,
            totalBytes = totalBytes
        )
    }

    /**
     * Scans a preset's location inside [baseDir] using canonical prefix checks.
     */
    fun validatePresetDirectory(preset: AsrModelPreset, baseDir: File): AsrBundleValidation {
        val baseCanonical = runCatching { baseDir.canonicalPath }.getOrNull()
            ?: return validatePresetInstall(preset, emptyMap())
        val target = File(baseDir, preset.localEntryName)
        if (!isSafeZipEntryPath(baseCanonical, preset.localEntryName)) {
            return validatePresetInstall(preset, emptyMap())
        }
        val sizes = linkedMapOf<String, Long>()
        when (preset.packageType) {
            AsrPackageType.SINGLE_FILE -> {
                if (target.isFile && target.length() > 0L) {
                    sizes[preset.localEntryName] = target.length()
                }
            }
            AsrPackageType.ZIP_BUNDLE, AsrPackageType.MULTI_FILE_MANIFEST -> {
                if (target.isDirectory) {
                    val rootCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return validatePresetInstall(preset, emptyMap())
                    val filesToCheck = if (preset.packageType == AsrPackageType.MULTI_FILE_MANIFEST && preset.manifestFiles.isNotEmpty()) {
                        preset.manifestFiles.map { it.relativePath }
                    } else {
                        preset.requiredFiles
                    }
                    for (req in filesToCheck) {
                        if (!isSafeZipEntryPath(rootCanonical, req)) continue
                        val f = File(target, req)
                        if (f.isFile && f.length() > 0L) {
                            sizes[req] = f.length()
                        }
                    }
                }
            }
        }
        return validatePresetInstall(preset, sizes)
    }

    /**
     * Strict ZIP-slip guard validating that [entryName] resolves strictly inside [baseDirCanonical].
     * Rejects null bytes, empty paths, backslashes traversal, drive letters, leading slashes, and sibling prefixes.
     */
    fun isSafeZipEntryPath(baseDirCanonical: String, entryName: String): Boolean {
        if (entryName.isBlank() || entryName.indexOf('\u0000') >= 0) return false
        val normalizedEntry = entryName.replace('\\', '/')
        if (normalizedEntry.startsWith("/")) return false
        if (Regex("^[A-Za-z]:").containsMatchIn(normalizedEntry)) return false
        val segments = normalizedEntry.split('/')
        if (segments.any { it == ".." }) return false
        return runCatching {
            val baseFile = File(baseDirCanonical).canonicalFile
            val candidate = File(baseFile, normalizedEntry).canonicalFile
            val basePath = baseFile.path
            val candPath = candidate.path
            val sep = File.separator
            candPath != basePath && candPath.startsWith(if (basePath.endsWith(sep)) basePath else basePath + sep)
        }.getOrDefault(false)
    }

    /**
     * Strict SSRF validator for the outbound Termux Voice ASR loopback worker.
     * Allows ONLY plain HTTP targeting literal `127.0.0.1:18423` with no userinfo,
     * no IPv6/hostname aliases, no query/fragment injection, and no path traversal.
     */
    fun validateLoopbackEndpoint(urlString: String): Boolean {
        val trimmed = urlString.trim()
        if (trimmed.isEmpty() || trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) != "http") return false
        if (uri.rawUserInfo != null) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        if (uri.host != LOOPBACK_HOST) return false
        if (uri.port != LOOPBACK_PORT) return false
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.contains("..") || rawPath.contains("%2e", ignoreCase = true) || rawPath.contains("\\")) return false
        return rawPath in ALLOWED_LOOPBACK_PATHS
    }

    /**
     * POSIX single-quoting helper neutralizing shell metacharacters, command substitution, and null bytes.
     */
    fun shellSingleQuote(value: String): String {
        val cleaned = value.replace("\u0000", "")
        return "'" + cleaned.replace("'", "'\\''") + "'"
    }

    /**
     * Generates a copyable Termux setup & loopback worker script targeting `127.0.0.1:18423`.
     * Never embeds real Bearer tokens or secrets.
     */
    fun buildTermuxSetupScript(
        modelPresetId: String,
        languageCode: String = "auto",
        tokenPlaceholder: String = "<PASTE_TOKEN_FROM_FERRITE>",
        modelDirDisplay: String = "${'$'}HOME/storage/shared/Ferrite/asr_models"
    ): String {
        val preset = findPreset(modelPresetId) ?: CURATED_PRESETS.first { it.id == "whisper-tiny-q5_1" }
        val qPreset = shellSingleQuote(preset.id)
        val qEntry = shellSingleQuote(preset.localEntryName)
        val qLang = shellSingleQuote(languageCode.ifBlank { "auto" })
        val qToken = shellSingleQuote(tokenPlaceholder)
        val qUrl = if (preset.downloadUrl != null) shellSingleQuote(preset.downloadUrl) else ""
        val modelDirLine = if (modelDirDisplay.startsWith("${'$'}HOME/")) {
            val suffix = modelDirDisplay.removePrefix("${'$'}HOME/")
            "MODEL_DIR=\"${'$'}HOME\"/" + shellSingleQuote(suffix)
        } else {
            "MODEL_DIR=" + shellSingleQuote(modelDirDisplay)
        }
        val downloadBlock = if (preset.downloadUrl != null) {
            "curl -fL -o \"${'$'}MODEL_DIR\"/$qEntry $qUrl"
        } else {
            "# Import-first / bundle preset: place $qEntry inside \"${'$'}MODEL_DIR\""
        }
        return """#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

# FERRITE Voice-Only ASR Loopback Worker (127.0.0.1:18423)
# Never shares Ferrite's inbound ADB port 18422.
$modelDirLine
PRESET_ID=$qPreset
LANG_CODE=$qLang
ASR_TOKEN=$qToken

termux-setup-storage || true
pkg update -y && pkg install -y git cmake clang python curl
mkdir -p "${'$'}MODEL_DIR"

if [ ! -d "${'$'}HOME/whisper.cpp" ]; then
  git clone --depth 1 https://github.com/ggml-org/whisper.cpp "${'$'}HOME/whisper.cpp"
  cmake -S "${'$'}HOME/whisper.cpp" -B "${'$'}HOME/whisper.cpp/build"
  cmake --build "${'$'}HOME/whisper.cpp/build" -j4 --config Release
fi

$downloadBlock

cat <<'PYEOF' > "${'$'}HOME/ferrite_asr_worker.py"
import hmac, json, os, subprocess, tempfile, time
from http.server import BaseHTTPRequestHandler, HTTPServer

TOKEN = os.environ.get("FERRITE_ASR_TOKEN", "")
MODEL_DIR = os.environ.get("FERRITE_ASR_MODEL_DIR", "")
WHISPER_BIN = os.path.expanduser("~/whisper.cpp/build/bin/whisper-cli")
MAX_BYTES = 1024 * 1024

class Handler(BaseHTTPRequestHandler):
    def _send(self, code, payload):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            self._send(200, {"ok": True, "port": 18423})
        else:
            self._send(404, {"error": "not_found"})

    def do_POST(self):
        if self.path != "/transcribe":
            self._send(404, {"error": "not_found"})
            return
        auth = self.headers.get("Authorization", "")
        expected = "Bearer " + TOKEN
        if not TOKEN or not hmac.compare_digest(auth, expected):
            self._send(401, {"error": "unauthorized"})
            return
        length = int(self.headers.get("Content-Length", "0"))
        if length <= 44 or length > MAX_BYTES:
            self._send(413, {"error": "invalid_wav_size"})
            return
        wav = self.rfile.read(length)
        lang = os.path.basename(self.headers.get("X-Ferrite-Lang", "auto")) or "auto"
        entry = os.path.basename(self.headers.get("X-Ferrite-Model-File", "ggml-tiny-q5_1.bin"))
        model_path = os.path.join(MODEL_DIR, entry)
        if not os.path.isfile(model_path):
            self._send(404, {"error": "model_missing"})
            return
        with tempfile.NamedTemporaryFile(suffix=".wav", delete=True) as tmp:
            tmp.write(wav)
            tmp.flush()
            t0 = time.monotonic()
            proc = subprocess.run(
                [WHISPER_BIN, "-m", model_path, "-f", tmp.name, "-l", lang, "-t", "4", "-nt"],
                capture_output=True, text=True, timeout=30
            )
            dt = int((time.monotonic() - t0) * 1000)
            if proc.returncode != 0:
                self._send(500, {"transcript": "", "latencyMs": dt, "rtf": 0.0, "backend": "whisper.cpp", "error": "runner_failed"})
                return
            self._send(200, {"transcript": proc.stdout.strip(), "latencyMs": dt, "rtf": 0.0, "backend": "whisper.cpp", "error": None})

    def log_message(self, format, *args):
        pass

if __name__ == "__main__":
    HTTPServer(("127.0.0.1", 18423), Handler).serve_forever()
PYEOF

echo "Starting FERRITE ASR worker for ${'$'}PRESET_ID (lang=${'$'}LANG_CODE) on 127.0.0.1:18423"
FERRITE_ASR_TOKEN="${'$'}ASR_TOKEN" FERRITE_ASR_MODEL_DIR="${'$'}MODEL_DIR" python "${'$'}HOME/ferrite_asr_worker.py"
"""
    }
}
