package com.example.floatingvolume

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JNI binding for isolated libwhisper_asr_jni.so (full flavor only).
 * Wrapped in runCatching so missing/skipped native libs degrade gracefully.
 */
object WhisperCppJni {
    val isLoaded: Boolean = runCatching {
        System.loadLibrary("whisper_asr_jni")
        true
    }.getOrDefault(false)

    external fun nativeInitModel(modelPath: String): Long
    external fun nativeRequestAbort(handle: Long)
    external fun nativeTranscribePcm16(handle: Long, pcm16: ShortArray, langCode: String, nThreads: Int): String
    external fun nativeFreeModel(handle: Long)
}

interface NativeAsrSession {
    val presetId: String
    val engineKind: EngineKind
    fun feedPcm16(samples: ShortArray)
    fun flushAndClose()
    fun closeImmediate()
    fun awaitCompletion(timeoutMs: Long = 2_500L): Boolean
}

/**
 * Full-flavor Whisper.cpp engine: each slot owns its own native handle & RollingWindowSlicer.
 * Never shares whisper_context pointers across Slot A and Slot B.
 */
class WhisperCppEngine(
    private val context: Context,
    private val preset: AsrModelPreset,
    private val modelFile: File,
    private val languageCode: String,
    private val threadCount: Int,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onReady: () -> Unit = {}
) : NativeAsrSession {
    override val presetId: String = preset.id
    override val engineKind: EngineKind = EngineKind.WHISPER_CPP

    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = RingFrameQueue(SharedMicFanOutCore.DEFAULT_QUEUE_CAPACITY_FRAMES)
    private val slicer = RollingWindowSlicer(windowMs = 3_000, overlapMs = 500)
    private val running = AtomicBoolean(true)
    private val doneLatch = CountDownLatch(1)
    @Volatile private var handlePtr: Long = 0L
    private var committedText: String = ""
    private var prevHypothesis: String = ""

    val droppedFrames: Long
        get() = queue.droppedFrames

    init {
        if (!WhisperCppJni.isLoaded) {
            running.set(false)
            postError("libwhisper_asr_jni.so not bundled in this build")
            doneLatch.countDown()
        } else {
            val scheduled = FerriteExecutors.executeVoiceWorker {
                try {
                    handlePtr = WhisperCppJni.nativeInitModel(modelFile.absolutePath)
                    if (handlePtr == 0L) {
                        postError("whisper.cpp failed to load ${modelFile.name}")
                        running.set(false)
                        return@executeVoiceWorker
                    }
                    mainHandler.post { onReady() }
                    workerLoop()
                } catch (t: Throwable) {
                    postError(LogScrubber.scrub(t.message ?: "whisper.cpp init error"))
                } finally {
                    releaseNative()
                    doneLatch.countDown()
                }
            }
            if (!scheduled) {
                running.set(false)
                postError("Voice ASR worker pool busy — try again")
                doneLatch.countDown()
            }
        }
    }

    override fun feedPcm16(samples: ShortArray) {
        if (running.get()) queue.push(samples)
    }

    override fun flushAndClose() {
        running.set(false)
    }

    override fun closeImmediate() {
        running.set(false)
        val h = synchronized(this) { handlePtr }
        if (h != 0L) runCatching { WhisperCppJni.nativeRequestAbort(h) }
        queue.clear()
    }

    override fun awaitCompletion(timeoutMs: Long): Boolean =
        runCatching { doneLatch.await(timeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS) }.getOrDefault(false)

    private fun workerLoop() {
        while (running.get() || queue.size > 0) {
            val frame = queue.poll()
            if (frame == null) {
                try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                continue
            }
            val window = slicer.appendAndTakeWindow(frame)
            val activeHandle = synchronized(this) { handlePtr }
            if (window != null && activeHandle != 0L && running.get()) {
                val safeWin = if (window.size > SharedMicFanOutCore.MAX_WHISPER_SAMPLES) {
                    window.copyOfRange(window.size - SharedMicFanOutCore.MAX_WHISPER_SAMPLES, window.size)
                } else {
                    window
                }
                val raw = WhisperCppJni.nativeTranscribePcm16(activeHandle, safeWin, languageCode, threadCount).orEmpty().trim()
                if (raw.isNotEmpty()) {
                    val stabilized = PrefixStabilizer.stabilize(committedText, prevHypothesis, raw)
                    committedText = stabilized.committedPrefix
                    prevHypothesis = raw
                    val display = LogScrubber.scrub(stabilized.displayText)
                    mainHandler.post { onPartial(display) }
                }
            }
        }
        val tail = slicer.snapshotCurrent()
        val tailHandle = synchronized(this) { handlePtr }
        if (tail.size >= 4_000 && tailHandle != 0L) {
            val safeTail = if (tail.size > SharedMicFanOutCore.MAX_WHISPER_SAMPLES) {
                tail.copyOfRange(tail.size - SharedMicFanOutCore.MAX_WHISPER_SAMPLES, tail.size)
            } else {
                tail
            }
            val raw = runCatching {
                WhisperCppJni.nativeTranscribePcm16(tailHandle, safeTail, languageCode, threadCount).orEmpty().trim()
            }.getOrDefault("")
            if (raw.isNotEmpty()) {
                val stabilized = PrefixStabilizer.stabilize(committedText, prevHypothesis, raw)
                committedText = stabilized.displayText
            }
        }
        val finalText = LogScrubber.scrub(committedText.ifBlank { prevHypothesis }.trim())
        mainHandler.post { onFinal(finalText) }
    }

    private fun releaseNative() {
        val h = synchronized(this) {
            val old = handlePtr
            handlePtr = 0L
            old
        }
        if (h != 0L) runCatching { WhisperCppJni.nativeFreeModel(h) }
    }

    private fun postError(msg: String) {
        mainHandler.post { onError(msg) }
    }
}

