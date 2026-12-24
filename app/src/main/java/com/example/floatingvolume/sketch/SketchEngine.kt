package com.example.floatingvolume.sketch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Core document & raster drawing engine for Ferrite Sketch.
 * Allocated strictly while SketchMiniActivity is alive; call dispose() onDestroy() for 0 MB standby RAM.
 */
class SketchEngine(
    private val cacheRootDir: File,
    private val memoryManager: SketchMemoryManager,
    initialWidth: Int = 1080,
    initialHeight: Int = 1080
) {
    enum class Tool {
        BRUSH,
        RECOLOR,
        ERASER,
        OFFSET_BRUSH,
        EYEDROPPER,
        PAN,
        FILL,
        LASSO_FILL,
        LINE,
        ARROW,
        SHAPE,
        SELECTION,
        TEXT,
        IMAGE,
        BLUR,
        LIQUIFY,
        MOSAIC
    }

    enum class GridMode { OFF, CELLS, CROSSES, DOTS, HEX, LINES }
    enum class LineStyle { SOLID, DASHED, DOTTED, CIRCLES, DIMENSION }
    enum class ArrowStyle { SIMPLE, FILLED, DOUBLE_SIDED }
    enum class ShapeKind { RECT, ROUNDED_RECT, OVAL, TRIANGLE }
    enum class SelectionMode { RECT, ELLIPSE, FREEHAND, POLY_LASSO }

    class Layer(
        val id: String = UUID.randomUUID().toString(),
        var name: String,
        var bitmap: Bitmap,
        var opacity: Int = 255,
        var visible: Boolean = true
    )

    data class SelectionBuffer(
        val bitmap: Bitmap,
        val bounds: RectF,
        var translateX: Float = 0f,
        var translateY: Float = 0f,
        var scale: Float = 1f,
        var rotationDeg: Float = 0f
    )

    data class SpeedpaintFrame(val width: Int, val height: Int, val jpegBytes: ByteArray)

    var canvasWidth: Int = initialWidth.coerceIn(8, 4096)
        private set
    var canvasHeight: Int = initialHeight.coerceIn(8, 4096)
        private set

    val layers: MutableList<Layer> = mutableListOf()
    var activeLayerIndex: Int = 0
        private set

    var backgroundColor: Int = Color.parseColor("#111318")
    var backgroundOpacity: Int = 255
    var checkerboardSizePx: Int = 24
    var gridMode: GridMode = GridMode.OFF
    var gridSizePx: Int = 64
    var gridContrastPct: Int = 32

    // Pixel-art mode
    var pixelArtMode: Boolean = false
    var pixelArtZoomThreshold: Float = 4f
    var pixelArtBrushSize: Float = 1f
    var pixelArtOpacityPct: Int = 100
    var pixelArtAntiAlias: Boolean = false

    // Active tool settings
    var activeTool: Tool = Tool.BRUSH
    var activeColor: Int = Color.parseColor("#38BDF8")
    var brushSizePx: Float = 14f
    var brushOpacityPct: Int = 100
    var activeTip: SketchBrushEngine.BrushTipConfig = SketchBrushEngine.PRESET_TIPS.first()
    var customTips: MutableList<SketchBrushEngine.BrushTipConfig> = mutableListOf()
    var lineStyle: LineStyle = LineStyle.SOLID
    var arrowStyle: ArrowStyle = ArrowStyle.SIMPLE
    var arrowReverse: Boolean = false
    var shapeKind: ShapeKind = ShapeKind.RECT
    var shapeFilled: Boolean = false
    var fillTolerance: Int = 32
    var fillAllLayersOutline: Boolean = true
    var selectionMode: SelectionMode = SelectionMode.RECT
    var mosaicBlockPx: Int = 14
    var effectStrength: Float = 0.5f

    // Text tool state
    var lastText: String = "Ferrite"
    var textHistory: MutableList<String> = mutableListOf()
    var textSizePx: Float = 64f
    var textOutline: Boolean = false
    var textFrameColor: Int = Color.TRANSPARENT
    var textFramePaddingPx: Float = 12f
    var textAlign: Paint.Align = Paint.Align.CENTER
    var activeTypeface: Typeface = Typeface.DEFAULT_BOLD

    // Active selection floating layer
    var selection: SelectionBuffer? = null
        private set
    val polyLassoPoints: MutableList<Pair<Float, Float>> = mutableListOf()

    // Viewport matrix (single source of truth)
    val viewportMatrix: Matrix = Matrix()
    val inverseMatrix: Matrix = Matrix()
    var rotationLocked: Boolean = false

    // Dirty-rect undo store
    val undoStore = SketchUndoStore(cacheRootDir)

    // Layer composite cache + reusable tile render cache pool
    private var compositeBitmap: Bitmap? = null
    private var compositeDirty: Boolean = true
    private val tileSizePx = 256
    private val tilePool = ArrayDeque<Bitmap>()
    private val tileCache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            if (size > 24 && eldest != null) {
                recycleOrPoolTile(eldest.value)
                return true
            }
            return false
        }
    }

    // Speedpaint recorded snapshots (bounded low-res JPEGs)
    private val speedpaintFrames = mutableListOf<SpeedpaintFrame>()
    private val maxSpeedpaintFrames = 180

    // Working stroke snapshot for dirty-rect diff
    private var pendingStrokeBefore: Bitmap? = null
    private var pendingStrokeRect: SketchUndoPolicy.DirtyRect? = null
    private var pendingStrokeLayerId: String? = null
    private var strokeSeedCounter = 1
    private var lastStabX = 0f
    private var lastStabY = 0f
    private var hasStabPoint = false

    val activeLayer: Layer
        get() = layers[activeLayerIndex.coerceIn(0, layers.lastIndex)]

    init {
        layers.add(createBlankLayer("Layer 1"))
        syncMemoryAccounting()
        memoryManager.bindCallbacks(
            releaseCaches = { releaseCachesForBackground() },
            spillUndo = { budget ->
                undoStore.spillToBudget(budget)
                syncMemoryAccounting()
            }
        )
    }

    private fun createBlankLayer(name: String): Layer {
        val bmp = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        return Layer(name = name, bitmap = bmp)
    }

    fun getCompositeBitmap(): Bitmap {
        var comp = compositeBitmap
        if (comp == null || comp.isRecycled || comp.width != canvasWidth || comp.height != canvasHeight) {
            comp?.let { if (!it.isRecycled) it.recycle() }
            comp = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
            compositeBitmap = comp
            compositeDirty = true
        }
        if (compositeDirty) {
            val c = Canvas(comp)
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (pixelArtMode && !pixelArtAntiAlias) p.isFilterBitmap = false
            layers.forEach { layer ->
                if (layer.visible && !layer.bitmap.isRecycled) {
                    p.alpha = layer.opacity.coerceIn(0, 255)
                    c.drawBitmap(layer.bitmap, 0f, 0f, p)
                }
            }
            compositeDirty = false
            syncMemoryAccounting()
        }
        return comp
    }

    fun renderFlattenedWithBackground(): Bitmap {
        val out = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val bgAlpha = backgroundOpacity.coerceIn(0, 255)
        if (bgAlpha > 0 && Color.alpha(backgroundColor) > 0) {
            c.drawColor(Color.argb(bgAlpha, Color.red(backgroundColor), Color.green(backgroundColor), Color.blue(backgroundColor)))
        }
        c.drawBitmap(getCompositeBitmap(), 0f, 0f, null)
        return out
    }

    fun obtainTile(tx: Int, ty: Int): Bitmap {
        val key = "$tx:$ty:$canvasWidth:$canvasHeight"
        tileCache[key]?.takeIf { !it.isRecycled }?.let { return it }
        val reused = tilePool.pollFirst()?.takeIf { !it.isRecycled && it.width == tileSizePx && it.height == tileSizePx }
        val bmp = reused ?: Bitmap.createBitmap(tileSizePx, tileSizePx, Bitmap.Config.ARGB_8888)
        val comp = getCompositeBitmap()
        val srcLeft = tx * tileSizePx
        val srcTop = ty * tileSizePx
        val srcW = (canvasWidth - srcLeft).coerceIn(0, tileSizePx)
        val srcH = (canvasHeight - srcTop).coerceIn(0, tileSizePx)
        val c = Canvas(bmp)
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (srcW > 0 && srcH > 0) {
            c.drawBitmap(comp, Rect(srcLeft, srcTop, srcLeft + srcW, srcTop + srcH), Rect(0, 0, srcW, srcH), null)
        }
        tileCache[key] = bmp
        syncMemoryAccounting()
        return bmp
    }

    private fun invalidateTilesAndComposite() {
        compositeDirty = true
        tileCache.values.forEach { recycleOrPoolTile(it) }
        tileCache.clear()
    }

    private fun recycleOrPoolTile(bmp: Bitmap) {
        if (bmp.isRecycled) return
        if (tilePool.size < 8) tilePool.addLast(bmp) else bmp.recycle()
    }

    fun releaseCachesForBackground() {
        compositeBitmap?.let { if (!it.isRecycled) it.recycle() }
        compositeBitmap = null
        compositeDirty = true
        tileCache.values.forEach { if (!it.isRecycled) it.recycle() }
        tileCache.clear()
        while (tilePool.isNotEmpty()) {
            val t = tilePool.pollFirst()
            if (t != null && !t.isRecycled) t.recycle()
        }
        syncMemoryAccounting()
    }

    fun syncMemoryAccounting() {
        memoryManager.layerBytes = layers.sumOf { if (!it.bitmap.isRecycled) it.bitmap.allocationByteCount.toLong() else 0L }
        memoryManager.compositeBytes = compositeBitmap?.let { if (!it.isRecycled) it.allocationByteCount.toLong() else 0L } ?: 0L
        memoryManager.tileCacheBytes = tileCache.values.sumOf { if (!it.isRecycled) it.allocationByteCount.toLong() else 0L } +
            tilePool.sumOf { if (!it.isRecycled) it.allocationByteCount.toLong() else 0L }
        memoryManager.undoResidentBytes = undoStore.residentBytes
        memoryManager.undoDiskBytes = undoStore.diskBytes
    }

    fun updateInverseMatrix() {
        viewportMatrix.invert(inverseMatrix)
    }

    fun screenToCanvas(sx: Float, sy: Float): Pair<Float, Float> {
        updateInverseMatrix()
        val pts = floatArrayOf(sx, sy)
        inverseMatrix.mapPoints(pts)
        return Pair(pts[0], pts[1])
    }

    fun currentZoom(): Float {
        val v = FloatArray(9)
        viewportMatrix.getValues(v)
        return hypot(v[Matrix.MSCALE_X].toDouble(), v[Matrix.MSKEW_Y].toDouble()).toFloat().coerceAtLeast(0.05f)
    }

    fun resetViewport(viewW: Int, viewH: Int, oneToOne: Boolean = false) {
        viewportMatrix.reset()
        if (viewW <= 0 || viewH <= 0) return
        val scale = if (oneToOne) 1f else {
            min(viewW.toFloat() / canvasWidth.toFloat(), viewH.toFloat() / canvasHeight.toFloat()) * 0.92f
        }
        val dx = (viewW - canvasWidth * scale) / 2f
        val dy = (viewH - canvasHeight * scale) / 2f
        viewportMatrix.postScale(scale, scale)
        viewportMatrix.postTranslate(dx, dy)
        updateInverseMatrix()
    }

    fun sampleColorAt(cx: Float, cy: Float): Int? {
        val x = cx.toInt()
        val y = cy.toInt()
        if (x !in 0 until canvasWidth || y !in 0 until canvasHeight) return null
        val c = getCompositeBitmap().getPixel(x, y)
        return if (Color.alpha(c) == 0) backgroundColor else c
    }

    // ---- Stroke lifecycle & Brush Tip Engine rendering ----

    fun beginStroke() {
        val layer = activeLayer
        pendingStrokeBefore?.let { if (!it.isRecycled) it.recycle() }
        pendingStrokeBefore = layer.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        pendingStrokeRect = null
        pendingStrokeLayerId = layer.id
        hasStabPoint = false
    }

    fun drawBrushSegment(
        rawX0: Float, rawY0: Float,
        rawX1: Float, rawY1: Float,
        pressure01: Float,
        speedPxPerMs: Float,
        touchSize01: Float,
        isStrokeStart: Boolean,
        overrideTool: Tool = activeTool
    ) {
        val layer = activeLayer
        val useTip = if (pixelArtMode) {
            activeTip.copy(shape = SketchBrushEngine.StampShape.SQUARE, blurSteps = 0, spacingPct = 10f)
        } else activeTip

        val (x1, y1) = if (!pixelArtMode && hasStabPoint) {
            SketchBrushEngine.stabilizePoint(lastStabX, lastStabY, rawX1, rawY1, useTip.stabilization, useTip.lagCompensation)
        } else Pair(rawX1, rawY1)
        val x0 = if (hasStabPoint) lastStabX else rawX0
        val y0 = if (hasStabPoint) lastStabY else rawY0
        lastStabX = x1; lastStabY = y1; hasStabPoint = true

        val baseDia = if (pixelArtMode) pixelArtBrushSize.coerceAtLeast(1f) else brushSizePx.coerceAtLeast(1f)
        val baseOp = (if (pixelArtMode) pixelArtOpacityPct else brushOpacityPct).coerceIn(1, 100) / 100f
        val samples = SketchBrushEngine.generateSegmentStamps(
            tip = useTip,
            x0 = x0, y0 = y0, x1 = x1, y1 = y1,
            baseDiameter = baseDia,
            baseOpacity01 = baseOp,
            pressure01 = pressure01,
            speedPxPerMs = speedPxPerMs,
            touchSize01 = touchSize01,
            seedStart = strokeSeedCounter,
            isStrokeStart = isStrokeStart
        )
        strokeSeedCounter += samples.size + 1

        val c = Canvas(layer.bitmap)
        val aa = if (pixelArtMode) pixelArtAntiAlias else true
        val paint = Paint(if (aa) Paint.ANTI_ALIAS_FLAG else 0).apply {
            color = if (overrideTool == Tool.ERASER) Color.BLACK else activeColor
            style = Paint.Style.FILL
            xfermode = when (overrideTool) {
                Tool.ERASER -> PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                Tool.RECOLOR -> PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
                else -> when (useTip.blendMode) {
                    SketchBrushEngine.BlendMode.SRC_OVER -> null
                    SketchBrushEngine.BlendMode.DARKEN -> PorterDuffXfermode(PorterDuff.Mode.DARKEN)
                    SketchBrushEngine.BlendMode.LIGHTEN -> PorterDuffXfermode(PorterDuff.Mode.LIGHTEN)
                    SketchBrushEngine.BlendMode.SCREEN -> PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                }
            }
            if (useTip.blurSteps > 0 && overrideTool != Tool.ERASER) {
                maskFilter = BlurMaskFilter((baseDia * 0.14f * useTip.blurSteps).coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
            }
        }

        samples.forEach { s ->
            paint.alpha = (s.opacity01 * 255f).roundToInt().coerceIn(2, 255)
            drawStamp(c, useTip.shape, s, paint)
            val pad = (s.diameter * 0.9f + useTip.blurSteps * 4f + 4f).toInt()
            val dRect = SketchUndoPolicy.clampRect(
                (s.x - pad).toInt(), (s.y - pad).toInt(),
                (s.x + pad).toInt(), (s.y + pad).toInt(),
                canvasWidth, canvasHeight
            )
            pendingStrokeRect = SketchUndoPolicy.unionRects(pendingStrokeRect, dRect)
        }
        invalidateTilesAndComposite()
    }

    private fun drawStamp(canvas: Canvas, shape: SketchBrushEngine.StampShape, s: SketchBrushEngine.StampSample, paint: Paint) {
        val r = (s.diameter / 2f).coerceAtLeast(0.5f)
        canvas.save()
        canvas.translate(s.x, s.y)
        canvas.rotate(s.angleDeg)
        when (shape) {
            SketchBrushEngine.StampShape.CIRCLE,
            SketchBrushEngine.StampShape.SOFT_CIRCLE -> canvas.drawCircle(0f, 0f, r, paint)
            SketchBrushEngine.StampShape.OVAL_CHISEL -> canvas.drawOval(RectF(-r, -r * 0.45f, r, r * 0.45f), paint)
            SketchBrushEngine.StampShape.SQUARE -> canvas.drawRect(-r, -r, r, r, paint)
            SketchBrushEngine.StampShape.CALLIGRAPHY -> canvas.drawRect(-r, -r * 0.24f, r, r * 0.24f, paint)
            SketchBrushEngine.StampShape.DIAMOND -> {
                val p = Path().apply {
                    moveTo(0f, -r); lineTo(r * 0.85f, 0f); lineTo(0f, r); lineTo(-r * 0.85f, 0f); close()
                }
                canvas.drawPath(p, paint)
            }
            SketchBrushEngine.StampShape.TRIANGLE -> {
                val p = Path().apply {
                    moveTo(0f, -r); lineTo(r, r * 0.85f); lineTo(-r, r * 0.85f); close()
                }
                canvas.drawPath(p, paint)
            }
            SketchBrushEngine.StampShape.STAR -> {
                val p = Path()
                for (i in 0 until 10) {
                    val ang = Math.toRadians(i * 36.0 - 90.0)
                    val rad = if (i % 2 == 0) r else r * 0.42f
                    val px = (cos(ang) * rad).toFloat()
                    val py = (sin(ang) * rad).toFloat()
                    if (i == 0) p.moveTo(px, py) else p.lineTo(px, py)
                }
                p.close()
                canvas.drawPath(p, paint)
            }
            SketchBrushEngine.StampShape.SCATTER_DOTS -> {
                val dr = (r * 0.28f).coerceAtLeast(1f)
                canvas.drawCircle(-r * 0.45f, -r * 0.2f, dr, paint)
                canvas.drawCircle(r * 0.38f, -r * 0.35f, dr * 0.85f, paint)
                canvas.drawCircle(r * 0.1f, r * 0.42f, dr * 1.1f, paint)
            }
        }
        canvas.restore()
    }

    fun endStroke(label: String = activeTool.name) {
        val beforeBmp = pendingStrokeBefore
        val rect = pendingStrokeRect
        val layerId = pendingStrokeLayerId
        pendingStrokeBefore = null
        pendingStrokeRect = null
        pendingStrokeLayerId = null
        hasStabPoint = false

        if (beforeBmp != null && rect != null && layerId != null && rect.isValid()) {
            val layer = layers.firstOrNull { it.id == layerId }
            if (layer != null) {
                val len = rect.width * rect.height
                val beforePx = IntArray(len)
                val afterPx = IntArray(len)
                beforeBmp.getPixels(beforePx, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
                layer.bitmap.getPixels(afterPx, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
                undoStore.pushDiff(label, layerId, rect, beforePx, afterPx)
                recordSpeedpaintFrame()
                memoryManager.enforceBudget()
                syncMemoryAccounting()
            }
        }
        beforeBmp?.let { if (!it.isRecycled) it.recycle() }
    }

    fun undo(): Boolean {
        val entry = undoStore.popUndo() ?: return false
        val patch = undoStore.readPatch(entry) ?: return false
        val layer = layers.firstOrNull { it.id == entry.layerId } ?: return false
        layer.bitmap.setPixels(patch.beforePixels, 0, patch.width, entry.rect.left, entry.rect.top, patch.width, patch.height)
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun redo(): Boolean {
        val entry = undoStore.popRedo() ?: return false
        val patch = undoStore.readPatch(entry) ?: return false
        val layer = layers.firstOrNull { it.id == entry.layerId } ?: return false
        layer.bitmap.setPixels(patch.afterPixels, 0, patch.width, entry.rect.left, entry.rect.top, patch.width, patch.height)
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun clearActiveLayer() {
        val fullRect = SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight)
        val before = IntArray(canvasWidth * canvasHeight)
        val after = IntArray(canvasWidth * canvasHeight)
        activeLayer.bitmap.getPixels(before, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
        Canvas(activeLayer.bitmap).drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        undoStore.pushDiff("Clear Layer", activeLayer.id, fullRect, before, after)
        invalidateTilesAndComposite()
        recordSpeedpaintFrame()
        memoryManager.enforceBudget()
        syncMemoryAccounting()
    }

    // ---- Flood Fill, Lasso Fill, Lines, Arrows, Shapes, Blur, Liquify, Mosaic ----

    fun floodFill(cx: Float, cy: Float) {
        val sx = cx.toInt()
        val sy = cy.toInt()
        if (sx !in 0 until canvasWidth || sy !in 0 until canvasHeight) return
        val w = canvasWidth; val h = canvasHeight
        val targetLayer = activeLayer
        val refBmp = if (fillAllLayersOutline) getCompositeBitmap() else targetLayer.bitmap
        val refPx = IntArray(w * h)
        refBmp.getPixels(refPx, 0, w, 0, 0, w, h)
        val dstBefore = IntArray(w * h)
        targetLayer.bitmap.getPixels(dstBefore, 0, w, 0, 0, w, h)
        val dstAfter = dstBefore.copyOf()

        val seedColor = refPx[sy * w + sx]
        val fillColor = activeColor
        if (SketchBrushEngine.colorsWithinTolerance(seedColor, fillColor, 0) && !fillAllLayersOutline) return

        val visited = BooleanArray(w * h)
        val queue = ArrayDeque<Int>()
        queue.add(sy * w + sx)
        visited[sy * w + sx] = true
        var minX = sx; var maxX = sx; var minY = sy; var maxY = sy

        while (queue.isNotEmpty()) {
            val idx = queue.removeFirst()
            val x = idx % w
            val y = idx / w
            dstAfter[idx] = fillColor
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y

            if (x > 0 && !visited[idx - 1] && SketchBrushEngine.colorsWithinTolerance(refPx[idx - 1], seedColor, fillTolerance)) {
                visited[idx - 1] = true; queue.add(idx - 1)
            }
            if (x + 1 < w && !visited[idx + 1] && SketchBrushEngine.colorsWithinTolerance(refPx[idx + 1], seedColor, fillTolerance)) {
                visited[idx + 1] = true; queue.add(idx + 1)
            }
            if (y > 0 && !visited[idx - w] && SketchBrushEngine.colorsWithinTolerance(refPx[idx - w], seedColor, fillTolerance)) {
                visited[idx - w] = true; queue.add(idx - w)
            }
            if (y + 1 < h && !visited[idx + w] && SketchBrushEngine.colorsWithinTolerance(refPx[idx + w], seedColor, fillTolerance)) {
                visited[idx + w] = true; queue.add(idx + w)
            }
        }
        val rw = maxX - minX + 1
        val rh = maxY - minY + 1
        val rect = SketchUndoPolicy.DirtyRect(minX, minY, rw, rh)
        val bPatch = IntArray(rw * rh)
        val aPatch = IntArray(rw * rh)
        for (ry in 0 until rh) {
            System.arraycopy(dstBefore, (minY + ry) * w + minX, bPatch, ry * rw, rw)
            System.arraycopy(dstAfter, (minY + ry) * w + minX, aPatch, ry * rw, rw)
        }
        targetLayer.bitmap.setPixels(dstAfter, 0, w, 0, 0, w, h)
        undoStore.pushDiff("Flood Fill", targetLayer.id, rect, bPatch, aPatch)
        invalidateTilesAndComposite()
        recordSpeedpaintFrame()
        memoryManager.enforceBudget()
        syncMemoryAccounting()
    }

    fun applyLassoFill(points: List<Pair<Float, Float>>, erase: Boolean) {
        if (points.size < 3) return
        beginStroke()
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            points.drop(1).forEach { lineTo(it.first, it.second) }
            close()
        }
        val b = RectF()
        path.computeBounds(b, true)
        val paint = Paint(if (pixelArtMode && !pixelArtAntiAlias) 0 else Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            if (erase) {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            } else {
                color = activeColor
                alpha = (brushOpacityPct * 255 / 100).coerceIn(1, 255)
            }
        }
        Canvas(activeLayer.bitmap).drawPath(path, paint)
        pendingStrokeRect = SketchUndoPolicy.clampRect(b.left.toInt() - 4, b.top.toInt() - 4, b.right.toInt() + 4, b.bottom.toInt() + 4, canvasWidth, canvasHeight)
        invalidateTilesAndComposite()
        endStroke(if (erase) "Lasso Erase" else "Lasso Fill")
    }

    fun commitLine(x0: Float, y0: Float, x1: Float, y1: Float) {
        beginStroke()
        val c = Canvas(activeLayer.bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            strokeWidth = brushSizePx.coerceAtLeast(1f)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            alpha = (brushOpacityPct * 255 / 100).coerceIn(1, 255)
            when (lineStyle) {
                LineStyle.DASHED -> pathEffect = DashPathEffect(floatArrayOf(strokeWidth * 3f, strokeWidth * 2f), 0f)
                LineStyle.DOTTED -> pathEffect = DashPathEffect(floatArrayOf(strokeWidth * 0.6f, strokeWidth * 2.2f), 0f)
                else -> Unit
            }
        }
        if (lineStyle == LineStyle.CIRCLES) {
            val d = hypot(x1 - x0, y1 - y0)
            val step = (brushSizePx * 1.9f).coerceAtLeast(6f)
            val count = (d / step).roundToInt().coerceAtLeast(1)
            paint.style = Paint.Style.FILL
            for (i in 0..count) {
                val t = i.toFloat() / count.toFloat()
                c.drawCircle(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, brushSizePx * 0.55f, paint)
            }
        } else {
            c.drawLine(x0, y0, x1, y1, paint)
            if (lineStyle == LineStyle.DIMENSION) {
                val txt = SketchBrushEngine.formatDimensionPx(x0, y0, x1, y1)
                val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeColor
                    textSize = (brushSizePx * 2.6f).coerceIn(20f, 56f)
                    typeface = Typeface.MONOSPACE
                    textAlign = Paint.Align.CENTER
                }
                c.drawText(txt, (x0 + x1) / 2f, (y0 + y1) / 2f - brushSizePx * 1.2f, tp)
            }
        }
        val pad = (brushSizePx * 2f + 48f).toInt()
        pendingStrokeRect = SketchUndoPolicy.clampRect(
            (min(x0, x1) - pad).toInt(), (min(y0, y1) - pad).toInt(),
            (max(x0, x1) + pad).toInt(), (max(y0, y1) + pad).toInt(),
            canvasWidth, canvasHeight
        )
        invalidateTilesAndComposite()
        endStroke("Line")
    }

    fun commitArrow(x0: Float, y0: Float, x1: Float, y1: Float) {
        val sx = if (arrowReverse) x1 else x0
        val sy = if (arrowReverse) y1 else y0
        val ex = if (arrowReverse) x0 else x1
        val ey = if (arrowReverse) y0 else y1
        beginStroke()
        val c = Canvas(activeLayer.bitmap)
        val sw = brushSizePx.coerceAtLeast(2f)
        val headLen = (sw * 3.8f).coerceAtLeast(16f)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor; strokeWidth = sw; style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = activeColor; style = Paint.Style.FILL }
        c.drawLine(sx, sy, ex, ey, strokePaint)
        fun drawHead(fx: Float, fy: Float, tx: Float, ty: Float) {
            val (p1, p2) = SketchBrushEngine.computeArrowHeadPoints(fx, fy, tx, ty, headLen)
            if (arrowStyle == ArrowStyle.FILLED || arrowStyle == ArrowStyle.DOUBLE_SIDED) {
                val tri = Path().apply { moveTo(tx, ty); lineTo(p1.first, p1.second); lineTo(p2.first, p2.second); close() }
                c.drawPath(tri, fillPaint)
            } else {
                c.drawLine(tx, ty, p1.first, p1.second, strokePaint)
                c.drawLine(tx, ty, p2.first, p2.second, strokePaint)
            }
        }
        drawHead(sx, sy, ex, ey)
        if (arrowStyle == ArrowStyle.DOUBLE_SIDED) drawHead(ex, ey, sx, sy)
        val pad = (headLen + sw + 12f).toInt()
        pendingStrokeRect = SketchUndoPolicy.clampRect(
            (min(x0, x1) - pad).toInt(), (min(y0, y1) - pad).toInt(),
            (max(x0, x1) + pad).toInt(), (max(y0, y1) + pad).toInt(),
            canvasWidth, canvasHeight
        )
        invalidateTilesAndComposite()
        endStroke("Arrow")
    }

    fun commitShape(rect: RectF) {
        beginStroke()
        val c = Canvas(activeLayer.bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            strokeWidth = brushSizePx.coerceAtLeast(2f)
            style = if (shapeFilled) Paint.Style.FILL else Paint.Style.STROKE
            alpha = (brushOpacityPct * 255 / 100).coerceIn(1, 255)
        }
        when (shapeKind) {
            ShapeKind.RECT -> c.drawRect(rect, p)
            ShapeKind.ROUNDED_RECT -> {
                val r = min(rect.width(), rect.height()) * 0.18f
                c.drawRoundRect(rect, r, r, p)
            }
            ShapeKind.OVAL -> c.drawOval(rect, p)
            ShapeKind.TRIANGLE -> {
                val path = Path().apply {
                    moveTo(rect.centerX(), rect.top)
                    lineTo(rect.right, rect.bottom)
                    lineTo(rect.left, rect.bottom)
                    close()
                }
                c.drawPath(path, p)
            }
        }
        val pad = (brushSizePx + 8f).toInt()
        pendingStrokeRect = SketchUndoPolicy.clampRect(
            rect.left.toInt() - pad, rect.top.toInt() - pad,
            rect.right.toInt() + pad, rect.bottom.toInt() + pad,
            canvasWidth, canvasHeight
        )
        invalidateTilesAndComposite()
        endStroke("Shape")
    }

    fun applyLocalEffect(cx: Float, cy: Float, dx: Float, dy: Float) {
        val radius = (brushSizePx * 2.2f).coerceIn(14f, 120f).toInt()
        val rect = SketchUndoPolicy.clampRect(
            cx.toInt() - radius, cy.toInt() - radius,
            cx.toInt() + radius, cy.toInt() + radius,
            canvasWidth, canvasHeight
        ) ?: return
        val w = rect.width; val h = rect.height
        val pixels = IntArray(w * h)
        activeLayer.bitmap.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        val out = pixels.copyOf()

        when (activeTool) {
            Tool.MOSAIC -> {
                val blk = mosaicBlockPx.coerceIn(4, 48)
                var by = 0
                while (by < h) {
                    var bx = 0
                    while (bx < w) {
                        val sx = (bx + blk / 2).coerceAtMost(w - 1)
                        val sy = (by + blk / 2).coerceAtMost(h - 1)
                        val col = pixels[sy * w + sx]
                        for (yy in by until min(h, by + blk)) {
                            for (xx in bx until min(w, bx + blk)) {
                                out[yy * w + xx] = col
                            }
                        }
                        bx += blk
                    }
                    by += blk
                }
            }
            Tool.BLUR -> {
                for (y in 1 until h - 1) {
                    for (x in 1 until w - 1) {
                        var a = 0; var r = 0; var g = 0; var b = 0
                        for (oy in -1..1) {
                            for (ox in -1..1) {
                                val c = pixels[(y + oy) * w + (x + ox)]
                                a += Color.alpha(c); r += Color.red(c); g += Color.green(c); b += Color.blue(c)
                            }
                        }
                        out[y * w + x] = Color.argb(a / 9, r / 9, g / 9, b / 9)
                    }
                }
            }
            Tool.LIQUIFY -> {
                val shiftX = (dx * effectStrength).coerceIn(-radius * 0.4f, radius * 0.4f)
                val shiftY = (dy * effectStrength).coerceIn(-radius * 0.4f, radius * 0.4f)
                val crx = w / 2f; val cry = h / 2f; val maxR = max(crx, cry).coerceAtLeast(1f)
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val dist = hypot(x - crx, y - cry)
                        if (dist < maxR) {
                            val falloff = 1f - dist / maxR
                            val sx = (x - shiftX * falloff).toInt().coerceIn(0, w - 1)
                            val sy = (y - shiftY * falloff).toInt().coerceIn(0, h - 1)
                            out[y * w + x] = pixels[sy * w + sx]
                        }
                    }
                }
            }
            else -> return
        }
        activeLayer.bitmap.setPixels(out, 0, w, rect.left, rect.top, w, h)
        pendingStrokeRect = SketchUndoPolicy.unionRects(pendingStrokeRect, rect)
        invalidateTilesAndComposite()
    }

    // ---- Selection operations ----

    fun captureSelection(bounds: RectF, path: Path? = null) {
        commitSelection()
        val rect = SketchUndoPolicy.clampRect(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt(), canvasWidth, canvasHeight) ?: return
        val out = Bitmap.createBitmap(rect.width, rect.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.save()
        c.translate(-rect.left.toFloat(), -rect.top.toFloat())
        if (path != null) c.clipPath(path)
        c.drawBitmap(activeLayer.bitmap, 0f, 0f, null)
        c.restore()

        // Clear captured area from active layer
        beginStroke()
        val lc = Canvas(activeLayer.bitmap)
        val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        if (path != null) lc.drawPath(path, clear) else lc.drawRect(RectF(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat()), clear)
        pendingStrokeRect = rect
        endStroke("Cut Selection")

        selection = SelectionBuffer(out, RectF(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat()))
        invalidateTilesAndComposite()
    }

    fun copySelectionInPlace() {
        val sel = selection ?: return
        val copy = sel.bitmap.copy(Bitmap.Config.ARGB_8888, true)
        commitSelection()
        selection = SelectionBuffer(copy, RectF(sel.bounds), sel.translateX + 24f, sel.translateY + 24f, sel.scale, sel.rotationDeg)
    }

    fun flipSelection(horizontal: Boolean) {
        val sel = selection ?: return
        val m = Matrix().apply { if (horizontal) postScale(-1f, 1f) else postScale(1f, -1f) }
        val flipped = Bitmap.createBitmap(sel.bitmap, 0, 0, sel.bitmap.width, sel.bitmap.height, m, true)
        if (flipped !== sel.bitmap) sel.bitmap.recycle()
        selection = sel.copy(bitmap = flipped)
    }

    fun removeSelectionBackground(tolerance: Int = 34) {
        val sel = selection ?: return
        val w = sel.bitmap.width; val h = sel.bitmap.height
        val px = IntArray(w * h)
        sel.bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val corner = px[0]
        for (i in px.indices) {
            if (SketchBrushEngine.colorsWithinTolerance(px[i], corner, tolerance)) px[i] = Color.TRANSPARENT
        }
        sel.bitmap.setPixels(px, 0, w, 0, 0, w, h)
    }

    fun binarizeSelection(threshold: Int = 128) {
        val sel = selection ?: return
        val w = sel.bitmap.width; val h = sel.bitmap.height
        val px = IntArray(w * h)
        sel.bitmap.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val a = Color.alpha(px[i])
            if (a < 20) continue
            val lum = (Color.red(px[i]) * 299 + Color.green(px[i]) * 587 + Color.blue(px[i]) * 114) / 1000
            px[i] = if (lum >= threshold) Color.WHITE else Color.BLACK
        }
        sel.bitmap.setPixels(px, 0, w, 0, 0, w, h)
    }

    fun commitSelection() {
        val sel = selection ?: return
        selection = null
        beginStroke()
        val c = Canvas(activeLayer.bitmap)
        c.save()
        c.translate(sel.bounds.centerX() + sel.translateX, sel.bounds.centerY() + sel.translateY)
        c.rotate(sel.rotationDeg)
        c.scale(sel.scale, sel.scale)
        c.drawBitmap(sel.bitmap, -sel.bitmap.width / 2f, -sel.bitmap.height / 2f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        c.restore()
        pendingStrokeRect = SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight)
        sel.bitmap.recycle()
        invalidateTilesAndComposite()
        endStroke("Combine Selection")
    }

    fun discardSelection() {
        selection?.bitmap?.recycle()
        selection = null
        polyLassoPoints.clear()
    }

    // ---- Text & Image insertion ----

    fun drawTextAt(text: String, cx: Float, cy: Float) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        lastText = clean
        textHistory.remove(clean)
        textHistory.add(0, clean)
        if (textHistory.size > 12) textHistory.removeAt(textHistory.lastIndex)

        beginStroke()
        val c = Canvas(activeLayer.bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            textSize = textSizePx.coerceIn(12f, 260f)
            typeface = activeTypeface
            textAlign = this@SketchEngine.textAlign
            style = Paint.Style.FILL
        }
        val tw = p.measureText(clean)
        val fm = p.fontMetrics
        val th = fm.descent - fm.ascent
        if (Color.alpha(textFrameColor) > 0) {
            val left = when (textAlign) {
                Paint.Align.LEFT -> cx
                Paint.Align.RIGHT -> cx - tw
                else -> cx - tw / 2f
            }
            val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = textFrameColor; style = Paint.Style.FILL }
            c.drawRoundRect(
                RectF(left - textFramePaddingPx, cy + fm.ascent - textFramePaddingPx, left + tw + textFramePaddingPx, cy + fm.descent + textFramePaddingPx),
                12f, 12f, fp
            )
        }
        if (textOutline) {
            val op = Paint(p).apply {
                style = Paint.Style.STROKE
                strokeWidth = (textSizePx * 0.10f).coerceAtLeast(3f)
                color = if (Color.red(activeColor) + Color.green(activeColor) + Color.blue(activeColor) > 380) Color.BLACK else Color.WHITE
            }
            c.drawText(clean, cx, cy, op)
        }
        c.drawText(clean, cx, cy, p)
        pendingStrokeRect = SketchUndoPolicy.clampRect((cx - tw - 48f).toInt(), (cy - th - 48f).toInt(), (cx + tw + 48f).toInt(), (cy + th + 48f).toInt(), canvasWidth, canvasHeight)
        invalidateTilesAndComposite()
        endStroke("Text")
    }

    fun insertImageFromUri(context: Context, uri: Uri, cropToFill: Boolean, roundedCorners: Boolean, removeBg: Boolean): Boolean {
        return runCatching {
            val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return false
            val rotated = applyExifOrientation(context, uri, raw)
            if (rotated !== raw) raw.recycle()

            val scale = if (cropToFill) {
                max(canvasWidth.toFloat() / rotated.width, canvasHeight.toFloat() / rotated.height)
            } else {
                min(canvasWidth.toFloat() / rotated.width, canvasHeight.toFloat() / rotated.height)
            }
            val dw = (rotated.width * scale).roundToInt().coerceAtLeast(8)
            val dh = (rotated.height * scale).roundToInt().coerceAtLeast(8)
            val scaled = Bitmap.createScaledBitmap(rotated, dw, dh, true)
            if (scaled !== rotated) rotated.recycle()

            val mutable = scaled.copy(Bitmap.Config.ARGB_8888, true)
            if (mutable !== scaled) scaled.recycle()

            if (removeBg) {
                val px = IntArray(mutable.width * mutable.height)
                mutable.getPixels(px, 0, mutable.width, 0, 0, mutable.width, mutable.height)
                val bg = px[0]
                for (i in px.indices) if (SketchBrushEngine.colorsWithinTolerance(px[i], bg, 32)) px[i] = Color.TRANSPARENT
                mutable.setPixels(px, 0, mutable.width, 0, 0, mutable.width, mutable.height)
            }

            beginStroke()
            val c = Canvas(activeLayer.bitmap)
            val dx = (canvasWidth - mutable.width) / 2f
            val dy = (canvasHeight - mutable.height) / 2f
            if (roundedCorners) {
                val clip = Path().apply {
                    addRoundRect(RectF(dx, dy, dx + mutable.width, dy + mutable.height), 48f, 48f, Path.Direction.CW)
                }
                c.save(); c.clipPath(clip); c.drawBitmap(mutable, dx, dy, null); c.restore()
            } else {
                c.drawBitmap(mutable, dx, dy, null)
            }
            mutable.recycle()
            pendingStrokeRect = SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight)
            invalidateTilesAndComposite()
            endStroke("Insert Image")
            true
        }.getOrDefault(false)
    }

    private fun applyExifOrientation(context: Context, uri: Uri, bmp: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            else -> return bmp
        }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    // ---- Layer manager ----

    fun addLayer(name: String = "Layer ${layers.size + 1}"): Boolean {
        if (layers.size >= 16) return false
        val snap = memoryManager.snapshot()
        if (!SketchMemoryBudget.canAllocateCanvas(canvasWidth, canvasHeight, layers.size + 1, snap.heapFreeBytes + memoryManager.compositeBytes)) {
            return false
        }
        layers.add(createBlankLayer(name))
        activeLayerIndex = layers.lastIndex
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun selectLayer(index: Int) {
        if (index in layers.indices) activeLayerIndex = index
    }

    fun deleteLayer(index: Int): Boolean {
        if (layers.size <= 1 || index !in layers.indices) return false
        val removed = layers.removeAt(index)
        if (!removed.bitmap.isRecycled) removed.bitmap.recycle()
        activeLayerIndex = activeLayerIndex.coerceIn(0, layers.lastIndex)
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun duplicateLayer(index: Int): Boolean {
        if (index !in layers.indices || layers.size >= 16) return false
        val src = layers[index]
        val copy = src.bitmap.copy(Bitmap.Config.ARGB_8888, true)
        layers.add(index + 1, Layer(name = "${src.name} Copy", bitmap = copy, opacity = src.opacity, visible = src.visible))
        activeLayerIndex = index + 1
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun renameLayer(index: Int, newName: String) {
        if (index !in layers.indices) return
        val clean = newName.trim().take(36)
        if (clean.isNotEmpty()) layers[index].name = clean
    }

    fun setLayerOpacity(index: Int, opacity: Int) {
        if (index !in layers.indices) return
        layers[index].opacity = opacity.coerceIn(0, 255)
        invalidateTilesAndComposite()
    }

    fun toggleLayerVisibility(index: Int) {
        if (index !in layers.indices) return
        layers[index].visible = !layers[index].visible
        invalidateTilesAndComposite()
    }

    fun moveLayer(index: Int, delta: Int) {
        val target = (index + delta).coerceIn(0, layers.lastIndex)
        if (target == index || index !in layers.indices) return
        val item = layers.removeAt(index)
        layers.add(target, item)
        activeLayerIndex = target
        invalidateTilesAndComposite()
    }

    fun mergeDown(index: Int): Boolean {
        if (index <= 0 || index !in layers.indices) return false
        val top = layers[index]
        val bottom = layers[index - 1]
        val c = Canvas(bottom.bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = top.opacity.coerceIn(0, 255) }
        if (top.visible) c.drawBitmap(top.bitmap, 0f, 0f, p)
        layers.removeAt(index)
        if (!top.bitmap.isRecycled) top.bitmap.recycle()
        activeLayerIndex = index - 1
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun flipLayer(index: Int, horizontal: Boolean) {
        if (index !in layers.indices) return
        val layer = layers[index]
        val m = Matrix().apply { if (horizontal) postScale(-1f, 1f) else postScale(1f, -1f) }
        val flipped = Bitmap.createBitmap(layer.bitmap, 0, 0, layer.bitmap.width, layer.bitmap.height, m, true)
        if (flipped !== layer.bitmap) {
            layer.bitmap.recycle()
            layer.bitmap = flipped
        }
        invalidateTilesAndComposite()
    }

    fun applyLayerColorFilter(index: Int, invert: Boolean = false, brightnessDelta: Float = 0f, hueDeg: Float = 0f) {
        if (index !in layers.indices) return
        val layer = layers[index]
        val cm = ColorMatrix()
        if (invert) {
            cm.postConcat(ColorMatrix(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                 0f,-1f, 0f, 0f, 255f,
                 0f, 0f,-1f, 0f, 255f,
                 0f, 0f, 0f, 1f, 0f
            )))
        }
        if (brightnessDelta != 0f) {
            cm.postConcat(ColorMatrix(floatArrayOf(
                1f, 0f, 0f, 0f, brightnessDelta,
                0f, 1f, 0f, 0f, brightnessDelta,
                0f, 0f, 1f, 0f, brightnessDelta,
                0f, 0f, 0f, 1f, 0f
            )))
        }
        if (hueDeg != 0f) {
            val rad = Math.toRadians(hueDeg.toDouble())
            val cosV = cos(rad).toFloat()
            val sinV = sin(rad).toFloat()
            val lr = 0.213f; val lg = 0.715f; val lb = 0.072f
            cm.postConcat(ColorMatrix(floatArrayOf(
                lr + cosV * (1 - lr) + sinV * (-lr), lg + cosV * (-lg) + sinV * (-lg), lb + cosV * (-lb) + sinV * (1 - lb), 0f, 0f,
                lr + cosV * (-lr) + sinV * 0.143f, lg + cosV * (1 - lg) + sinV * 0.140f, lb + cosV * (-lb) + sinV * (-0.283f), 0f, 0f,
                lr + cosV * (-lr) + sinV * (-(1 - lr)), lg + cosV * (-lg) + sinV * lg, lb + cosV * (1 - lb) + sinV * lb, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )))
        }
        val out = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(layer.bitmap, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(cm) })
        layer.bitmap.recycle()
        layer.bitmap = out
        invalidateTilesAndComposite()
    }

    // ---- Canvas Resize ----

    fun resizeCanvas(
        reqW: Int,
        reqH: Int,
        anchor: SketchBrushEngine.Anchor,
        lockAspect: Boolean,
        scaleContent: Boolean,
        smoothing: Boolean
    ): SketchBrushEngine.ResizePlacement {
        val placement = SketchBrushEngine.computeResizePlacement(canvasWidth, canvasHeight, reqW, reqH, anchor, lockAspect, scaleContent)
        discardSelection()
        undoStore.clearAll()
        layers.forEach { layer ->
            val next = if (scaleContent) {
                Bitmap.createScaledBitmap(layer.bitmap, placement.newWidth, placement.newHeight, smoothing)
            } else {
                Bitmap.createBitmap(placement.newWidth, placement.newHeight, Bitmap.Config.ARGB_8888).also { dst ->
                    Canvas(dst).drawBitmap(layer.bitmap, placement.offsetX.toFloat(), placement.offsetY.toFloat(), null)
                }
            }
            if (next !== layer.bitmap) {
                layer.bitmap.recycle()
                layer.bitmap = next
            }
        }
        canvasWidth = placement.newWidth
        canvasHeight = placement.newHeight
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return placement
    }

    // ---- Project Bundle Interop ----

    fun exportProjectBundle(id: String, name: String): SketchStorage.ProjectBundle {
        val snaps = layers.map { l ->
            val bos = ByteArrayOutputStream()
            l.bitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)
            SketchStorage.LayerSnapshot(l.id, l.name, l.opacity, l.visible, bos.toByteArray())
        }
        return SketchStorage.ProjectBundle(id, name, canvasWidth, canvasHeight, backgroundColor, backgroundOpacity, snaps)
    }

    fun loadProjectBundle(bundle: SketchStorage.ProjectBundle, historyFile: File? = null) {
        discardSelection()
        releaseCachesForBackground()
        layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
        layers.clear()
        canvasWidth = bundle.width.coerceIn(8, 4096)
        canvasHeight = bundle.height.coerceIn(8, 4096)
        backgroundColor = bundle.backgroundColor
        backgroundOpacity = bundle.backgroundOpacity.coerceIn(0, 255)
        bundle.layers.forEach { snap ->
            val decoded = BitmapFactory.decodeByteArray(snap.pngBytes, 0, snap.pngBytes.size)
            val bmp = if (decoded != null) {
                val mut = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
                Canvas(mut).drawBitmap(decoded, 0f, 0f, null)
                decoded.recycle()
                mut
            } else {
                Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
            }
            layers.add(Layer(snap.id, snap.name, bmp, snap.opacity, snap.visible))
        }
        if (layers.isEmpty()) layers.add(createBlankLayer("Layer 1"))
        activeLayerIndex = layers.lastIndex
        undoStore.clearAll()
        if (historyFile != null && historyFile.exists()) {
            undoStore.loadHistoryFromFile(historyFile)
        }
        invalidateTilesAndComposite()
        syncMemoryAccounting()
    }

    // ---- Speedpaint snapshot buffer ----

    fun recordSpeedpaintFrame() {
        if (speedpaintFrames.size >= maxSpeedpaintFrames) {
            speedpaintFrames.removeAt(0)
        }
        runCatching {
            val comp = renderFlattenedWithBackground()
            val maxDim = 480
            val s = min(maxDim.toFloat() / comp.width, maxDim.toFloat() / comp.height).coerceAtMost(1f)
            val tw = (comp.width * s).roundToInt().coerceAtLeast(64)
            val th = (comp.height * s).roundToInt().coerceAtLeast(64)
            val thumb = Bitmap.createScaledBitmap(comp, tw, th, true)
            val bos = ByteArrayOutputStream()
            thumb.compress(Bitmap.CompressFormat.JPEG, 72, bos)
            thumb.recycle()
            comp.recycle()
            speedpaintFrames.add(SpeedpaintFrame(tw, th, bos.toByteArray()))
        }
    }

    fun getSpeedpaintFrameCount(): Int = speedpaintFrames.size

    fun decodeSpeedpaintFrame(index: Int): Bitmap? {
        val f = speedpaintFrames.getOrNull(index) ?: return null
        return BitmapFactory.decodeByteArray(f.jpegBytes, 0, f.jpegBytes.size)
    }

    fun clearSpeedpaintFrames() {
        speedpaintFrames.clear()
    }

    fun dispose() {
        discardSelection()
        pendingStrokeBefore?.let { if (!it.isRecycled) it.recycle() }
        pendingStrokeBefore = null
        releaseCachesForBackground()
        layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
        layers.clear()
        undoStore.clearAll()
        speedpaintFrames.clear()
        memoryManager.clearCallbacks()
        syncMemoryAccounting()
    }
}
