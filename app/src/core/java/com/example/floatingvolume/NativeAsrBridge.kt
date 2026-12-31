package com.example.floatingvolume

import android.content.Context
import java.io.File

/**
 * Core-flavor parity stub for NativeAsrBridge.
 * Strictly zero native/Vosk/Sherpa/Whisper/AI imports so Core remains 0 extra deps and 0 .so binaries.
 */
interface NativeAsrSession {
    val presetId: String
    val engineKind: EngineKind
    fun feedPcm16(samples: ShortArray)
    fun flushAndClose()
    fun closeImmediate()
    fun awaitCompletion(timeoutMs: Long = 2_500L): Boolean
}

object NativeAsrBridge {
    fun isNativeAvailable(): Boolean = false

    fun isEngineAvailable(kind: EngineKind): Boolean =
        kind == EngineKind.ANDROID_STT || kind == EngineKind.LOOPBACK

    fun startSession(
        @Suppress("UNUSED_PARAMETER") context: Context,
        preset: AsrModelPreset,
        @Suppress("UNUSED_PARAMETER") modelPath: File,
        @Suppress("UNUSED_PARAMETER") languageCode: String,
        @Suppress("UNUSED_PARAMETER") threadCount: Int,
        @Suppress("UNUSED_PARAMETER") onPartial: (String) -> Unit,
        @Suppress("UNUSED_PARAMETER") onFinal: (String) -> Unit,
        onError: (String) -> Unit,
        @Suppress("UNUSED_PARAMETER") onReady: () -> Unit = {}
    ): NativeAsrSession? {
        onError("${preset.title} requires the Full edition native engine")
        return null
    }

    fun getDroppedFrames(@Suppress("UNUSED_PARAMETER") session: NativeAsrSession?): Long = 0L

    fun releaseSession(@Suppress("UNUSED_PARAMETER") session: NativeAsrSession?) {}

    fun releaseSessionAsync(
        @Suppress("UNUSED_PARAMETER") session: NativeAsrSession?,
        @Suppress("UNUSED_PARAMETER") timeoutMs: Long = 2_500L,
        onDone: (() -> Unit)? = null
    ) {
        onDone?.invoke()
    }

    fun hasActiveEngines(): Boolean = false

    fun unloadIdle() {}

    fun unloadAll() {}

    fun onHostMemoryPressure(@Suppress("UNUSED_PARAMETER") critical: Boolean) {}
}
