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
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive single-Matrix viewport canvas for Ferrite Sketch.
 * Handles 1-finger draw (with MotionEvent historical points, stylus pressure & palm rejection),
 * 2-finger pan/zoom/rotate, 2-finger tap undo, hold-eyedropper, offset-cursor mode,
 * checkerboard, 6 grid overlays, floating selection frame, and viewport scrollbars.
 */
class SketchCanvasView(
    context: Context,
    private val engine: SketchEngine
) : View(context) {

    var isDarkTheme: Boolean = true
        set(value) { field = value; invalidate() }

    var stylusOnlyMode: Boolean = false
    var twoFingerTapUndoEnabled: Boolean = true
    var eyedropperHoldMs: Long = 520L
    var pressureGain: Float = 1.0f
    var showScrollbars: Boolean = true
    var readOnlyBannerMode: Boolean = false

    // Precise Offset-Cursor Brush state (controlled by floating Draw trigger)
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

    private var viewportReady = false
    private var flashEinkWhite = false

    // Touch gesture tracking
    private var drawingActive = false
    private var gestureActive = false
    private var multiTouchSawMove = false
    private var multiTouchDownAtMs = 0L
    private var primaryPointerId = MotionEvent.INVALID_POINTER_ID
    private var lastCx = 0f
    private var lastCy = 0f
    private var lastEventTimeMs = 0L
    private var previewStartX = 0f
    private var previewStartY = 0f
    private var previewCurrX = 0f
    private var previewCurrY = 0f
    private val lassoPoints = mutableListOf<Pair<Float, Float>>()

    // 2-finger gesture baselines
    private var prevSpan = 0f
    private var prevAngle = 0f
    private var prevMidX = 0f
    private var prevMidY = 0f

    // Selection dragging
    private var draggingSelection = false
    private var selDragLastX = 0f
    private var selDragLastY = 0f

    // Hold-eyedropper
    private val handler = Handler(Looper.getMainLooper())
    private var holdPickArmed = false
    private var holdDownX = 0f
    private var holdDownY = 0f
    private val holdPickRunnable = Runnable {
        if (!holdPickArmed || drawingActive || gestureActive) return@Runnable
        val (cx, cy) = engine.screenToCanvas(holdDownX, holdDownY)
        engine.sampleColorAt(cx, cy)?.let { picked ->
            engine.activeColor = picked
            onColorPicked?.invoke(picked)
            onHapticTick?.invoke()
            onStatusChanged?.invoke("Picked #${String.format("%06X", picked and 0xFFFFFF)}")
            invalidate()
        }
        holdPickArmed = false
    }

    // Reusable Paints
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val checkerPaintA = Paint()
    private val checkerPaintB = Paint()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val scrollPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
    }
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val tempPath = Path()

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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (flashEinkWhite) {
            canvas.drawColor(Color.WHITE)
            return
        }

        // Surround backdrop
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
            val p = Paint().apply {
                color = Color.argb(
                    bgAlpha,
                    Color.red(engine.backgroundColor),
                    Color.green(engine.backgroundColor),
                    Color.blue(engine.backgroundColor)
                )
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        }

        // 2. Tile render cache composite for low memory spikes on large canvases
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

        // 3. Active floating selection preview
        engine.selection?.let { sel ->
            canvas.save()
            canvas.translate(sel.bounds.centerX() + sel.translateX, sel.bounds.centerY() + sel.translateY)
            canvas.rotate(sel.rotationDeg)
            canvas.scale(sel.scale, sel.scale)
            canvas.drawBitmap(sel.bitmap, -sel.bitmap.width / 2f, -sel.bitmap.height / 2f, bitmapPaint)
            guidePaint.color = Color.parseColor("#38BDF8")
            guidePaint.strokeWidth = (2.5f / zoom).coerceAtLeast(1f)
            canvas.drawRect(-sel.bitmap.width / 2f, -sel.bitmap.height / 2f, sel.bitmap.width / 2f, sel.bitmap.height / 2f, guidePaint)
            canvas.restore()
        }

        // 4. Grid overlay
        if (engine.gridMode != SketchEngine.GridMode.OFF) {
            drawGrid(canvas, w, h, zoom)
        }

        // 5. Interactive tool previews (Line/Arrow/Shape/Lasso/Selection)
        drawActivePreview(canvas, zoom)

        // 6. Offset-cursor crosshair
        if (engine.activeTool == SketchEngine.Tool.OFFSET_BRUSH && !readOnlyBannerMode) {
            val r = (engine.brushSizePx / 2f).coerceAtLeast(6f / zoom)
            cursorPaint.color = if (offsetCursorDrawing) Color.parseColor("#38BDF8") else Color.parseColor("#F59E0B")
            cursorPaint.strokeWidth = (2.4f / zoom).coerceAtLeast(0.8f)
            canvas.drawCircle(offsetCursorX, offsetCursorY, r, cursorPaint)
            canvas.drawLine(offsetCursorX - r * 1.7f, offsetCursorY, offsetCursorX + r * 1.7f, offsetCursorY, cursorPaint)
            canvas.drawLine(offsetCursorX, offsetCursorY - r * 1.7f, offsetCursorX, offsetCursorY + r * 1.7f, cursorPaint)
        }

        // 7. Canvas boundary frame
        borderPaint.color = Color.parseColor(if (isDarkTheme) "#334155" else "#64748B")
        borderPaint.strokeWidth = (1.6f / zoom).coerceAtLeast(0.8f)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), borderPaint)

        canvas.restore()

        // 8. Viewport scrollbars
        if (showScrollbars) drawScrollbars(canvas, w, h)
    }

    private fun drawCheckerboard(canvas: Canvas, w: Int, h: Int) {
        val sz = engine.checkerboardSizePx.coerceIn(8, 128)
        checkerPaintA.color = Color.parseColor(if (isDarkTheme) "#1C1E26" else "#FFFFFF")
        checkerPaintB.color = Color.parseColor(if (isDarkTheme) "#121318" else "#E2E8F0")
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
                    if (engine.selectionMode == SketchEngine.SelectionMode.FREEHAND || engine.activeTool == SketchEngine.Tool.LASSO_FILL) {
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val toolType = event.getToolType(event.actionIndex)
        val isStylus = toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

        // Cancelled-touch palm rejection
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelHoldPick()
            if (drawingActive) {
                engine.endStroke("Cancelled")
                drawingActive = false
            }
            gestureActive = false
            draggingSelection = false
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
                val scaleFactor = (span / prevSpan).coerceIn(0.6f, 1.6f)
                val targetZoom = engine.currentZoom() * scaleFactor
                val clampedScale = when {
                    targetZoom < 0.15f -> 0.15f / engine.currentZoom()
                    targetZoom > 32f -> 32f / engine.currentZoom()
                    else -> scaleFactor
                }
                engine.viewportMatrix.postTranslate(midX - prevMidX, midY - prevMidY)
                engine.viewportMatrix.postScale(clampedScale, clampedScale, midX, midY)
                if (!engine.rotationLocked) {
                    val dDeg = Math.toDegrees((angle - prevAngle).toDouble()).toFloat()
                    engine.viewportMatrix.postRotate(dDeg, midX, midY)
                }
                engine.updateInverseMatrix()
                prevSpan = span; prevAngle = angle; prevMidX = midX; prevMidY = midY
                invalidate()
            }
            return true
        }

        if (action == MotionEvent.ACTION_POINTER_UP && gestureActive) {
            if (twoFingerTapUndoEnabled && !multiTouchSawMove && (SystemClock.uptimeMillis() - multiTouchDownAtMs) < 260L) {
                onTwoFingerUndo?.invoke()
            }
            if (event.pointerCount <= 2) {
                gestureActive = false
            }
            return true
        }

        if (gestureActive) {
            if (action == MotionEvent.ACTION_UP) gestureActive = false
            return true
        }

        // Read-only Banner mode or Stylus-only gate: allow panning only with fingers
        val forcePan = readOnlyBannerMode || engine.activeTool == SketchEngine.Tool.PAN || (stylusOnlyMode && !isStylus)

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                primaryPointerId = event.getPointerId(0)
                val sx = event.x; val sy = event.y
                val (cx, cy) = engine.screenToCanvas(sx, sy)
                lastCx = cx; lastCy = cy; lastEventTimeMs = event.eventTime
                prevMidX = sx; prevMidY = sy

                if (forcePan) return true

                // Floating selection drag
                engine.selection?.let { sel ->
                    val expanded = RectF(sel.bounds).apply { offset(sel.translateX, sel.translateY); inset(-40f, -40f) }
                    if (expanded.contains(cx, cy)) {
                        draggingSelection = true
                        selDragLastX = cx; selDragLastY = cy
                        return true
                    }
                }

                // Instant tools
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
                        engine.floodFill(cx, cy)
                        onHapticTick?.invoke()
                        invalidate()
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
                        offsetCursorX = cx; offsetCursorY = cy
                        if (offsetCursorDrawing) commitOffsetBrushPoint(isStart = false)
                        invalidate()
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
                        // Arm hold-eyedropper
                        holdPickArmed = true
                        holdDownX = sx; holdDownY = sy
                        handler.postDelayed(holdPickRunnable, eyedropperHoldMs)

                        drawingActive = true
                        engine.beginStroke()
                        val pressure = (event.pressure * pressureGain).coerceIn(0.05f, 1f)
                        val toolOverride = if (toolType == MotionEvent.TOOL_TYPE_ERASER) SketchEngine.Tool.ERASER else engine.activeTool
                        engine.drawBrushSegment(cx, cy, cx, cy, pressure, 0f, event.size.coerceIn(0f, 1f), isStrokeStart = true, overrideTool = toolOverride)
                        invalidate()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (forcePan) {
                    engine.viewportMatrix.postTranslate(event.x - prevMidX, event.y - prevMidY)
                    engine.updateInverseMatrix()
                    prevMidX = event.x; prevMidY = event.y
                    invalidate()
                    return true
                }
                if (draggingSelection) {
                    val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                    engine.selection?.let {
                        it.translateX += (cx - selDragLastX)
                        it.translateY += (cy - selDragLastY)
                    }
                    selDragLastX = cx; selDragLastY = cy
                    invalidate()
                    return true
                }
                if (engine.activeTool == SketchEngine.Tool.OFFSET_BRUSH) {
                    val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                    val dx = cx - lastCx; val dy = cy - lastCy
                    offsetCursorX = (offsetCursorX + dx).coerceIn(0f, engine.canvasWidth.toFloat())
                    offsetCursorY = (offsetCursorY + dy).coerceIn(0f, engine.canvasHeight.toFloat())
                    lastCx = cx; lastCy = cy
                    if (offsetCursorDrawing) {
                        engine.drawBrushSegment(offsetCursorX - dx, offsetCursorY - dy, offsetCursorX, offsetCursorY, 0.7f, 0.3f, 0.4f, false, SketchEngine.Tool.BRUSH)
                    }
                    invalidate()
                    return true
                }
                if (!drawingActive) return true

                if (hypot(event.x - holdDownX, event.y - holdDownY) > 12f) cancelHoldPick()

                val toolOverride = if (toolType == MotionEvent.TOOL_TYPE_ERASER) SketchEngine.Tool.ERASER else engine.activeTool
                when (engine.activeTool) {
                    SketchEngine.Tool.LINE, SketchEngine.Tool.ARROW, SketchEngine.Tool.SHAPE -> {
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
                        // Consume historical points for smooth high-rate curves
                        val hCount = event.historySize
                        for (i in 0 until hCount) {
                            val (hx, hy) = engine.screenToCanvas(event.getHistoricalX(i), event.getHistoricalY(i))
                            val ht = event.getHistoricalEventTime(i)
                            val dt = max(1L, ht - lastEventTimeMs).toFloat()
                            val speed = hypot(hx - lastCx, hy - lastCy) / dt
                            val hp = (event.getHistoricalPressure(i) * pressureGain).coerceIn(0.05f, 1f)
                            engine.drawBrushSegment(lastCx, lastCy, hx, hy, hp, speed, event.getHistoricalSize(i).coerceIn(0f, 1f), false, toolOverride)
                            lastCx = hx; lastCy = hy; lastEventTimeMs = ht
                        }
                        val (cx, cy) = engine.screenToCanvas(event.x, event.y)
                        val dt = max(1L, event.eventTime - lastEventTimeMs).toFloat()
                        val speed = hypot(cx - lastCx, cy - lastCy) / dt
                        val p = (event.pressure * pressureGain).coerceIn(0.05f, 1f)
                        engine.drawBrushSegment(lastCx, lastCy, cx, cy, p, speed, event.size.coerceIn(0f, 1f), false, toolOverride)
                        lastCx = cx; lastCy = cy; lastEventTimeMs = event.eventTime
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelHoldPick()
                if (draggingSelection) {
                    draggingSelection = false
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
                                val b = RectF(); p.computeBounds(b, true)
                                engine.captureSelection(b, p)
                                lassoPoints.clear()
                            }
                            SketchEngine.SelectionMode.POLY_LASSO -> Unit
                        }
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
