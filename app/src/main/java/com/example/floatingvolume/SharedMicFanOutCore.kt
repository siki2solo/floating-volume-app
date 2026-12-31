package com.example.floatingvolume

import java.util.ArrayDeque
import kotlin.math.min

/**
 * Audio routing strategy for Android built-in SpeechRecognizer during Dual Compare.
 */
enum class SttRoutingMode {
    PFD_PIPE_SHARED,
    SEQUENTIAL_BUFFERED
}

/**
 * Admission decision for loading/running one or two on-device ASR engines simultaneously.
 */
data class DualEngineAdmissionResult(
    val allowed: Boolean,
    val shouldThrottle: Boolean,
    val reason: String,
    val whisperThreads: Int,
    val sherpaThreads: Int
)

/**
 * Pure-JVM bounded ring-frame queue with drop-oldest backpressure and dropped-frame accounting.
 * Used per consumer pane in Dual Compare so a slow engine never stalls AudioRecord capture
 * or starves the faster sibling window.
 */
class RingFrameQueue(val capacityFrames: Int) {
    init {
        require(capacityFrames > 0) { "capacityFrames must be > 0" }
    }

    private val lock = Any()
    private val queue = ArrayDeque<ShortArray>(capacityFrames)
    private var dropped = 0L

    val droppedFrames: Long
        get() = synchronized(lock) { dropped }

    val size: Int
        get() = synchronized(lock) { queue.size }

    fun push(frame: ShortArray) {
        val copy = frame.copyOf()
        synchronized(lock) {
            if (queue.size >= capacityFrames) {
                queue.pollFirst()
                dropped++
            }
            queue.addLast(copy)
        }
    }

    fun poll(): ShortArray? = synchronized(lock) { queue.pollFirst() }

    fun drainAll(): List<ShortArray> = synchronized(lock) {
        if (queue.isEmpty()) return emptyList()
        val out = ArrayList<ShortArray>(queue.size)
        while (queue.isNotEmpty()) {
            out.add(queue.removeFirst())
        }
        out
    }

    fun clear() {
        synchronized(lock) {
            queue.clear()
        }
    }

    fun resetCounters() {
        synchronized(lock) {
            queue.clear()
            dropped = 0L
        }
    }
}

/**
 * Fixed-rate PCM16 sliding-window slicer for non-streaming models (whisper.cpp, Moonshine, SenseVoice).
 * Keeps a rolling ring buffer up to [windowSamples] and emits a window every [stepSamples]
 * while preserving [overlapSamples] of audio context so words straddling chunk boundaries stay intact.
 */
class RollingWindowSlicer(
    val sampleRateHz: Int = VoiceLabCore.SAMPLE_RATE_HZ,
    val windowMs: Int = 3_000,
    val overlapMs: Int = 500
) {
    init {
        require(sampleRateHz > 0) { "sampleRateHz must be > 0" }
        require(windowMs in 2_000..5_000) { "windowMs should stay in 2000..5000 ms" }
        require(overlapMs in 0 until windowMs) { "overlapMs must be in 0 until windowMs" }
    }

    val windowSamples: Int = (sampleRateHz * windowMs) / 1000
    val overlapSamples: Int = (sampleRateHz * overlapMs) / 1000
    val stepSamples: Int = (windowSamples - overlapSamples).coerceAtLeast(1)

    private var ring = ShortArray(0)
    private var samplesSinceEmit = 0

    /**
     * Appends incoming PCM16 mono samples and returns a ready snapshot whenever [stepSamples]
     * new samples have arrived (capped at [windowSamples]). Returns null otherwise.
     */
    fun appendAndTakeWindow(samples: ShortArray): ShortArray? {
        if (samples.isEmpty()) return null
        val combined = ShortArray(ring.size + samples.size)
        System.arraycopy(ring, 0, combined, 0, ring.size)
        System.arraycopy(samples, 0, combined, ring.size, samples.size)
        ring = if (combined.size > windowSamples) {
            combined.copyOfRange(combined.size - windowSamples, combined.size)
        } else {
            combined
        }
        samplesSinceEmit += samples.size
        if (samplesSinceEmit >= stepSamples && ring.size >= stepSamples) {
            samplesSinceEmit = 0
            return ring.copyOf()
        }
        return null
    }

    fun snapshotCurrent(): ShortArray = ring.copyOf()

    fun reset() {
        ring = ShortArray(0)
        samplesSinceEmit = 0
    }
}

