package com.example.floatingvolume

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri

/**
 * Core Edition OCR facade stub.
 * Keeps Core APK free of ML Kit binaries while giving clear guidance when OCR is invoked.
 */
class OfflineOcrFacade(@Suppress("UNUSED_PARAMETER") private val appContext: Context) {

    fun recognizeBitmap(
        @Suppress("UNUSED_PARAMETER") bitmap: Bitmap,
        @Suppress("UNUSED_PARAMETER") onSuccess: (String) -> Unit,
        onFailure: (String) -> Unit
    ) {
        onFailure(CORE_UNAVAILABLE_MSG)
    }

    /** Core flavor stub — returns unsupported message so manual drag redaction can proceed cleanly. */
    fun recognizeLineBoxes(
        @Suppress("UNUSED_PARAMETER") bitmap: Bitmap,
        @Suppress("UNUSED_PARAMETER") onSuccess: (List<OcrLineBox>) -> Unit,
        onFailure: (String) -> Unit
    ) {
        onFailure(CORE_UNAVAILABLE_MSG)
    }

    fun recognizeUri(
        @Suppress("UNUSED_PARAMETER") uri: Uri,
        @Suppress("UNUSED_PARAMETER") onSuccess: (String) -> Unit,
        onFailure: (String) -> Unit
    ) {
        onFailure(CORE_UNAVAILABLE_MSG)
    }

    fun close() {}

    companion object {
        const val isSupported: Boolean = false
        private const val CORE_UNAVAILABLE_MSG =
            "Offline OCR is omitted in Core Edition to keep the APK compact. Install the Full AI Edition APK for ML Kit OCR."
    }
}
