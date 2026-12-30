package com.example.floatingvolume

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.floatingvolume.ui.theme.FerriteThemeTokens
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Full + Core shared controller for FERRITE Voice-Only ASR Lab.
 *
 * Features:
 * - Runtime RECORD_AUDIO permission check + 16 kHz mono PCM16 WAV recorder capped at 30 s.
 * - Live RMS bar, elapsed timer, AudioTrack playback, VAD silence trim, and clip discard.
 * - Layer 1 Android SpeechRecognizer strictly on main thread, with API 33+ PFD pipe audio
 *   injection (44-byte WAV header stripped + explicit EOF write-FD close inside finally)
 *   and clean fallback to live-mic baseline when < API 33 or OEM rejects EXTRA_AUDIO_SOURCE.
 * - Sequential A/B comparison against optional Termux loopback worker (127.0.0.1:18423),
 *   with LCS word diff, latency ms, RTF, hallucination warnings, and EN/Devanagari/Hinglish
 *   Ferrite command scoring.
 * - Full v6.9 / v7.7 seams: FLAG_SECURE, Duress decoy mode, LogScrubber, releaseAll(),
 *   and pruneVoiceLabClips() wired into MainActivity.onTrimMemory().
 */
class VoiceLabController(
    private val activity: Activity,
    private val appLockManagerProvider: () -> AppLockManager?,
    private val onRequestAudioPermission: () -> Unit
) {
    private val appContext: Context = activity.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val voiceFacade = NeuralVoiceFacade(appContext)
    private val loopbackClient = LoopbackVoiceAsrClient(appContext)

    private var sheetDialog: Dialog? = null
    private var statusBannerTv: TextView? = null
    private var runnerPillTv: TextView? = null
    private var timerTv: TextView? = null
    private var rmsBar: ProgressBar? = null
    private var resultsTv: TextView? = null
    private var diffTv: TextView? = null
    private var commandBadgeTv: TextView? = null
    private var btnRecord: Button? = null
    private var btnPlay: Button? = null
    private var btnTrim: Button? = null
    private var btnDiscard: Button? = null
    private var btnCompare: Button? = null

    private val isRecording = AtomicBoolean(false)
    private val isPlaying = AtomicBoolean(false)
    private val isComparing = AtomicBoolean(false)

    @Volatile private var activeAudioRecord: AudioRecord? = null
    @Volatile private var activeAudioTrack: AudioTrack? = null
    @Volatile private var activeWriteFd: ParcelFileDescriptor? = null
    @Volatile private var activeClipFile: File? = null
    @Volatile private var lastWavBytes: ByteArray? = null
    @Volatile private var lastDurationMs: Long = 0L
    @Volatile private var lastMostlySilence: Boolean = false
    private var speechRecognizer: SpeechRecognizer? = null

    private var selectedLang: String = "auto"
    private var selectedSlotA: String = BASELINE_ANDROID_STT
    private var selectedSlotB: String = "whisper-tiny-q5_1"
    private var selectedCommandId: String = "volume_down"
    private var loopbackReachable: Boolean = false
    private var pendingRecordAfterPermission: Boolean = false

    fun getActiveClipFile(): File? = activeClipFile

    fun show() {
        val duress = AppLockManager.isDuressSessionActive()
        selectedSlotA = voiceFacade.activeAsrSlotA() ?: BASELINE_ANDROID_STT
        selectedSlotB = voiceFacade.activeAsrSlotB() ?: "whisper-tiny-q5_1"
        dismissSheetOnly()

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (appLockManagerProvider()?.shouldUseFlagSecure() == true) {
                addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        dialog.setOnDismissListener {
            releaseAll()
            clearViewRefs()
            sheetDialog = null
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = FerriteThemeTokens.glassCardDrawable(
                density = density,
                radiusDp = 20f,
                denseForReading = true,
                purpleBias = true
            )
        }

        // Top Title + Runner Pill + Close
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "Voice-Only ASR Lab"
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
        runnerPillTv = TextView(activity).apply {
            text = if (duress) "Protected Session" else "Checking loopback 127.0.0.1:18423..."
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        titleCol.addView(runnerPillTv)
        headerRow.addView(titleCol)
        headerRow.addView(
            makeGlassButton(
                label = "Close",
                textColor = FerriteThemeTokens.TEXT_SECONDARY,
                fillColor = FerriteThemeTokens.SURFACE_INSET,
                strokeColor = FerriteThemeTokens.STROKE_SUBTLE
            ) { dialog.dismiss() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        )
        root.addView(headerRow)

        if (duress) {
            root.addView(TextView(activity).apply {
                text = "Voice Lab has no recorded clips or installed local models in this session."
                setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(36), dp(12), dp(36))
            })
            dialog.setContentView(root)
            dialog.show()
            dialog.window?.setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            sheetDialog = dialog
            return
        }

        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }

        // Inline status banner
        statusBannerTv = TextView(activity).apply {
            text = "Ready · 16 kHz mono PCM16 (max 30s)"
            setTextColor(FerriteThemeTokens.ACCENT_CYAN)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(FerriteThemeTokens.SURFACE_INSET)
                setStroke(dp(1), FerriteThemeTokens.STROKE_BLUE_RIM)
                cornerRadius = dp(10).toFloat()
            }
        }
        body.addView(statusBannerTv, matchWrapBottom(dp(8)))

        // Recorder Card
        val recCard = makeInnerCard(density, purpleBias = false)
        val meterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timerTv = TextView(activity).apply {
            text = "0.0s / 30.0s"
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        meterRow.addView(timerTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) })
        rmsBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        meterRow.addView(rmsBar, LinearLayout.LayoutParams(0, dp(10), 1f))
        recCard.addView(meterRow, matchWrapBottom(dp(8)))

        val recBtnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnRecord = makeGlassButton(
            label = "Record",
            textColor = FerriteThemeTokens.TEXT_ON_ACCENT,
            fillColor = FerriteThemeTokens.ACCENT_BLUE,
            strokeColor = FerriteThemeTokens.ACCENT_CYAN
        ) { toggleRecording() }
        btnPlay = makeGlassButton(
            label = "Play",
            textColor = FerriteThemeTokens.TEXT_PRIMARY,
            fillColor = FerriteThemeTokens.SURFACE_INSET,
            strokeColor = FerriteThemeTokens.STROKE_BLUE_RIM
        ) { playCurrentClip() }
        btnTrim = makeGlassButton(
            label = "Trim",
            textColor = FerriteThemeTokens.TEXT_PRIMARY,
            fillColor = FerriteThemeTokens.SURFACE_INSET,
            strokeColor = FerriteThemeTokens.STROKE_BLUE_RIM
        ) { trimCurrentClipSilence() }
        btnDiscard = makeGlassButton(
            label = "Discard",
            textColor = FerriteThemeTokens.STATUS_ERROR,
            fillColor = FerriteThemeTokens.SURFACE_INSET,
            strokeColor = FerriteThemeTokens.STATUS_ERROR
        ) { discardCurrentClip() }
        recBtnRow.addView(btnRecord, weightedBtn(dp(48), 1.15f, dp(4)))
        recBtnRow.addView(btnPlay, weightedBtn(dp(48), 0.9f, dp(4)))
        recBtnRow.addView(btnTrim, weightedBtn(dp(48), 0.9f, dp(4)))
        recBtnRow.addView(btnDiscard, weightedBtn(dp(48), 0.95f, 0))
        recCard.addView(recBtnRow)
        body.addView(recCard, matchWrapBottom(dp(8)))

        // Language chips
        val langLabel = TextView(activity).apply {
            text = "Language"
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        }
        body.addView(langLabel, matchWrapBottom(dp(4)))
        val langRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val langButtons = mutableMapOf<String, Button>()
        LANG_CODES.forEach { code ->
            val b = makeGlassButton(
                label = code,
                textColor = if (selectedLang == code) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY,
                fillColor = if (selectedLang == code) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.SURFACE_INSET,
                strokeColor = if (selectedLang == code) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.STROKE_SUBTLE
            ) {
                selectedLang = code
                langButtons.forEach { (k, btn) ->
                    val on = k == selectedLang
                    btn.setTextColor(if (on) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY)
                    btn.background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(if (on) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.SURFACE_INSET)
                        setStroke(dp(1), if (on) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.STROKE_SUBTLE)
                    }
                }
            }
            langButtons[code] = b
            langRow.addView(b, weightedBtn(dp(48), 1f, if (code != LANG_CODES.last()) dp(4) else 0))
        }
        body.addView(langRow, matchWrapBottom(dp(8)))

        // Model A / Model B pickers
        val modelsCard = makeInnerCard(density, purpleBias = true)
        val modelChoices = buildAvailableModelChoices()
        val slotALabelTv = TextView(activity).apply {
            text = "Model A: ${labelForChoice(selectedSlotA)}"
            setTextColor(FerriteThemeTokens.ACCENT_CYAN)
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        val slotBLabelTv = TextView(activity).apply {
            text = "Model B: ${labelForChoice(selectedSlotB)}"
            setTextColor(FerriteThemeTokens.ACCENT_PURPLE)
            textSize = 11f
            typeface = Typeface.MONOSPACE
        }
        modelsCard.addView(slotALabelTv, matchWrapBottom(dp(4)))
        modelsCard.addView(slotBLabelTv, matchWrapBottom(dp(6)))

        val slotRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        slotRow.addView(
            makeGlassButton(
                label = "Cycle A",
                textColor = FerriteThemeTokens.TEXT_PRIMARY,
                fillColor = FerriteThemeTokens.SURFACE_INSET,
                strokeColor = FerriteThemeTokens.ACCENT_CYAN
            ) {
                val idx = modelChoices.indexOf(selectedSlotA).let { if (it < 0) 0 else (it + 1) % modelChoices.size }
                selectedSlotA = modelChoices[idx]
                voiceFacade.setActiveAsrSlotA(selectedSlotA)
                slotALabelTv.text = "Model A: ${labelForChoice(selectedSlotA)}"
            },
            weightedBtn(dp(48), 1f, dp(6))
        )
        slotRow.addView(
            makeGlassButton(
                label = "Cycle B",
                textColor = FerriteThemeTokens.TEXT_PRIMARY,
                fillColor = FerriteThemeTokens.SURFACE_INSET,
                strokeColor = FerriteThemeTokens.ACCENT_PURPLE
            ) {
                val idx = modelChoices.indexOf(selectedSlotB).let { if (it < 0) 0 else (it + 1) % modelChoices.size }
                selectedSlotB = modelChoices[idx]
                voiceFacade.setActiveAsrSlotB(selectedSlotB)
                slotBLabelTv.text = "Model B: ${labelForChoice(selectedSlotB)}"
            },
            weightedBtn(dp(48), 1f, 0)
        )
        modelsCard.addView(slotRow, matchWrapBottom(dp(8)))

        btnCompare = makeGlassButton(
            label = "Run A/B Compare",
            textColor = FerriteThemeTokens.TEXT_ON_ACCENT,
            fillColor = FerriteThemeTokens.ACCENT_CYAN,
            strokeColor = FerriteThemeTokens.ACCENT_BLUE
        ) { runAbCompare() }
        modelsCard.addView(btnCompare, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        body.addView(modelsCard, matchWrapBottom(dp(8)))

        // Quick EN/HI Command Test Deck
        val cmdHeader = TextView(activity).apply {
            text = "EN / HI Command Test Deck"
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        }
        body.addView(cmdHeader, matchWrapBottom(dp(4)))
        val cmdScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
        val cmdRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val cmdButtons = mutableMapOf<String, Button>()
        VoiceLabCore.FERRITE_COMMANDS.forEach { cmd ->
            val b = makeGlassButton(
                label = cmd.label,
                textColor = if (selectedCommandId == cmd.id) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY,
                fillColor = if (selectedCommandId == cmd.id) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.SURFACE_INSET,
                strokeColor = if (selectedCommandId == cmd.id) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.STROKE_SUBTLE
            ) {
                selectedCommandId = cmd.id
                cmdButtons.forEach { (id, btn) ->
                    val on = id == selectedCommandId
                    btn.setTextColor(if (on) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY)
                    btn.background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(if (on) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.SURFACE_INSET)
                        setStroke(dp(1), if (on) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.STROKE_SUBTLE)
                    }
                }
                commandBadgeTv?.text = "Target: ${cmd.label} (${cmd.phrasesDevanagari.firstOrNull().orEmpty()} / ${cmd.phrasesHinglish.firstOrNull().orEmpty()})"
            }
            cmdButtons[cmd.id] = b
            cmdRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) })
        }
        cmdScroll.addView(cmdRow)
        body.addView(cmdScroll, matchWrapBottom(dp(6)))

        commandBadgeTv = TextView(activity).apply {
            val cmd = VoiceLabCore.FERRITE_COMMANDS.firstOrNull { it.id == selectedCommandId }
            text = if (cmd != null) "Target: ${cmd.label} (${cmd.phrasesDevanagari.firstOrNull().orEmpty()} / ${cmd.phrasesHinglish.firstOrNull().orEmpty()})" else ""
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 10f
            typeface = Typeface.MONOSPACE
        }
        body.addView(commandBadgeTv, matchWrapBottom(dp(8)))

        // Results + Diff Card
        val resCard = makeInnerCard(density, purpleBias = false)
        resultsTv = TextView(activity).apply {
            text = loadSavedSummary()
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        diffTv = TextView(activity).apply {
            text = "Word diff appears here after A/B compare."
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(6), 0, 0)
        }
        resCard.addView(resultsTv)
        resCard.addView(diffTv)
        body.addView(resCard, matchWrapBottom(dp(8)))

        // Copy Termux Setup Script (passes token only on explicit copy in non-duress session; never logged)
        body.addView(
            makeGlassButton(
                label = "Copy Termux Setup (127.0.0.1:18423)",
                textColor = FerriteThemeTokens.TEXT_PRIMARY,
                fillColor = FerriteThemeTokens.SURFACE_ELEVATED,
                strokeColor = FerriteThemeTokens.STROKE_PURPLE_RIM
            ) { copyTermuxScript() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        )

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(root)
        dialog.show()
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.86f).toInt()
        dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.94f).toInt(), maxH)
        sheetDialog = dialog

        refreshRunnerStatusAsync()
    }

    fun onRecordAudioPermissionResult(granted: Boolean) {
        if (granted) {
            setStatus("Microphone permission granted", FerriteThemeTokens.STATUS_SUCCESS)
            if (pendingRecordAfterPermission) {
                pendingRecordAfterPermission = false
                startRecording()
            }
        } else {
            pendingRecordAfterPermission = false
            setStatus("Microphone permission denied — enable RECORD_AUDIO to capture clips", FerriteThemeTokens.STATUS_ERROR)
        }
    }

    fun releaseAll() {
        isRecording.set(false)
        isPlaying.set(false)
        isComparing.set(false)
        loopbackClient.cancelInFlight()
        runCatching { activeWriteFd?.close() }
        activeWriteFd = null
        runCatching {
            activeAudioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
                rec.release()
            }
        }
        activeAudioRecord = null
        runCatching {
            activeAudioTrack?.let { tr ->
                if (tr.playState == AudioTrack.PLAYSTATE_PLAYING) tr.stop()
                tr.release()
            }
        }
        activeAudioTrack = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroySpeechRecognizerOnMain()
        } else {
            mainHandler.post { destroySpeechRecognizerOnMain() }
        }
    }

    private fun destroySpeechRecognizerOnMain() {
        runCatching {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        }
        speechRecognizer = null
    }

    private fun dismissSheetOnly() {
        val d = sheetDialog
        sheetDialog = null
        if (d != null && d.isShowing) {
            runCatching { d.dismiss() }
        }
    }

    private fun clearViewRefs() {
        statusBannerTv = null
        runnerPillTv = null
        timerTv = null
        rmsBar = null
        resultsTv = null
        diffTv = null
        commandBadgeTv = null
        btnRecord = null
        btnPlay = null
        btnTrim = null
        btnDiscard = null
        btnCompare = null
    }

    private fun refreshRunnerStatusAsync() {
        if (AppLockManager.isDuressSessionActive()) return
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            val ok = loopbackClient.probeHealth(timeoutMs = 500)
            loopbackReachable = ok
            mainHandler.post {
                runnerPillTv?.text = if (ok) "Loopback 127.0.0.1:18423 Ready" else "Built-in STT Only"
                runnerPillTv?.setTextColor(if (ok) FerriteThemeTokens.STATUS_SUCCESS else FerriteThemeTokens.TEXT_SECONDARY)
            }
        }
    }

    private fun toggleRecording() {
        if (AppLockManager.isDuressSessionActive()) return
        if (isRecording.get()) {
            isRecording.set(false)
            btnRecord?.text = "Record"
            setStatus("Finalizing clip...", FerriteThemeTokens.ACCENT_CYAN)
            return
        }
        val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            pendingRecordAfterPermission = true
            setStatus("Requesting RECORD_AUDIO permission...", FerriteThemeTokens.STATUS_WARNING)
            onRequestAudioPermission()
            return
        }
        startRecording()
    }

    private fun startRecording() {
        if (AppLockManager.isDuressSessionActive() || isRecording.get()) return
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingRecordAfterPermission = true
            setStatus("Requesting RECORD_AUDIO permission...", FerriteThemeTokens.STATUS_WARNING)
            onRequestAudioPermission()
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            VoiceLabCore.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(VoiceLabCore.BYTES_PER_SECOND / 5)

        isRecording.set(true)
        btnRecord?.text = "Stop"
        setStatus("Recording 16 kHz mono PCM16 (max 30s)...", FerriteThemeTokens.STATUS_WARNING)

        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    VoiceLabCore.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord init failed")
                }
                activeAudioRecord = recorder
                recorder.startRecording()

                val pcmOut = ByteArrayOutputStream(VoiceLabCore.BYTES_PER_SECOND * 4)
                val chunk = ByteArray(1280) // 40 ms @ 16 kHz PCM16 mono
                while (isRecording.get() && pcmOut.size() < VoiceLabCore.MAX_PCM_BYTES) {
                    val remaining = VoiceLabCore.MAX_PCM_BYTES - pcmOut.size()
                    val toRead = chunk.size.coerceAtMost(remaining)
                    val read = recorder.read(chunk, 0, toRead)
                    if (read > 0) {
                        pcmOut.write(chunk, 0, read)
                        val slice = chunk.copyOfRange(0, read)
                        val (db, _) = VoiceLabCore.computeRmsAndPeak(slice)
                        val level = ((db + 60.0) * (100.0 / 60.0)).toInt().coerceIn(0, 100)
                        val durMs = (pcmOut.size().toLong() * 1000L) / VoiceLabCore.BYTES_PER_SECOND.toLong()
                        mainHandler.post {
                            rmsBar?.progress = level
                            timerTv?.text = "${VoiceLabCore.formatDurationSec(durMs)} / 30.0s"
                        }
                    } else if (read < 0) {
                        break
                    }
                }
                val rawPcm = pcmOut.toByteArray()
                val evenLen = rawPcm.size - (rawPcm.size % 2)
                val cleanPcm = if (evenLen == rawPcm.size) rawPcm else rawPcm.copyOf(evenLen)
                if (cleanPcm.isEmpty()) {
                    throw IllegalStateException("No audio frames captured")
                }
                val wavBytes = VoiceLabCore.buildWav16kMono(cleanPcm)
                val clipFile = writeClipAtomic(wavBytes)
                val (overallDb, _) = VoiceLabCore.computeRmsAndPeak(cleanPcm)
                lastWavBytes = wavBytes
                lastDurationMs = (cleanPcm.size.toLong() * 1000L) / VoiceLabCore.BYTES_PER_SECOND.toLong()
                lastMostlySilence = overallDb < -45.0
                activeClipFile = clipFile
                mainHandler.post {
                    btnRecord?.text = "Record"
                    rmsBar?.progress = 0
                    timerTv?.text = "${VoiceLabCore.formatDurationSec(lastDurationMs)} / 30.0s"
                    setStatus(
                        "Clip ready (${VoiceLabCore.formatDurationSec(lastDurationMs)}, ${wavBytes.size / 1024} KB)",
                        FerriteThemeTokens.STATUS_SUCCESS
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    btnRecord?.text = "Record"
                    rmsBar?.progress = 0
                    setStatus("Record failed: ${LogScrubber.scrub(t.message ?: "error")}", FerriteThemeTokens.STATUS_ERROR)
                }
            } finally {
                isRecording.set(false)
                runCatching {
                    recorder?.let {
                        if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                        it.release()
                    }
                }
                if (activeAudioRecord === recorder) activeAudioRecord = null
            }
        }
    }

    private fun playCurrentClip() {
        val wav = lastWavBytes
        if (wav == null || wav.size <= VoiceLabCore.WAV_HEADER_BYTES || isPlaying.get()) {
            if (wav == null) setStatus("Record a clip first", FerriteThemeTokens.STATUS_WARNING)
            return
        }
        isPlaying.set(true)
        setStatus("Playing clip...", FerriteThemeTokens.ACCENT_CYAN)
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            var track: AudioTrack? = null
            try {
                val pcm = VoiceLabCore.stripWavHeader(wav)
                val minBuf = AudioTrack.getMinBufferSize(
                    VoiceLabCore.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(pcm.size.coerceAtMost(32_000))
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(VoiceLabCore.SAMPLE_RATE_HZ)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(minBuf)
                    .build()
                activeAudioTrack = track
                track.play()
                var offset = 0
                while (isPlaying.get() && offset < pcm.size) {
                    val len = (pcm.size - offset).coerceAtMost(4096)
                    val written = track.write(pcm, offset, len)
                    if (written <= 0) break
                    offset += written
                }
                mainHandler.post {
                    setStatus("Playback finished", FerriteThemeTokens.TEXT_SECONDARY)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setStatus("Playback error: ${LogScrubber.scrub(t.message ?: "error")}", FerriteThemeTokens.STATUS_ERROR)
                }
            } finally {
                isPlaying.set(false)
                runCatching {
                    track?.let {
                        if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.stop()
                        it.release()
                    }
                }
                if (activeAudioTrack === track) activeAudioTrack = null
            }
        }
    }

    private fun trimCurrentClipSilence() {
        val wav = lastWavBytes ?: run {
            setStatus("Record a clip first", FerriteThemeTokens.STATUS_WARNING)
            return
        }
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            runCatching {
                val pcm = VoiceLabCore.stripWavHeader(wav)
                val trimmed = VoiceLabCore.trimSilenceVad(pcm)
                if (trimmed.pcmBytes.isEmpty()) {
                    throw IllegalStateException("Clip is mostly silence")
                }
                val newWav = VoiceLabCore.buildWav16kMono(trimmed.pcmBytes)
                val f = writeClipAtomic(newWav)
                lastWavBytes = newWav
                lastDurationMs = trimmed.trimmedDurationMs
                lastMostlySilence = trimmed.isMostlySilence
                activeClipFile = f
                trimmed
            }.onSuccess { trimmed ->
                mainHandler.post {
                    timerTv?.text = "${VoiceLabCore.formatDurationSec(trimmed.trimmedDurationMs)} / 30.0s"
                    setStatus(
                        "Trimmed ${VoiceLabCore.formatDurationSec(trimmed.originalDurationMs)} -> ${VoiceLabCore.formatDurationSec(trimmed.trimmedDurationMs)}",
                        FerriteThemeTokens.STATUS_SUCCESS
                    )
                }
            }.onFailure { err ->
                mainHandler.post {
                    setStatus(err.message ?: "Trim failed", FerriteThemeTokens.STATUS_WARNING)
                }
            }
        }
    }

    private fun discardCurrentClip() {
        releaseAll()
        val f = activeClipFile
        activeClipFile = null
        lastWavBytes = null
        lastDurationMs = 0L
        lastMostlySilence = false
        if (f != null) {
            runCatching { f.delete() }
        }
        timerTv?.text = "0.0s / 30.0s"
        rmsBar?.progress = 0
        setStatus("Clip discarded", FerriteThemeTokens.TEXT_SECONDARY)
    }

    private fun runAbCompare() {
        if (AppLockManager.isDuressSessionActive() || isComparing.get()) return
        val wav = lastWavBytes ?: run {
            setStatus("Record a clip before running A/B compare", FerriteThemeTokens.STATUS_WARNING)
            return
        }
        isComparing.set(true)
        btnCompare?.isEnabled = false
        setStatus("Running Model A then Model B sequentially...", FerriteThemeTokens.ACCENT_CYAN)

        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            try {
                val resA = runSingleSlot(selectedSlotA, wav, lastDurationMs)
                val resB = runSingleSlot(selectedSlotB, wav, lastDurationMs)
                val cmdA = VoiceLabCore.scoreCommand(resA.transcript, selectedCommandId)
                val cmdB = VoiceLabCore.scoreCommand(resB.transcript, selectedCommandId)
                val diffTokens = VoiceLabCore.diffWords(resA.transcript, resB.transcript)

                val summaryText = buildString {
                    appendLine("A [${labelForChoice(selectedSlotA)}] · ${resA.latencyMs}ms · RTF ${VoiceLabCore.formatRtf(resA.rtf)}")
                    appendLine("  ${resA.error?.let { "ERR: $it" } ?: resA.transcript.ifBlank { "(empty)" }}")
                    if (resA.isHallucination) appendLine("  WARN hallucination: ${resA.hallucinationReasons.joinToString(", ")}")
                    appendLine("  CMD: ${if (cmdA.passed) "PASS (${cmdA.languageHint}, ${String.format(Locale.US, "%.2f", cmdA.confidence)})" else "MISS"}")
                    appendLine()
                    appendLine("B [${labelForChoice(selectedSlotB)}] · ${resB.latencyMs}ms · RTF ${VoiceLabCore.formatRtf(resB.rtf)}")
                    appendLine("  ${resB.error?.let { "ERR: $it" } ?: resB.transcript.ifBlank { "(empty)" }}")
                    if (resB.isHallucination) appendLine("  WARN hallucination: ${resB.hallucinationReasons.joinToString(", ")}")
                    append("  CMD: ${if (cmdB.passed) "PASS (${cmdB.languageHint}, ${String.format(Locale.US, "%.2f", cmdB.confidence)})" else "MISS"}")
                }
                val scrubbedSummary = LogScrubber.scrub(summaryText)
                saveLastSummary(scrubbedSummary)

                mainHandler.post {
                    resultsTv?.text = scrubbedSummary
                    diffTv?.text = buildDiffSpannable(diffTokens)
                    btnCompare?.isEnabled = true
                    setStatus("A/B comparison complete", FerriteThemeTokens.STATUS_SUCCESS)
                }
            } finally {
                isComparing.set(false)
                mainHandler.post { btnCompare?.isEnabled = true }
            }
        }
    }

    private fun runSingleSlot(slotId: String, wavBytes: ByteArray, audioDurationMs: Long): AsrTranscribeResult {
        return if (slotId == BASELINE_ANDROID_STT) {
            runAndroidSpeechRecognizer(wavBytes, audioDurationMs)
        } else {
            loopbackClient.transcribe(
                AsrTranscribeRequest(
                    wavBytes = wavBytes,
                    modelPresetId = slotId,
                    languageCode = selectedLang
                )
            )
        }
    }

    /**
     * Layer 1 Android SpeechRecognizer:
     * - Created, started, and destroyed strictly on the main thread.
     * - API 33+: strips 44-byte WAV header, injects PCM16 via ParcelFileDescriptor.createPipe(),
     *   and closes write FD explicitly after flush + in finally so recognizer receives EOF.
     * - < API 33 or OEM rejection: surfaces explicit status banner and runs live-mic fallback.
     */
    private fun runAndroidSpeechRecognizer(wavBytes: ByteArray, audioDurationMs: Long): AsrTranscribeResult {
        val startedNs = System.nanoTime()
        val resultRef = AtomicReference<AsrTranscribeResult?>(null)
        val latch = CountDownLatch(1)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            mainHandler.post {
                setStatus(
                    "API < 33: EXTRA_AUDIO_SOURCE unavailable; using live-mic SpeechRecognizer fallback",
                    FerriteThemeTokens.STATUS_WARNING
                )
                startLiveMicBaseline(selectedLang, startedNs, audioDurationMs, resultRef, latch)
            }
            latch.await(20, TimeUnit.SECONDS)
            return resultRef.get() ?: AsrTranscribeResult(
                transcript = "",
                latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L),
                rtf = 0.0,
                backend = "Android STT (live mic)",
                error = "Timed out waiting for live-mic baseline"
            )
        }

        val pcmBytes = runCatching { VoiceLabCore.stripWavHeader(wavBytes) }.getOrElse {
            return AsrTranscribeResult("", 0L, 0.0, "Android STT", error = it.message ?: "Invalid WAV")
        }
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse {
            return AsrTranscribeResult("", 0L, 0.0, "Android STT", error = "Pipe creation failed")
        }
        val readFd = pipe[0]
        val writeFd = pipe[1]
        activeWriteFd = writeFd

        mainHandler.post {
            try {
                destroySpeechRecognizerOnMain()
                if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                    runCatching { readFd.close() }
                    runCatching { writeFd.close() }
                    resultRef.set(AsrTranscribeResult("", 0L, 0.0, "Android STT", error = "System SpeechRecognizer unavailable"))
                    latch.countDown()
                    return@post
                }
                val sr = SpeechRecognizer.createSpeechRecognizer(appContext)
                speechRecognizer = sr
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onError(error: Int) {
                        runCatching { readFd.close() }
                        val ms = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                        // OEM rejected EXTRA_AUDIO_SOURCE -> surface explicit message & live-mic fallback option
                        setStatus(
                            "OEM SpeechRecognizer rejected audio pipe (code $error); tap Record or retry live-mic baseline",
                            FerriteThemeTokens.STATUS_WARNING
                        )
                        resultRef.set(
                            AsrTranscribeResult(
                                transcript = "",
                                latencyMs = ms,
                                rtf = VoiceLabCore.computeRtf(ms, audioDurationMs),
                                backend = "Android STT (PFD pipe)",
                                error = "EXTRA_AUDIO_SOURCE error $error (fallback: live mic)"
                            )
                        )
                        destroySpeechRecognizerOnMain()
                        latch.countDown()
                    }
                    override fun onResults(results: Bundle?) {
                        runCatching { readFd.close() }
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                        val scrubbed = LogScrubber.scrub(text)
                        val ms = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                        val hall = VoiceLabCore.detectHallucinations(scrubbed, audioDurationMs, lastMostlySilence)
                        resultRef.set(
                            AsrTranscribeResult(
                                transcript = scrubbed,
                                latencyMs = ms,
                                rtf = VoiceLabCore.computeRtf(ms, audioDurationMs),
                                backend = "Android STT (PFD pipe)",
                                isHallucination = hall.isNotEmpty(),
                                hallucinationReasons = hall
                            )
                        )
                        destroySpeechRecognizerOnMain()
                        latch.countDown()
                    }
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    if (selectedLang != "auto") putExtra(RecognizerIntent.EXTRA_LANGUAGE, selectedLang)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, VoiceLabCore.CHANNELS)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, VoiceLabCore.SAMPLE_RATE_HZ)
                }
                sr.startListening(intent)
            } catch (t: Throwable) {
                runCatching { readFd.close() }
                runCatching { writeFd.close() }
                resultRef.set(AsrTranscribeResult("", 0L, 0.0, "Android STT", error = LogScrubber.scrub(t.message ?: "STT error")))
                latch.countDown()
            }
        }

        // Stream PCM16 frames on ioPool and ALWAYS close write FD for explicit EOF
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { os ->
                    var offset = 0
                    while (offset < pcmBytes.size && latch.count > 0L) {
                        val len = (pcmBytes.size - offset).coerceAtMost(3200)
                        os.write(pcmBytes, offset, len)
                        offset += len
                    }
                    os.flush()
                }
            } catch (_: Throwable) {
                // Recognizer may close read end early
            } finally {
                runCatching { writeFd.close() }
                if (activeWriteFd === writeFd) activeWriteFd = null
            }
        }

        latch.await(20, TimeUnit.SECONDS)
        if (resultRef.get() == null) {
            mainHandler.post { destroySpeechRecognizerOnMain() }
            runCatching { readFd.close() }
            runCatching { writeFd.close() }
        }
        return resultRef.get() ?: AsrTranscribeResult(
            transcript = "",
            latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L),
            rtf = 0.0,
            backend = "Android STT (PFD pipe)",
            error = "Timed out"
        )
    }

    private fun startLiveMicBaseline(
        lang: String,
        startedNs: Long,
        audioDurationMs: Long,
        resultRef: AtomicReference<AsrTranscribeResult?>,
        latch: CountDownLatch
    ) {
        try {
            destroySpeechRecognizerOnMain()
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                resultRef.set(AsrTranscribeResult("", 0L, 0.0, "Android STT (live mic)", error = "System SpeechRecognizer unavailable"))
                latch.countDown()
                return
            }
            val sr = SpeechRecognizer.createSpeechRecognizer(appContext)
            speechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) {
                    val ms = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                    resultRef.set(AsrTranscribeResult("", ms, VoiceLabCore.computeRtf(ms, audioDurationMs), "Android STT (live mic)", error = "SpeechRecognizer error $error"))
                    destroySpeechRecognizerOnMain()
                    latch.countDown()
                }
                override fun onResults(results: Bundle?) {
                    val text = LogScrubber.scrub(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim())
                    val ms = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                    resultRef.set(AsrTranscribeResult(text, ms, VoiceLabCore.computeRtf(ms, audioDurationMs), "Android STT (live mic)"))
                    destroySpeechRecognizerOnMain()
                    latch.countDown()
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                if (lang != "auto") putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            }
            sr.startListening(intent)
        } catch (t: Throwable) {
            resultRef.set(AsrTranscribeResult("", 0L, 0.0, "Android STT (live mic)", error = LogScrubber.scrub(t.message ?: "error")))
            latch.countDown()
        }
    }

    private fun copyTermuxScript() {
        if (AppLockManager.isDuressSessionActive()) return
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            val token = loopbackClient.loadOrCreateToken() ?: "<PASTE_TOKEN_FROM_FERRITE>"
            val script = VoiceLabCore.buildTermuxSetupScript(
                modelPresetId = if (selectedSlotB != BASELINE_ANDROID_STT) selectedSlotB else "whisper-tiny-q5_1",
                languageCode = selectedLang,
                tokenPlaceholder = token
            )
            mainHandler.post {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Ferrite ASR Termux Worker", script))
                setStatus("Copied Termux 127.0.0.1:18423 setup script", FerriteThemeTokens.STATUS_SUCCESS)
            }
        }
    }

    private fun writeClipAtomic(wavBytes: ByteArray): File {
        val dir = clipsDir(appContext)
        if (!dir.exists()) dir.mkdirs()
        val dest = File(dir, "clip_${System.currentTimeMillis()}.wav")
        val tmp = File(dir, ".${dest.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(wavBytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.delete()
            throw IllegalStateException("Atomic clip save failed")
        }
        return dest
    }

    private fun buildAvailableModelChoices(): List<String> {
        val baseDir = File(Environment.getExternalStorageDirectory(), VoiceLabCore.SHARED_ASR_DIR_REL_PATH)
        val readyIds = VoiceLabCore.CURATED_PRESETS
            .filter { VoiceLabCore.validatePresetDirectory(it, baseDir).state == AsrInstallState.READY }
            .map { it.id }
        val fallbackIds = if (readyIds.isEmpty()) listOf("whisper-tiny-q5_1", "whisper-base-q5_1") else readyIds
        return listOf(BASELINE_ANDROID_STT) + fallbackIds
    }

    private fun labelForChoice(choice: String): String {
        if (choice == BASELINE_ANDROID_STT) return "Android STT"
        return VoiceLabCore.findPreset(choice)?.title ?: choice
    }

    private fun buildDiffSpannable(tokens: List<WordDiffToken>): CharSequence {
        if (tokens.isEmpty()) return "No transcript tokens to diff."
        val ssb = SpannableStringBuilder("Diff: ")
        tokens.forEach { t ->
            val start = ssb.length
            val prefix = when (t.kind) {
                DiffKind.SAME -> ""
                DiffKind.REMOVED -> "-"
                DiffKind.ADDED -> "+"
            }
            val color = when (t.kind) {
                DiffKind.SAME -> FerriteThemeTokens.TEXT_PRIMARY
                DiffKind.REMOVED -> FerriteThemeTokens.STATUS_ERROR
                DiffKind.ADDED -> FerriteThemeTokens.STATUS_SUCCESS
            }
            ssb.append(prefix).append(t.word).append(" ")
            ssb.setSpan(ForegroundColorSpan(color), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ssb
    }

    private fun saveLastSummary(scrubbed: String) {
        if (AppLockManager.isDuressSessionActive()) return
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putString(PREF_LAST_BENCHMARK, scrubbed.take(1200)).apply()
    }

    private fun loadSavedSummary(): String {
        if (AppLockManager.isDuressSessionActive()) return "No benchmark runs yet."
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        val raw = prefs.getString(PREF_LAST_BENCHMARK, "").orEmpty().trim()
        return if (raw.isEmpty()) "No A/B runs yet. Record a short clip and tap Run A/B Compare." else LogScrubber.scrub(raw)
    }

    private fun setStatus(msg: String, color: Int) {
        statusBannerTv?.text = msg
        statusBannerTv?.setTextColor(color)
    }

    private fun makeInnerCard(density: Float, purpleBias: Boolean): LinearLayout {
        val dp10 = (10 * density).toInt()
        val dp12 = (12 * density).toInt()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp12, dp10, dp12, dp10)
            background = FerriteThemeTokens.glassCardDrawable(
                density = density,
                radiusDp = 14f,
                denseForReading = true,
                purpleBias = purpleBias
            )
        }
    }

    private fun makeGlassButton(
        label: String,
        textColor: Int,
        fillColor: Int,
        strokeColor: Int,
        onClick: () -> Unit
    ): Button {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        return Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            minWidth = 0
            minHeight = dp(48)
            setPadding(dp(8), 0, dp(8), 0)
            setTextColor(textColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(fillColor)
                setStroke(dp(1), strokeColor)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun matchWrapBottom(bottomPx: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = bottomPx
        }

    private fun weightedBtn(heightPx: Int, weight: Float, endMarginPx: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, heightPx, weight).apply { marginEnd = endMarginPx }

    companion object {
        const val BASELINE_ANDROID_STT = "__android_stt__"
        const val PREF_LAST_BENCHMARK = "ferrite_v78_voice_lab_last_benchmark"
        private val LANG_CODES = listOf("auto", "en", "hi", "ta", "bn")

        fun clipsDir(context: Context): File = File(context.cacheDir, "voice_lab_clips")

        /**
         * Called from MainActivity.onTrimMemory() / MemoryPressureGuard to evict stale
         * temporary .wav clips without deleting the currently active recording/playback file.
         */
        fun pruneVoiceLabClips(context: Context, activeClipFile: File? = null): Int {
            val dir = clipsDir(context)
            if (!dir.exists()) return 0
            val activeCanonical = runCatching { activeClipFile?.canonicalPath }.getOrNull()
            var removed = 0
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val sameActive = activeCanonical != null && runCatching { f.canonicalPath == activeCanonical }.getOrDefault(false)
                if (!sameActive && f.delete()) {
                    removed++
                }
            }
            return removed
        }
    }
}
