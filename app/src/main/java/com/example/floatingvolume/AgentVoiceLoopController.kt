package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * FloatingVolume v6.0 Wave 2 Echo-Free Sentence-Chunked Voice Loop Controller (Guard #4).
 *
 * - Pure Android SpeechRecognizer + TextToSpeech (zero extra Gradle dependencies).
 * - Strips <think>...</think>, <|channel>thought...<channel|>, <tool>, <tool_call>, <|tool_call>,
 *   markdown markers, and URLs BEFORE TextToSpeech.speak(..., TextToSpeech.QUEUE_ADD, ...).
 * - Echo-free voice_loop_auto_continue: triggers next listening cycle ONLY inside
 *   UtteranceProgressListener.onDone() after all queued sentences finish + 350ms cooldown.
 * - Reports live speech RMS [0..1] to animate SlimeOrbCanvasView during listening/speaking.
 */
class AgentVoiceLoopController(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val onStateChanged: (VoiceState, String) -> Unit,
    private val onFinalTranscript: (String) -> Unit,
    private val onRmsPulse: (Float) -> Unit
) {
    enum class VoiceState {
        IDLE,
        LISTENING,
        THINKING,
        SPEAKING
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false

    @Volatile
    var currentState: VoiceState = VoiceState.IDLE
        private set

    @Volatile
    private var sessionActive: Boolean = false

    @Volatile
    private var streamFinished: Boolean = true

    private val pendingUtterances = AtomicInteger(0)
    private val sentenceBuffer = StringBuilder()
    private val pendingAutoListenRunnable = Runnable {
        if (sessionActive && isAutoContinueEnabled(prefs) && currentState != VoiceState.LISTENING) {
            startListeningInternal()
        } else if (currentState == VoiceState.SPEAKING && pendingUtterances.get() <= 0) {
            updateState(VoiceState.IDLE, "")
        }
    }

    enum class MicMode(val id: String, val label: String) {
        TOGGLE("toggle", "Tap Toggle"),
        PUSH_TO_TALK("push_to_talk", "Push-to-Talk")
    }

    fun isVoiceLoopActive(): Boolean = sessionActive

    fun interruptSpeakingToListen() {
        mainHandler.post {
            mainHandler.removeCallbacks(pendingAutoListenRunnable)
            sentenceBuffer.setLength(0)
            pendingUtterances.set(0)
            stopTtsOnly()
            sessionActive = true
            startListeningInternal()
        }
    }

    fun setTtsRatePitch(rate: Float, pitch: Float) {
        val safeRate = rate.coerceIn(0.7f, 1.5f)
        val safePitch = pitch.coerceIn(0.8f, 1.3f)
        prefs.edit()
            .putFloat(KEY_TTS_RATE, safeRate)
            .putFloat(KEY_TTS_PITCH, safePitch)
            .apply()
        runCatching {
            tts?.setSpeechRate(safeRate)
            tts?.setPitch(safePitch)
        }
    }

    fun startVoiceTurn() {
        mainHandler.post {
            mainHandler.removeCallbacks(pendingAutoListenRunnable)
            sessionActive = true
            streamFinished = true
            sentenceBuffer.setLength(0)
            pendingUtterances.set(0)
            stopTtsOnly()
            ensureTtsInitialized()
            startListeningInternal()
        }
    }

    fun stopAll() {
        mainHandler.post {
            sessionActive = false
            streamFinished = true
            mainHandler.removeCallbacks(pendingAutoListenRunnable)
            sentenceBuffer.setLength(0)
            pendingUtterances.set(0)
            stopListeningOnly()
            stopTtsOnly()
            onRmsPulse(0f)
            updateState(VoiceState.IDLE, "")
        }
    }

    fun destroy() {
        stopAll()
        mainHandler.post {
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            ttsReady = false
        }
    }

    /**
     * Feeds streamed LLM tokens into the sentence chunker during an active voice turn.
     */
    fun onStreamToken(chunk: String) {
        if (!sessionActive || chunk.isEmpty()) return
        mainHandler.post {
            if (!sessionActive) return@post
            streamFinished = false
            sentenceBuffer.append(chunk)
            flushCompleteSentences(forceAll = false)
        }
    }

    /**
     * Flushes any trailing sentence fragment when LLM streaming completes.
     */
    fun onStreamComplete(fullFallbackText: String = "") {
        if (!sessionActive) return
        mainHandler.post {
            if (!sessionActive) return@post
            streamFinished = true
            if (sentenceBuffer.isEmpty() && pendingUtterances.get() == 0 && fullFallbackText.isNotBlank()) {
                sentenceBuffer.append(fullFallbackText)
            }
            flushCompleteSentences(forceAll = true)
            // If nothing speakable was queued (e.g. silent tool response), schedule echo-free auto-continue cleanly
            if (pendingUtterances.get() <= 0) {
                onRmsPulse(0f)
                if (isAutoContinueEnabled(prefs)) {
                    mainHandler.removeCallbacks(pendingAutoListenRunnable)
                    mainHandler.postDelayed(pendingAutoListenRunnable, ECHO_COOLDOWN_MS)
                } else {
                    sessionActive = false
                    updateState(VoiceState.IDLE, "")
                }
            }
        }
    }

    private fun ensureTtsInitialized() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                runCatching {
                    tts?.language = Locale.getDefault()
                    tts?.setSpeechRate(prefs.getFloat(KEY_TTS_RATE, 1.0f).coerceIn(0.7f, 1.5f))
                    tts?.setPitch(prefs.getFloat(KEY_TTS_PITCH, 1.0f).coerceIn(0.8f, 1.3f))
                }
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        mainHandler.post {
                            if (sessionActive) {
                                updateState(VoiceState.SPEAKING, "Speaking…")
                                onRmsPulse(0.65f)
                            }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        handleUtteranceFinished()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        handleUtteranceFinished()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        handleUtteranceFinished()
                    }
                })
            }
        }
    }

    private fun handleUtteranceFinished() {
        val remaining = pendingUtterances.decrementAndGet().coerceAtLeast(0)
        mainHandler.post {
            if (remaining <= 0 && streamFinished) {
                onRmsPulse(0f)
                if (sessionActive && isAutoContinueEnabled(prefs)) {
                    // Guard #4: Echo-free 350ms cooldown after UtteranceProgressListener.onDone()
                    mainHandler.removeCallbacks(pendingAutoListenRunnable)
                    mainHandler.postDelayed(pendingAutoListenRunnable, ECHO_COOLDOWN_MS)
                } else {
                    sessionActive = false
                    updateState(VoiceState.IDLE, "")
                }
            }
        }
    }

    private fun flushCompleteSentences(forceAll: Boolean) {
        val raw = sentenceBuffer.toString()
        // Wait if currently inside an unclosed <think> or <|channel>thought or <tool...> tag
        if (!forceAll && hasUnclosedHiddenTag(raw)) {
            return
        }
        val boundaryIdx = if (forceAll) raw.length else findSentenceBoundary(raw)
        if (boundaryIdx <= 0) return

        val slice = raw.substring(0, boundaryIdx)
        sentenceBuffer.delete(0, boundaryIdx)

        val speakable = sanitizeForSpeech(slice)
        if (speakable.length < 2) return

        ensureTtsInitialized()
        if (!ttsReady) return
        val uid = "fv_utt_" + UUID.randomUUID().toString().take(8)
        pendingUtterances.incrementAndGet()
        updateState(VoiceState.SPEAKING, "Speaking…")
        runCatching {
            tts?.speak(speakable, TextToSpeech.QUEUE_ADD, null, uid)
        }.onFailure {
            pendingUtterances.decrementAndGet()
        }
    }

    private fun startListeningInternal() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            sessionActive = false
            updateState(VoiceState.IDLE, "On-device SpeechRecognizer unavailable")
            return
        }
        stopListeningOnly()
        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (sr == null) {
            sessionActive = false
            updateState(VoiceState.IDLE, "Could not start SpeechRecognizer")
            return
        }
        speechRecognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                updateState(VoiceState.LISTENING, "Listening…")
            }

            override fun onBeginningOfSpeech() {
                updateState(VoiceState.LISTENING, "Hearing voice…")
            }

            override fun onRmsChanged(rmsdB: Float) {
                val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                onRmsPulse(norm)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                onRmsPulse(0f)
                if (sessionActive) updateState(VoiceState.THINKING, "Transcribing…")
            }

            override fun onError(error: Int) {
                onRmsPulse(0f)
                sessionActive = false
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "No speech heard"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission needed"
                    else -> "Voice stopped (code $error)"
                }
                updateState(VoiceState.IDLE, msg)
            }

            override fun onResults(results: Bundle?) {
                onRmsPulse(0f)
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (heard.isBlank()) {
                    sessionActive = false
                    updateState(VoiceState.IDLE, "No speech detected")
                } else {
                    updateState(VoiceState.THINKING, "Thinking…")
                    onFinalTranscript(heard)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotBlank()) {
                    updateState(VoiceState.LISTENING, "🎙 ${partial.take(42)}")
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        runCatching {
            sr.startListening(intent)
        }.onFailure {
            sessionActive = false
            updateState(VoiceState.IDLE, "Voice start failed")
        }
    }

    private fun stopListeningOnly() {
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    private fun stopTtsOnly() {
        runCatching { tts?.stop() }
    }

    private fun updateState(state: VoiceState, label: String) {
        currentState = state
        onStateChanged(state, label)
    }

    companion object {
        const val KEY_VOICE_AUTO_CONTINUE = "voice_loop_auto_continue"
        const val KEY_VOICE_MIC_MODE = "voice_loop_mic_mode"
        const val KEY_TTS_RATE = "voice_tts_rate"
        const val KEY_TTS_PITCH = "voice_tts_pitch"
        const val DEFAULT_VOICE_AUTO_CONTINUE = true
        const val ECHO_COOLDOWN_MS = 350L

        private val THINK_BLOCK_RX = Regex("""<think>[\s\S]*?(?:</think>|$)""", RegexOption.IGNORE_CASE)
        private val GEMMA_THOUGHT_RX = Regex("""<\|channel>thought[\s\S]*?(?:<channel\|>|$)""", RegexOption.IGNORE_CASE)
        private val TOOL_XML_RX = Regex("""<(?:tool|tool_call)>[\s\S]*?(?:</(?:tool|tool_call)>|$)""", RegexOption.IGNORE_CASE)
        private val GEMMA_TOOL_RX = Regex("""<\|tool_call>[\s\S]*?(?:<tool_call\|>|$)""", RegexOption.IGNORE_CASE)
        private val URL_RX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        private val CODE_FENCE_RX = Regex("""\x60{3}[\s\S]*?\x60{3}""")
        private val MD_TOKENS_RX = Regex("""[*_~#>\x60]+""")
        private val MULTI_SPACE_RX = Regex("""\s+""")

        fun isAutoContinueEnabled(prefs: SharedPreferences): Boolean {
            return prefs.getBoolean(KEY_VOICE_AUTO_CONTINUE, DEFAULT_VOICE_AUTO_CONTINUE)
        }

        fun getMicMode(prefs: SharedPreferences): MicMode {
            val raw = prefs.getString(KEY_VOICE_MIC_MODE, MicMode.TOGGLE.id)
            return if (raw == MicMode.PUSH_TO_TALK.id) MicMode.PUSH_TO_TALK else MicMode.TOGGLE
        }

        private fun hasUnclosedHiddenTag(s: String): Boolean {
            val lower = s.lowercase(Locale.US)
            if (lower.contains("<think>") && !lower.contains("</think>")) return true
            if (lower.contains("<|channel>thought") && !lower.contains("<channel|>")) return true
            if (lower.contains("<tool>") && !lower.contains("</tool>")) return true
            if (lower.contains("<tool_call>") && !lower.contains("</tool_call>")) return true
            if (lower.contains("<|tool_call>") && !lower.contains("<tool_call|>")) return true
            return false
        }

        private fun findSentenceBoundary(s: String): Int {
            for (i in s.indices) {
                val c = s[i]
                if ((c == '.' || c == '!' || c == '?' || c == '\n') && i >= 12) {
                    val nextIsSpaceOrEnd = (i + 1 == s.length) || s[i + 1].isWhitespace()
                    if (c == '\n' || nextIsSpaceOrEnd) {
                        return i + 1
                    }
                }
            }
            return -1
        }

        /**
         * Guard #4: Strips reasoning traces, tool markup, markdown, and URLs before TextToSpeech.QUEUE_ADD.
         */
        fun sanitizeForSpeech(raw: String): String {
            var s = THINK_BLOCK_RX.replace(raw, " ")
            s = GEMMA_THOUGHT_RX.replace(s, " ")
            s = TOOL_XML_RX.replace(s, " ")
            s = GEMMA_TOOL_RX.replace(s, " ")
            s = CODE_FENCE_RX.replace(s, " ")
            s = URL_RX.replace(s, " ")
            s = MD_TOKENS_RX.replace(s, " ")
            return MULTI_SPACE_RX.replace(s, " ").trim()
        }
    }
}
