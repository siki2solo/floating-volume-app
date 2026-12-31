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
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Full + Core shared controller for FERRITE v8.0 Voice-Only ASR Lab.
 *
 * Modes:
 * - Live Type: one large real-time typing text window fed directly by the active engine.
 *   Android STT runs directly on the main thread via SpeechRecognizer (zero pipe deadlock).
 * - Dual Compare: two side-by-side live typing text windows fed from strictly ONE AudioRecord
 *   16 kHz mono PCM16 stream fanned out via SharedMicFanOutCore on dedicated daemon pools.
 *
 * Engine routing:
 * - Full flavor: runs Whisper.cpp, Vosk, and sherpa-onnx natively in-app via NativeAsrBridge.
 * - Core flavor: runs Android built-in SpeechRecognizer baseline and labels native presets
 *   honestly as "Full edition native engine" / "External runner".
 *
 * Storage & security:
 * - Dual-storage model resolution via VoiceModelManager (Private noBackupFilesDir/asr_models
 *   primary + Shared Ferrite/asr_models fallback) with inline Download / Cancel controls.
 * - Full FLAG_SECURE, Duress decoy, LogScrubber, releaseAll(), and pruneVoiceLabClips() hooks.
 */
class VoiceLabController(
    private val activity: Activity,
    private val appLockManagerProvider: () -> AppLockManager?,
    private val onRequestAudioPermission: () -> Unit
) {
    enum class LabMode { LIVE_TYPE, DUAL_COMPARE }

    private val appContext: Context = activity.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val voiceFacade = NeuralVoiceFacade(appContext)
    private val modelManager = VoiceModelManager(appContext)
    private val loopbackClient = LoopbackVoiceAsrClient(appContext)

    private var sheetDialog: Dialog? = null
    private var statusBannerTv: TextView? = null
    private var admissionBannerTv: TextView? = null
    private var timerTv: TextView? = null
    private var rmsBar: ProgressBar? = null
    private var modeLiveBtn: Button? = null
    private var modeDualBtn: Button? = null
    private var btnSpeak: Button? = null
    private var btnClear: Button? = null
    private var btnCopyText: Button? = null
    private var livePaneContainer: LinearLayout? = null
    private var dualPaneContainer: LinearLayout? = null
    private var liveTextTv: TextView? = null
    private var liveMetaTv: TextView? = null
    private var liveDownloadBtn: Button? = null
    private var paneATitleTv: TextView? = null
    private var paneATextTv: TextView? = null
    private var paneAMetaTv: TextView? = null
    private var paneADownloadBtn: Button? = null
    private var paneBTitleTv: TextView? = null
    private var paneBTextTv: TextView? = null
    private var paneBMetaTv: TextView? = null
    private var paneBDownloadBtn: Button? = null
    private var diffTv: TextView? = null
    private var commandBadgeTv: TextView? = null
    private var advancedBody: LinearLayout? = null

    private val isListening = AtomicBoolean(false)
    private val isFinalizing = AtomicBoolean(false)
    private val sessionGen = AtomicLong(0L)
    @Volatile private var activeAudioRecord: AudioRecord? = null
    @Volatile private var activeSessionA: NativeAsrSession? = null
    @Volatile private var activeSessionB: NativeAsrSession? = null
    @Volatile private var activeReadFd: ParcelFileDescriptor? = null
    @Volatile private var activeWriteFd: ParcelFileDescriptor? = null
    @Volatile private var activeClipFile: File? = null
    @Volatile private var oemPipeRejected: Boolean = false
    @Volatile private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var directSttActive: Boolean = false
    private var activeWatchdogRunnable: Runnable? = null
    private var activeTimerRunnable: Runnable? = null
    private var activeFinalizeTimeoutRunnable: Runnable? = null
    private var shieldListenerRegistered: Boolean = false
    private val shieldVisibilityListener: (Boolean) -> Unit = { shielded ->
        if (shielded) {
            mainHandler.post {
                if (isListening.get() || isFinalizing.get() || directSttActive || activeAudioRecord != null) {
                    releaseAll()
                    btnSpeak?.text = "Speak & Type"
                    rmsBar?.progress = 0
                }
                setStatus("Paused while App Lock Shield is active", FerriteThemeTokens.STATUS_WARNING)
            }
        }
    }

    private var mode: LabMode = LabMode.LIVE_TYPE
    private var selectedLang: String = "auto"
    private var selectedSlotA: String = BASELINE_ANDROID_STT
    private var selectedSlotB: String = "whisper-tiny-q5_1"
    private var selectedCommandId: String = "volume_down"
    private var transcriptA: String = ""
    private var transcriptB: String = ""
    private var lastLatencyAMs: Long = 0L
    private var lastLatencyBMs: Long = 0L
    private var lastDurationMs: Long = 0L
    private var pendingStartAfterPermission: Boolean = false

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
            unregisterShieldListener()
            releaseAll()
            clearViewRefs()
            sheetDialog = null
        }
        registerShieldListener()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = FerriteThemeTokens.glassCardDrawable(
                density = density,
                radiusDp = 20f,
                denseForReading = true,
                purpleBias = true
            )
        }

        // Top Title + Flavor Subtitle + Close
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
        titleCol.addView(TextView(activity).apply {
            text = if (duress) {
                "Protected Session"
            } else if (NativeAsrBridge.isNativeAvailable()) {
                "In-App Engines: whisper.cpp · Vosk · sherpa-onnx"
            } else {
                "Core Lite · Android STT (native engines in Full edition)"
            }
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        })
        headerRow.addView(titleCol)
        headerRow.addView(
            makeGlassButton("Close", FerriteThemeTokens.TEXT_SECONDARY, FerriteThemeTokens.SURFACE_INSET, FerriteThemeTokens.STROKE_SUBTLE) {
                dialog.dismiss()
            },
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
            dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            sheetDialog = dialog
            return
        }

        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }

        // Status + Thermal/RAM Admission Banner
        statusBannerTv = TextView(activity).apply {
            text = "Ready · 16 kHz mono single-mic stream"
            setTextColor(FerriteThemeTokens.ACCENT_CYAN)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(FerriteThemeTokens.SURFACE_INSET)
                setStroke(dp(1), FerriteThemeTokens.STROKE_BLUE_RIM)
                cornerRadius = dp(10).toFloat()
            }
        }
        body.addView(statusBannerTv, matchWrapBottom(dp(6)))

        admissionBannerTv = TextView(activity).apply {
            text = "Checking RAM & thermal headroom..."
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        body.addView(admissionBannerTv)

        // Mode Switcher: Live Type vs Dual Compare
        val modeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        modeLiveBtn = makeGlassButton("Live Type", FerriteThemeTokens.TEXT_ON_ACCENT, FerriteThemeTokens.ACCENT_CYAN, FerriteThemeTokens.ACCENT_CYAN) {
            mode = LabMode.LIVE_TYPE
            refreshModeUi()
        }
        modeDualBtn = makeGlassButton("Dual Compare", FerriteThemeTokens.TEXT_PRIMARY, FerriteThemeTokens.SURFACE_INSET, FerriteThemeTokens.STROKE_SUBTLE) {
            mode = LabMode.DUAL_COMPARE
            refreshModeUi()
        }
        modeRow.addView(modeLiveBtn, weightedBtn(dp(48), 1f, dp(6)))
        modeRow.addView(modeDualBtn, weightedBtn(dp(48), 1f, 0))
        body.addView(modeRow, matchWrapBottom(dp(8)))

        // Mic Meter + Primary Speak Control
        val micCard = makeInnerCard(density, purpleBias = false)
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
        micCard.addView(meterRow, matchWrapBottom(dp(8)))

        val actionRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnSpeak = makeGlassButton("Speak & Type", FerriteThemeTokens.TEXT_ON_ACCENT, FerriteThemeTokens.ACCENT_BLUE, FerriteThemeTokens.ACCENT_CYAN) {
            toggleLiveCapture()
        }
        btnCopyText = makeGlassButton("Copy", FerriteThemeTokens.TEXT_PRIMARY, FerriteThemeTokens.SURFACE_INSET, FerriteThemeTokens.STROKE_BLUE_RIM) {
            copyTranscripts()
        }
        btnClear = makeGlassButton("Clear", FerriteThemeTokens.STATUS_ERROR, FerriteThemeTokens.SURFACE_INSET, FerriteThemeTokens.STATUS_ERROR) {
            clearTranscripts()
        }
        actionRow.addView(btnSpeak, weightedBtn(dp(48), 1.4f, dp(6)))
        actionRow.addView(btnCopyText, weightedBtn(dp(48), 0.7f, dp(6)))
        actionRow.addView(btnClear, weightedBtn(dp(48), 0.7f, 0))
        micCard.addView(actionRow)
        body.addView(micCard, matchWrapBottom(dp(8)))

        // Language chips
        val langRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val langBtns = mutableMapOf<String, Button>()
        LANG_CODES.forEach { code ->
            val b = makeGlassButton(
                code,
                if (selectedLang == code) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY,
                if (selectedLang == code) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.SURFACE_INSET,
                if (selectedLang == code) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.STROKE_SUBTLE
            ) {
                selectedLang = code
                langBtns.forEach { (k, btn) ->
                    val on = k == selectedLang
                    btn.setTextColor(if (on) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY)
                    btn.background = pillDrawable(::dp, on, FerriteThemeTokens.ACCENT_CYAN)
                }
            }
            langBtns[code] = b
            langRow.addView(b, weightedBtn(dp(48), 1f, if (code != LANG_CODES.last()) dp(4) else 0))
        }
        body.addView(langRow, matchWrapBottom(dp(8)))

        // Model selectors
        val choices = buildAllModelChoices()
        val selectorRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        selectorRow.addView(
            makeGlassButton("Cycle A", FerriteThemeTokens.TEXT_PRIMARY, FerriteThemeTokens.SURFACE_INSET, FerriteThemeTokens.ACCENT_CYAN) {
                val idx = choices.indexOf(selectedSlotA).let { if (it < 0) 0 else (it + 1) % choices.size }
                selectedSlotA = choices[idx]
                voiceFacade.setActiveAsrSlotA(selectedSlotA)
                refreshPaneMetadata()
                refreshAdmissionBanner()
            },
            weightedBtn(dp(48), 1f, dp(6))
        )
        selectorRow.addView(
            makeGlassButton("Cycle B", FerriteThemeTokens.TEXT_PRIMARY, FerriteThemeTokens.SURFACE_INSET, FerriteThemeTokens.ACCENT_PURPLE) {
                val idx = choices.indexOf(selectedSlotB).let { if (it < 0) 0 else (it + 1) % choices.size }
                selectedSlotB = choices[idx]
                voiceFacade.setActiveAsrSlotB(selectedSlotB)
                refreshPaneMetadata()
                refreshAdmissionBanner()
            },
            weightedBtn(dp(48), 1f, 0)
        )
        body.addView(selectorRow, matchWrapBottom(dp(8)))

        // LIVE TYPE Single Window
        livePaneContainer = makeInnerCard(density, purpleBias = false).apply {
            liveMetaTv = TextView(activity).apply {
                setTextColor(FerriteThemeTokens.ACCENT_CYAN)
                textSize = 10f
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            }
            addView(liveMetaTv, matchWrapBottom(dp(4)))
            liveTextTv = TextView(activity).apply {
                text = "Tap Speak & Type to stream words live here..."
                setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
                textSize = 14f
                minHeight = dp(112)
                setTextIsSelectable(true)
            }
            addView(liveTextTv, matchWrapBottom(dp(6)))
            liveDownloadBtn = makeGlassButton("Download Model", FerriteThemeTokens.TEXT_ON_ACCENT, FerriteThemeTokens.ACCENT_CYAN, FerriteThemeTokens.ACCENT_BLUE) {
                triggerInlineDownload(selectedSlotA)
            }
            addView(liveDownloadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        }
        body.addView(livePaneContainer, matchWrapBottom(dp(8)))

        // DUAL COMPARE Side-by-Side Live Windows
        dualPaneContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        val paneA = makeInnerCard(density, purpleBias = false).apply {
            paneATitleTv = TextView(activity).apply {
                setTextColor(FerriteThemeTokens.ACCENT_CYAN)
                textSize = 10f
                typeface = Typeface.MONOSPACE
            }
            addView(paneATitleTv, matchWrapBottom(dp(4)))
            paneATextTv = TextView(activity).apply {
                text = "Window A waiting..."
                setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
                textSize = 12f
                minHeight = dp(128)
                setTextIsSelectable(true)
            }
            addView(paneATextTv, matchWrapBottom(dp(4)))
            paneAMetaTv = TextView(activity).apply {
                text = "0ms · drops 0"
                setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
                textSize = 9f
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            }
            addView(paneAMetaTv, matchWrapBottom(dp(4)))
            paneADownloadBtn = makeGlassButton("Download A", FerriteThemeTokens.TEXT_ON_ACCENT, FerriteThemeTokens.ACCENT_CYAN, FerriteThemeTokens.ACCENT_BLUE) {
                triggerInlineDownload(selectedSlotA)
            }
            addView(paneADownloadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        }
        val paneB = makeInnerCard(density, purpleBias = true).apply {
            paneBTitleTv = TextView(activity).apply {
                setTextColor(FerriteThemeTokens.ACCENT_PURPLE)
                textSize = 10f
                typeface = Typeface.MONOSPACE
            }
            addView(paneBTitleTv, matchWrapBottom(dp(4)))
            paneBTextTv = TextView(activity).apply {
                text = "Window B waiting..."
                setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
                textSize = 12f
                minHeight = dp(128)
                setTextIsSelectable(true)
            }
            addView(paneBTextTv, matchWrapBottom(dp(4)))
            paneBMetaTv = TextView(activity).apply {
                text = "0ms · drops 0"
                setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
                textSize = 9f
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            }
            addView(paneBMetaTv, matchWrapBottom(dp(4)))
            paneBDownloadBtn = makeGlassButton("Download B", FerriteThemeTokens.TEXT_ON_ACCENT, FerriteThemeTokens.ACCENT_PURPLE, FerriteThemeTokens.ACCENT_BLUE) {
                triggerInlineDownload(selectedSlotB)
            }
            addView(paneBDownloadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        }
        dualPaneContainer?.addView(paneA, weightedBtn(ViewGroup.LayoutParams.WRAP_CONTENT, 1f, dp(6)))
        dualPaneContainer?.addView(paneB, weightedBtn(ViewGroup.LayoutParams.WRAP_CONTENT, 1f, 0))
        body.addView(dualPaneContainer, matchWrapBottom(dp(8)))

        // Live Diff & Command Scoring Card
        val diffCard = makeInnerCard(density, purpleBias = false)
        diffTv = TextView(activity).apply {
            text = "Live word diff appears after Dual Compare."
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        diffCard.addView(diffTv, matchWrapBottom(dp(6)))
        val cmdScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
        val cmdRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val cmdButtons = mutableMapOf<String, Button>()
        VoiceLabCore.FERRITE_COMMANDS.forEach { cmd ->
            val b = makeGlassButton(
                cmd.label,
                if (selectedCommandId == cmd.id) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY,
                if (selectedCommandId == cmd.id) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.SURFACE_INSET,
                if (selectedCommandId == cmd.id) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.STROKE_SUBTLE
            ) {
                selectedCommandId = cmd.id
                cmdButtons.forEach { (id, btn) ->
                    val on = id == selectedCommandId
                    btn.setTextColor(if (on) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY)
                    btn.background = pillDrawable(::dp, on, FerriteThemeTokens.ACCENT_PURPLE)
                }
                updateCommandScoreReadout()
            }
            cmdButtons[cmd.id] = b
            cmdRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) })
        }
        cmdScroll.addView(cmdRow)
        diffCard.addView(cmdScroll, matchWrapBottom(dp(4)))
        commandBadgeTv = TextView(activity).apply {
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 10f
            typeface = Typeface.MONOSPACE
        }
        diffCard.addView(commandBadgeTv)
        body.addView(diffCard, matchWrapBottom(dp(8)))

        // Collapsed Advanced Termux Worker Section
        val advToggle = makeGlassButton("Advanced: Optional Termux Runner (127.0.0.1:18423)", FerriteThemeTokens.TEXT_SECONDARY, FerriteThemeTokens.SURFACE_ELEVATED, FerriteThemeTokens.STROKE_SUBTLE) {
            val cur = advancedBody ?: return@makeGlassButton
            cur.visibility = if (cur.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        body.addView(advToggle, matchWrapBottom(dp(4)))
        advancedBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(
                makeGlassButton("Copy Termux Setup Script (127.0.0.1:18423)", FerriteThemeTokens.TEXT_PRIMARY, FerriteThemeTokens.SURFACE_INSET, FerriteThemeTokens.STROKE_PURPLE_RIM) {
                    copyTermuxScript()
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
            )
        }
        body.addView(advancedBody, matchWrapBottom(dp(6)))

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(root)
        dialog.show()
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.88f).toInt()
        dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.95f).toInt(), maxH)
        sheetDialog = dialog

        refreshModeUi()
        refreshPaneMetadata()
        refreshAdmissionBanner()
        updateCommandScoreReadout()
    }

    fun onRecordAudioPermissionResult(granted: Boolean) {
        if (granted) {
            setStatus("Microphone permission granted", FerriteThemeTokens.STATUS_SUCCESS)
            if (pendingStartAfterPermission) {
                pendingStartAfterPermission = false
                startLiveCapture()
            }
        } else {
            pendingStartAfterPermission = false
            setStatus("RECORD_AUDIO denied — enable mic permission to speak & type", FerriteThemeTokens.STATUS_ERROR)
        }
    }

    private fun registerShieldListener() {
        if (!shieldListenerRegistered) {
            shieldListenerRegistered = true
            DeviceAppLockOverlay.addShieldVisibilityListener(shieldVisibilityListener)
        }
    }

    private fun unregisterShieldListener() {
        if (shieldListenerRegistered) {
            shieldListenerRegistered = false
            DeviceAppLockOverlay.removeShieldVisibilityListener(shieldVisibilityListener)
        }
    }

    fun releaseAll() {
        unregisterShieldListener()
        isListening.set(false)
        isFinalizing.set(false)
        directSttActive = false
        sessionGen.incrementAndGet()
        cancelScheduledRunnables()
        loopbackClient.cancelInFlight()
        closePipeFdsSafely()
        val sessA = activeSessionA
        val sessB = activeSessionB
        activeSessionA = null
        activeSessionB = null
        NativeAsrBridge.releaseSessionAsync(sessA)
        NativeAsrBridge.releaseSessionAsync(sessB)
        val rec = activeAudioRecord
        activeAudioRecord = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
            }
            FerriteExecutors.executeIo { runCatching { rec.release() } }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroySpeechRecognizerOnMain()
        } else {
            mainHandler.post { destroySpeechRecognizerOnMain() }
        }
    }

    private fun cancelScheduledRunnables() {
        activeWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        activeWatchdogRunnable = null
        activeTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        activeTimerRunnable = null
        activeFinalizeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        activeFinalizeTimeoutRunnable = null
    }

    private fun closePipeFdsSafely() {
        val r = activeReadFd
        val w = activeWriteFd
        activeReadFd = null
        activeWriteFd = null
        runCatching { w?.close() }
        runCatching { r?.close() }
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
        if (d != null && d.isShowing) runCatching { d.dismiss() }
    }

    private fun clearViewRefs() {
        statusBannerTv = null
        admissionBannerTv = null
        timerTv = null
        rmsBar = null
        modeLiveBtn = null
        modeDualBtn = null
        btnSpeak = null
        btnClear = null
        btnCopyText = null
        livePaneContainer = null
        dualPaneContainer = null
        liveTextTv = null
        liveMetaTv = null
        liveDownloadBtn = null
        paneATitleTv = null
        paneATextTv = null
        paneAMetaTv = null
        paneADownloadBtn = null
        paneBTitleTv = null
        paneBTextTv = null
        paneBMetaTv = null
        paneBDownloadBtn = null
        diffTv = null
        commandBadgeTv = null
        advancedBody = null
    }

    private fun refreshModeUi() {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val isLive = mode == LabMode.LIVE_TYPE
        modeLiveBtn?.setTextColor(if (isLive) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY)
        modeLiveBtn?.background = pillDrawable(dp, isLive, FerriteThemeTokens.ACCENT_CYAN)
        modeDualBtn?.setTextColor(if (!isLive) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY)
        modeDualBtn?.background = pillDrawable(dp, !isLive, FerriteThemeTokens.ACCENT_PURPLE)
        livePaneContainer?.visibility = if (isLive) View.VISIBLE else View.GONE
        dualPaneContainer?.visibility = if (isLive) View.GONE else View.VISIBLE
        refreshAdmissionBanner()
    }

    private fun refreshPaneMetadata() {
        val metaA = slotStatusLine(selectedSlotA)
        val metaB = slotStatusLine(selectedSlotB)
        liveMetaTv?.text = metaA.first
        liveDownloadBtn?.visibility = if (metaA.second) View.VISIBLE else View.GONE
        liveDownloadBtn?.text = metaA.third

        paneATitleTv?.text = "A · ${labelForChoice(selectedSlotA)}"
        paneAMetaTv?.text = "${lastLatencyAMs}ms · drops ${NativeAsrBridge.getDroppedFrames(activeSessionA)}"
        paneADownloadBtn?.visibility = if (metaA.second) View.VISIBLE else View.GONE
        paneADownloadBtn?.text = metaA.third

        paneBTitleTv?.text = "B · ${labelForChoice(selectedSlotB)}"
        paneBMetaTv?.text = "${lastLatencyBMs}ms · drops ${NativeAsrBridge.getDroppedFrames(activeSessionB)}"
        paneBDownloadBtn?.visibility = if (metaB.second) View.VISIBLE else View.GONE
        paneBDownloadBtn?.text = metaB.third
    }

    private fun slotStatusLine(slotId: String): Triple<String, Boolean, String> {
        if (slotId == BASELINE_ANDROID_STT) {
            return Triple("Android STT · Built-in", false, "")
        }
        val preset = VoiceLabCore.findPreset(slotId) ?: return Triple(slotId, false, "")
        if (preset.nativeOnly && !NativeAsrBridge.isNativeAvailable()) {
            return Triple("${preset.title} · Full edition native engine", false, "")
        }
        if (preset.engineKind == EngineKind.LOOPBACK) {
            return Triple("${preset.title} · External runner", false, "")
        }
        if (modelManager.isDownloading(preset.id)) {
            val prog = modelManager.getProgress(preset.id)
            val txt = if ((prog?.downloadedBytes ?: 0L) == 0L && (prog?.totalBytes ?: 0L) <= 0L) {
                prog?.currentFileLabel?.ifBlank { "Connecting…" } ?: "Connecting…"
            } else {
                SharedMicFanOutCore.formatDownloadProgressText(
                    prog?.downloadedBytes ?: 0L,
                    prog?.totalBytes ?: 0L,
                    prog?.speedMbPerSec ?: 0.0
                )
            }
            return Triple("${preset.title} · $txt", true, "Cancel")
        }
        val resolved = modelManager.resolvePreset(preset)
        if (resolved != null) {
            return Triple("${preset.title} · ${preset.engineKind.label} · ${resolved.location.label}", false, "")
        }
        val partialBytes = modelManager.getPartialBytes(preset)
        if (partialBytes > 0L) {
            val retryLbl = SharedMicFanOutCore.formatRetryFromPartLabel(partialBytes)
            return Triple("${preset.title} · Interrupted (.part saved)", !preset.importFirst, retryLbl)
        }
        val label = if (preset.importFirst) "Import in Storage" else "Download ${preset.sizeLabel}"
        return Triple("${preset.title} · Not installed", !preset.importFirst, label)
    }

    private fun refreshAdmissionBanner() {
        val sample = MemoryPressureAndroidHelper.sample(appContext)
        val ramA = VoiceLabCore.findPreset(selectedSlotA)?.estimatedRamMb ?: 40
        val ramB = VoiceLabCore.findPreset(selectedSlotB)?.estimatedRamMb ?: 40
        val adm = SharedMicFanOutCore.evaluateDualEngineAdmission(
            availRamMb = sample.availableRamMb,
            ramAMb = ramA,
            ramBMb = ramB,
            thermalStatus = sample.thermalStatus,
            isDualMode = (mode == LabMode.DUAL_COMPARE)
        )
        admissionBannerTv?.text = adm.reason
        admissionBannerTv?.setTextColor(
            when {
                !adm.allowed -> FerriteThemeTokens.STATUS_ERROR
                adm.shouldThrottle -> FerriteThemeTokens.STATUS_WARNING
                else -> FerriteThemeTokens.TEXT_SECONDARY
            }
        )
    }

    private fun triggerInlineDownload(slotId: String) {
        val preset = VoiceLabCore.findPreset(slotId) ?: return
        if (modelManager.isDownloading(preset.id)) {
            modelManager.cancelDownload(preset.id)
            setStatus("Cancelled ${preset.title} download", FerriteThemeTokens.TEXT_SECONDARY)
            refreshPaneMetadata()
            return
        }
        setStatus("Connecting… ${preset.title}", FerriteThemeTokens.ACCENT_CYAN)
        modelManager.startOrResumeDownload(preset, NativeAsrBridge.isNativeAvailable()) { p ->
            when (p.phase) {
                AsrDownloadPhase.DOWNLOADING -> {
                    val label = if (p.downloadedBytes == 0L && p.totalBytes <= 0L) {
                        p.currentFileLabel.ifBlank { "Connecting…" }
                    } else {
                        "${preset.title} · ${SharedMicFanOutCore.formatDownloadProgressText(p.downloadedBytes, p.totalBytes, p.speedMbPerSec)}"
                    }
                    setStatus(label, FerriteThemeTokens.ACCENT_CYAN)
                    refreshPaneMetadata()
                }
                AsrDownloadPhase.EXTRACTING, AsrDownloadPhase.VERIFYING -> {
                    setStatus(p.currentFileLabel.ifBlank { "Verifying…" }, FerriteThemeTokens.ACCENT_PURPLE)
                    refreshPaneMetadata()
                }
                AsrDownloadPhase.COMPLETE -> {
                    setStatus("${preset.title} ready in Private storage", FerriteThemeTokens.STATUS_SUCCESS)
                    refreshPaneMetadata()
                }
                AsrDownloadPhase.PAUSED -> {
                    setStatus("${preset.title} paused", FerriteThemeTokens.STATUS_WARNING)
                    refreshPaneMetadata()
                }
                AsrDownloadPhase.CANCELLED -> {
                    setStatus("${preset.title} cancelled", FerriteThemeTokens.TEXT_SECONDARY)
                    refreshPaneMetadata()
                }
                AsrDownloadPhase.ERROR -> {
                    setStatus("Download error: ${p.error ?: "failed"}", FerriteThemeTokens.STATUS_ERROR)
                    refreshPaneMetadata()
                }
                else -> {}
            }
        }
        refreshPaneMetadata()
    }

    private fun toggleLiveCapture() {
        if (AppLockManager.isDuressSessionActive()) return
        if (DeviceAppLockOverlay.isShieldOrAudioGuardActive()) {
            setStatus("Paused while App Lock Shield is active", FerriteThemeTokens.STATUS_WARNING)
            return
        }
        if (isFinalizing.get()) {
            setStatus("Finalizing transcripts…", FerriteThemeTokens.ACCENT_CYAN)
            return
        }
        if (isListening.get()) {
            stopLiveCapture()
            return
        }
        val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            pendingStartAfterPermission = true
            setStatus("Requesting RECORD_AUDIO permission…", FerriteThemeTokens.STATUS_WARNING)
            onRequestAudioPermission()
            return
        }
        startLiveCapture()
    }

    private fun stopLiveCapture() {
        val myGen = sessionGen.get()
        isListening.set(false)
        isFinalizing.set(true)
        btnSpeak?.text = "Finalizing…"
        setStatus("Finalizing…", FerriteThemeTokens.ACCENT_CYAN)
        activeTimerRunnable?.let { mainHandler.removeCallbacks(it) }
        activeTimerRunnable = null

        if (directSttActive) {
            runCatching { speechRecognizer?.stopListening() }
            val timeoutRun = Runnable {
                if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get()) && isFinalizing.get()) {
                    directSttActive = false
                    destroySpeechRecognizerOnMain()
                    finishUiAfterCapture(myGen, "Session complete (${VoiceLabCore.formatDurationSec(lastDurationMs)})", FerriteThemeTokens.STATUS_SUCCESS)
                }
            }
            activeFinalizeTimeoutRunnable = timeoutRun
            mainHandler.postDelayed(timeoutRun, 2_500L)
            return
        }

        // Unblock AudioRecord.read() immediately so the capture loop flushes tails and exits cleanly.
        runCatching {
            activeAudioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
            }
        }
    }

    private fun preflightNativeSlot(slotId: String): Pair<Boolean, String?> {
        if (slotId == BASELINE_ANDROID_STT) return true to null
        val preset = VoiceLabCore.findPreset(slotId) ?: return false to "Unknown model preset"
        if (preset.engineKind == EngineKind.LOOPBACK) return true to null
        if (!NativeAsrBridge.isNativeAvailable()) {
            return false to "Full edition native engine required"
        }
        val resolved = modelManager.resolvePreset(preset)
        if (resolved == null) {
            return false to "${preset.title} not downloaded — tap Download below"
        }
        return true to null
    }

    private fun finishUiAfterCapture(myGen: Long, statusMsg: String, statusColor: Int) {
        if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
        cancelScheduledRunnables()
        isListening.set(false)
        isFinalizing.set(false)
        directSttActive = false
        btnSpeak?.text = "Speak & Type"
        rmsBar?.progress = 0
        updateDiffAndCommands()
        setStatus(statusMsg, statusColor)
    }

    private fun startLiveCapture() {
        if (AppLockManager.isDuressSessionActive() || isListening.get() || isFinalizing.get()) return
        if (DeviceAppLockOverlay.isShieldOrAudioGuardActive()) {
            setStatus("Paused while App Lock Shield is active", FerriteThemeTokens.STATUS_WARNING)
            return
        }
        cancelScheduledRunnables()
        // Mutual memory arbitration: release idle local LLM if headroom is tight before loading native ASR
        val hasNativeSlot = (selectedSlotA != BASELINE_ANDROID_STT && VoiceLabCore.findPreset(selectedSlotA)?.nativeOnly == true) ||
            (mode == LabMode.DUAL_COMPARE && selectedSlotB != BASELINE_ANDROID_STT && VoiceLabCore.findPreset(selectedSlotB)?.nativeOnly == true)
        if (hasNativeSlot) {
            val sample = MemoryPressureAndroidHelper.sample(appContext)
            if (sample.isLowMemory || sample.thermalSevere || (sample.availableRamMb in 1..1400)) {
                runCatching { AsmModelOrchestrator.getInstance(appContext).unloadIdleForVoice() }
            }
        }
        val isDual = mode == LabMode.DUAL_COMPARE
        val sttInA = selectedSlotA == BASELINE_ANDROID_STT
        val sttInB = isDual && selectedSlotB == BASELINE_ANDROID_STT

        // Pre-flight check BEFORE opening AudioRecord so missing models fail fast cleanly.
        val pfA = if (!sttInA) preflightNativeSlot(selectedSlotA) else (true to null)
        val pfB = if (isDual && !sttInB) preflightNativeSlot(selectedSlotB) else (true to null)
        if (!isDual && !sttInA && !pfA.first) {
            val msg = pfA.second ?: "Model not ready"
            liveTextTv?.text = msg
            setStatus(msg, FerriteThemeTokens.STATUS_ERROR)
            return
        }
        if (isDual && !sttInA && !sttInB && !pfA.first && !pfB.first) {
            val msg = "Neither Slot A nor Slot B is installed — download a model first"
            paneATextTv?.text = pfA.second ?: "Not installed"
            paneBTextTv?.text = pfB.second ?: "Not installed"
            setStatus(msg, FerriteThemeTokens.STATUS_ERROR)
            return
        }

        val myGen = sessionGen.incrementAndGet()
        transcriptA = ""
        transcriptB = ""
        lastLatencyAMs = 0L
        lastLatencyBMs = 0L
        lastDurationMs = 0L
        liveTextTv?.text = ""
        paneATextTv?.text = ""
        paneBTextTv?.text = ""
        timerTv?.text = "0.0s / 30.0s"
        rmsBar?.progress = 0

        val startMs = System.currentTimeMillis()

        // Single-window Live Type with Android STT runs directly on main thread (NO AudioRecord, NO pipe).
        if (!isDual && sttInA) {
            startDirectAndroidStt(myGen = myGen, startMs = startMs, preferOffline = false, allowRetry = true)
            return
        }

        val sample = MemoryPressureAndroidHelper.sample(appContext)
        val ramA = VoiceLabCore.findPreset(selectedSlotA)?.estimatedRamMb ?: 40
        val ramB = VoiceLabCore.findPreset(selectedSlotB)?.estimatedRamMb ?: 40
        val adm = SharedMicFanOutCore.evaluateDualEngineAdmission(
            availRamMb = sample.availableRamMb,
            ramAMb = ramA,
            ramBMb = ramB,
            thermalStatus = sample.thermalStatus,
            isDualMode = isDual
        )
        if (!adm.allowed) {
            setStatus(adm.reason, FerriteThemeTokens.STATUS_ERROR)
            return
        }

        diffTv?.text = if (isDual) "Streaming both windows from 1 mic…" else "Loading engine & listening…"
        isListening.set(true)
        btnSpeak?.text = "Stop"
        setStatus(
            if (isDual) "Preparing dual stream (1 mic → 2 windows)…" else "Loading model…",
            FerriteThemeTokens.STATUS_WARNING
        )

        var sttPipeWrite: ParcelFileDescriptor? = null
        val routing = SharedMicFanOutCore.decideSttRouting(Build.VERSION.SDK_INT, oemPipeRejected)
        val usePfdPipeForStt = isDual && (sttInA || sttInB) && routing == SttRoutingMode.PFD_PIPE_SHARED

        if (usePfdPipeForStt) {
            val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()
            if (pipe != null) {
                val readFd = pipe[0]
                sttPipeWrite = pipe[1]
                activeReadFd = readFd
                activeWriteFd = sttPipeWrite
                mainHandler.post {
                    if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get()) && isListening.get()) {
                        startAndroidSttFromPipe(myGen, readFd, isSlotB = sttInB && !sttInA, startMs = startMs)
                    } else {
                        closePipeFdsSafely()
                    }
                }
            } else {
                oemPipeRejected = true
                setStatus("STT pipe unavailable — native engine running; use Live Type for Android STT", FerriteThemeTokens.STATUS_WARNING)
            }
        } else if (isDual && (sttInA || sttInB)) {
            val fallbackMsg = "OEM/API STT pipe unavailable — clip saved; use Live Type for Android STT"
            if (sttInB && !sttInA) paneBTextTv?.text = fallbackMsg else paneATextTv?.text = fallbackMsg
            setStatus(fallbackMsg, FerriteThemeTokens.STATUS_WARNING)
        }

        if (!sttInA) {
            activeSessionA = createNativeSlotSession(myGen, selectedSlotA, isSlotB = false, adm, startMs)
        }
        if (isDual && !sttInB) {
            activeSessionB = createNativeSlotSession(myGen, selectedSlotB, isSlotB = true, adm, startMs)
        }

        val minBuf = AudioRecord.getMinBufferSize(
            VoiceLabCore.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SharedMicFanOutCore.CHUNK_BYTES * 2)

        val scheduled = FerriteExecutors.executeVoiceMic {
            var recorder: AudioRecord? = null
            val pcmBuffer = ByteArrayOutputStream(VoiceLabCore.BYTES_PER_SECOND * 4)
            var allZeroAccumMs = 0L
            var warnedAllZero = false
            try {
                recorder = openAudioRecordWithFallback(minBuf * 2, myGen)
                activeAudioRecord = recorder

                val chunk = ByteArray(SharedMicFanOutCore.CHUNK_BYTES)
                val pipeOs = sttPipeWrite?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
                try {
                    while (isListening.get() && SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get()) && pcmBuffer.size() < VoiceLabCore.MAX_PCM_BYTES) {
                        val remaining = VoiceLabCore.MAX_PCM_BYTES - pcmBuffer.size()
                        val read = recorder.read(chunk, 0, chunk.size.coerceAtMost(remaining))
                        if (read > 0) {
                            pcmBuffer.write(chunk, 0, read)
                            val samples = SharedMicFanOutCore.pcm16BytesToShorts(chunk, read)
                            activeSessionA?.feedPcm16(samples)
                            activeSessionB?.feedPcm16(samples)
                            if (pipeOs != null && activeWriteFd != null) {
                                runCatching {
                                    pipeOs.write(chunk, 0, read)
                                    pipeOs.flush()
                                }
                            }
                            val chunkMs = (read.toLong() * 1000L) / VoiceLabCore.BYTES_PER_SECOND.toLong()
                            if (SharedMicFanOutCore.isAllZeroPcm16(samples)) {
                                allZeroAccumMs += chunkMs
                                if (allZeroAccumMs >= 2_000L && !warnedAllZero) {
                                    warnedAllZero = true
                                    mainHandler.post {
                                        if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                                            setStatus("Mic returning all zeros — check mute or mic access", FerriteThemeTokens.STATUS_WARNING)
                                        }
                                    }
                                }
                            } else {
                                allZeroAccumMs = 0L
                                warnedAllZero = false
                            }
                            val (db, _) = VoiceLabCore.computeRmsAndPeak(chunk.copyOfRange(0, read))
                            val level = ((db + 60.0) * (100.0 / 60.0)).toInt().coerceIn(0, 100)
                            val durMs = (pcmBuffer.size().toLong() * 1000L) / VoiceLabCore.BYTES_PER_SECOND.toLong()
                            lastDurationMs = durMs
                            mainHandler.post {
                                if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                                    rmsBar?.progress = level
                                    timerTv?.text = "${VoiceLabCore.formatDurationSec(durMs)} / 30.0s"
                                    paneAMetaTv?.text = "${lastLatencyAMs}ms · drops ${NativeAsrBridge.getDroppedFrames(activeSessionA)}"
                                    paneBMetaTv?.text = "${lastLatencyBMs}ms · drops ${NativeAsrBridge.getDroppedFrames(activeSessionB)}"
                                }
                            }
                        } else if (read < 0) {
                            break
                        }
                    }
                } finally {
                    runCatching { pipeOs?.close() }
                    if (activeWriteFd === sttPipeWrite) activeWriteFd = null
                }

                // Transition UI cleanly to Finalizing while native tails flush off-main with bounded latch.
                isListening.set(false)
                isFinalizing.set(true)
                mainHandler.post {
                    if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                        btnSpeak?.text = "Finalizing…"
                        setStatus("Finalizing…", FerriteThemeTokens.ACCENT_CYAN)
                    }
                }

                val sessA = activeSessionA
                val sessB = activeSessionB
                sessA?.flushAndClose()
                sessB?.flushAndClose()

                val rawPcm = pcmBuffer.toByteArray()
                val evenLen = rawPcm.size - (rawPcm.size % 2)
                if (evenLen > 0) {
                    val wav = VoiceLabCore.buildWav16kMono(rawPcm.copyOf(evenLen))
                    activeClipFile = writeClipAtomic(wav)
                    if (isDual && selectedSlotB != BASELINE_ANDROID_STT && VoiceLabCore.findPreset(selectedSlotB)?.engineKind == EngineKind.LOOPBACK) {
                        val res = loopbackClient.transcribe(AsrTranscribeRequest(wav, selectedSlotB, selectedLang))
                        if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                            transcriptB = res.error?.let { "ERR: $it" } ?: res.transcript
                            lastLatencyBMs = res.latencyMs
                            mainHandler.post {
                                if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                                    paneBTextTv?.text = transcriptB
                                }
                            }
                        }
                    }
                }

                sessA?.awaitCompletion(2_500L)
                sessB?.awaitCompletion(2_500L)
                if (activeSessionA === sessA) activeSessionA = null
                if (activeSessionB === sessB) activeSessionB = null
                NativeAsrBridge.releaseSessionAsync(sessA)
                NativeAsrBridge.releaseSessionAsync(sessB)

                mainHandler.post {
                    finishUiAfterCapture(
                        myGen,
                        "Session complete (${VoiceLabCore.formatDurationSec(lastDurationMs)})",
                        FerriteThemeTokens.STATUS_SUCCESS
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    finishUiAfterCapture(
                        myGen,
                        "Mic error: ${LogScrubber.scrub(t.message ?: "error")}",
                        FerriteThemeTokens.STATUS_ERROR
                    )
                }
            } finally {
                isListening.set(false)
                runCatching {
                    recorder?.let {
                        if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                        it.release()
                    }
                }
                if (activeAudioRecord === recorder) activeAudioRecord = null
            }
        }
        if (!scheduled) {
            closePipeFdsSafely()
            NativeAsrBridge.releaseSessionAsync(activeSessionA)
            NativeAsrBridge.releaseSessionAsync(activeSessionB)
            activeSessionA = null
            activeSessionB = null
            finishUiAfterCapture(myGen, "Mic worker busy — try again", FerriteThemeTokens.STATUS_ERROR)
        }
    }

    private fun openAudioRecordWithFallback(bufferSizeBytes: Int, myGen: Long): AudioRecord {
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        var lastError: Throwable? = null
        for ((idx, source) in sources.withIndex()) {
            var candidate: AudioRecord? = null
            try {
                candidate = AudioRecord(
                    source,
                    VoiceLabCore.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes
                )
                if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord init failed (source=$source)")
                }
                candidate.startRecording()
                if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("AudioRecord failed to start (source=$source)")
                }
                if (idx > 0) {
                    mainHandler.post {
                        if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                            setStatus("Listening live (MIC fallback)…", FerriteThemeTokens.STATUS_WARNING)
                        }
                    }
                }
                return candidate
            } catch (t: Throwable) {
                lastError = t
                runCatching {
                    candidate?.let {
                        if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                        it.release()
                    }
                }
            }
        }
        throw lastError ?: IllegalStateException("AudioRecord unavailable on this device")
    }

    private fun startDirectAndroidStt(
        myGen: Long,
        startMs: Long,
        preferOffline: Boolean,
        allowRetry: Boolean
    ) {
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            liveTextTv?.text = "Android SpeechRecognizer unavailable — install/enable Google Speech Services or download an in-app model."
            setStatus("Android SpeechRecognizer unavailable on this device", FerriteThemeTokens.STATUS_ERROR)
            return
        }
        destroySpeechRecognizerOnMain()
        directSttActive = true
        isListening.set(true)
        btnSpeak?.text = "Stop"
        setStatus("Listening live (Android STT)…", FerriteThemeTokens.STATUS_WARNING)

        val tick = object : Runnable {
            override fun run() {
                if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get()) || !isListening.get()) return
                val dur = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                lastDurationMs = dur
                timerTv?.text = "${VoiceLabCore.formatDurationSec(dur)} / 30.0s"
                if (dur >= 30_000L) {
                    stopLiveCapture()
                } else {
                    mainHandler.postDelayed(this, 200L)
                }
            }
        }
        activeTimerRunnable = tick
        mainHandler.postDelayed(tick, 200L)

        try {
            val sr = SpeechRecognizer.createSpeechRecognizer(appContext)
            speechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    setStatus("Listening — speak now…", FerriteThemeTokens.STATUS_WARNING)
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    val level = ((rmsdB + 2f) * 10f).toInt().coerceIn(0, 100)
                    rmsBar?.progress = level
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    setStatus("Finalizing…", FerriteThemeTokens.ACCENT_CYAN)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onPartialResults(partialResults: Bundle?) {
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    val txt = LogScrubber.scrub(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
                    if (txt.isEmpty()) return
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                    transcriptA = txt
                    lastLatencyAMs = elapsed
                    liveTextTv?.text = txt
                    paneATextTv?.text = txt
                    updateDiffAndCommands()
                }
                override fun onError(error: Int) {
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    if (allowRetry && preferOffline && SharedMicFanOutCore.isOfflineRetryableSttError(error)) {
                        setStatus("Offline pack unavailable — retrying online…", FerriteThemeTokens.STATUS_WARNING)
                        startDirectAndroidStt(myGen, startMs, preferOffline = false, allowRetry = false)
                        return
                    }
                    val desc = SharedMicFanOutCore.describeSpeechRecognizerError(error)
                    destroySpeechRecognizerOnMain()
                    if (transcriptA.isBlank()) {
                        liveTextTv?.text = desc
                    }
                    finishUiAfterCapture(myGen, desc, FerriteThemeTokens.STATUS_ERROR)
                }
                override fun onResults(results: Bundle?) {
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    val txt = LogScrubber.scrub(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                    transcriptA = txt.ifBlank { transcriptA }
                    lastLatencyAMs = elapsed
                    lastDurationMs = elapsed
                    liveTextTv?.text = transcriptA.ifBlank { "(no speech detected)" }
                    paneATextTv?.text = transcriptA.ifBlank { "(no speech detected)" }
                    destroySpeechRecognizerOnMain()
                    finishUiAfterCapture(myGen, "Session complete (${VoiceLabCore.formatDurationSec(elapsed)})", FerriteThemeTokens.STATUS_SUCCESS)
                }
            })
            val bcp47 = SharedMicFanOutCore.mapToBcp47Language(selectedLang)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                if (preferOffline) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
                if (bcp47 != null) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, bcp47)
                }
            }
            sr.startListening(intent)
        } catch (t: Throwable) {
            destroySpeechRecognizerOnMain()
            val msg = "SpeechRecognizer failed: ${LogScrubber.scrub(t.message ?: "error")}"
            liveTextTv?.text = msg
            finishUiAfterCapture(myGen, msg, FerriteThemeTokens.STATUS_ERROR)
        }
    }

    private fun createNativeSlotSession(
        myGen: Long,
        slotId: String,
        isSlotB: Boolean,
        adm: DualEngineAdmissionResult,
        startMs: Long
    ): NativeAsrSession? {
        val preset = VoiceLabCore.findPreset(slotId) ?: return null
        if (preset.engineKind == EngineKind.LOOPBACK) return null
        if (!NativeAsrBridge.isNativeAvailable()) {
            mainHandler.post {
                if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return@post
                val msg = "Full edition native engine required"
                if (isSlotB) paneBTextTv?.text = msg else { liveTextTv?.text = msg; paneATextTv?.text = msg }
            }
            return null
        }
        val resolved = modelManager.resolvePreset(preset)
        if (resolved == null) {
            mainHandler.post {
                if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return@post
                val msg = "Model not downloaded — tap Download below"
                if (isSlotB) paneBTextTv?.text = msg else { liveTextTv?.text = msg; paneATextTv?.text = msg }
            }
            return null
        }
        val threads = if (preset.engineKind == EngineKind.WHISPER_CPP) adm.whisperThreads else adm.sherpaThreads
        return NativeAsrBridge.startSession(
            context = appContext,
            preset = preset,
            modelPath = resolved.path,
            languageCode = selectedLang,
            threadCount = threads,
            onPartial = { txt ->
                if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                    if (isSlotB) {
                        transcriptB = txt
                        lastLatencyBMs = elapsed
                        paneBTextTv?.text = txt
                        paneBMetaTv?.text = "${elapsed}ms · drops ${NativeAsrBridge.getDroppedFrames(activeSessionB)}"
                    } else {
                        transcriptA = txt
                        lastLatencyAMs = elapsed
                        liveTextTv?.text = txt
                        paneATextTv?.text = txt
                        paneAMetaTv?.text = "${elapsed}ms · drops ${NativeAsrBridge.getDroppedFrames(activeSessionA)}"
                    }
                    updateDiffAndCommands()
                }
            },
            onFinal = { txt ->
                if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                    if (isSlotB) {
                        transcriptB = txt
                        lastLatencyBMs = elapsed
                        paneBTextTv?.text = txt.ifBlank { "(no speech detected)" }
                    } else {
                        transcriptA = txt
                        lastLatencyAMs = elapsed
                        liveTextTv?.text = txt.ifBlank { "(no speech detected)" }
                        paneATextTv?.text = txt.ifBlank { "(no speech detected)" }
                    }
                    updateDiffAndCommands()
                }
            },
            onError = { err ->
                if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                    if (isSlotB) paneBTextTv?.text = "ERR: $err" else { liveTextTv?.text = "ERR: $err"; paneATextTv?.text = "ERR: $err" }
                    setStatus("${preset.title}: $err", FerriteThemeTokens.STATUS_ERROR)
                }
            },
            onReady = {
                if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get()) && isListening.get()) {
                    setStatus("Listening live (${preset.title} ready)…", FerriteThemeTokens.STATUS_WARNING)
                }
            }
        )
    }

    private fun startAndroidSttFromPipe(myGen: Long, readFd: ParcelFileDescriptor, isSlotB: Boolean, startMs: Long) {
        val pipeActive = AtomicBoolean(false)
        try {
            destroySpeechRecognizerOnMain()
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                closePipeFdsSafely()
                oemPipeRejected = true
                val msg = "SpeechRecognizer unavailable — native engine continuing"
                if (isSlotB) paneBTextTv?.text = msg else paneATextTv?.text = msg
                return
            }

            // 3-second liveness watchdog: prevents OEM services that ignore EXTRA_AUDIO_SOURCE from hanging Dual Compare.
            val watchdog = Runnable {
                if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return@Runnable
                if (!pipeActive.get()) {
                    oemPipeRejected = true
                    closePipeFdsSafely()
                    destroySpeechRecognizerOnMain()
                    val msg = "OEM STT pipe timed out — native engine continuing; clip saved for fallback"
                    if (isSlotB) paneBTextTv?.text = msg else paneATextTv?.text = msg
                    setStatus(msg, FerriteThemeTokens.STATUS_WARNING)
                }
            }
            activeWatchdogRunnable = watchdog
            mainHandler.postDelayed(watchdog, 3_000L)

            val sr = SpeechRecognizer.createSpeechRecognizer(appContext)
            speechRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { pipeActive.set(true) }
                override fun onBeginningOfSpeech() { pipeActive.set(true) }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onPartialResults(partialResults: Bundle?) {
                    pipeActive.set(true)
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    val txt = LogScrubber.scrub(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
                    if (txt.isEmpty()) return
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                    if (isSlotB) {
                        transcriptB = txt; lastLatencyBMs = elapsed; paneBTextTv?.text = txt
                    } else {
                        transcriptA = txt; lastLatencyAMs = elapsed; liveTextTv?.text = txt; paneATextTv?.text = txt
                    }
                    updateDiffAndCommands()
                }
                override fun onError(error: Int) {
                    activeWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    activeWatchdogRunnable = null
                    closePipeFdsSafely()
                    if (!pipeActive.get() || error == 3 || error == 5 || error == 8 || error == 11 || error == 12 || error == 13) {
                        oemPipeRejected = true
                    }
                    if (SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) {
                        val msg = SharedMicFanOutCore.describeSpeechRecognizerError(error)
                        if (isSlotB) paneBTextTv?.text = msg else paneATextTv?.text = msg
                        setStatus("Android STT pipe: $msg", FerriteThemeTokens.STATUS_WARNING)
                    }
                    destroySpeechRecognizerOnMain()
                }
                override fun onResults(results: Bundle?) {
                    pipeActive.set(true)
                    activeWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                    activeWatchdogRunnable = null
                    closePipeFdsSafely()
                    if (!SharedMicFanOutCore.isCurrentGeneration(myGen, sessionGen.get())) return
                    val txt = LogScrubber.scrub(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                    if (isSlotB) {
                        transcriptB = txt; lastLatencyBMs = elapsed; paneBTextTv?.text = txt.ifBlank { "(empty)" }
                    } else {
                        transcriptA = txt; lastLatencyAMs = elapsed; liveTextTv?.text = txt.ifBlank { "(empty)" }; paneATextTv?.text = txt.ifBlank { "(empty)" }
                    }
                    updateDiffAndCommands()
                    destroySpeechRecognizerOnMain()
                }
            })
            val bcp47 = SharedMicFanOutCore.mapToBcp47Language(selectedLang)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                if (bcp47 != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, bcp47)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, VoiceLabCore.CHANNELS)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, VoiceLabCore.SAMPLE_RATE_HZ)
                }
            }
            sr.startListening(intent)
        } catch (t: Throwable) {
            oemPipeRejected = true
            closePipeFdsSafely()
            val msg = "STT pipe rejected: ${LogScrubber.scrub(t.message ?: "error")}"
            if (isSlotB) paneBTextTv?.text = msg else paneATextTv?.text = msg
        }
    }

    private fun updateDiffAndCommands() {
        if (mode == LabMode.DUAL_COMPARE && (transcriptA.isNotBlank() || transcriptB.isNotBlank())) {
            val tokens = VoiceLabCore.diffWords(transcriptA, transcriptB)
            diffTv?.text = buildDiffSpannable(tokens)
        }
        updateCommandScoreReadout()
    }

    private fun updateCommandScoreReadout() {
        val sample = if (mode == LabMode.LIVE_TYPE) transcriptA else transcriptA.ifBlank { transcriptB }
        if (sample.isBlank()) {
            val cmd = VoiceLabCore.FERRITE_COMMANDS.firstOrNull { it.id == selectedCommandId }
            commandBadgeTv?.text = cmd?.let {
                "Target: ${it.label} (${it.phrasesDevanagari.firstOrNull().orEmpty()} / ${it.phrasesHinglish.firstOrNull().orEmpty()})"
            } ?: ""
            return
        }
        val res = VoiceLabCore.scoreCommand(sample, selectedCommandId)
        commandBadgeTv?.text = if (res.passed) {
            "CMD PASS · ${res.label} (${res.languageHint}, ${String.format(Locale.US, "%.2f", res.confidence)})"
        } else {
            "CMD MISS · waiting for target phrase"
        }
    }

    private fun copyTranscripts() {
        val text = if (mode == LabMode.LIVE_TYPE) {
            transcriptA
        } else {
            "A [${labelForChoice(selectedSlotA)}]: $transcriptA\nB [${labelForChoice(selectedSlotB)}]: $transcriptB"
        }
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Ferrite Voice Transcript", LogScrubber.scrub(text)))
        setStatus("Copied transcript", FerriteThemeTokens.STATUS_SUCCESS)
    }

    private fun clearTranscripts() {
        releaseAll()
        transcriptA = ""
        transcriptB = ""
        lastLatencyAMs = 0L
        lastLatencyBMs = 0L
        lastDurationMs = 0L
        activeClipFile?.let { runCatching { it.delete() } }
        activeClipFile = null
        liveTextTv?.text = ""
        paneATextTv?.text = ""
        paneBTextTv?.text = ""
        timerTv?.text = "0.0s / 30.0s"
        rmsBar?.progress = 0
        diffTv?.text = "Cleared."
        setStatus("Cleared transcripts & clip", FerriteThemeTokens.TEXT_SECONDARY)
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
        runCatching { pruneVoiceLabClips(appContext, keepCount = SharedMicFanOutCore.MAX_SAVED_CLIPS, activeClipFile = dest) }
        return dest
    }

    private fun buildAllModelChoices(): List<String> =
        listOf(BASELINE_ANDROID_STT) + VoiceLabCore.CURATED_PRESETS.map { it.id }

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

    private fun setStatus(msg: String, color: Int) {
        statusBannerTv?.text = msg
        statusBannerTv?.setTextColor(color)
    }

    private fun pillDrawable(dp: (Int) -> Int, active: Boolean, activeColor: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(if (active) activeColor else FerriteThemeTokens.SURFACE_INSET)
            setStroke(dp(1), if (active) activeColor else FerriteThemeTokens.STROKE_SUBTLE)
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

    private fun makeGlassButton(label: String, textColor: Int, fillColor: Int, strokeColor: Int, onClick: () -> Unit): Button {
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

        fun countSavedClips(context: Context): Int {
            val dir = clipsDir(context)
            if (!dir.exists()) return 0
            return dir.listFiles()?.count { it.isFile && it.name.endsWith(".wav", ignoreCase = true) } ?: 0
        }

        fun pruneVoiceLabClips(
            context: Context,
            keepCount: Int = SharedMicFanOutCore.MAX_SAVED_CLIPS,
            activeClipFile: File? = null
        ): Int {
            val dir = clipsDir(context)
            if (!dir.exists()) return 0
            val files = dir.listFiles()?.filter { it.isFile } ?: return 0
            val entries = files.map { f ->
                val canon = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
                SharedMicFanOutCore.ClipEntry(canon, f.lastModified())
            }
            val activeCanon = runCatching { activeClipFile?.canonicalPath }.getOrNull()
            val toDelete = SharedMicFanOutCore.selectClipsToDelete(
                entries = entries,
                maxKeep = keepCount,
                activePath = activeCanon
            ).toSet()
            var removed = 0
            files.forEach { f ->
                val canon = runCatching { f.canonicalPath }.getOrElse { f.absolutePath }
                if (canon in toDelete && f.delete()) removed++
            }
            return removed
        }
    }
}
