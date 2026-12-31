package com.example.floatingvolume

import android.content.Context
import java.io.File

/**
 * Full-flavor facade for optional offline neural ASR (Qwen3-ASR) and neural TTS
 * (Kokoro / Qwen3-TTS) model slots. Falls back cleanly to Android system
 * SpeechRecognizer / TextToSpeech whenever no neural weights are installed.
 * NeuralVoiceFacade manages neural model slots and fallback hint strings, while live in-process Whisper.cpp / Vosk / Sherpa-ONNX runs in NativeAsrBridge.kt.
 */
class NeuralVoiceFacade(private val appContext: Context) {

    fun isFlavorSupported(): Boolean = true

    fun activeAsrModelPath(): String? {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        val p = prefs.getString(PREF_ACTIVE_ASR_PATH, "").orEmpty().trim()
        return p.takeIf { it.isNotEmpty() && File(it).exists() }
    }

    fun activeTtsModelPath(): String? {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        val p = prefs.getString(PREF_ACTIVE_TTS_PATH, "").orEmpty().trim()
        return p.takeIf { it.isNotEmpty() && File(it).exists() }
    }

    fun setActiveAsrModel(path: String?) {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putString(PREF_ACTIVE_ASR_PATH, path.orEmpty()).apply()
    }

    fun setActiveTtsModel(path: String?) {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putString(PREF_ACTIVE_TTS_PATH, path.orEmpty()).apply()
    }

    fun activeAsrPresetId(): String? {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        return prefs.getString(PREF_ACTIVE_ASR_PRESET_ID, "").orEmpty().trim().ifEmpty { null }
    }

    fun setActiveAsrPresetId(presetId: String?) {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putString(PREF_ACTIVE_ASR_PRESET_ID, presetId.orEmpty().trim()).apply()
    }

    fun activeAsrSlotA(): String? {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        return prefs.getString(PREF_ACTIVE_ASR_SLOT_A, "").orEmpty().trim().ifEmpty { null }
    }

    fun setActiveAsrSlotA(pathOrPresetId: String?) {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putString(PREF_ACTIVE_ASR_SLOT_A, pathOrPresetId.orEmpty().trim()).apply()
    }

    fun activeAsrSlotB(): String? {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        return prefs.getString(PREF_ACTIVE_ASR_SLOT_B, "").orEmpty().trim().ifEmpty { null }
    }

    fun setActiveAsrSlotB(pathOrPresetId: String?) {
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putString(PREF_ACTIVE_ASR_SLOT_B, pathOrPresetId.orEmpty().trim()).apply()
    }

    fun asrSlotSummary(): String {
        val a = activeAsrSlotA() ?: "Android STT"
        val b = activeAsrSlotB() ?: "Unassigned"
        return "A: $a · B: $b"
    }

    fun statusSummary(): String {
        val asr = activeAsrModelPath()?.substringAfterLast('/') ?: "Android STT"
        val tts = activeTtsModelPath()?.substringAfterLast('/') ?: "Android TTS"
        return "ASR: $asr · TTS: $tts"
    }

    fun transcribeOrFallbackHint(): String {
        val asr = activeAsrModelPath()
        return if (asr != null) {
            "Neural ASR ready (${asr.substringAfterLast('/')}); using system fallback until native ASR runner is linked"
        } else {
            "Android SpeechRecognizer active"
        }
    }

    fun synthesizeOrFallbackHint(): String {
        val tts = activeTtsModelPath()
        return if (tts != null) {
            "Neural TTS ready (${tts.substringAfterLast('/')}); using system fallback until native TTS runner is linked"
        } else {
            "Android TextToSpeech active"
        }
    }

    companion object {
        const val PREF_ACTIVE_ASR_PATH = "ferrite_v73_active_asr_path"
        const val PREF_ACTIVE_TTS_PATH = "ferrite_v73_active_tts_path"
        const val PREF_ACTIVE_ASR_PRESET_ID = "ferrite_v78_active_asr_preset_id"
        const val PREF_ACTIVE_ASR_SLOT_A = "ferrite_v78_asr_slot_a"
        const val PREF_ACTIVE_ASR_SLOT_B = "ferrite_v78_asr_slot_b"
        val isSupported: Boolean = true
    }
}
