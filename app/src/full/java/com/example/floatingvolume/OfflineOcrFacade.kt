package com.example.floatingvolume

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * Full AI Edition offline OCR facade backed by ML Kit Latin Text Recognition.
 * Isolated to src/full/ so Core Edition excludes com.google.mlkit (~10.55 MiB).
 */
class OfflineOcrFacade(private val appContext: Context) {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun recognizeBitmap(
        bitmap: Bitmap,
        onSuccess: (String) -> Unit,
        onFailure: (String) -> Unit
    ) {
        if (bitmap.isRecycled) {
            onFailure("Image bitmap is no longer available. Capture or pick the image again.")
            return
        }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    onSuccess(result.text.trim())
                }
                .addOnFailureListener { err ->
                    onFailure("Offline OCR failed: ${err.message ?: "unreadable image"}. Try a sharper crop.")
                }
        } catch (t: Throwable) {
            onFailure("Offline OCR error: ${t.message ?: "unexpected error"}.")
        }
    }

    /** Returns detected text lines with exact ML Kit pixel bounding boxes for accurate redaction. */
    fun recognizeLineBoxes(
        bitmap: Bitmap,
        onSuccess: (List<OcrLineBox>) -> Unit,
        onFailure: (String) -> Unit
    ) {
        if (bitmap.isRecycled) {
            onFailure("Image bitmap is no longer available. Capture or pick the image again.")
            return
        }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    val boxes = mutableListOf<OcrLineBox>()
                    for (block in result.textBlocks) {
                        for (line in block.lines) {
                            val box = line.boundingBox ?: continue
                            val txt = line.text.trim()
                            if (txt.isNotEmpty() && box.width() > 0 && box.height() > 0) {
                                boxes.add(OcrLineBox(txt, box.left, box.top, box.right, box.bottom))
                            }
                        }
                    }
                    onSuccess(boxes)
                }
                .addOnFailureListener { err ->
                    onFailure("Offline OCR failed: ${err.message ?: "unreadable image"}. Try a sharper crop.")
                }
        } catch (t: Throwable) {
            onFailure("Offline OCR error: ${t.message ?: "unexpected error"}.")
        }
    }

    fun recognizeUri(
        uri: Uri,
        onSuccess: (String) -> Unit,
        onFailure: (String) -> Unit
    ) {
        try {
            val image = InputImage.fromFilePath(appContext, uri)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    onSuccess(result.text.trim())
                }
                .addOnFailureListener { err ->
                    onFailure("Offline OCR failed: ${err.message ?: "unreadable file"}. Try re-selecting the image.")
                }
        } catch (t: Throwable) {
            onFailure("Could not open image for OCR: ${t.message ?: "permission denied"}.")
        }
    }

    fun close() {
        runCatching { recognizer.close() }
    }

    companion object {
        const val isSupported: Boolean = true
    }
}