/**
 * Full-flavor Vosk streaming word-by-word engine (org.vosk:vosk-android:0.3.75).
 */
class VoskStreamingEngine(
    private val preset: AsrModelPreset,
    private val modelDir: File,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onReady: () -> Unit = {}
) : NativeAsrSession {
    override val presetId: String = preset.id
    override val engineKind: EngineKind = EngineKind.VOSK

    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = RingFrameQueue(SharedMicFanOutCore.DEFAULT_QUEUE_CAPACITY_FRAMES)
    private val running = AtomicBoolean(true)
    private val doneLatch = CountDownLatch(1)
    private val committed = StringBuilder()
    @Volatile private var voskModel: Model? = null
    @Volatile private var voskRecognizer: Recognizer? = null

    val droppedFrames: Long
        get() = queue.droppedFrames

    init {
        val scheduled = FerriteExecutors.executeVoiceWorker {
            try {
                val model = Model(modelDir.absolutePath)
                val recognizer = Recognizer(model, VoiceLabCore.SAMPLE_RATE_HZ.toFloat())
                voskModel = model
                voskRecognizer = recognizer
                mainHandler.post { onReady() }
                while (running.get() || queue.size > 0) {
                    val frame = queue.poll()
                    if (frame == null) {
                        try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    val isFinal = recognizer.acceptWaveForm(frame, frame.size)
                    val jsonStr = if (isFinal) recognizer.result else recognizer.partialResult
                    val json = runCatching { JSONObject(jsonStr) }.getOrNull()
                    if (isFinal) {
                        val seg = json?.optString("text").orEmpty().trim()
                        if (seg.isNotEmpty()) {
                            if (committed.isNotEmpty()) committed.append(' ')
                            committed.append(seg)
                        }
                        val out = LogScrubber.scrub(committed.toString())
                        mainHandler.post { onPartial(out) }
                    } else {
                        val partial = json?.optString("partial").orEmpty().trim()
                        val display = listOf(committed.toString(), partial).filter { it.isNotEmpty() }.joinToString(" ")
                        if (display.isNotEmpty()) {
                            val out = LogScrubber.scrub(display)
                            mainHandler.post { onPartial(out) }
                        }
                    }
                }
                val endJson = runCatching { JSONObject(recognizer.finalResult) }.getOrNull()
                val tail = endJson?.optString("text").orEmpty().trim()
                if (tail.isNotEmpty()) {
                    if (committed.isNotEmpty()) committed.append(' ')
                    committed.append(tail)
                }
                val finalOut = LogScrubber.scrub(committed.toString().trim())
                mainHandler.post { onFinal(finalOut) }
            } catch (t: Throwable) {
                mainHandler.post { onError(LogScrubber.scrub(t.message ?: "Vosk error")) }
            } finally {
                runCatching { voskRecognizer?.close() }
                runCatching { voskModel?.close() }
                voskRecognizer = null
                voskModel = null
                doneLatch.countDown()
            }
        }
        if (!scheduled) {
            running.set(false)
            mainHandler.post { onError("Voice ASR worker pool busy — try again") }
            doneLatch.countDown()
        }
    }

    override fun feedPcm16(samples: ShortArray) {
        if (running.get()) queue.push(samples)
    }

    override fun flushAndClose() {
        running.set(false)
    }

    override fun closeImmediate() {
        running.set(false)
        queue.clear()
    }

    override fun awaitCompletion(timeoutMs: Long): Boolean =
        runCatching { doneLatch.await(timeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS) }.getOrDefault(false)
}

/**
 * Full-flavor sherpa-onnx engine covering streaming Zipformer + offline Moonshine/SenseVoice.
 *
 * CRITICAL: Always passes assetManager = null when loading models from filesystem
 * (noBackupFilesDir/asr_models or Ferrite/asr_models).
 */
class SherpaOnnxEngine(
    private val preset: AsrModelPreset,
    private val modelDir: File,
    private val languageCode: String,
    private val numThreads: Int,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onReady: () -> Unit = {}
) : NativeAsrSession {
    override val presetId: String = preset.id
    override val engineKind: EngineKind = preset.engineKind

    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = RingFrameQueue(SharedMicFanOutCore.DEFAULT_QUEUE_CAPACITY_FRAMES)
    private val slicer = RollingWindowSlicer(windowMs = 3_000, overlapMs = 500)
    private val running = AtomicBoolean(true)
    private val doneLatch = CountDownLatch(1)
    private var onlineRecognizer: OnlineRecognizer? = null
    private var offlineRecognizer: OfflineRecognizer? = null

    val droppedFrames: Long
        get() = queue.droppedFrames

    init {
        val scheduled = FerriteExecutors.executeVoiceWorker {
            try {
                if (preset.engineKind == EngineKind.SHERPA_STREAMING) {
                    runStreamingZipformer()
                } else {
                    runOfflineOnnx()
                }
            } catch (t: Throwable) {
                mainHandler.post { onError(LogScrubber.scrub(t.message ?: "sherpa-onnx error")) }
            } finally {
                runCatching { onlineRecognizer?.release() }
                runCatching { offlineRecognizer?.release() }
                onlineRecognizer = null
                offlineRecognizer = null
                doneLatch.countDown()
            }
        }
        if (!scheduled) {
            running.set(false)
            mainHandler.post { onError("Voice ASR worker pool busy — try again") }
            doneLatch.countDown()
        }
    }

    private fun runStreamingZipformer() {
        val encoder = findRequiredFile(modelDir, "encoder")
        val decoder = findRequiredFile(modelDir, "decoder")
        val joiner = findRequiredFile(modelDir, "joiner")
        val tokens = File(modelDir, "tokens.txt")

        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = VoiceLabCore.SAMPLE_RATE_HZ, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath
                ),
                tokens = tokens.absolutePath,
                numThreads = numThreads.coerceIn(1, 2),
                debug = false
            )
        )
        // Always pass assetManager = null for downloaded/imported filesystem models
        val rec = OnlineRecognizer(assetManager = null, config = config)
        onlineRecognizer = rec
        val stream = rec.createStream()
        mainHandler.post { onReady() }
        var lastText = ""

        try {
            while (running.get() || queue.size > 0) {
                val frame = queue.poll()
                if (frame == null) {
                    try { Thread.sleep(20L) } catch (_: InterruptedException) { break }
                    continue
                }
                val floats = FloatArray(frame.size) { frame[it] / 32768.0f }
                stream.acceptWaveform(floats, VoiceLabCore.SAMPLE_RATE_HZ)
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }
                val text = rec.getResult(stream).text.trim()
                if (text.isNotEmpty() && text != lastText) {
                    lastText = text
                    val safe = LogScrubber.scrub(text)
                    mainHandler.post { onPartial(safe) }
                }
            }
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val finalText = LogScrubber.scrub(rec.getResult(stream).text.trim().ifBlank { lastText })
            mainHandler.post { onFinal(finalText) }
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun runOfflineOnnx() {
        val tokens = File(modelDir, "tokens.txt")
        val modelConfig = if (preset.family == AsrModelFamily.MOONSHINE) {
            OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    preprocessor = File(modelDir, "preprocess.onnx").absolutePath,
                    encoder = File(modelDir, "encode.int8.onnx").takeIf { it.isFile }?.absolutePath
                        ?: findRequiredFile(modelDir, "encoder").absolutePath,
                    uncachedDecoder = File(modelDir, "uncached_decode.int8.onnx").takeIf { it.isFile }?.absolutePath
                        ?: findRequiredFile(modelDir, "decoder").absolutePath,
                    cachedDecoder = File(modelDir, "cached_decode.int8.onnx").takeIf { it.isFile }?.absolutePath
                        ?: findRequiredFile(modelDir, "decoder").absolutePath
                ),
                tokens = tokens.absolutePath,
                numThreads = numThreads.coerceIn(1, 2),
                debug = false
            )
        } else {
            val senseModel = File(modelDir, "model.int8.onnx").takeIf { it.isFile }
                ?: findRequiredFile(modelDir, "model")
            OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = senseModel.absolutePath,
                    language = if (languageCode == "auto") "" else languageCode,
                    useInverseTextNormalization = true
                ),
                tokens = tokens.absolutePath,
                numThreads = numThreads.coerceIn(1, 2),
                debug = false
            )
        }
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = VoiceLabCore.SAMPLE_RATE_HZ, featureDim = 80),
            modelConfig = modelConfig
        )
        // Always pass assetManager = null for downloaded/imported filesystem models
        val rec = OfflineRecognizer(assetManager = null, config = config)
        offlineRecognizer = rec
        mainHandler.post { onReady() }

        var committed = ""
        var prevHyp = ""
        while (running.get() || queue.size > 0) {
            val frame = queue.poll()
            if (frame == null) {
                try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                continue
            }
            val window = slicer.appendAndTakeWindow(frame)
            if (window != null && running.get()) {
                val decoded = decodeOfflineWindow(rec, window)
                if (decoded.isNotEmpty()) {
                    val stab = PrefixStabilizer.stabilize(committed, prevHyp, decoded)
                    committed = stab.committedPrefix
                    prevHyp = decoded
                    val safe = LogScrubber.scrub(stab.displayText)
                    mainHandler.post { onPartial(safe) }
                }
            }
        }
        val tail = slicer.snapshotCurrent()
        if (tail.size >= 4_000) {
            val decoded = decodeOfflineWindow(rec, tail)
            if (decoded.isNotEmpty()) {
                committed = PrefixStabilizer.stabilize(committed, prevHyp, decoded).displayText
            }
        }
        val finalText = LogScrubber.scrub(committed.ifBlank { prevHyp }.trim())
        mainHandler.post { onFinal(finalText) }
    }

    private fun decodeOfflineWindow(rec: OfflineRecognizer, window: ShortArray): String {
        val stream = rec.createStream()
        return try {
            val floats = FloatArray(window.size) { window[it] / 32768.0f }
            stream.acceptWaveform(floats, VoiceLabCore.SAMPLE_RATE_HZ)
            rec.decode(stream)
            rec.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun findRequiredFile(dir: File, prefix: String): File {
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith(prefix, ignoreCase = true) && it.name.endsWith(".onnx", ignoreCase = true)
        } ?: throw IllegalStateException("Missing ONNX file matching '$prefix*.onnx' in ${dir.name}")
    }

    override fun feedPcm16(samples: ShortArray) {
        if (running.get()) queue.push(samples)
    }

    override fun flushAndClose() {
        running.set(false)
    }

    override fun closeImmediate() {
        running.set(false)
        queue.clear()
    }

    override fun awaitCompletion(timeoutMs: Long): Boolean =
        runCatching { doneLatch.await(timeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS) }.getOrDefault(false)
}