/**
 * Longest-common-prefix stabilizer for rolling-window transcripts so previously agreed words
 * stay locked in the live text window while only the trailing unstable hypothesis updates.
 */
object PrefixStabilizer {
    data class StabilizedText(
        val committedPrefix: String,
        val liveTail: String,
        val displayText: String
    )

    fun stabilize(
        committed: String,
        previousHypothesis: String,
        currentHypothesis: String
    ): StabilizedText {
        val prevWords = tokenize(previousHypothesis)
        val currWords = tokenize(currentHypothesis)
        val commonCount = longestCommonPrefixWordCount(prevWords, currWords)
        val committedWords = tokenize(committed).toMutableList()

        if (commonCount > 0) {
            val newStable = currWords.subList(0, commonCount)
            val overlap = suffixPrefixWordOverlap(committedWords, newStable)
            for (i in overlap until newStable.size) {
                committedWords.add(newStable[i])
            }
        }

        val tailWords = if (commonCount < currWords.size) {
            currWords.subList(commonCount, currWords.size)
        } else {
            emptyList()
        }
        val cleanTail = dropLeadingOverlap(committedWords, tailWords)
        val committedStr = committedWords.joinToString(" ")
        val tailStr = cleanTail.joinToString(" ")
        val display = listOf(committedStr, tailStr).filter { it.isNotEmpty() }.joinToString(" ")
        return StabilizedText(
            committedPrefix = committedStr,
            liveTail = tailStr,
            displayText = display
        )
    }

    fun longestCommonPrefixWordCount(a: List<String>, b: List<String>): Int {
        val limit = min(a.size, b.size)
        var i = 0
        while (i < limit && a[i].equals(b[i], ignoreCase = true)) {
            i++
        }
        return i
    }

    private fun suffixPrefixWordOverlap(existing: List<String>, incoming: List<String>): Int {
        val maxCheck = min(existing.size, incoming.size)
        for (len in maxCheck downTo 1) {
            var matched = true
            for (k in 0 until len) {
                if (!existing[existing.size - len + k].equals(incoming[k], ignoreCase = true)) {
                    matched = false
                    break
                }
            }
            if (matched) return len
        }
        return 0
    }

    private fun dropLeadingOverlap(committed: List<String>, tail: List<String>): List<String> {
        val overlap = suffixPrefixWordOverlap(committed, tail)
        return if (overlap > 0 && overlap <= tail.size) tail.subList(overlap, tail.size) else tail
    }

    private fun tokenize(raw: String): List<String> =
        raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
}

/**
 * Shared PCM16 mic fan-out policy & resource admission helpers.
 */
object SharedMicFanOutCore {
    const val CHUNK_DURATION_MS = 200
    const val CHUNK_SAMPLES = (VoiceLabCore.SAMPLE_RATE_HZ * CHUNK_DURATION_MS) / 1000 // 3,200 samples
    const val CHUNK_BYTES = CHUNK_SAMPLES * VoiceLabCore.BYTES_PER_SAMPLE              // 6,400 bytes
    const val DEFAULT_QUEUE_CAPACITY_FRAMES = 40                                        // ~8 s buffer
    const val REQUIRED_HEADROOM_MB = 512
    const val THERMAL_STATUS_SEVERE = 3
    const val WHISPER_SINGLE_THREADS = 4
    const val WHISPER_DUAL_THREADS = 2
    const val SHERPA_SINGLE_THREADS = 2
    const val SHERPA_DUAL_THREADS = 1

