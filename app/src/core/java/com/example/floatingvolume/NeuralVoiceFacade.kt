package com.example.floatingvolume

import android.content.Context

/**
 * Core-flavor facade matching full NeuralVoiceFacade signatures exactly.
 * Keeps local neural LLM/TTS weights excluded while sharing zero-dependency
 * VoiceLabCore Model A / Model B / active ASR slot preferences.
 */
class NeuralVoiceFacade(private val appContext: Context) {

    fun isFlavorSupported(): Boolean = false

    fun activeAsrModelPath(): String? = null

    fun activeTtsModelPath(): String? = null

    fun setActiveAsrModel(@Suppress("UNUSED_PARAMETER") path: String?) {}

    fun setActiveTtsModel(@Suppress("UNUSED_PARAMETER") path: String?) {}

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

    fun statusSummary(): String = "Core Lite · Android STT/TTS"

    fun transcribeOrFallbackHint(): String = "Android SpeechRecognizer active"

    fun synthesizeOrFallbackHint(): String = "Android TextToSpeech active"

    companion object {
        const val PREF_ACTIVE_ASR_PATH = "ferrite_v73_active_asr_path"
        const val PREF_ACTIVE_TTS_PATH = "ferrite_v73_active_tts_path"
        const val PREF_ACTIVE_ASR_PRESET_ID = "ferrite_v78_active_asr_preset_id"
        const val PREF_ACTIVE_ASR_SLOT_A = "ferrite_v78_asr_slot_a"
        const val PREF_ACTIVE_ASR_SLOT_B = "ferrite_v78_asr_slot_b"
        val isSupported: Boolean = false
    }
}
