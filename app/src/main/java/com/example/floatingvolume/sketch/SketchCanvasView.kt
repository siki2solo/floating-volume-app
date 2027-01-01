package com.example.floatingvolume.sketch

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Interactive single-Matrix viewport canvas for Ferrite Sketch:
 * - Zero-alloc onDraw() with tile render cache, adjustable checkerboard, 6 grid modes, symmetry axis guides,
 *   Reference Image overlay, floating unified Transform Frame (corner scale + top rotation lollipop),
 *   and optional edge-drag Canvas Resize handles.
 * - Async off-UI-thread scanline flood fill, historical stylus pressure points, 2-finger pan/zoom/rotate,
 *   2-finger tap undo, configurable hold-pipette, and Offset-Cursor precision brush.
 */
class SketchCanvasView(
    context: Context,
    private val engine: SketchEngine
) : View(context) {

    var isDarkTheme: Boolean = true
        set(value) { field = value; invalidate() }

    var checkerBrightness: Int = 50
        set(value) { field = value.coerceIn(0, 100); invalidate() }

    var stylusOnlyMode: Boolean = false
    var twoFingerZoomEnabled: Boolean = true
    var twoFingerTapUndoEnabled: Boolean = true
    var pipetteHoldEnabled: Boolean = true
    var eyedropperHoldMs: Long = 520L
    var pressureGain: Float = 1.0f
    var offsetCursorSpeed: Float = 1.0f
    var allowCanvasResizeHandles: Boolean = true
    var allowPanOutsideTransform: Boolean = true
    var showScrollbars: Boolean = true
    var readOnlyBannerMode: Boolean = false

    // Precise Offset-Cursor Brush state
    var offsetCursorX: Float = 0f
    var offsetCursorY: Float = 0f
    var offsetCursorDrawing: Boolean = false
    private var offsetCursorInitialized: Boolean = false

    // Callbacks wired by SketchMiniActivity
    var onColorPicked: ((Int) -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null
    var onTwoFingerUndo: (() -> Unit)? = null
    var onTextTap: ((cx: Float, cy: Float) -> Unit)? = null
    var onHapticTick: (() -> Unit)? = null
    var onViewportChanged: ((zoomPct: Int) -> Unit)? = null
    var onTransformStateChanged: (() -> Unit)? = null
    var onCanvasEdgeResized: ((newW: Int, newH: Int) -> Unit)? = null

    private var viewportReady = false
    private var flashEinkWhite = false

    // Touch gesture tracking
    private var drawingActive = false
    private var gestureActive = false
    private var panningOutside = false
    private var panLastSx = 0f
    private var panLastSy = 0f
    private var multiTouchSawMove = false
    private var multiTouchDownAtMs = 0L
    private var lastCx = 0f
    private var lastCy = 0f
    private var lastEventTimeMs = 0L
    private var previewStartX = 0f
    private var previewStartY = 0f
    private var previewCurrX = 0f
    private var previewCurrY = 0f
    private val lassoPoints = mutableListOf<Pair<Float, Float>>()

    // v7.2 Perspective VP handle drag & 4-point Cubic Bezier staging
    private var draggingVpIndex: Int = 0 // 0=none, 1=VP1, 2=VP2
    val bezierPoints = mutableListOf<SketchBrushEngine.Point2D>()

    fun commitPendingBezier() {
        if (bezierPoints.size == 4) {
            engine.commitBezier(bezierPoints[0], bezierPoints[1], bezierPoints[2], bezierPoints[3])
            bezierPoints.clear()
            invalidate()
        }
    }

    fun clearPendingBezier() {
        bezierPoints.clear()
        invalidate()
    }

    // 2-finger gesture baselines
    private var prevSpan = 0f
    private var prevAngle = 0f
    private var prevMidX = 0f
    private var prevMidY = 0f

    // Unified Transform Frame dragging (Selection / PendingText / PendingImage)
    private enum class TransformDrag { NONE, MOVE, SCALE, ROTATE }
    private var transformDrag = TransformDrag.NONE
    private var tfStartDist = 1f
    private var tfStartScale = 1f
    private var tfStartAngle = 0f
    private var tfStartRot = 0f
    private var tfLastCx = 0f
    private var tfLastCy = 0f

    // On-canvas edge resize drag
    private enum class ResizeEdge { NONE, RIGHT, BOTTOM, CORNER }
    private var activeResizeEdge = ResizeEdge.NONE
    private var resizePreviewW = 0
    private var resizePreviewH = 0

    // Hold-eyedropper
    private val handler = Handler(Looper.getMainLooper())
    private var holdPickArmed = false
    private var holdDownX = 0f
    private var holdDownY = 0f
    private val holdPickRunnable = Runnable {
        if (!holdPickArmed || drawingActive || gestureActive || !pipetteHoldEnabled) return@Runnable
        val (cx, cy) = engine.screenToCanvas(holdDownX, holdDownY)
        engine.sampleColorAt(cx, cy)?.let { picked ->
            engine.activeColor = picked
            onColorPicked?.invoke(picked)
            onHapticTick?.invoke()
            onStatusChanged?.invoke("Picked #${String.format(java.util.Locale.ROOT, "%06X", picked and 0xFFFFFF)}")
            invalidate()
        }
        holdPickArmed = false
    }

    // Reusable Paints & Shapes (zero allocations in onDraw)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bgFillPaint = Paint()
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
    private val checkerPaintA = Paint()
    private val checkerPaintB = Paint()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val symPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 26f }
    private val textRenderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val scrollPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.6f }
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val tempPath = Path()
    private val tfPts = FloatArray(2)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setHardwareAccelerationEnabled(enabled: Boolean) {
        setLayerType(if (enabled) LAYER_TYPE_HARDWARE else LAYER_TYPE_SOFTWARE, null)
        invalidate()
    }

    fun resetView(oneToOne: Boolean = false) {
        engine.resetViewport(width, height, oneToOne = oneToOne)
        viewportReady = true
        if (!offsetCursorInitialized) {
            offsetCursorX = engine.canvasWidth / 2f
            offsetCursorY = engine.canvasHeight / 2f
            offsetCursorInitialized = true
        }
        onViewportChanged?.invoke((engine.currentZoom() * 100f).toInt())
        invalidate()
    }

    fun triggerEinkFlash() {
        flashEinkWhite = true
        invalidate()
        postDelayed({
            flashEinkWhite = false
            invalidate()
        }, 70L)
    }

    fun commitOffsetBrushPoint(isStart: Boolean) {
        if (isStart) engine.beginStroke()
        engine.drawBrushSegment(
            offsetCursorX, offsetCursorY,
            offsetCursorX, offsetCursorY,
            pressure01 = 0.7f,
            speedPxPerMs = 0.2f,
            touchSize01 = 0.4f,
            isStrokeStart = isStart,
            overrideTool = SketchEngine.Tool.BRUSH
        )
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!viewportReady && w > 0 && h > 0) {
            resetView(oneToOne = false)
        }
    }

    private fun activeTransformMeta(): Triple<Float, Float, FloatArray>? {
        engine.selection?.let { sel ->
            val hw = (sel.bitmap.width * sel.scale) / 2f
            val hh = (sel.bitmap.height * sel.scale) / 2f
            return Triple(sel.bounds.centerX() + sel.translateX, sel.bounds.centerY() + sel.translateY, floatArrayOf(hw, hh, sel.rotationDeg, sel.scale))
        }
        engine.pendingImage?.let { img ->
            val hw = (img.bitmap.width * img.scale) / 2f
            val hh = (img.bitmap.height * img.scale) / 2f
            return Triple(img.centerX, img.centerY, floatArrayOf(hw, hh, img.rotationDeg, img.scale))
        }
        engine.pendingText?.let { pt ->
            val (tw, th) = engine.measurePendingTextSize(pt)
            return Triple(pt.centerX, pt.centerY, floatArrayOf(tw / 2f, th / 2f, pt.rotationDeg, pt.scale))
        }
        return null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (flashEinkWhite) {
            canvas.drawColor(Color.WHITE)
            return
        }

        canvas.drawColor(Color.parseColor(if (isDarkTheme) "#050508" else "#E2E8F0"))

        val w = engine.canvasWidth
        val h = engine.canvasHeight
        val zoom = engine.currentZoom()
        val pixelCrisp = engine.pixelArtMode && (!engine.pixelArtAntiAlias || zoom >= engine.pixelArtZoomThreshold)
        bitmapPaint.isFilterBitmap = !pixelCrisp

        canvas.save()
        canvas.concat(engine.viewportMatrix)

        // 1. Adjustable checkerboard + background color/opacity
        drawCheckerboard(canvas, w, h)
        val bgAlpha = engine.backgroundOpacity.coerceIn(0, 255)
        if (bgAlpha > 0 && Color.alpha(engine.backgroundColor) > 0) {
            bgFillPaint.color = Color.argb(
                bgAlpha,
                Color.red(engine.backgroundColor),
                Color.green(engine.backgroundColor),
                Color.blue(engine.backgroundColor)
            )
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgFillPaint)
        }

        // 2. Non-exported Reference Overlay (underneath strokes if semi-transparent or pinned on top)
        val ref = engine.referenceOverlay
        if (ref != null && ref.visible && !ref.bitmap.isRecycled) {
            canvas.save()
            canvas.translate(ref.centerX, ref.centerY)
            canvas.scale(ref.scale, ref.scale)
            bitmapPaint.alpha = (ref.alphaPct * 255 / 100).coerceIn(10, 255)
            canvas.drawBitmap(ref.bitmap, -ref.bitmap.width / 2f, -ref.bitmap.height / 2f, bitmapPaint)
            bitmapPaint.alpha = 255
            canvas.restore()
        }

        // 3. Tile render cache composite
        val comp = engine.getCompositeBitmap()
        if (w * h > 1024 * 1024 && !pixelCrisp) {
            val tileSize = 256
            val cols = (w + tileSize - 1) / tileSize
            val rows = (h + tileSize - 1) / tileSize
            for (ty in 0 until rows) {
                for (tx in 0 until cols) {
                    val tile = engine.obtainTile(tx, ty)
                    val tw = min(tileSize, w - tx * tileSize)
                    val th = min(tileSize, h - ty * tileSize)
                    srcRect.set(0, 0, tw, th)
                    dstRect.set((tx * tileSize).toFloat(), (ty * tileSize).toFloat(), (tx * tileSize + tw).toFloat(), (ty * tileSize + th).toFloat())
                    canvas.drawBitmap(tile, srcRect, dstRect, bitmapPaint)
                }
            }
        } else {
            canvas.drawBitmap(comp, 0f, 0f, bitmapPaint)
        }

        // 4. Unified Interactive Transform Overlays (Selection / Live Image / Live Text)
        drawInteractiveTransformOverlays(canvas, zoom)

        // 5. Grid overlay + Symmetry axis guides (excluded from export!)
        if (engine.gridMode != SketchEngine.GridMode.OFF) {
            drawGrid(canvas, w, h, zoom)
        }
        if (engine.symmetryMode != SketchBrushEngine.SymmetryMode.OFF && !readOnlyBannerMode) {
            symPaint.color = Color.argb(175, 6, 182, 212)
            symPaint.strokeWidth = (2.2f / zoom).coerceAtLeast(0.8f)
            if (engine.symmetryMode == SketchBrushEngine.SymmetryMode.MIRROR_X || engine.symmetryMode == SketchBrushEngine.SymmetryMode.QUAD) {
                canvas.drawLine(w / 2f, 0f, w / 2f, h.toFloat(), symPaint)
            }
            if (engine.symmetryMode == SketchBrushEngine.SymmetryMode.MIRROR_Y || engine.symmetryMode == SketchBrushEngine.SymmetryMode.QUAD) {
                canvas.drawLine(0f, h / 2f, w.toFloat(), h / 2f, symPaint)
            }
        }
        if (engine.perspectiveMode != SketchBrushEngine.PerspectiveMode.OFF && !readOnlyBannerMode) {
            symPaint.color = Color.argb(110, 245, 158, 11)
            symPaint.strokeWidth = (1.4f / zoom).coerceAtLeast(0.6f)
            val rays1 = SketchBrushEngine.computePerspectiveRays(engine.vp1X, engine.vp1Y, w, h, 12)
            for (r in rays1) {
                canvas.drawLine(r.first.x, r.first.y, r.second.x, r.second.y, symPaint)
            }
            val vpR = (10f / zoom).coerceIn(4f, 36f)
            handleFillPaint.color = Color.parseColor("#F59E0B")
            handleStrokePaint.color = Color.WHITE
            handleStrokePaint.strokeWidth = (1.6f / zoom).coerceAtLeast(0.6f)
            canvas.drawCircle(engine.vp1X, engine.vp1Y, vpR, handleFillPaint)
            canvas.drawCircle(engine.vp1X, engine.vp1Y, vpR, handleStrokePaint)
            if (engine.perspectiveMode == SketchBrushEngine.PerspectiveMode.TWO_POINT) {
                symPaint.color = Color.argb(100, 236, 72, 153)
                val rays2 = SketchBrushEngine.computePerspectiveRays(engine.vp2X, engine.vp2Y, w, h, 12)
                for (r in rays2) {
                    canvas.drawLine(r.first.x, r.first.y, r.second.x, r.second.y, symPaint)
                }
                handleFillPaint.color = Color.parseColor("#EC4899")
                canvas.drawCircle(engine.vp2X, engine.vp2Y, vpR, handleFillPaint)
                canvas.drawCircle(engine.vp2X, engine.vp2Y, vpR, handleStrokePaint)
            }
        }

        // 6. Active tool previews (Line/Arrow/Shape/Lasso/Selection)
        drawActivePreview(canvas, zoom)

        // 7. Offset-cursor reticle
        if (engine.activeTool == SketchEngine.Tool.OFFSET_BRUSH && !readOnlyBannerMode) {
            val r = (engine.brushSizePx / 2f).coerceAtLeast(6f / zoom)
            cursorPaint.color = if (offsetCursorDrawing) Color.parseColor("#38BDF8") else Color.parseColor("#F59E0B")
            cursorPaint.strokeWidth = (2.4f / zoom).coerceAtLeast(0.8f)
            canvas.drawCircle(offsetCursorX, offsetCursorY, r, cursorPaint)
            canvas.drawLine(offsetCursorX - r * 1.7f, offsetCursorY, offsetCursorX + r * 1.7f, offsetCursorY, cursorPaint)
            canvas.drawLine(offsetCursorX, offsetCursorY - r * 1.7f, offsetCursorX, offsetCursorY + r * 1.7f, cursorPaint)
        }

        // 8. Canvas frame + Optional Edge Resize Handles
        borderPaint.color = Color.parseColor(if (isDarkTheme) "#334155" else "#64748B")
        borderPaint.strokeWidth = (1.6f / zoom).coerceAtLeast(0.8f)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), borderPaint)

        if (activeResizeEdge != ResizeEdge.NONE && resizePreviewW > 0 && resizePreviewH > 0) {
            guidePaint.color = Color.parseColor("#06B6D4")
            guidePaint.strokeWidth = (2.5f / zoom).coerceAtLeast(1f)
            canvas.drawRect(0f, 0f, resizePreviewW.toFloat(), resizePreviewH.toFloat(), guidePaint)
        }

        if (allowCanvasResizeHandles && !readOnlyBannerMode && activeTransformMeta() == null) {
            val hs = (14f / zoom).coerceIn(4f, 44f)
            handleFillPaint.color = Color.parseColor("#06B6D4")
            handleStrokePaint.color = Color.WHITE
            handleStrokePaint.strokeWidth = (1.8f / zoom).coerceAtLeast(0.6f)
            // Right handle, Bottom handle, Bottom-Right corner handle
            val rx = w.toFloat(); val ry = h / 2f
            val bx = w / 2f; val by = h.toFloat()
            canvas.drawCircle(rx, ry, hs * 0.55f, handleFillPaint); canvas.drawCircle(rx, ry, hs * 0.55f, handleStrokePaint)
            canvas.drawCircle(bx, by, hs * 0.55f, handleFillPaint); canvas.drawCircle(bx, by, hs * 0.55f, handleStrokePaint)
            canvas.drawCircle(w.toFloat(), h.toFloat(), hs * 0.7f, handleFillPaint); canvas.drawCircle(w.toFloat(), h.toFloat(), hs * 0.7f, handleStrokePaint)
        }

        canvas.restore()

        if (showScrollbars) drawScrollbars(canvas, w, h)
    }

    private fun drawInteractiveTransformOverlays(canvas: Canvas, zoom: Float) {
        engine.selection?.let { sel ->
            canvas.save()
            canvas.translate(sel.bounds.centerX() + sel.translateX, sel.bounds.centerY() + sel.translateY)
            canvas.rotate(sel.rotationDeg)
            canvas.scale(sel.scale, sel.scale)
            canvas.drawBitmap(sel.bitmap, -sel.bitmap.width / 2f, -sel.bitmap.height / 2f, bitmapPaint)
            canvas.restore()
        }
        engine.pendingImage?.let { img ->
            canvas.save()
            canvas.translate(img.centerX, img.centerY)
            canvas.rotate(img.rotationDeg)
            canvas.scale(img.scale, img.scale)
            bitmapPaint.alpha = (img.alphaPct * 255 / 100).coerceIn(1, 255)
            canvas.drawBitmap(img.bitmap, -img.bitmap.width / 2f, -img.bitmap.height / 2f, bitmapPaint)
            bitmapPaint.alpha = 255
            canvas.restore()
        }
        engine.pendingText?.let { pt ->
            canvas.save()
            canvas.translate(pt.centerX, pt.centerY)
            canvas.rotate(pt.rotationDeg)
            val sz = (engine.textSizePx * pt.scale).coerceIn(12f, 360f)
            textRenderPaint.color = engine.activeColor
            textRenderPaint.textSize = sz
            textRenderPaint.typeface = engine.activeTypeface
            textRenderPaint.textAlign = engine.textAlign
            val tw = textRenderPaint.measureText(pt.text)
            val fm = textRenderPaint.fontMetrics
            val baseY = -(fm.ascent + fm.descent) / 2f
            if (Color.alpha(engine.textFrameColor) > 0) {
                val left = when (engine.textAlign) {
                    Paint.Align.LEFT -> 0f
                    Paint.Align.RIGHT -> -tw
                    else -> -tw / 2f
                }
                textFramePaint.color = engine.textFrameColor
                dstRect.set(left - engine.textFramePaddingPx, baseY + fm.ascent - engine.textFramePaddingPx, left + tw + engine.textFramePaddingPx, baseY + fm.descent + engine.textFramePaddingPx)
                canvas.drawRoundRect(dstRect, 12f, 12f, textFramePaint)
            }
            if (engine.textOutline) {
                textOutlinePaint.textSize = sz
                textOutlinePaint.typeface = engine.activeTypeface
                textOutlinePaint.textAlign = engine.textAlign
                textOutlinePaint.strokeWidth = (sz * 0.10f).coerceAtLeast(3f)
                textOutlinePaint.color = if (Color.red(engine.activeColor) + Color.green(engine.activeColor) + Color.blue(engine.activeColor) > 380) Color.BLACK else Color.WHITE
                canvas.drawText(pt.text, 0f, baseY, textOutlinePaint)
            }
            canvas.drawText(pt.text, 0f, baseY, textRenderPaint)
            canvas.restore()
        }

        // Draw Transform bounding box + 4 corners + top lollipop handle
        val meta = activeTransformMeta() ?: return
        val cx = meta.first
        val cy = meta.second
        val hw = meta.third[0].coerceAtLeast(16f)
        val hh = meta.third[1].coerceAtLeast(16f)
        val rotDeg = meta.third[2]

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotDeg)
        guidePaint.color = Color.parseColor("#06B6D4")
        guidePaint.strokeWidth = (2.6f / zoom).coerceAtLeast(1f)
        canvas.drawRect(-hw, -hh, hw, hh, guidePaint)

        val lolliStem = (44f / zoom).coerceIn(14f, 96f)
        canvas.drawLine(0f, -hh, 0f, -hh - lolliStem, guidePaint)

        val hRad = (10f / zoom).coerceIn(4f, 28f)
        handleFillPaint.color = Color.parseColor("#06B6D4")
        handleStrokePaint.color = Color.WHITE
        handleStrokePaint.strokeWidth = (2f / zoom).coerceAtLeast(0.7f)

        // 4 corner scale handles
        canvas.drawCircle(-hw, -hh, hRad, handleFillPaint); canvas.drawCircle(-hw, -hh, hRad, handleStrokePaint)
        canvas.drawCircle(hw, -hh, hRad, handleFillPaint); canvas.drawCircle(hw, -hh, hRad, handleStrokePaint)
        canvas.drawCircle(-hw, hh, hRad, handleFillPaint); canvas.drawCircle(-hw, hh, hRad, handleStrokePaint)
        canvas.drawCircle(hw, hh, hRad, handleFillPaint); canvas.drawCircle(hw, hh, hRad, handleStrokePaint)

        // Top rotation lollipop handle
        handleFillPaint.color = Color.parseColor("#F59E0B")
        canvas.drawCircle(0f, -hh - lolliStem, hRad * 1.15f, handleFillPaint)
        canvas.drawCircle(0f, -hh - lolliStem, hRad * 1.15f, handleStrokePaint)
        canvas.restore()

        // W x H · Angle° badge in screen-friendly scale above box
        pillBgPaint.color = Color.argb(215, 14, 14, 18)
        pillTextPaint.color = Color.WHITE
        pillTextPaint.textSize = (18f / zoom).coerceIn(8f, 36f)
        val label = "${(hw * 2f).roundToInt()}x${(hh * 2f).roundToInt()} · ${rotDeg.roundToInt()}°"
        val txtW = pillTextPaint.measureText(label) + (20f / zoom)
        val txtH = (28f / zoom)
        dstRect.set(cx - txtW / 2f, cy + hh + (14f / zoom), cx + txtW / 2f, cy + hh + (14f / zoom) + txtH)
        canvas.drawRoundRect(dstRect, txtH / 2f, txtH / 2f, pillBgPaint)
        canvas.drawText(label, cx, dstRect.centerY() + (6f / zoom), pillTextPaint)
    }

    private fun drawCheckerboard(canvas: Canvas, w: Int, h: Int) {
        val sz = engine.checkerboardSizePx.coerceIn(8, 128)
        val b = checkerBrightness / 100f
        val cA = if (isDarkTheme) (18 + (b * 28f).toInt()).coerceIn(8, 245) else (210 + (b * 42f).toInt()).coerceIn(180, 255)
        val cB = (cA - 16).coerceIn(6, 245)
        checkerPaintA.color = Color.rgb(cA, cA, (cA + 4).coerceAtMost(255))
        checkerPaintB.color = Color.rgb(cB, cB, (cB + 4).coerceAtMost(255))
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), checkerPaintA)
        var y = 0
        var row = 0
        while (y < h) {
            var x = if (row % 2 == 0) 0 else sz
            while (x < w) {
                canvas.drawRect(x.toFloat(), y.toFloat(), min(w, x + sz).toFloat(), min(h, y + sz).toFloat(), checkerPaintB)
                x += sz * 2
            }
            y += sz
            row++
        }
    }

    private fun drawGrid(canvas: Canvas, w: Int, h: Int, zoom: Float) {
        val alpha = (engine.gridContrastPct.coerceIn(5, 100) * 255 / 100)
        gridPaint.color = if (isDarkTheme) Color.argb(alpha, 148, 163, 184) else Color.argb(alpha, 15, 23, 42)
        gridPaint.strokeWidth = (1.1f / zoom).coerceAtLeast(0.5f)
        val step = engine.gridSizePx.coerceIn(8, 256)

        when (engine.gridMode) {
            SketchEngine.GridMode.OFF -> Unit
            SketchEngine.GridMode.CELLS -> {
                var x = 0; while (x <= w) { canvas.drawLine(x.toFloat(), 0f, x.toFloat(), h.toFloat(), gridPaint); x += step }
                var y = 0; while (y <= h) { canvas.drawLine(0f, y.toFloat(), w.toFloat(), y.toFloat(), gridPaint); y += step }
            }
            SketchEngine.GridMode.LINES -> {
                var y = 0; while (y <= h) { canvas.drawLine(0f, y.toFloat(), w.toFloat(), y.toFloat(), gridPaint); y += step }
            }
            SketchEngine.GridMode.DOTS -> {
                val prev = gridPaint.style
                gridPaint.style = Paint.Style.FILL
                val r = (1.8f / zoom).coerceAtLeast(0.8f)
                var y = step; while (y < h) {
                    var x = step; while (x < w) { canvas.drawCircle(x.toFloat(), y.toFloat(), r, gridPaint); x += step }
                    y += step
                }
                gridPaint.style = prev
            }
            SketchEngine.GridMode.CROSSES -> {
                val arm = (step * 0.14f).coerceAtLeast(3f)
                var y = step; while (y < h) {
                    var x = step; while (x < w) {
                        canvas.drawLine(x - arm, y.toFloat(), x + arm, y.toFloat(), gridPaint)
                        canvas.drawLine(x.toFloat(), y - arm, x.toFloat(), y + arm, gridPaint)
                        x += step
                    }
                    y += step
                }
            }
            SketchEngine.GridMode.HEX -> {
                val r = step.toFloat() * 0.7f
                val centers = SketchBrushEngine.computeHexGridCenters(w, h, r)
                centers.forEach { (cx, cy) ->
                    tempPath.reset()
                    for (i in 0 until 6) {
                        val ang = Math.toRadians(i * 60.0)
                        val px = cx + (cos(ang) * r).toFloat()
                        val py = cy + (sin(ang) * r).toFloat()
                        if (i == 0) tempPath.moveTo(px, py) else tempPath.lineTo(px, py)
                    }
                    tempPath.close()
                    canvas.drawPath(tempPath, gridPaint)
                }
            }
        }
    }

    private fun drawActivePreview(canvas: Canvas, zoom: Float) {
        guidePaint.color = Color.parseColor("#38BDF8")
        guidePaint.strokeWidth = (2.4f / zoom).coerceAtLeast(1f)
        if (drawingActive) {
            when (engine.activeTool) {
                SketchEngine.Tool.LINE, SketchEngine.Tool.ARROW -> {
                    canvas.drawLine(previewStartX, previewStartY, previewCurrX, previewCurrY, guidePaint)
                }
                SketchEngine.Tool.SHAPE, SketchEngine.Tool.SELECTION -> {
                    if (engine.activeTool == SketchEngine.Tool.SELECTION && engine.selectionMode == SketchEngine.SelectionMode.FREEHAND) {
                        if (lassoPoints.size > 1) {
                            tempPath.reset()
                            tempPath.moveTo(lassoPoints.first().first, lassoPoints.first().second)
                            lassoPoints.drop(1).forEach { tempPath.lineTo(it.first, it.second) }
                            canvas.drawPath(tempPath, guidePaint)
                        }
                    } else {
                        val r = RectF(min(previewStartX, previewCurrX), min(previewStartY, previewCurrY), max(previewStartX, previewCurrX), max(previewStartY, previewCurrY))
                        if (engine.activeTool == SketchEngine.Tool.SELECTION && engine.selectionMode == SketchEngine.SelectionMode.ELLIPSE) {
                            canvas.drawOval(r, guidePaint)
                        } else {
                            canvas.drawRect(r, guidePaint)
                        }
                    }
                }
                SketchEngine.Tool.LASSO_FILL -> {
                    if (lassoPoints.size > 1) {
                        tempPath.reset()
                        tempPath.moveTo(lassoPoints.first().first, lassoPoints.first().second)
                        lassoPoints.drop(1).forEach { tempPath.lineTo(it.first, it.second) }
                        canvas.drawPath(tempPath, guidePaint)
                    }
                }
                else -> Unit
            }
        }
        if (engine.polyLassoPoints.isNotEmpty()) {
            tempPath.reset()
            tempPath.moveTo(engine.polyLassoPoints.first().first, engine.polyLassoPoints.first().second)
            engine.polyLassoPoints.drop(1).forEach { tempPath.lineTo(it.first, it.second) }
            canvas.drawPath(tempPath, guidePaint)
        }
        if (bezierPoints.isNotEmpty()) {
            val ptR = (7f / zoom).coerceIn(3f, 24f)
            handleFillPaint.color = Color.parseColor("#06B6D4")
            handleStrokePaint.color = Color.WHITE
            handleStrokePaint.strokeWidth = (1.5f / zoom).coerceAtLeast(0.5f)
            for (i in bezierPoints.indices) {
                val p = bezierPoints[i]
                if (i > 0) {
                    val prev = bezierPoints[i - 1]
                    canvas.drawLine(prev.x, prev.y, p.x, p.y, symPaint)
                }
                canvas.drawCircle(p.x, p.y, ptR, handleFillPaint)
                canvas.drawCircle(p.x, p.y, ptR, handleStrokePaint)
            }
            if (bezierPoints.size == 4) {
                tempPath.reset()
                tempPath.moveTo(bezierPoints[0].x, bezierPoints[0].y)
                tempPath.cubicTo(
                    bezierPoints[1].x, bezierPoints[1].y,
                    bezierPoints[2].x, bezierPoints[2].y,
                    bezierPoints[3].x, bezierPoints[3].y
                )
                guidePaint.color = Color.parseColor("#10B981")
                canvas.drawPath(tempPath, guidePaint)
            }
        }
    }

    private fun drawScrollbars(canvas: Canvas, w: Int, h: Int) {
        if (width <= 0 || height <= 0) return
        val pts = floatArrayOf(0f, 0f, w.toFloat(), h.toFloat())
        engine.viewportMatrix.mapPoints(pts)
        val cLeft = min(pts[0], pts[2])
        val cRight = max(pts[0], pts[2])
        val cTop = min(pts[1], pts[3])
        val cBottom = max(pts[1], pts[3])
        val spanW = (cRight - cLeft).coerceAtLeast(1f)
        val spanH = (cBottom - cTop).coerceAtLeast(1f)
        scrollPaint.color = Color.argb(110, 148, 163, 184)

        if (spanW > width * 1.02f) {
            val frac = (width / spanW).coerceIn(0.1f, 1f)
            val start = ((-cLeft) / spanW).coerceIn(0f, 1f - frac)
            canvas.drawRoundRect(start * width, height - 10f, (start + frac) * width, height - 4f, 4f, 4f, scrollPaint)
        }
        if (spanH > height * 1.02f) {
            val frac = (height / spanH).coerceIn(0.1f, 1f)
            val start = ((-cTop) / spanH).coerceIn(0f, 1f - frac)
            canvas.drawRoundRect(width - 10f, start * height, width - 4f, (start + frac) * height, 4f, 4f, scrollPaint)
        }
    }

    private fun hitTestTransform(cx: Float, cy: Float, zoom: Float): TransformDrag {
        val meta = activeTransformMeta() ?: return TransformDrag.NONE
        val bx = meta.first; val by = meta.second
        val hw = meta.third[0]; val hh = meta.third[1]; val rotDeg = meta.third[2]
        // Map point into local unrotated overlay space
        val rad = -rotDeg * PI / 180.0
        val dx = cx - bx; val dy = cy - by
        val lx = (dx * cos(rad) - dy * sin(rad)).toFloat()
        val ly = (dx * sin(rad) + dy * cos(rad)).toFloat()
        val hitTol = (30f / zoom).coerceIn(18f, 120f)
        val lolliStem = (44f / zoom).coerceIn(14f, 96f)
        if (hypot(lx, ly + hh + lolliStem) <= hitTol) return TransformDrag.ROTATE
        val corners = arrayOf(-hw to -hh, hw to -hh, -hw to hh, hw to hh)
        for ((kx, ky) in corners) {
            if (hypot(lx - kx, ly - ky) <= hitTol) return TransformDrag.SCALE
        }
        if (abs(lx) <= hw + hitTol * 0.4f && abs(ly) <= hh + hitTol * 0.4f) return TransformDrag.MOVE
        return TransformDrag.NONE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val toolType = event.getToolType(event.actionIndex)
        val isStylus = toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

        if (action == MotionEvent.ACTION_CANCEL) {
            cancelHoldPick()
            if (drawingActive) {
                engine.endStroke("Cancelled")
                drawingActive = false
            }
            gestureActive = false
            transformDrag = TransformDrag.NONE
            activeResizeEdge = ResizeEdge.NONE
            draggingVpIndex = 0
            panningOutside = false
            lassoPoints.clear()
            invalidate()
            return true
        }

        // 2-finger gesture (pan / zoom / rotate + optional 2-finger tap undo)
        if (event.pointerCount >= 2 && action != MotionEvent.ACTION_POINTER_UP) {
            cancelHoldPick()
            if (drawingActive) {
                engine.endStroke()
                drawingActive = false
                lassoPoints.clear()
            }
            val x0 = event.getX(0); val y0 = event.getY(0)
            val x1 = event.getX(1); val y1 = event.getY(1)
            val span = hypot(x1 - x0, y1 - y0).coerceAtLeast(1f)
            val angle = atan2((y1 - y0).toDouble(), (x1 - x0).toDouble()).toFloat()
            val midX = (x0 + x1) / 2f
            val midY = (y0 + y1) / 2f

            if (!gestureActive) {
                gestureActive = true
                multiTouchSawMove = false
                multiTouchDownAtMs = SystemClock.uptimeMillis()
                prevSpan = span; prevAngle = angle; prevMidX = midX; prevMidY = midY
            } else if (action == MotionEvent.ACTION_MOVE) {
                val moved = hypot(midX - prevMidX, midY - prevMidY)
                if (moved > 8f || abs(span - prevSpan) > 10f) multiTouchSawMove = true
                engine.viewportMatrix.postTranslate(midX - prevMidX, midY - prevMidY)
                if (twoFingerZoomEnabled) {
                    val scaleFactor = (span / prevSpan).coerceIn(0.6f, 1.6f)
                    val targetZoom = engine.currentZoom() * scaleFactor
                    val clampedScale = when {
                        targetZoom < 0.15f -> 0.15f / engine.currentZoom()
                        targetZoom > 32f -> 32f / engine.currentZoom()
                        else -> scaleFactor
                    }
                    engine.viewportMatrix.postScale(clampedScale, clampedScale, midX, midY)
                }
                if (!engine.rotationLocked) {
                    val dDeg = Math.toDegrees((angle - prevAngle).toDouble()).toFloat()
                    engine.viewportMatrix.postRotate(dDeg, midX, midY)
                }
                engine.updateInverseMatrix()
                prevSpan = span; prevAngle = angle; prevMidX = midX; prevMidY = midY
                onViewportChanged?.invoke((engine.currentZoom() * 100f).toInt())
                invalidate()
            }
            return true
        }

        if (action == MotionEvent.ACTION_POINTER_UP && gestureActive) {
            if (twoFingerTapUndoEnabled && !multiTouchSawMove && (SystemClock.uptimeMillis() - multiTouchDownAtMs) < 260L) {
                onTwoFingerUndo?.invoke()
            }
            if (event.pointerCount <= 2) gestureActive = false
            return true
        }

        if (gestureActive) {
            if (action == MotionEvent.ACTION_UP) gestureActive = false
            return true
        }

        val forcePan = readOnlyBannerMode || engine.activeTool == SketchEngine.Tool.PAN || (stylusOnlyMode && !isStylus)

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val sx = event.x; val sy = event.y
                val (cx, cy) = engine.screenToCanvas(sx, sy)
                val zoom = engine.currentZoom()
                lastCx = cx; lastCy = cy; lastEventTimeMs = event.eventTime
                prevMidX = sx; prevMidY = sy
                panLastSx = sx; panLastSy = sy

                if (forcePan) return true

                // Unified interactive Transform Frame hit-test (Selection / Live Text / Live Image)
                val tfMeta = activeTransformMeta()
                if (tfMeta != null) {
                    val dragType = hitTestTransform(cx, cy, zoom)
                    if (dragType != TransformDrag.NONE) {
                        transformDrag = dragType
                        tfLastCx = cx; tfLastCy = cy
                        tfStartDist = hypot(cx - tfMeta.first, cy - tfMeta.second).coerceAtLeast(12f)
                        tfStartScale = tfMeta.third[3]
                        tfStartRot = tfMeta.third[2]
                        tfStartAngle = Math.toDegrees(atan2((cy - tfMeta.second).toDouble(), (cx - tfMeta.first).toDouble())).toFloat()
                        return true
                    } else if (allowPanOutsideTransform) {
                        panningOutside = true
                        return true
                    }
                }

                // Perspective vanishing-point handle drag hit-test
                if (engine.perspectiveMode != SketchBrushEngine.PerspectiveMode.OFF && tfMeta == null) {
                    val vpTol = (28f / zoom).coerceIn(14f, 96f)
                    if (hypot(cx - engine.vp1X, cy - engine.vp1Y) <= vpTol) {
                        draggingVpIndex = 1
                        return true
                    }
                    if (engine.perspectiveMode == SketchBrushEngine.PerspectiveMode.TWO_POINT &&
                        hypot(cx - engine.vp2X, cy - engine.vp2Y) <= vpTol
                    ) {
                        draggingVpIndex = 2
                        return true
                    }
                }

                // On-canvas edge resize handle hit-test
                if (allowCanvasResizeHandles && tfMeta == null) {
                    val tol = (28f / zoom).coerceIn(14f, 96f)
                    val w = engine.canvasWidth.toFloat(); val h = engine.canvasHeight.toFloat()
                    when {
                        hypot(cx - w, cy - h) <= tol -> activeResizeEdge = ResizeEdge.CORNER
                        hypot(cx - w, cy - h / 2f) <= tol -> activeResizeEdge = ResizeEdge.RIGHT
                        hypot(cx - w / 2f, cy - h) <= tol -> activeResizeEdge = ResizeEdge.BOTTOM
                    }
                    if (activeResizeEdge != ResizeEdge.NONE) {
                        resizePreviewW = engine.canvasWidth
                        resizePreviewH = engine.canvasHeight
                        invalidate()
                        return true
                    }
                }

                when (engine.activeTool) {
                    SketchEngine.Tool.EYEDROPPER -> {
                        engine.sampleColorAt(cx, cy)?.let { picked ->
                            engine.activeColor = picked
                            onColorPicked?.invoke(picked)
                            onHapticTick?.invoke()
                        }
                        return true
                    }
                    SketchEngine.Tool.FILL -> {
                        val job = engine.prepareFloodFillJob(cx, cy) ?: return true
                        val exec = engine.backgroundExecutor
                        if (exec != null && !exec.isShutdown) {
                            exec.execute {
                                val res = engine.computeFloodFillPatch(job)
                                handler.post {
                                    if (res != null) {
                                        engine.applyFloodFillPatch(job.layerId, res.first, res.second, res.third.first)
                                        onHapticTick?.invoke()
                                        invalidate()
                                    }
                                }
                            }
                        } else {
                            engine.floodFill(cx, cy)
                            onHapticTick?.invoke()
                            invalidate()
                        }
                        return true
                    }
                    SketchEngine.Tool.TEXT -> {
                        onTextTap?.invoke(cx, cy)
                        return true
                    }
                    SketchEngine.Tool.SELECTION -> {
                        if (engine.selectionMode == SketchEngine.SelectionMode.POLY_LASSO) {
                            engine.polyLassoPoints.add(Pair(cx, cy))
                            invalidate()
                            return true
                        }
                        drawingActive = true
                        previewStartX = cx; previewStartY = cy; previewCurrX = cx; previewCurrY = cy
                        lassoPoints.clear(); lassoPoints.add(Pair(cx, cy))
                        return true
                    }
                    SketchEngine.Tool.LINE, SketchEngine.Tool.ARROW, SketchEngine.Tool.SHAPE -> {
                        drawingActive = true
                        previewStartX = cx; previewStartY = cy; previewCurrX = cx; previewCurrY = cy
                        return true
                    }
                    SketchEngine.Tool.LASSO_FILL -> {
                        drawingActive = true
                        lassoPoints.clear(); lassoPoints.add(Pair(cx, cy))
                        return true
                    }
                    SketchEngine.Tool.OFFSET_BRUSH -> {
                        lastCx = cx; lastCy = cy
                        if (offsetCursorDrawing) commitOffsetBrushPoint(isStart = false)
                        invalidate()
                        return true
                    }
                    SketchEngine.Tool.BEZIER -> {
                        if (bezierPoints.size >= 4) {
                            commitPendingBezier()
                        } else {
                            bezierPoints.add(SketchBrushEngine.Point2D(cx, cy))
                            onStatusChanged?.invoke(if (bezierPoints.size == 4) "Bezier ready — tap Apply or canvas" else "Bezier point ${bezierPoints.size}/4")
                            invalidate()
                        }
                        return true
                    }
                    SketchEngine.Tool.BLUR, SketchEngine.Tool.LIQUIFY, SketchEngine.Tool.MOSAIC -> {
                        drawingActive = true
                        engine.beginStroke()
                        engine.applyLocalEffect(cx, cy, 0f, 0f)
                        invalidate()
                        return true
                    }
                    else -> {
                        if (pipetteHoldEnabled) {
                            holdPickArmed = true
                            holdDownX = sx; holdDownY = sy
                            handler.postDelayed(holdPickRunnable, eyedropperHoldMs)
                        }
                        drawingActive = true
                        engine.beginStroke()
                        val pressure = (event.pressure * pressureGain).coerceIn(0.05f, 1f)
                        val toolOverride = if (toolType == MotionEvent.TOOL_TYPE_ERASER) SketchEngine.Tool.ERASER else engine.activeTool
                        val tiltRad = event.getAxisValue(MotionEvent.AXIS_TILT)
                        val orientRad = event.orientation
                        engine.drawBrushSegment(cx, cy, cx, cy, pressure, 0f, event.size.coerceIn(0f, 1f), isStrokeStart = true, overrideTool = toolOverride, tiltRad = tiltRad, orientationRad = orientRad)
                        invalidate()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (forcePan || panningOutside) {
                    engine.viewportMatrix.postTranslate(event.x - panLastSx, event.y - panLastSy)
                    engine.updateInverseMatrix()
                    panLastSx = event.x; panLastSy = event.y
                    invalidate()
                    return true
                }
                if (transformDrag != TransformDrag.NONE) {
                    val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                    val meta = activeTransformMeta()
                    if (meta != null) {
                        val bx = meta.first; val by = meta.second
                        when (transformDrag) {
                            TransformDrag.MOVE -> {
                                val dx = cx - tfLastCx; val dy = cy - tfLastCy
                                engine.selection?.let { it.translateX += dx; it.translateY += dy }
                                engine.pendingImage?.let { it.centerX += dx; it.centerY += dy }
                                engine.pendingText?.let { it.centerX += dx; it.centerY += dy }
                                tfLastCx = cx; tfLastCy = cy
                            }
                            TransformDrag.SCALE -> {
                                val dist = hypot(cx - bx, cy - by).coerceAtLeast(8f)
                                val nextScale = (tfStartScale * (dist / tfStartDist)).coerceIn(0.15f, 6.0f)
                                engine.selection?.let { it.scale = nextScale }
                                engine.pendingImage?.let { it.scale = nextScale }
                                engine.pendingText?.let { it.scale = nextScale }
                            }
                            TransformDrag.ROTATE -> {
                                val curAng = Math.toDegrees(atan2((cy - by).toDouble(), (cx - bx).toDouble())).toFloat()
                                var rot = tfStartRot + (curAng - tfStartAngle)
                                // Gentle 15° magnetic snap near cardinal angles
                                val nearest15 = (rot / 15f).roundToInt() * 15f
                                if (abs(rot - nearest15) < 2.8f) rot = nearest15
                                engine.selection?.let { it.rotationDeg = rot }
                                engine.pendingImage?.let { it.rotationDeg = rot }
                                engine.pendingText?.let { it.rotationDeg = rot }
                            }
                            TransformDrag.NONE -> Unit
                        }
                        invalidate()
                    }
                    return true
                }
                if (draggingVpIndex != 0) {
                    val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                    if (draggingVpIndex == 1) {
                        engine.vp1X = cx; engine.vp1Y = cy
                    } else {
                        engine.vp2X = cx; engine.vp2Y = cy
                    }
                    invalidate()
                    return true
                }
                if (activeResizeEdge != ResizeEdge.NONE) {
                    val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                    if (activeResizeEdge == ResizeEdge.RIGHT || activeResizeEdge == ResizeEdge.CORNER) {
                        resizePreviewW = cx.roundToInt().coerceIn(64, 4096)
                    }
                    if (activeResizeEdge == ResizeEdge.BOTTOM || activeResizeEdge == ResizeEdge.CORNER) {
                        resizePreviewH = cy.roundToInt().coerceIn(64, 4096)
                    }
                    onStatusChanged?.invoke("Resize: ${resizePreviewW}x${resizePreviewH}")
                    invalidate()
                    return true
                }
                if (engine.activeTool == SketchEngine.Tool.OFFSET_BRUSH) {
                    val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                    val dx = (cx - lastCx) * offsetCursorSpeed
                    val dy = (cy - lastCy) * offsetCursorSpeed
                    val prevOx = offsetCursorX; val prevOy = offsetCursorY
                    offsetCursorX = (offsetCursorX + dx).coerceIn(0f, engine.canvasWidth.toFloat())
                    offsetCursorY = (offsetCursorY + dy).coerceIn(0f, engine.canvasHeight.toFloat())
                    lastCx = cx; lastCy = cy
                    if (offsetCursorDrawing) {
                        engine.drawBrushSegment(prevOx, prevOy, offsetCursorX, offsetCursorY, 0.7f, 0.3f, 0.4f, false, SketchEngine.Tool.BRUSH)
                    }
                    invalidate()
                    return true
                }
                if (!drawingActive) return true
                if (hypot(event.x - holdDownX, event.y - holdDownY) > 12f) cancelHoldPick()

                val toolOverride = if (toolType == MotionEvent.TOOL_TYPE_ERASER) SketchEngine.Tool.ERASER else engine.activeTool
                when (engine.activeTool) {
                    SketchEngine.Tool.LINE -> {
                        val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                        if (engine.perspectiveSnapEnabled && engine.perspectiveMode != SketchBrushEngine.PerspectiveMode.OFF) {
                            val snapped = SketchBrushEngine.snapPointToPerspective(
                                previewStartX, previewStartY, cx, cy,
                                engine.vp1X, engine.vp1Y,
                                if (engine.perspectiveMode == SketchBrushEngine.PerspectiveMode.TWO_POINT) engine.vp2X else null,
                                if (engine.perspectiveMode == SketchBrushEngine.PerspectiveMode.TWO_POINT) engine.vp2Y else null
                            )
                            previewCurrX = snapped.first; previewCurrY = snapped.second
                        } else {
                            previewCurrX = cx; previewCurrY = cy
                        }
                    }
                    SketchEngine.Tool.ARROW, SketchEngine.Tool.SHAPE -> {
                        val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                        previewCurrX = cx; previewCurrY = cy
                    }
                    SketchEngine.Tool.LASSO_FILL -> {
                        val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                        lassoPoints.add(Pair(cx, cy))
                    }
                    SketchEngine.Tool.SELECTION -> {
                        val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                        previewCurrX = cx; previewCurrY = cy
                        if (engine.selectionMode == SketchEngine.SelectionMode.FREEHAND) lassoPoints.add(Pair(cx, cy))
                    }
                    SketchEngine.Tool.BLUR, SketchEngine.Tool.LIQUIFY, SketchEngine.Tool.MOSAIC -> {
                        val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                        engine.applyLocalEffect(cx, cy, cx - lastCx, cy - lastCy)
                        lastCx = cx; lastCy = cy
                    }
                    else -> {
                        val tiltRad = event.getAxisValue(MotionEvent.AXIS_TILT)
                        val orientRad = event.orientation
                        val hCount = event.historySize
                        for (i in 0 until hCount) {
                            val (hx, hy) = engine.screenToCanvas(event.getHistoricalX(i), event.getHistoricalY(i))
                            val ht = event.getHistoricalEventTime(i)
                            val dt = max(1L, ht - lastEventTimeMs).toFloat()
                            val speed = hypot(hx - lastCx, hy - lastCy) / dt
                            val hp = (event.getHistoricalPressure(i) * pressureGain).coerceIn(0.05f, 1f)
                            engine.drawBrushSegment(lastCx, lastCy, hx, hy, hp, speed, event.getHistoricalSize(i).coerceIn(0f, 1f), false, toolOverride, tiltRad, orientRad)
                            lastCx = hx; lastCy = hy; lastEventTimeMs = ht
                        }
                        val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                        val dt = max(1L, event.eventTime - lastEventTimeMs).toFloat()
                        val speed = hypot(cx - lastCx, cy - lastCy) / dt
                        val p = (event.pressure * pressureGain).coerceIn(0.05f, 1f)
                        engine.drawBrushSegment(lastCx, lastCy, cx, cy, p, speed, event.size.coerceIn(0f, 1f), false, toolOverride, tiltRad, orientRad)
                        lastCx = cx; lastCy = cy; lastEventTimeMs = event.eventTime
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelHoldPick()
                panningOutside = false
                if (draggingVpIndex != 0) {
                    draggingVpIndex = 0
                    invalidate()
                    return true
                }
                if (transformDrag != TransformDrag.NONE) {
                    transformDrag = TransformDrag.NONE
                    onTransformStateChanged?.invoke()
                    invalidate()
                    return true
                }
                if (activeResizeEdge != ResizeEdge.NONE) {
                    val nw = resizePreviewW
                    val nh = resizePreviewH
                    activeResizeEdge = ResizeEdge.NONE
                    resizePreviewW = 0; resizePreviewH = 0
                    if (nw >= 64 && nh >= 64 && (nw != engine.canvasWidth || nh != engine.canvasHeight)) {
                        onCanvasEdgeResized?.invoke(nw, nh)
                    }
                    invalidate()
                    return true
                }
                if (!drawingActive) return true
                drawingActive = false
                when (engine.activeTool) {
                    SketchEngine.Tool.LINE -> engine.commitLine(previewStartX, previewStartY, previewCurrX, previewCurrY)
                    SketchEngine.Tool.ARROW -> engine.commitArrow(previewStartX, previewStartY, previewCurrX, previewCurrY)
                    SketchEngine.Tool.SHAPE -> {
                        val r = RectF(min(previewStartX, previewCurrX), min(previewStartY, previewCurrY), max(previewStartX, previewCurrX), max(previewStartY, previewCurrY))
                        if (r.width() > 3f && r.height() > 3f) engine.commitShape(r)
                    }
                    SketchEngine.Tool.LASSO_FILL -> {
                        val erase = Color.alpha(engine.activeColor) == 0
                        engine.applyLassoFill(lassoPoints.toList(), erase = erase)
                        lassoPoints.clear()
                    }
                    SketchEngine.Tool.SELECTION -> {
                        val r = RectF(min(previewStartX, previewCurrX), min(previewStartY, previewCurrY), max(previewStartX, previewCurrX), max(previewStartY, previewCurrY))
                        when (engine.selectionMode) {
                            SketchEngine.SelectionMode.RECT -> if (r.width() > 8f && r.height() > 8f) engine.captureSelection(r)
                            SketchEngine.SelectionMode.ELLIPSE -> if (r.width() > 8f && r.height() > 8f) {
                                val p = Path().apply { addOval(r, Path.Direction.CW) }
                                engine.captureSelection(r, p)
                            }
                            SketchEngine.SelectionMode.FREEHAND -> if (lassoPoints.size >= 3) {
                                val p = Path().apply {
                                    moveTo(lassoPoints.first().first, lassoPoints.first().second)
                                    lassoPoints.drop(1).forEach { lineTo(it.first, it.second) }
                                    close()
                                }
                                val b = RectF()
                                @Suppress("DEPRECATION")
                                p.computeBounds(b, true)
                                engine.captureSelection(b, p)
                                lassoPoints.clear()
                            }
                            SketchEngine.SelectionMode.POLY_LASSO,
                            SketchEngine.SelectionMode.MAGIC_WAND -> Unit
                        }
                        onTransformStateChanged?.invoke()
                    }
                    SketchEngine.Tool.BLUR, SketchEngine.Tool.LIQUIFY, SketchEngine.Tool.MOSAIC -> engine.endStroke(engine.activeTool.name)
                    else -> engine.endStroke()
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun cancelHoldPick() {
        holdPickArmed = false
        handler.removeCallbacks(holdPickRunnable)
    }

    override fun onDetachedFromWindow() {
        cancelHoldPick()
        super.onDetachedFromWindow()
    }
}