    /**
     * Converts little-endian PCM16 bytes into signed 16-bit samples.
     */
    fun pcm16BytesToShorts(bytes: ByteArray, lengthBytes: Int = bytes.size): ShortArray {
        val sampleCount = (lengthBytes.coerceIn(0, bytes.size)) / 2
        val out = ShortArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort()
        }
        return out
    }

    /**
     * Converts signed 16-bit samples back into little-endian PCM16 bytes.
     */
    fun shortsToPcm16Bytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Evaluates RAM headroom + thermal status before loading one or two native ASR engines.
     * Scales thread counts automatically when running two native engines side-by-side.
     */
    fun evaluateDualEngineAdmission(
        availRamMb: Int,
        ramAMb: Int,
        ramBMb: Int,
        thermalStatus: Int,
        isDualMode: Boolean
    ): DualEngineAdmissionResult {
        val neededMb = ramAMb.coerceAtLeast(0) + (if (isDualMode) ramBMb.coerceAtLeast(0) else 0) + REQUIRED_HEADROOM_MB
        val thermalHigh = thermalStatus >= THERMAL_STATUS_SEVERE
        val whisperThreads = if (isDualMode || thermalHigh) WHISPER_DUAL_THREADS else WHISPER_SINGLE_THREADS
        val sherpaThreads = if (isDualMode || thermalHigh) SHERPA_DUAL_THREADS else SHERPA_SINGLE_THREADS

        if (thermalHigh) {
            return DualEngineAdmissionResult(
                allowed = !isDualMode || (availRamMb <= 0 || availRamMb >= neededMb),
                shouldThrottle = true,
                reason = "Device thermal status severe ($thermalStatus); throttling native ASR threads to $whisperThreads/$sherpaThreads",
                whisperThreads = whisperThreads,
                sherpaThreads = sherpaThreads
            )
        }
        if (availRamMb > 0 && availRamMb < neededMb) {
            return DualEngineAdmissionResult(
                allowed = false,
                shouldThrottle = true,
                reason = "Low RAM headroom: ${availRamMb} MB free, need ${neededMb} MB (${neededMb - REQUIRED_HEADROOM_MB} MB engines + ${REQUIRED_HEADROOM_MB} MB buffer)",
                whisperThreads = whisperThreads,
                sherpaThreads = sherpaThreads
            )
        }
        return DualEngineAdmissionResult(
            allowed = true,
            shouldThrottle = false,
            reason = if (isDualMode) {
                "Dual-engine admission OK (${availRamMb} MB free, threads $whisperThreads/$sherpaThreads)"
            } else {
                "Single-engine admission OK (${availRamMb} MB free, threads $whisperThreads/$sherpaThreads)"
            },
            whisperThreads = whisperThreads,
            sherpaThreads = sherpaThreads
        )
    }

    /**
     * Decides whether Android built-in SpeechRecognizer can share the single AudioRecord
     * stream via API 33+ PFD pipe or must fall back to sequential comparison on the buffered clip.
     */
    fun decideSttRouting(sdkInt: Int, oemPipeRejected: Boolean): SttRoutingMode {
        return if (sdkInt >= 33 && !oemPipeRejected) {
            SttRoutingMode.PFD_PIPE_SHARED
        } else {
            SttRoutingMode.SEQUENTIAL_BUFFERED
        }
    }

    /**
     * Maps Voice Lab short language chips to BCP-47 tags expected by Android SpeechRecognizer.
     * Returns null for "auto" so the caller omits EXTRA_LANGUAGE and lets the recognizer auto-detect.
     */
    fun mapToBcp47Language(code: String?): String? {
        val norm = code?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        return when (norm) {
            "", "auto" -> null
            "en" -> "en-US"
            "hi" -> "hi-IN"
            "ta" -> "ta-IN"
            "bn" -> "bn-IN"
            else -> if (norm.contains('-')) code?.trim() else norm
        }
    }

    /**
     * Decodes all standard Android SpeechRecognizer error codes (1..13) into concise inline messages.
     */
    fun describeSpeechRecognizerError(errorCode: Int): String = when (errorCode) {
        1 -> "Network timeout (code 1)"
        2 -> "Network error (code 2) — check connection or offline pack"
        3 -> "Audio recording error (code 3)"
        4 -> "Recognizer server error (code 4)"
        5 -> "Recognizer client error (code 5)"
        6 -> "No speech heard — try speaking closer (code 6)"
        7 -> "No speech match — try again (code 7)"
        8 -> "Recognizer busy — wait a moment (code 8)"
        9 -> "Mic permission denied (code 9)"
        10 -> "Too many requests (code 10)"
        11 -> "Recognizer server disconnected (code 11)"
        12 -> "Language not supported (code 12) — install language pack or try auto"
        13 -> "Language pack unavailable offline (code 13) — retrying online"
        else -> "Speech recognizer error (code $errorCode)"
    }

    /**
     * True for SpeechRecognizer errors where retrying once without EXTRA_PREFER_OFFLINE may succeed.
     */
    fun isOfflineRetryableSttError(errorCode: Int): Boolean =
        errorCode == 2 || errorCode == 12 || errorCode == 13

    /**
     * Returns true ONLY when every single PCM16 sample in the slice is exact zero.
     * Quiet-room audio (even +/-1 LSB noise) returns false so we never false-warn users.
     */
    fun isAllZeroPcm16(samples: ShortArray, count: Int = samples.size): Boolean {
        val len = count.coerceIn(0, samples.size)
        if (len == 0) return false
        for (i in 0 until len) {
            if (samples[i] != 0.toShort()) return false
        }
        return true
    }

    /**
     * Byte-array overload checking whether every little-endian PCM16 sample is exact zero.
     */
    fun isAllZeroPcm16(bytes: ByteArray, lengthBytes: Int = bytes.size): Boolean {
        val usable = (lengthBytes.coerceIn(0, bytes.size)) and 1.inv()
        if (usable <= 0) return false
        for (i in 0 until usable) {
            if (bytes[i] != 0.toByte()) return false
        }
        return true
    }

    private val OFFICIAL_DOWNLOAD_EXACT_HOSTS = setOf(
        "huggingface.co",
        "hf.co",
        "github.com",
        "alphacephei.com"
    )

    private val OFFICIAL_DOWNLOAD_SUFFIXES = listOf(
        ".hf.co",
        ".huggingface.co",
        ".github.com",
        ".githubusercontent.com",
        ".alphacephei.com"
    )

    /**
     * Validates HTTPS-only ASR model download & redirect URLs against the official CDN allowlist
     * (plus optional explicit BYOM host(s) for importFirst presets).
     */
    fun isAllowedAsrDownloadUrl(rawUrl: String?, extraAllowedHosts: Set<String> = emptySet()): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 }) return false
        val uri = try {
            java.net.URI(trimmed)
        } catch (_: Throwable) {
            return false
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (!uri.rawUserInfo.isNullOrEmpty()) return false
        val host = uri.host?.lowercase(java.util.Locale.US)?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false
        if (host in OFFICIAL_DOWNLOAD_EXACT_HOSTS) return true
        if (OFFICIAL_DOWNLOAD_SUFFIXES.any { host.endsWith(it) }) return true
        val normalizedExtras = extraAllowedHosts
            .map { it.trim().lowercase(java.util.Locale.US).trimEnd('.') }
            .filter { it.isNotEmpty() }
        return normalizedExtras.any { host == it }
    }

    /**
     * Atomic session generation check used to drop stale async callbacks after Stop/Clear/Restart.
     */
    fun isCurrentGeneration(expectedGen: Long, currentGen: Long): Boolean =
        expectedGen > 0L && expectedGen == currentGen

    /**
     * Formats download progress honestly: shows percentage when Content-Length is known (> 0),
     * or live MB downloaded when the server uses chunked transfer encoding.
     */
    fun formatDownloadProgressText(downloadedBytes: Long, totalBytes: Long, speedMbPerSec: Double): String {
        val safeDl = downloadedBytes.coerceAtLeast(0L)
        val dlMb = safeDl / (1024.0 * 1024.0)
        val speedPart = if (speedMbPerSec > 0.0) {
            " (${String.format(java.util.Locale.US, "%.1f", speedMbPerSec)} MB/s)"
        } else {
            ""
        }
        return if (totalBytes > 0L) {
            val pct = ((safeDl * 100L) / totalBytes).toInt().coerceIn(0, 100)
            "${pct}%${speedPart}"
        } else {
            "${String.format(java.util.Locale.US, "%.1f", dlMb)} MB${speedPart}"
        }
    }

    /** Hard cap on PCM16 samples forwarded to whisper.cpp (60s @ 16 kHz). */
    const val MAX_WHISPER_SAMPLES: Int = 960_000

    /** Default bounded retention cap for saved Voice Lab .wav clips. */
    const val MAX_SAVED_CLIPS: Int = 5

    /** Safety headroom added on top of estimated model download bytes (150 MB). */
    const val FREE_SPACE_HEADROOM_BYTES: Long = 150L * 1024L * 1024L

    /** Minimum free bytes required when a preset's expected byte size is unknown (200 MB). */
    const val UNKNOWN_SIZE_MIN_FREE_BYTES: Long = 200L * 1024L * 1024L

    data class SpaceCheckResult(
        val allowed: Boolean,
        val requiredBytes: Long,
        val availableBytes: Long,
        val message: String
    )

    data class ClipEntry(
        val path: String,
        val lastModifiedMs: Long
    )

    /**
     * Clamps PCM16 sample counts cleanly to [0, MAX_WHISPER_SAMPLES].
     */
    fun clampWhisperSampleCount(sampleCount: Int): Int =
        sampleCount.coerceIn(0, MAX_WHISPER_SAMPLES)

    /**
     * Pre-flight free-space check for model downloads:
     * - SINGLE_FILE / MULTI_FILE_MANIFEST: expectedBytes * 1.25 + 150 MB
     * - ZIP_BUNDLE: expectedBytes * 2.25 + 150 MB (archive + extracted payload)
     * - Unknown size (<= 0): 200 MB floor
     */
    fun hasEnoughFreeSpace(
        availableBytes: Long,
        expectedModelBytes: Long,
        isZipBundle: Boolean
    ): SpaceCheckResult {
        val avail = availableBytes.coerceAtLeast(0L)
        val required = if (expectedModelBytes <= 0L) {
            UNKNOWN_SIZE_MIN_FREE_BYTES
        } else {
            val multiplier = if (isZipBundle) 2.25 else 1.25
            val scaled = (expectedModelBytes.toDouble() * multiplier).toLong().coerceAtLeast(expectedModelBytes)
            scaled + FREE_SPACE_HEADROOM_BYTES
        }
        val availMb = avail / (1024L * 1024L)
        val needMb = (required + (1024L * 1024L - 1L)) / (1024L * 1024L)
        return if (avail >= required) {
            SpaceCheckResult(true, required, avail, "OK (${availMb} MB free, need ${needMb} MB)")
        } else {
            SpaceCheckResult(false, required, avail, "Low storage: need ${needMb} MB free, only ${availMb} MB available")
        }
    }

    /**
     * Formats explicit resume label when a partial download (.part) is preserved.
     */
    fun formatRetryFromPartLabel(partialBytes: Long): String {
        val mb = partialBytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return if (partialBytes > 0L) {
            "Retry (Resume from ${String.format(java.util.Locale.US, "%.1f", mb)} MB)"
        } else {
            "Retry"
        }
    }

    /**
     * Pure-JVM keep-last-N clip eviction selector.
     * Always protects [activePath] and deletes oldest clips beyond [maxKeep].
     */
    fun selectClipsToDelete(
        entries: List<ClipEntry>,
        maxKeep: Int = MAX_SAVED_CLIPS,
        activePath: String? = null
    ): List<String> {
        val keepLimit = maxKeep.coerceAtLeast(0)
        if (entries.size <= keepLimit) return emptyList()
        val sortedNewestFirst = entries.sortedWith(
            compareByDescending<ClipEntry> { it.lastModifiedMs }.thenByDescending { it.path }
        )
        val keepSet = HashSet<String>()
        if (!activePath.isNullOrBlank()) {
            keepSet.add(activePath)
        }
        for (entry in sortedNewestFirst) {
            if (keepSet.size >= keepLimit) break
            keepSet.add(entry.path)
        }
        return sortedNewestFirst
            .filter { it.path !in keepSet && (activePath.isNullOrBlank() || it.path != activePath) }
            .map { it.path }
    }
}
