package com.example.floatingvolume

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Normalized bitmap coordinate in [0f, 1f]. */
data class CutoutNormPoint(val x: Float, val y: Float)

/** Normalized bitmap rectangle in [0f, 1f]. */
data class CutoutNormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/** Pixel-space OCR line box returned by OfflineOcrFacade.recognizeLineBoxes. */
data class OcrLineBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

/** Active tool inside the minimal Cutout Preview inline editor. */
enum class CutoutBrushTool {
    NONE,
    PEN,
    HIGHLIGHTER,
    ARROW,
    REDACT
}

/** Drawable vector mark kinds stored normalized to the rendered cutout bitmap. */
enum class CutoutStrokeKind {
    PEN,
    HIGHLIGHTER,
    ARROW
}

/** Vector stroke stored in normalized [0f, 1f] coordinates so zoom/export stay sharp. */
data class CutoutStrokeMark(
    val kind: CutoutStrokeKind,
    val colorArgb: Int,
    val widthNorm: Float,
    val points: List<CutoutNormPoint>
)

/** Reversible editor action for Undo/Redo. */
sealed class CutoutEditorAction {
    data class AddStroke(val stroke: CutoutStrokeMark) : CutoutEditorAction()
    data class AddRedact(val rect: CutoutNormRect) : CutoutEditorAction()
}

/** Outer padding (in pixels) added around the unclipped cutout bitmap. */
data class CutoutFramePadding(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val totalX: Float get() = left + right
    val totalY: Float get() = top + bottom
}

/** Reversible preset state snapshot so Polaroid never leaks into Clean/Glow. */
data class CutoutPresetState(
    val preset: String,
    val solidBg: Boolean,
    val cornerRadiusDp: Int
)

/** Clamped viewport zoom and pan state. */
data class CutoutZoomPanState(
    val scale: Float,
    val panX: Float,
    val panY: Float
)

/** Pure-Kotlin geometry, preset transition, OCR redaction filtering, and Undo/Redo logic. */
object CutoutEditorCore {
    const val MIN_ZOOM = 1f
    const val MAX_ZOOM = 4f
    const val PRESET_CLEAN = "clean"
    const val PRESET_GLOW = "glow"
    const val PRESET_POLAROID = "polaroid"

    private val emailRegex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val phoneRegex = Regex("""(?:\+?\d[\d\s().-]{6,15}\d)""")
    private val otpRegex = Regex("""\b\d{4,8}\b""")
    private val tokenRegex = Regex("""\b(?:sk-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{12,}|AIza[0-9A-Za-z_-]{12,}|Bearer\s+[A-Za-z0-9._-]{8,})\b""")
    private val cardRegex = Regex("""\b(?:\d[ -]?){13,19}\b""")

    /** Reserves full outer frame space so borders, halos, and Polaroid chins never clip content. */
    fun computeOuterPaddingPx(
        preset: String,
        borderPx: Float,
        density: Float
    ): CutoutFramePadding {
        val d = density.coerceAtLeast(1f)
        val b = borderPx.coerceAtLeast(0f)
        return when (preset) {
            PRESET_GLOW -> {
                val halo = max(b, 4f * d) + 14f * d
                CutoutFramePadding(halo, halo, halo, halo)
            }
            PRESET_POLAROID -> {
                val side = max(b, 10f * d)
                val top = max(b, 10f * d)
                val bottom = max(b * 2.4f, 44f * d)
                CutoutFramePadding(side, top, side, bottom)
            }
            else -> {
                val pad = if (b > 0.5f) b + 2f * d else 0f
                CutoutFramePadding(pad, pad, pad, pad)
            }
        }
    }

    fun clampZoom(scale: Float): Float = scale.coerceIn(MIN_ZOOM, MAX_ZOOM)

    fun clampZoomPan(
        scale: Float,
        panX: Float,
        panY: Float,
        viewWidth: Float,
        viewHeight: Float
    ): CutoutZoomPanState {
        val s = clampZoom(scale)
        if (s <= 1.01f) return CutoutZoomPanState(1f, 0f, 0f)
        val maxPanX = max(0f, (viewWidth * (s - 1f)) * 0.5f)
        val maxPanY = max(0f, (viewHeight * (s - 1f)) * 0.5f)
        return CutoutZoomPanState(
            scale = s,
            panX = panX.coerceIn(-maxPanX, maxPanX),
            panY = panY.coerceIn(-maxPanY, maxPanY)
        )
    }

    /** Maps a point inside displayed bitmap bounds to clamped [0f, 1f] coordinates. */
    fun mapViewToNorm(
        viewX: Float,
        viewY: Float,
        imgLeft: Float,
        imgTop: Float,
        imgWidth: Float,
        imgHeight: Float
    ): CutoutNormPoint? {
        if (imgWidth <= 1f || imgHeight <= 1f) return null
        val nx = ((viewX - imgLeft) / imgWidth).coerceIn(0f, 1f)
        val ny = ((viewY - imgTop) / imgHeight).coerceIn(0f, 1f)
        return CutoutNormPoint(nx, ny)
    }