/**
 * Full-flavor facade managing active native ASR sessions, admission checks,
 * idle unloading on onTrimMemory(), and graceful fallback when a model is absent.
 */
object NativeAsrBridge {
    private val activeSessions = mutableListOf<NativeAsrSession>()
    private val lock = Any()

    fun isNativeAvailable(): Boolean = true

    fun isEngineAvailable(kind: EngineKind): Boolean = when (kind) {
        EngineKind.WHISPER_CPP -> WhisperCppJni.isLoaded
        EngineKind.VOSK -> runCatching { Class.forName("org.vosk.Model"); true }.getOrDefault(false)
        EngineKind.SHERPA_STREAMING ->
            runCatching { Class.forName("com.k2fsa.sherpa.onnx.OnlineRecognizer"); true }.getOrDefault(false)
        EngineKind.SHERPA_OFFLINE ->
            runCatching { Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer"); true }.getOrDefault(false)
        EngineKind.ANDROID_STT, EngineKind.LOOPBACK -> true
    }

    fun startSession(
        context: Context,
        preset: AsrModelPreset,
        modelPath: File,
        languageCode: String,
        threadCount: Int,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
        onReady: () -> Unit = {}
    ): NativeAsrSession? {
        val sample = MemoryPressureAndroidHelper.sample(context)
        val allow = MemoryPressureGuard.shouldAllowHeavyLoad(
            availableRamMb = sample.availableRamMb,
            totalRamMb = sample.totalRamMb,
            isLowMemory = sample.isLowMemory,
            thermalSevere = sample.thermalSevere
        )
        if (!allow) {
            onError("Low memory pressure — free RAM or unload chat LLM before starting ${preset.title}")
            return null
        }

        val session: NativeAsrSession = when (preset.engineKind) {
            EngineKind.WHISPER_CPP -> WhisperCppEngine(context, preset, modelPath, languageCode, threadCount, onPartial, onFinal, onError, onReady)
            EngineKind.VOSK -> VoskStreamingEngine(preset, modelPath, onPartial, onFinal, onError, onReady)
            EngineKind.SHERPA_STREAMING, EngineKind.SHERPA_OFFLINE ->
                SherpaOnnxEngine(preset, modelPath, languageCode, threadCount, onPartial, onFinal, onError, onReady)
            EngineKind.ANDROID_STT, EngineKind.LOOPBACK -> {
                onError("Not a native in-process ASR engine")
                return null
            }
        }
        synchronized(lock) { activeSessions.add(session) }
        return session
    }

    fun getDroppedFrames(session: NativeAsrSession?): Long = when (session) {
        is WhisperCppEngine -> session.droppedFrames
        is VoskStreamingEngine -> session.droppedFrames
        is SherpaOnnxEngine -> session.droppedFrames
        else -> 0L
    }

    fun releaseSession(session: NativeAsrSession?) {
        if (session == null) return
        session.closeImmediate()
        synchronized(lock) { activeSessions.remove(session) }
    }

    fun releaseSessionAsync(
        session: NativeAsrSession?,
        timeoutMs: Long = 2_500L,
        onDone: (() -> Unit)? = null
    ) {
        if (session == null) {
            onDone?.invoke()
            return
        }
        session.closeImmediate()
        synchronized(lock) { activeSessions.remove(session) }
        val scheduled = FerriteExecutors.executeIo {
            runCatching { session.awaitCompletion(timeoutMs) }
            if (onDone != null) {
                Handler(Looper.getMainLooper()).post { onDone() }
            }
        }
        if (!scheduled) onDone?.invoke()
    }

    fun hasActiveEngines(): Boolean = synchronized(lock) { activeSessions.isNotEmpty() }

    fun unloadIdle() {
        val snapshot = synchronized(lock) {
            val copy = activeSessions.toList()
            activeSessions.clear()
            copy
        }
        snapshot.forEach { runCatching { it.closeImmediate() } }
    }

    fun unloadAll() {
        unloadIdle()
    }

    fun onHostMemoryPressure(critical: Boolean) {
        if (critical) {
            unloadAll()
        } else {
            unloadIdle()
        }
    }
}
