package com.example.floatingvolume

import android.content.Context

/**
 * Core-flavor stub matching full NeuralVoiceFacade signatures exactly.
 * Uses Android system SpeechRecognizer / TextToSpeech only.
 */
class NeuralVoiceFacade(@Suppress("UNUSED_PARAMETER") private val appContext: Context) {

    fun isFlavorSupported(): Boolean = false

    fun activeAsrModelPath(): String? = null

    fun activeTtsModelPath(): String? = null

    fun setActiveAsrModel(@Suppress("UNUSED_PARAMETER") path: String?) {}

    fun setActiveTtsModel(@Suppress("UNUSED_PARAMETER") path: String?) {}

    fun statusSummary(): String = "Core Lite · Android STT/TTS"

    fun transcribeOrFallbackHint(): String = "Android SpeechRecognizer active"

    fun synthesizeOrFallbackHint(): String = "Android TextToSpeech active"

    companion object {
        const val PREF_ACTIVE_ASR_PATH = "ferrite_v73_active_asr_path"
        const val PREF_ACTIVE_TTS_PATH = "ferrite_v73_active_tts_path"
        val isSupported: Boolean = false
    }
}