    /** Maps a drag gesture (or tap) to a normalized redaction box in [0f, 1f]. */
    fun mapDragToRedactRect(
        start: CutoutNormPoint,
        end: CutoutNormPoint
    ): CutoutNormRect {
        val l = min(start.x, end.x)
        val r = max(start.x, end.x)
        val t = min(start.y, end.y)
        val b = max(start.y, end.y)
        if (abs(r - l) < 0.025f || abs(b - t) < 0.025f) {
            return CutoutNormRect(
                left = (end.x - 0.14f).coerceIn(0f, 0.72f),
                top = (end.y - 0.032f).coerceIn(0f, 0.936f),
                right = (end.x + 0.14f).coerceIn(0.28f, 1f),
                bottom = (end.y + 0.032f).coerceIn(0.064f, 1f)
            )
        }
        return CutoutNormRect(l, t, r, b)
    }

    /** Detects emails, phones, OTP codes, payment-like numbers, and API tokens. */
    fun isSensitiveText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return emailRegex.containsMatchIn(trimmed) ||
            phoneRegex.containsMatchIn(trimmed) ||
            tokenRegex.containsMatchIn(trimmed) ||
            cardRegex.containsMatchIn(trimmed) ||
            otpRegex.containsMatchIn(trimmed)
    }

    /** Filters OCR line boxes to normalized redaction rects covering only sensitive lines. */
    fun filterSensitiveLineBoxes(
        lines: List<OcrLineBox>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        padFrac: Float = 0.004f
    ): List<CutoutNormRect> {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || lines.isEmpty()) return emptyList()
        val w = bitmapWidth.toFloat()
        val h = bitmapHeight.toFloat()
        return lines
            .filter { isSensitiveText(it.text) && it.right > it.left && it.bottom > it.top }
            .map { box ->
                CutoutNormRect(
                    left = (box.left / w - padFrac).coerceIn(0f, 1f),
                    top = (box.top / h - padFrac).coerceIn(0f, 1f),
                    right = (box.right / w + padFrac).coerceIn(0f, 1f),
                    bottom = (box.bottom / h + padFrac).coerceIn(0f, 1f)
                )
            }
            .filter { it.right > it.left && it.bottom > it.top }
    }

    /** Reversible preset transition so Polaroid never leaves solidBg stuck on Clean or Glow. */
    fun applyPresetTransition(
        current: CutoutPresetState,
        savedNonPolaroid: CutoutPresetState?,
        targetPreset: String
    ): Pair<CutoutPresetState, CutoutPresetState> {
        val safeTarget = when (targetPreset) {
            PRESET_GLOW, PRESET_POLAROID -> targetPreset
            else -> PRESET_CLEAN
        }
        val anchor = if (current.preset != PRESET_POLAROID) current else (savedNonPolaroid ?: CutoutPresetState(PRESET_CLEAN, false, 16))
        val next = when (safeTarget) {
            PRESET_POLAROID -> CutoutPresetState(PRESET_POLAROID, solidBg = false, cornerRadiusDp = 0)
            PRESET_GLOW -> CutoutPresetState(PRESET_GLOW, solidBg = anchor.solidBg, cornerRadiusDp = anchor.cornerRadiusDp)
            else -> CutoutPresetState(PRESET_CLEAN, solidBg = anchor.solidBg, cornerRadiusDp = anchor.cornerRadiusDp)
        }
        return next to anchor
    }

    /** Undo/Redo stack keeping brush strokes and manual/auto redaction rects cleanly ordered. */
    class UndoRedoStack(private val maxHistory: Int = 80) {
        private val undoStack = ArrayDeque<CutoutEditorAction>()
        private val redoStack = ArrayDeque<CutoutEditorAction>()

        fun push(action: CutoutEditorAction) {
            if (undoStack.size >= maxHistory) undoStack.removeFirst()
            undoStack.addLast(action)
            redoStack.clear()
        }

        fun pushAll(actions: List<CutoutEditorAction>) {
            actions.forEach { push(it) }
        }

        fun undo(): CutoutEditorAction? {
            if (undoStack.isEmpty()) return null
            val last = undoStack.removeLast()
            redoStack.addLast(last)
            return last
        }

        fun redo(): CutoutEditorAction? {
            if (redoStack.isEmpty()) return null
            val last = redoStack.removeLast()
            undoStack.addLast(last)
            return last
        }

        fun clear() {
            undoStack.clear()
            redoStack.clear()
        }

        fun canUndo(): Boolean = undoStack.isNotEmpty()
        fun canRedo(): Boolean = redoStack.isNotEmpty()
        fun hasEdits(): Boolean = undoStack.isNotEmpty()

        fun strokes(): List<CutoutStrokeMark> =
            undoStack.mapNotNull { (it as? CutoutEditorAction.AddStroke)?.stroke }

        fun redactRects(): List<CutoutNormRect> =
            undoStack.mapNotNull { (it as? CutoutEditorAction.AddRedact)?.rect }
    }
}
