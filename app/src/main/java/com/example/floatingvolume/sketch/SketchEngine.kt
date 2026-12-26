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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ExecutorService
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Core document & raster drawing engine for Ferrite Sketch.
 * Features:
 * - Layer blend modes, alpha lock, layer lock, & undoable layer ops
 * - Lazy dirty-tile undo backup & dirty-tile cache invalidation (zero per-move allocs)
 * - Symmetry drawing (Off / Mirror X / Mirror Y / Quad)
 * - Background-offloaded scanline flood fill & speedpaint JPEG disk spill
 * - Optional non-exported Reference Image overlay & live interactive Text/Image transform staging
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
        MOSAIC,
        BEZIER,
        GRADIENT,
        SMUDGE,
        CLONE,
        MAGIC_WAND
    }

    enum class GridMode { OFF, CELLS, CROSSES, DOTS, HEX, LINES }
    enum class LineStyle { SOLID, DASHED, DOTTED, CIRCLES, DIMENSION }
    enum class ArrowStyle { SIMPLE, FILLED, DOUBLE_SIDED }
    enum class ShapeKind { RECT, ROUNDED_RECT, OVAL, TRIANGLE, POLYGON, STAR, SPEECH_BUBBLE, ARC }
    enum class SelectionMode { RECT, ELLIPSE, FREEHAND, POLY_LASSO, MAGIC_WAND }

    enum class LayerBlendMode(val label: String) {
        NORMAL("Normal"),
        MULTIPLY("Multiply"),
        SCREEN("Screen"),
        OVERLAY("Overlay"),
        DARKEN("Darken"),
        LIGHTEN("Lighten"),
        ADD("Add");

        fun porterDuffMode(): PorterDuff.Mode = when (this) {
            NORMAL -> PorterDuff.Mode.SRC_OVER
            MULTIPLY -> PorterDuff.Mode.MULTIPLY
            SCREEN -> PorterDuff.Mode.SCREEN
            OVERLAY -> PorterDuff.Mode.OVERLAY
            DARKEN -> PorterDuff.Mode.DARKEN
            LIGHTEN -> PorterDuff.Mode.LIGHTEN
            ADD -> PorterDuff.Mode.ADD
        }
    }

    class Layer(
        val id: String = UUID.randomUUID().toString(),
        var name: String,
        var bitmap: Bitmap,
        var opacity: Int = 255,
        var visible: Boolean = true,
        var blendMode: LayerBlendMode = LayerBlendMode.NORMAL,
        var alphaLock: Boolean = false,
        var locked: Boolean = false,
        var clippedToBelow: Boolean = false,
        var groupId: String? = null,
        var hasMask: Boolean = false
    )

    data class SelectionBuffer(
        val bitmap: Bitmap,
        val bounds: RectF,
        var translateX: Float = 0f,
        var translateY: Float = 0f,
        var scale: Float = 1f,
        var rotationDeg: Float = 0f
    )

    data class ReferenceOverlay(
        var bitmap: Bitmap,
        var centerX: Float,
        var centerY: Float,
        var scale: Float = 1f,
        var alphaPct: Int = 55,
        var visible: Boolean = true
    )

    data class PendingTextOverlay(
        var text: String,
        var centerX: Float,
        var centerY: Float,
        var scale: Float = 1f,
        var rotationDeg: Float = 0f
    )

    data class PendingImageOverlay(
        var bitmap: Bitmap,
        var centerX: Float,
        var centerY: Float,
        var scale: Float = 1f,
        var rotationDeg: Float = 0f,
        var roundedCorners: Boolean = false,
        var alphaPct: Int = 100
    )

    data class PreparedFillJob(
        val layerId: String,
        val seedX: Int,
        val seedY: Int,
        val fillColor: Int,
        val tolerance: Int,
        val refPx: IntArray,
        val dstBefore: IntArray,
        val w: Int,
        val h: Int
    )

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
    var symmetryMode: SketchBrushEngine.SymmetryMode = SketchBrushEngine.SymmetryMode.OFF
    var perspectiveMode: SketchBrushEngine.PerspectiveMode = SketchBrushEngine.PerspectiveMode.OFF
    var perspectiveSnapEnabled: Boolean = false
    var vp1X: Float = initialWidth * 0.25f
    var vp1Y: Float = initialHeight * 0.45f
    var vp2X: Float = initialWidth * 0.78f
    var vp2Y: Float = initialHeight * 0.45f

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

    // Active transform overlays
    var selection: SelectionBuffer? = null
        private set
    val polyLassoPoints: MutableList<Pair<Float, Float>> = mutableListOf()
    var pendingText: PendingTextOverlay? = null
    var pendingImage: PendingImageOverlay? = null
    var referenceOverlay: ReferenceOverlay? = null

    // Viewport matrix (single source of truth)
    val viewportMatrix: Matrix = Matrix()
    val inverseMatrix: Matrix = Matrix()
    var rotationLocked: Boolean = false

    // Optional background worker for speedpaint spill & budget enforcement
    var backgroundExecutor: ExecutorService? = null
    var onLayerLockedWarning: (() -> Unit)? = null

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

    // Reusable stroke/composite drawing objects (zero per-move heap allocations)
    private val compositePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stampPath = Path()
    private val stampRect = RectF()
    private val stampCanvas = Canvas()
    private val xferClear = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    private val xferSrcAtop = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    private val xferDarken = PorterDuffXfermode(PorterDuff.Mode.DARKEN)
    private val xferLighten = PorterDuffXfermode(PorterDuff.Mode.LIGHTEN)
    private val xferScreen = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    private val blendModeXferCache = HashMap<LayerBlendMode, PorterDuffXfermode>(8)
    private val blurFilterCache = object : LinkedHashMap<Int, BlurMaskFilter>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, BlurMaskFilter>?): Boolean = size > 12
    }

    // Disk-spilled speedpaint frames (zero JPEG heap accumulation)
    private val speedpaintDir = File(cacheRootDir, "ferrite_sketch_sp_" + UUID.randomUUID().toString().take(8)).apply {
        mkdirs()
    }
    private val speedpaintFiles = java.util.Collections.synchronizedList(mutableListOf<File>())
    private var speedpaintSeq = 0
    private val maxSpeedpaintFrames = 240

    // Lazy dirty-tile backup for current stroke (replaces full-bitmap copy on beginStroke)
    private val backedUpTiles = HashMap<Long, Bitmap>()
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

    private fun tileKey(tx: Int, ty: Int): Long =
        (tx.toLong() shl 32) or (ty.toLong() and 0xFFFFFFFFL)

    private fun xferForBlend(mode: LayerBlendMode): PorterDuffXfermode? {
        if (mode == LayerBlendMode.NORMAL) return null
        return blendModeXferCache.getOrPut(mode) { PorterDuffXfermode(mode.porterDuffMode()) }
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
            stampCanvas.setBitmap(comp)
            stampCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            compositePaint.isFilterBitmap = !(pixelArtMode && !pixelArtAntiAlias)
            for (i in layers.indices) {
                val layer = layers[i]
                if (layer.visible && !layer.bitmap.isRecycled) {
                    compositePaint.alpha = layer.opacity.coerceIn(0, 255)
                    compositePaint.xfermode = xferForBlend(layer.blendMode)
                    stampCanvas.drawBitmap(layer.bitmap, 0f, 0f, compositePaint)
                }
            }
            compositePaint.xfermode = null
            compositePaint.alpha = 255
            compositeDirty = false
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

    fun renderThumbnailJpeg(maxEdge: Int = 256): ByteArray? {
        return runCatching {
            val comp = renderFlattenedWithBackground()
            val scale = min(maxEdge.toFloat() / comp.width, maxEdge.toFloat() / comp.height).coerceAtMost(1f)
            val tw = (comp.width * scale).roundToInt().coerceAtLeast(32)
            val th = (comp.height * scale).roundToInt().coerceAtLeast(32)
            val thumb = Bitmap.createScaledBitmap(comp, tw, th, true)
            if (thumb !== comp) comp.recycle()
            val bos = ByteArrayOutputStream()
            thumb.compress(Bitmap.CompressFormat.JPEG, 78, bos)
            thumb.recycle()
            bos.toByteArray()
        }.getOrNull()
    }

    fun renderLayerThumbnail(layerIndex: Int, sizePx: Int = 96): Bitmap? {
        val layer = layers.getOrNull(layerIndex) ?: return null
        if (layer.bitmap.isRecycled) return null
        return runCatching {
            val scale = min(sizePx.toFloat() / canvasWidth, sizePx.toFloat() / canvasHeight).coerceAtMost(1f)
            val tw = (canvasWidth * scale).roundToInt().coerceAtLeast(16)
            val th = (canvasHeight * scale).roundToInt().coerceAtLeast(16)
            Bitmap.createScaledBitmap(layer.bitmap, tw, th, true)
        }.getOrNull()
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
        return bmp
    }

    fun invalidateDirtyTiles(rect: SketchUndoPolicy.DirtyRect?) {
        compositeDirty = true
        if (rect == null) {
            invalidateTilesAndComposite()
            return
        }
        val minTx = (rect.left / tileSizePx).coerceAtLeast(0)
        val maxTx = ((rect.right - 1).coerceAtLeast(rect.left) / tileSizePx).coerceAtLeast(0)
        val minTy = (rect.top / tileSizePx).coerceAtLeast(0)
        val maxTy = ((rect.bottom - 1).coerceAtLeast(rect.top) / tileSizePx).coerceAtLeast(0)
        for (ty in minTy..maxTy) {
            for (tx in minTx..maxTx) {
                val key = "$tx:$ty:$canvasWidth:$canvasHeight"
                tileCache.remove(key)?.let { recycleOrPoolTile(it) }
            }
        }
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
        val ref = referenceOverlay
        val c = getCompositeBitmap().getPixel(x, y)
        if (Color.alpha(c) == 0 && ref != null && ref.visible && !ref.bitmap.isRecycled) {
            val rx = ((x - ref.centerX) / ref.scale + ref.bitmap.width / 2f).roundToInt()
            val ry = ((y - ref.centerY) / ref.scale + ref.bitmap.height / 2f).roundToInt()
            if (rx in 0 until ref.bitmap.width && ry in 0 until ref.bitmap.height) {
                val rc = ref.bitmap.getPixel(rx, ry)
                if (Color.alpha(rc) > 20) return rc
            }
        }
        return if (Color.alpha(c) == 0) backgroundColor else c
    }

    private fun checkActiveLayerEditable(): Boolean {
        if (activeLayer.locked) {
            onLayerLockedWarning?.invoke()
            return false
        }
        return true
    }

    // ---- Lazy dirty-tile stroke backup & Brush Tip Engine rendering ----

    private fun clearBackedUpTiles() {
        backedUpTiles.values.forEach { if (!it.isRecycled) it.recycle() }
        backedUpTiles.clear()
    }

    private fun ensureTilesBackedUp(rect: SketchUndoPolicy.DirtyRect, layer: Layer) {
        val minTx = (rect.left / tileSizePx).coerceAtLeast(0)
        val maxTx = ((rect.right - 1).coerceAtLeast(rect.left) / tileSizePx).coerceAtLeast(0)
        val minTy = (rect.top / tileSizePx).coerceAtLeast(0)
        val maxTy = ((rect.bottom - 1).coerceAtLeast(rect.top) / tileSizePx).coerceAtLeast(0)
        for (ty in minTy..maxTy) {
            for (tx in minTx..maxTx) {
                val key = tileKey(tx, ty)
                if (backedUpTiles.containsKey(key)) continue
                val sx = tx * tileSizePx
                val sy = ty * tileSizePx
                val tw = (canvasWidth - sx).coerceIn(1, tileSizePx)
                val th = (canvasHeight - sy).coerceIn(1, tileSizePx)
                val tileBmp = Bitmap.createBitmap(layer.bitmap, sx, sy, tw, th)
                backedUpTiles[key] = tileBmp
            }
        }
    }

    fun beginStroke() {
        clearBackedUpTiles()
        pendingStrokeRect = null
        pendingStrokeLayerId = activeLayer.id
        hasStabPoint = false
    }

    private fun blurFilterForRadius(radiusPx: Float): BlurMaskFilter? {
        val r = radiusPx.coerceAtLeast(1f)
        val key = (r * 2f).roundToInt()
        return blurFilterCache.getOrPut(key) {
            BlurMaskFilter(r, BlurMaskFilter.Blur.NORMAL)
        }
    }

    fun drawBrushSegment(
        rawX0: Float, rawY0: Float,
        rawX1: Float, rawY1: Float,
        pressure01: Float,
        speedPxPerMs: Float,
        touchSize01: Float,
        isStrokeStart: Boolean,
        overrideTool: Tool = activeTool,
        tiltRad: Float = 0f,
        orientationRad: Float = 0f
    ) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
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

        stampCanvas.setBitmap(layer.bitmap)
        val aa = if (pixelArtMode) pixelArtAntiAlias else true
        strokePaint.isAntiAlias = aa
        strokePaint.color = if (overrideTool == Tool.ERASER) Color.BLACK else activeColor
        strokePaint.style = Paint.Style.FILL
        strokePaint.xfermode = when {
            overrideTool == Tool.ERASER -> xferClear
            layer.alphaLock || overrideTool == Tool.RECOLOR -> xferSrcAtop
            else -> when (useTip.blendMode) {
                SketchBrushEngine.BlendMode.SRC_OVER -> null
                SketchBrushEngine.BlendMode.DARKEN -> xferDarken
                SketchBrushEngine.BlendMode.LIGHTEN -> xferLighten
                SketchBrushEngine.BlendMode.SCREEN -> xferScreen
            }
        }
        strokePaint.maskFilter = if (useTip.blurSteps > 0 && overrideTool != Tool.ERASER) {
            blurFilterForRadius((baseDia * 0.14f * useTip.blurSteps).coerceAtLeast(1f))
        } else null

        var strokeDirty: SketchUndoPolicy.DirtyRect? = null
        val sym = symmetryMode
        for (i in samples.indices) {
            val s = samples[i]
            strokePaint.alpha = (s.opacity01 * 255f).roundToInt().coerceIn(2, 255)
            val pad = (s.diameter * 0.9f + useTip.blurSteps * 4f + 4f).toInt()
            val effectiveAngle = if (tiltRad > 0.08f && (useTip.shape == SketchBrushEngine.StampShape.CALLIGRAPHY || useTip.shape == SketchBrushEngine.StampShape.OVAL_CHISEL)) {
                SketchBrushEngine.computeTiltBrushAngle(s.angleDeg, tiltRad, orientationRad)
            } else s.angleDeg
            if (sym == SketchBrushEngine.SymmetryMode.OFF) {
                val dRect = SketchUndoPolicy.clampRect(
                    (s.x - pad).toInt(), (s.y - pad).toInt(),
                    (s.x + pad).toInt(), (s.y + pad).toInt(),
                    canvasWidth, canvasHeight
                )
                if (dRect != null) {
                    ensureTilesBackedUp(dRect, layer)
                    strokeDirty = SketchUndoPolicy.unionRects(strokeDirty, dRect)
                }
                drawStamp(stampCanvas, useTip.shape, s.x, s.y, s.diameter, effectiveAngle, strokePaint)
            } else {
                val pts = SketchBrushEngine.mirrorPoints(s.x, s.y, canvasWidth, canvasHeight, sym)
                for (pIdx in pts.indices) {
                    val mx = pts[pIdx].first
                    val my = pts[pIdx].second
                    val flippedAngle = when {
                        pIdx == 1 && (sym == SketchBrushEngine.SymmetryMode.MIRROR_X || sym == SketchBrushEngine.SymmetryMode.QUAD) -> -effectiveAngle
                        pIdx == 2 && sym == SketchBrushEngine.SymmetryMode.MIRROR_Y -> -effectiveAngle
                        pIdx == 2 && sym == SketchBrushEngine.SymmetryMode.QUAD -> 180f - effectiveAngle
                        pIdx == 3 -> 180f + effectiveAngle
                        else -> effectiveAngle
                    }
                    val dRect = SketchUndoPolicy.clampRect(
                        (mx - pad).toInt(), (my - pad).toInt(),
                        (mx + pad).toInt(), (my + pad).toInt(),
                        canvasWidth, canvasHeight
                    )
                    if (dRect != null) {
                        ensureTilesBackedUp(dRect, layer)
                        strokeDirty = SketchUndoPolicy.unionRects(strokeDirty, dRect)
                    }
                    drawStamp(stampCanvas, useTip.shape, mx, my, s.diameter, flippedAngle, strokePaint)
                }
            }
        }
        pendingStrokeRect = SketchUndoPolicy.unionRects(pendingStrokeRect, strokeDirty)
        invalidateDirtyTiles(strokeDirty)
    }

    private fun drawStamp(
        canvas: Canvas,
        shape: SketchBrushEngine.StampShape,
        x: Float,
        y: Float,
        diameter: Float,
        angleDeg: Float,
        paint: Paint
    ) {
        val r = (diameter / 2f).coerceAtLeast(0.5f)
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(angleDeg)
        when (shape) {
            SketchBrushEngine.StampShape.CIRCLE,
            SketchBrushEngine.StampShape.SOFT_CIRCLE -> canvas.drawCircle(0f, 0f, r, paint)
            SketchBrushEngine.StampShape.OVAL_CHISEL -> {
                stampRect.set(-r, -r * 0.45f, r, r * 0.45f)
                canvas.drawOval(stampRect, paint)
            }
            SketchBrushEngine.StampShape.SQUARE -> canvas.drawRect(-r, -r, r, r, paint)
            SketchBrushEngine.StampShape.CALLIGRAPHY -> canvas.drawRect(-r, -r * 0.24f, r, r * 0.24f, paint)
            SketchBrushEngine.StampShape.DIAMOND -> {
                stampPath.reset()
                stampPath.moveTo(0f, -r); stampPath.lineTo(r * 0.85f, 0f)
                stampPath.lineTo(0f, r); stampPath.lineTo(-r * 0.85f, 0f); stampPath.close()
                canvas.drawPath(stampPath, paint)
            }
            SketchBrushEngine.StampShape.TRIANGLE -> {
                stampPath.reset()
                stampPath.moveTo(0f, -r); stampPath.lineTo(r, r * 0.85f)
                stampPath.lineTo(-r, r * 0.85f); stampPath.close()
                canvas.drawPath(stampPath, paint)
            }
            SketchBrushEngine.StampShape.STAR -> {
                stampPath.reset()
                for (i in 0 until 10) {
                    val ang = Math.toRadians(i * 36.0 - 90.0)
                    val rad = if (i % 2 == 0) r else r * 0.42f
                    val px = (cos(ang) * rad).toFloat()
                    val py = (sin(ang) * rad).toFloat()
                    if (i == 0) stampPath.moveTo(px, py) else stampPath.lineTo(px, py)
                }
                stampPath.close()
                canvas.drawPath(stampPath, paint)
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
        val rect = pendingStrokeRect
        val layerId = pendingStrokeLayerId
        pendingStrokeRect = null
        pendingStrokeLayerId = null
        hasStabPoint = false

        if (rect != null && layerId != null && rect.isValid() && backedUpTiles.isNotEmpty()) {
            val layer = layers.firstOrNull { it.id == layerId }
            if (layer != null && !layer.bitmap.isRecycled) {
                val len = rect.width * rect.height
                val beforePx = IntArray(len)
                val afterPx = IntArray(len)
                layer.bitmap.getPixels(afterPx, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
                // Assemble beforePx directly from backed-up 256x256 tiles covering rect
                val minTx = rect.left / tileSizePx
                val maxTx = (rect.right - 1) / tileSizePx
                val minTy = rect.top / tileSizePx
                val maxTy = (rect.bottom - 1) / tileSizePx
                for (ty in minTy..maxTy) {
                    for (tx in minTx..maxTx) {
                        val tile = backedUpTiles[tileKey(tx, ty)] ?: continue
                        if (tile.isRecycled) continue
                        val sx = tx * tileSizePx
                        val sy = ty * tileSizePx
                        val ix0 = max(rect.left, sx)
                        val iy0 = max(rect.top, sy)
                        val ix1 = min(rect.right, sx + tile.width)
                        val iy1 = min(rect.bottom, sy + tile.height)
                        val cw = ix1 - ix0
                        val ch = iy1 - iy0
                        if (cw > 0 && ch > 0) {
                            tile.getPixels(
                                beforePx,
                                (iy0 - rect.top) * rect.width + (ix0 - rect.left),
                                rect.width,
                                ix0 - sx,
                                iy0 - sy,
                                cw,
                                ch
                            )
                        }
                    }
                }
                undoStore.pushDiff(label, layerId, rect, beforePx, afterPx)
                clearBackedUpTiles()
                schedulePostEditMaintenance()
                return
            }
        }
        clearBackedUpTiles()
    }

    private fun schedulePostEditMaintenance() {
        syncMemoryAccounting()
        val quickThumb = captureSpeedpaintThumbBitmap()
        val exec = backgroundExecutor
        if (exec != null && !exec.isShutdown) {
            runCatching {
                exec.execute {
                    spillSpeedpaintBitmap(quickThumb)
                    memoryManager.enforceBudget()
                }
            }.onFailure {
                spillSpeedpaintBitmap(quickThumb)
                memoryManager.enforceBudget()
            }
        } else {
            spillSpeedpaintBitmap(quickThumb)
            memoryManager.enforceBudget()
        }
    }

    fun undo(): Boolean {
        val entry = undoStore.peekUndo() ?: return false
        val patch = undoStore.readPatch(entry) ?: return false
        val layer = layers.firstOrNull { it.id == entry.layerId } ?: return false
        if (layer.bitmap.isRecycled) return false
        layer.bitmap.setPixels(patch.beforePixels, 0, patch.width, entry.rect.left, entry.rect.top, patch.width, patch.height)
        undoStore.commitUndoPop(entry)
        invalidateDirtyTiles(entry.rect)
        syncMemoryAccounting()
        return true
    }

    fun redo(): Boolean {
        val entry = undoStore.peekRedo() ?: return false
        val patch = undoStore.readPatch(entry) ?: return false
        val layer = layers.firstOrNull { it.id == entry.layerId } ?: return false
        if (layer.bitmap.isRecycled) return false
        layer.bitmap.setPixels(patch.afterPixels, 0, patch.width, entry.rect.left, entry.rect.top, patch.width, patch.height)
        undoStore.commitRedoPop(entry)
        invalidateDirtyTiles(entry.rect)
        syncMemoryAccounting()
        return true
    }

    fun clearActiveLayer() {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        val fullRect = SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight)
        val before = IntArray(canvasWidth * canvasHeight)
        val after = IntArray(canvasWidth * canvasHeight)
        layer.bitmap.getPixels(before, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
        Canvas(layer.bitmap).drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        undoStore.pushDiff("Clear Layer", layer.id, fullRect, before, after)
        invalidateTilesAndComposite()
        schedulePostEditMaintenance()
    }

    // ---- Scanline Flood Fill (Background-friendly + Sync wrapper), Lasso Fill, Lines, Arrows, Shapes, Effects ----

    fun prepareFloodFillJob(cx: Float, cy: Float): PreparedFillJob? {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return null
        val sx = cx.toInt()
        val sy = cy.toInt()
        if (sx !in 0 until canvasWidth || sy !in 0 until canvasHeight) return null
        val w = canvasWidth; val h = canvasHeight
        val refBmp = if (fillAllLayersOutline) getCompositeBitmap() else layer.bitmap
        val refPx = IntArray(w * h)
        refBmp.getPixels(refPx, 0, w, 0, 0, w, h)
        val dstBefore = IntArray(w * h)
        layer.bitmap.getPixels(dstBefore, 0, w, 0, 0, w, h)
        return PreparedFillJob(layer.id, sx, sy, activeColor, fillTolerance, refPx, dstBefore, w, h)
    }

    fun computeFloodFillPatch(job: PreparedFillJob): Triple<SketchUndoPolicy.DirtyRect, IntArray, Pair<IntArray, IntArray>>? {
        val dstAfter = job.dstBefore.copyOf()
        val bounds = SketchBrushEngine.scanlineFloodFill(
            refPx = job.refPx,
            dstPx = dstAfter,
            w = job.w,
            h = job.h,
            seedX = job.seedX,
            seedY = job.seedY,
            fillColor = job.fillColor,
            tolerance0To255 = job.tolerance
        ) ?: return null
        val rw = bounds.width
        val rh = bounds.height
        val rect = SketchUndoPolicy.DirtyRect(bounds.minX, bounds.minY, rw, rh)
        val bPatch = IntArray(rw * rh)
        val aPatch = IntArray(rw * rh)
        for (ry in 0 until rh) {
            val rowIdx = (bounds.minY + ry) * job.w + bounds.minX
            System.arraycopy(job.dstBefore, rowIdx, bPatch, ry * rw, rw)
            System.arraycopy(dstAfter, rowIdx, aPatch, ry * rw, rw)
        }
        return Triple(rect, aPatch, Pair(bPatch, aPatch))
    }

    fun applyFloodFillPatch(layerId: String, rect: SketchUndoPolicy.DirtyRect, afterPatch: IntArray, beforePatch: IntArray) {
        val layer = layers.firstOrNull { it.id == layerId } ?: return
        if (layer.bitmap.isRecycled) return
        if (layer.alphaLock) {
            // Respect alphaLock by keeping alpha of existing non-zero pixels only
            val cur = IntArray(afterPatch.size)
            layer.bitmap.getPixels(cur, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
            for (i in cur.indices) {
                if (Color.alpha(cur[i]) == 0) afterPatch[i] = cur[i]
            }
        }
        layer.bitmap.setPixels(afterPatch, 0, rect.width, rect.left, rect.top, rect.width, rect.height)
        undoStore.pushDiff("Flood Fill", layer.id, rect, beforePatch, afterPatch)
        invalidateDirtyTiles(rect)
        schedulePostEditMaintenance()
    }

    fun floodFill(cx: Float, cy: Float) {
        val job = prepareFloodFillJob(cx, cy) ?: return
        val res = computeFloodFillPatch(job) ?: return
        applyFloodFillPatch(job.layerId, res.first, res.second, res.third.first)
    }

    fun applyLassoFill(points: List<Pair<Float, Float>>, erase: Boolean) {
        val layer = activeLayer
        if (!checkActiveLayerEditable() || points.size < 3) return
        beginStroke()
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            points.drop(1).forEach { lineTo(it.first, it.second) }
            close()
        }
        val b = RectF()
        @Suppress("DEPRECATION")
        path.computeBounds(b, true)
        val rect = SketchUndoPolicy.clampRect(b.left.toInt() - 4, b.top.toInt() - 4, b.right.toInt() + 4, b.bottom.toInt() + 4, canvasWidth, canvasHeight)
        if (rect != null) ensureTilesBackedUp(rect, layer)
        val paint = Paint(if (pixelArtMode && !pixelArtAntiAlias) 0 else Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            if (erase) {
                xfermode = xferClear
            } else {
                color = activeColor
                alpha = (brushOpacityPct * 255 / 100).coerceIn(1, 255)
                if (layer.alphaLock) xfermode = xferSrcAtop
            }
        }
        Canvas(layer.bitmap).drawPath(path, paint)
        pendingStrokeRect = rect
        invalidateDirtyTiles(rect)
        endStroke(if (erase) "Lasso Erase" else "Lasso Fill")
    }

    fun commitLine(x0: Float, y0: Float, x1: Float, y1: Float) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        beginStroke()
        val c = Canvas(layer.bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            strokeWidth = brushSizePx.coerceAtLeast(1f)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            alpha = (brushOpacityPct * 255 / 100).coerceIn(1, 255)
            if (layer.alphaLock) xfermode = xferSrcAtop
            when (lineStyle) {
                LineStyle.DASHED -> pathEffect = DashPathEffect(floatArrayOf(strokeWidth * 3f, strokeWidth * 2f), 0f)
                LineStyle.DOTTED -> pathEffect = DashPathEffect(floatArrayOf(strokeWidth * 0.6f, strokeWidth * 2.2f), 0f)
                else -> Unit
            }
        }
        val pts0 = SketchBrushEngine.mirrorPoints(x0, y0, canvasWidth, canvasHeight, symmetryMode)
        val pts1 = SketchBrushEngine.mirrorPoints(x1, y1, canvasWidth, canvasHeight, symmetryMode)
        val pad = (brushSizePx * 2f + 48f).toInt()
        var dirty: SketchUndoPolicy.DirtyRect? = null
        for (idx in pts0.indices) {
            val sx = pts0[idx].first; val sy = pts0[idx].second
            val ex = pts1[idx].first; val ey = pts1[idx].second
            val dRect = SketchUndoPolicy.clampRect(
                (min(sx, ex) - pad).toInt(), (min(sy, ey) - pad).toInt(),
                (max(sx, ex) + pad).toInt(), (max(sy, ey) + pad).toInt(),
                canvasWidth, canvasHeight
            )
            if (dRect != null) {
                ensureTilesBackedUp(dRect, layer)
                dirty = SketchUndoPolicy.unionRects(dirty, dRect)
            }
            if (lineStyle == LineStyle.CIRCLES) {
                val d = hypot(ex - sx, ey - sy)
                val step = (brushSizePx * 1.9f).coerceAtLeast(6f)
                val count = (d / step).roundToInt().coerceAtLeast(1)
                paint.style = Paint.Style.FILL
                for (i in 0..count) {
                    val t = i.toFloat() / count.toFloat()
                    c.drawCircle(sx + (ex - sx) * t, sy + (ey - sy) * t, brushSizePx * 0.55f, paint)
                }
            } else {
                paint.style = Paint.Style.STROKE
                c.drawLine(sx, sy, ex, ey, paint)
                if (lineStyle == LineStyle.DIMENSION && idx == 0) {
                    val txt = SketchBrushEngine.formatDimensionPx(sx, sy, ex, ey)
                    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = activeColor
                        textSize = (brushSizePx * 2.6f).coerceIn(20f, 56f)
                        typeface = Typeface.MONOSPACE
                        textAlign = Paint.Align.CENTER
                    }
                    c.drawText(txt, (sx + ex) / 2f, (sy + ey) / 2f - brushSizePx * 1.2f, tp)
                }
            }
        }
        pendingStrokeRect = dirty
        invalidateDirtyTiles(dirty)
        endStroke("Line")
    }

    fun commitArrow(x0: Float, y0: Float, x1: Float, y1: Float) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        val sx = if (arrowReverse) x1 else x0
        val sy = if (arrowReverse) y1 else y0
        val ex = if (arrowReverse) x0 else x1
        val ey = if (arrowReverse) y0 else y1
        beginStroke()
        val c = Canvas(layer.bitmap)
        val sw = brushSizePx.coerceAtLeast(2f)
        val headLen = (sw * 3.8f).coerceAtLeast(16f)
        val pad = (headLen + sw + 12f).toInt()
        val rect = SketchUndoPolicy.clampRect(
            (min(x0, x1) - pad).toInt(), (min(y0, y1) - pad).toInt(),
            (max(x0, x1) + pad).toInt(), (max(y0, y1) + pad).toInt(),
            canvasWidth, canvasHeight
        )
        if (rect != null) ensureTilesBackedUp(rect, layer)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor; strokeWidth = sw; style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
            if (layer.alphaLock) xfermode = xferSrcAtop
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor; style = Paint.Style.FILL
            if (layer.alphaLock) xfermode = xferSrcAtop
        }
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
        pendingStrokeRect = rect
        invalidateDirtyTiles(rect)
        endStroke("Arrow")
    }

    fun commitShape(rect: RectF) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        beginStroke()
        val c = Canvas(layer.bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            strokeWidth = brushSizePx.coerceAtLeast(2f)
            style = if (shapeFilled) Paint.Style.FILL else Paint.Style.STROKE
            alpha = (brushOpacityPct * 255 / 100).coerceIn(1, 255)
            if (layer.alphaLock) xfermode = xferSrcAtop
        }
        val pad = (brushSizePx + 8f).toInt()
        val dirty = SketchUndoPolicy.clampRect(
            rect.left.toInt() - pad, rect.top.toInt() - pad,
            rect.right.toInt() + pad, rect.bottom.toInt() + pad,
            canvasWidth, canvasHeight
        )
        if (dirty != null) ensureTilesBackedUp(dirty, layer)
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
            ShapeKind.POLYGON -> {
                val verts = SketchProExtras.polygonVertices(rect.centerX(), rect.centerY(), min(rect.width(), rect.height()) * 0.5f, 6)
                val path = Path().apply {
                    moveTo(verts.first().x, verts.first().y)
                    verts.drop(1).forEach { lineTo(it.x, it.y) }
                    close()
                }
                c.drawPath(path, p)
            }
            ShapeKind.STAR -> {
                val verts = SketchProExtras.starVertices(rect.centerX(), rect.centerY(), min(rect.width(), rect.height()) * 0.5f, 5, 0.45f)
                val path = Path().apply {
                    moveTo(verts.first().x, verts.first().y)
                    verts.drop(1).forEach { lineTo(it.x, it.y) }
                    close()
                }
                c.drawPath(path, p)
            }
            ShapeKind.SPEECH_BUBBLE -> {
                val verts = SketchProExtras.speechBubbleOutline(rect.left, rect.top, rect.right, rect.bottom - min(28f, rect.height() * 0.2f), rect.centerX() - rect.width() * 0.1f, rect.bottom)
                val path = Path().apply {
                    moveTo(verts.first().x, verts.first().y)
                    verts.drop(1).forEach { lineTo(it.x, it.y) }
                    close()
                }
                c.drawPath(path, p)
            }
            ShapeKind.ARC -> {
                c.drawArc(rect, 200f, 140f, false, p)
            }
        }
        pendingStrokeRect = dirty
        invalidateDirtyTiles(dirty)
        endStroke("Shape")
    }

    fun commitBezier(
        p0: SketchBrushEngine.Point2D,
        c1: SketchBrushEngine.Point2D,
        c2: SketchBrushEngine.Point2D,
        p1: SketchBrushEngine.Point2D
    ) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        beginStroke()
        val c = Canvas(layer.bitmap)
        val sw = brushSizePx.coerceAtLeast(2f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            strokeWidth = sw
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            alpha = (brushOpacityPct * 255 / 100).coerceIn(1, 255)
            if (layer.alphaLock) xfermode = xferSrcAtop
        }
        val minX = min(min(p0.x, c1.x), min(c2.x, p1.x)) - sw - 8f
        val minY = min(min(p0.y, c1.y), min(c2.y, p1.y)) - sw - 8f
        val maxX = max(max(p0.x, c1.x), max(c2.x, p1.x)) + sw + 8f
        val maxY = max(max(p0.y, c1.y), max(c2.y, p1.y)) + sw + 8f
        val dirty = SketchUndoPolicy.clampRect(minX.toInt(), minY.toInt(), maxX.toInt(), maxY.toInt(), canvasWidth, canvasHeight)
        if (dirty != null) ensureTilesBackedUp(dirty, layer)
        val path = Path().apply {
            moveTo(p0.x, p0.y)
            cubicTo(c1.x, c1.y, c2.x, c2.y, p1.x, p1.y)
        }
        c.drawPath(path, p)
        pendingStrokeRect = dirty
        invalidateDirtyTiles(dirty)
        endStroke("Bezier")
    }

    fun applyComicGridTemplate(panelCount: Int, gutterPx: Float = 18f, marginPx: Float = 24f) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        val panels = SketchBrushEngine.computeComicPanels(canvasWidth, canvasHeight, panelCount, gutterPx, marginPx)
        beginStroke()
        val dirty = SketchUndoPolicy.clampRect(0, 0, canvasWidth, canvasHeight, canvasWidth, canvasHeight)
        if (dirty != null) ensureTilesBackedUp(dirty, layer)
        val c = Canvas(layer.bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            strokeWidth = max(4f, brushSizePx * 0.55f).coerceAtMost(18f)
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.MITER
            if (layer.alphaLock) xfermode = xferSrcAtop
        }
        for (rect in panels) {
            c.drawRect(rect.left, rect.top, rect.right, rect.bottom, p)
        }
        pendingStrokeRect = dirty
        invalidateDirtyTiles(dirty)
        endStroke("Comic Grid $panelCount")
    }

    fun applyLocalEffect(cx: Float, cy: Float, dx: Float, dy: Float) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        val radius = (brushSizePx * 2.2f).coerceIn(14f, 120f).toInt()
        val rect = SketchUndoPolicy.clampRect(
            cx.toInt() - radius, cy.toInt() - radius,
            cx.toInt() + radius, cy.toInt() + radius,
            canvasWidth, canvasHeight
        ) ?: return
        ensureTilesBackedUp(rect, layer)
        val w = rect.width; val h = rect.height
        val pixels = IntArray(w * h)
        layer.bitmap.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        var out = pixels.copyOf()

        when (activeTool) {
            Tool.MOSAIC -> {
                val blk = mosaicBlockPx.coerceIn(4, 48)
                var by = 0
                while (by < h) {
                    val yEnd = min(h, by + blk)
                    var bx = 0
                    while (bx < w) {
                        val xEnd = min(w, bx + blk)
                        var aSum = 0L; var rSum = 0L; var gSum = 0L; var bSum = 0L; var cnt = 0L
                        for (yy in by until yEnd) {
                            val row = yy * w
                            for (xx in bx until xEnd) {
                                val c = pixels[row + xx]
                                aSum += Color.alpha(c)
                                rSum += Color.red(c)
                                gSum += Color.green(c)
                                bSum += Color.blue(c)
                                cnt++
                            }
                        }
                        val col = if (cnt > 0L) {
                            Color.argb((aSum / cnt).toInt(), (rSum / cnt).toInt(), (gSum / cnt).toInt(), (bSum / cnt).toInt())
                        } else pixels[by * w + bx]
                        for (yy in by until yEnd) {
                            val row = yy * w
                            for (xx in bx until xEnd) {
                                out[row + xx] = col
                            }
                        }
                        bx += blk
                    }
                    by += blk
                }
            }
            Tool.BLUR -> {
                val passes = (1 + (effectStrength * 3f).roundToInt()).coerceIn(1, 4)
                val kernelR = (1 + (effectStrength * 2f).roundToInt()).coerceIn(1, 3)
                var srcBuf = pixels.copyOf()
                var dstBuf = out
                repeat(passes) {
                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            var a = 0; var r = 0; var g = 0; var b = 0; var cnt = 0
                            val oy0 = max(0, y - kernelR); val oy1 = min(h - 1, y + kernelR)
                            val ox0 = max(0, x - kernelR); val ox1 = min(w - 1, x + kernelR)
                            for (oy in oy0..oy1) {
                                val row = oy * w
                                for (ox in ox0..ox1) {
                                    val c = srcBuf[row + ox]
                                    a += Color.alpha(c); r += Color.red(c); g += Color.green(c); b += Color.blue(c)
                                    cnt++
                                }
                            }
                            if (cnt > 0) {
                                dstBuf[y * w + x] = Color.argb(a / cnt, r / cnt, g / cnt, b / cnt)
                            }
                        }
                    }
                    val tmp = srcBuf; srcBuf = dstBuf; dstBuf = tmp
                }
                out = srcBuf
            }
            Tool.LIQUIFY -> {
                val shiftX = (dx * effectStrength).coerceIn(-radius * 0.45f, radius * 0.45f)
                val shiftY = (dy * effectStrength).coerceIn(-radius * 0.45f, radius * 0.45f)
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
        layer.bitmap.setPixels(out, 0, w, rect.left, rect.top, w, h)
        pendingStrokeRect = SketchUndoPolicy.unionRects(pendingStrokeRect, rect)
        invalidateDirtyTiles(rect)
    }

    // ---- Interactive Selection, Live Text & Live Image Transform Staging ----

    fun captureSelection(bounds: RectF, path: Path? = null) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        commitSelection()
        val rect = SketchUndoPolicy.clampRect(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt(), canvasWidth, canvasHeight) ?: return
        val out = Bitmap.createBitmap(rect.width, rect.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.save()
        c.translate(-rect.left.toFloat(), -rect.top.toFloat())
        if (path != null) c.clipPath(path)
        c.drawBitmap(layer.bitmap, 0f, 0f, null)
        c.restore()

        beginStroke()
        ensureTilesBackedUp(rect, layer)
        val lc = Canvas(layer.bitmap)
        val clear = Paint().apply { xfermode = xferClear }
        if (path != null) lc.drawPath(path, clear) else lc.drawRect(RectF(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat()), clear)
        pendingStrokeRect = rect
        endStroke("Cut Selection")

        selection = SelectionBuffer(out, RectF(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat()))
        invalidateDirtyTiles(rect)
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
        SketchBrushEngine.removeEdgeBackground(px, w, h, tolerance, Color.TRANSPARENT)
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
        val layer = activeLayer
        selection = null
        if (!checkActiveLayerEditable()) {
            if (!sel.bitmap.isRecycled) sel.bitmap.recycle()
            return
        }
        beginStroke()
        val rect = SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight)
        ensureTilesBackedUp(rect, layer)
        val c = Canvas(layer.bitmap)
        c.save()
        c.translate(sel.bounds.centerX() + sel.translateX, sel.bounds.centerY() + sel.translateY)
        c.rotate(sel.rotationDeg)
        c.scale(sel.scale, sel.scale)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (layer.alphaLock) p.xfermode = xferSrcAtop
        c.drawBitmap(sel.bitmap, -sel.bitmap.width / 2f, -sel.bitmap.height / 2f, p)
        c.restore()
        pendingStrokeRect = rect
        sel.bitmap.recycle()
        invalidateTilesAndComposite()
        endStroke("Combine Selection")
    }

    fun discardSelection() {
        selection?.bitmap?.recycle()
        selection = null
        polyLassoPoints.clear()
    }

    // ---- Interactive Text staging & rendering ----

    fun startInteractiveText(text: String, cx: Float, cy: Float) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        lastText = clean
        pendingText = PendingTextOverlay(clean, cx, cy, 1f, 0f)
    }

    fun measurePendingTextSize(pt: PendingTextOverlay): Pair<Float, Float> {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (textSizePx * pt.scale).coerceIn(12f, 360f)
            typeface = activeTypeface
        }
        val tw = p.measureText(pt.text).coerceAtLeast(32f)
        val fm = p.fontMetrics
        val th = (fm.descent - fm.ascent).coerceAtLeast(24f)
        return Pair(tw + textFramePaddingPx * 2f, th + textFramePaddingPx * 2f)
    }

    fun commitPendingText(): Boolean {
        val pt = pendingText ?: return false
        pendingText = null
        drawTextAt(pt.text, pt.centerX, pt.centerY, pt.scale, pt.rotationDeg)
        return true
    }

    fun discardPendingText() {
        pendingText = null
    }

    fun drawTextAt(text: String, cx: Float, cy: Float, scaleFactor: Float = 1f, rotationDeg: Float = 0f) {
        val layer = activeLayer
        if (!checkActiveLayerEditable()) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        lastText = clean
        textHistory.remove(clean)
        textHistory.add(0, clean)
        if (textHistory.size > 12) textHistory.removeAt(textHistory.lastIndex)

        beginStroke()
        val rect = SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight)
        ensureTilesBackedUp(rect, layer)
        val c = Canvas(layer.bitmap)
        c.save()
        c.translate(cx, cy)
        c.rotate(rotationDeg)
        val sz = (textSizePx * scaleFactor).coerceIn(12f, 360f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeColor
            textSize = sz
            typeface = activeTypeface
            textAlign = this@SketchEngine.textAlign
            style = Paint.Style.FILL
            if (layer.alphaLock) xfermode = xferSrcAtop
        }
        val tw = p.measureText(clean)
        val fm = p.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f
        if (Color.alpha(textFrameColor) > 0) {
            val left = when (textAlign) {
                Paint.Align.LEFT -> 0f
                Paint.Align.RIGHT -> -tw
                else -> -tw / 2f
            }
            val fp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = textFrameColor
                style = Paint.Style.FILL
                if (layer.alphaLock) xfermode = xferSrcAtop
            }
            c.drawRoundRect(
                RectF(left - textFramePaddingPx, baselineOffset + fm.ascent - textFramePaddingPx, left + tw + textFramePaddingPx, baselineOffset + fm.descent + textFramePaddingPx),
                12f, 12f, fp
            )
        }
        if (textOutline) {
            val op = Paint(p).apply {
                style = Paint.Style.STROKE
                strokeWidth = (sz * 0.10f).coerceAtLeast(3f)
                color = if (Color.red(activeColor) + Color.green(activeColor) + Color.blue(activeColor) > 380) Color.BLACK else Color.WHITE
            }
            c.drawText(clean, 0f, baselineOffset, op)
        }
        c.drawText(clean, 0f, baselineOffset, p)
        c.restore()
        pendingStrokeRect = rect
        invalidateTilesAndComposite()
        endStroke("Text")
    }

    // ---- Sampled URI Decode + Interactive Image Staging + EXIF ----

    fun decodeSampledBitmapFromUri(context: Context, uri: Uri, maxEdge: Int = 4096): Bitmap? {
        return runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
            val targetMax = maxEdge.coerceIn(256, 4096)
            val sample = SketchBrushEngine.computeSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, targetMax)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
                ?: return null
            val oriented = applyExifOrientation(context, uri, raw)
            if (oriented !== raw && !raw.isRecycled) raw.recycle()
            if (max(oriented.width, oriented.height) > targetMax) {
                val s = targetMax.toFloat() / max(oriented.width, oriented.height).toFloat()
                val nw = (oriented.width * s).roundToInt().coerceAtLeast(8)
                val nh = (oriented.height * s).roundToInt().coerceAtLeast(8)
                val capped = Bitmap.createScaledBitmap(oriented, nw, nh, true)
                if (capped !== oriented && !oriented.isRecycled) oriented.recycle()
                capped
            } else {
                oriented
            }
        }.getOrNull()
    }

    fun startInteractiveImageFromUri(
        context: Context,
        uri: Uri,
        cropToFill: Boolean,
        roundedCorners: Boolean,
        removeBg: Boolean
    ): Boolean {
        discardPendingImage()
        val decoded = decodeSampledBitmapFromUri(context, uri, max(max(canvasWidth, canvasHeight), 2048).coerceAtMost(4096))
            ?: return false
        val scale = if (cropToFill) {
            max(canvasWidth.toFloat() / decoded.width, canvasHeight.toFloat() / decoded.height)
        } else {
            min(canvasWidth.toFloat() / decoded.width, canvasHeight.toFloat() / decoded.height)
        }
        val dw = (decoded.width * scale).roundToInt().coerceIn(8, 4096)
        val dh = (decoded.height * scale).roundToInt().coerceIn(8, 4096)
        val scaled = Bitmap.createScaledBitmap(decoded, dw, dh, true)
        if (scaled !== decoded && !decoded.isRecycled) decoded.recycle()
        val mut = if (scaled.isMutable) scaled else scaled.copy(Bitmap.Config.ARGB_8888, true).also {
            if (!scaled.isRecycled) scaled.recycle()
        }
        if (removeBg) {
            val px = IntArray(mut.width * mut.height)
            mut.getPixels(px, 0, mut.width, 0, 0, mut.width, mut.height)
            SketchBrushEngine.removeEdgeBackground(px, mut.width, mut.height, 34, Color.TRANSPARENT)
            mut.setPixels(px, 0, mut.width, 0, 0, mut.width, mut.height)
        }
        pendingImage = PendingImageOverlay(
            bitmap = mut,
            centerX = canvasWidth / 2f,
            centerY = canvasHeight / 2f,
            scale = 1f,
            rotationDeg = 0f,
            roundedCorners = roundedCorners,
            alphaPct = 100
        )
        return true
    }

    fun commitPendingImage(): Boolean {
        val img = pendingImage ?: return false
        pendingImage = null
        val layer = activeLayer
        if (!checkActiveLayerEditable()) {
            if (!img.bitmap.isRecycled) img.bitmap.recycle()
            return false
        }
        beginStroke()
        val rect = SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight)
        ensureTilesBackedUp(rect, layer)
        val c = Canvas(layer.bitmap)
        c.save()
        c.translate(img.centerX, img.centerY)
        c.rotate(img.rotationDeg)
        c.scale(img.scale, img.scale)
        val hw = img.bitmap.width / 2f
        val hh = img.bitmap.height / 2f
        if (img.roundedCorners) {
            val clip = Path().apply {
                addRoundRect(RectF(-hw, -hh, hw, hh), 48f, 48f, Path.Direction.CW)
            }
            c.clipPath(clip)
        }
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = (img.alphaPct * 255 / 100).coerceIn(1, 255)
            if (layer.alphaLock) xfermode = xferSrcAtop
        }
        c.drawBitmap(img.bitmap, -hw, -hh, p)
        c.restore()
        if (!img.bitmap.isRecycled) img.bitmap.recycle()
        pendingStrokeRect = rect
        invalidateTilesAndComposite()
        endStroke("Insert Image")
        return true
    }

    fun discardPendingImage() {
        pendingImage?.bitmap?.let { if (!it.isRecycled) it.recycle() }
        pendingImage = null
    }

    fun insertImageFromUri(context: Context, uri: Uri, cropToFill: Boolean, roundedCorners: Boolean, removeBg: Boolean): Boolean {
        if (!startInteractiveImageFromUri(context, uri, cropToFill, roundedCorners, removeBg)) return false
        return commitPendingImage()
    }

    fun setReferenceImageFromUri(context: Context, uri: Uri): Boolean {
        clearReferenceImage()
        val bmp = decodeSampledBitmapFromUri(context, uri, 2048) ?: return false
        referenceOverlay = ReferenceOverlay(
            bitmap = bmp,
            centerX = canvasWidth / 2f,
            centerY = canvasHeight / 2f,
            scale = min(canvasWidth.toFloat() / bmp.width, canvasHeight.toFloat() / bmp.height).coerceAtMost(1f) * 0.8f,
            alphaPct = 55,
            visible = true
        )
        return true
    }

    fun clearReferenceImage() {
        referenceOverlay?.bitmap?.let { if (!it.isRecycled) it.recycle() }
        referenceOverlay = null
    }

    private fun applyExifOrientation(context: Context, uri: Uri, bmp: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val spec = SketchBrushEngine.exifTransformForOrientation(orientation)
        if (spec.isIdentity) return bmp
        val m = Matrix().apply {
            if (spec.rotateDeg != 0f) postRotate(spec.rotateDeg)
            if (spec.scaleX != 1f || spec.scaleY != 1f) postScale(spec.scaleX, spec.scaleY)
        }
        val transformed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (transformed !== bmp && !bmp.isRecycled) bmp.recycle()
        return transformed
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

    fun isLayerEmpty(index: Int): Boolean {
        val l = layers.getOrNull(index) ?: return true
        if (l.bitmap.isRecycled) return true
        val row = IntArray(l.bitmap.width)
        val step = (l.bitmap.height / 32).coerceAtLeast(1)
        var y = 0
        while (y < l.bitmap.height) {
            l.bitmap.getPixels(row, 0, l.bitmap.width, 0, y, l.bitmap.width, 1)
            for (c in row) if (Color.alpha(c) > 0) return false
            y += step
        }
        return true
    }

    fun duplicateLayer(index: Int): Boolean {
        if (index !in layers.indices || layers.size >= 16) return false
        val src = layers[index]
        val copy = src.bitmap.copy(Bitmap.Config.ARGB_8888, true)
        layers.add(
            index + 1,
            Layer(
                name = "${src.name} Copy",
                bitmap = copy,
                opacity = src.opacity,
                visible = src.visible,
                blendMode = src.blendMode,
                alphaLock = src.alphaLock,
                locked = false
            )
        )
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

    fun setLayerBlendMode(index: Int, mode: LayerBlendMode) {
        if (index !in layers.indices) return
        layers[index].blendMode = mode
        invalidateTilesAndComposite()
    }

    fun toggleLayerAlphaLock(index: Int) {
        if (index !in layers.indices) return
        layers[index].alphaLock = !layers[index].alphaLock
    }

    fun toggleLayerLocked(index: Int) {
        if (index !in layers.indices) return
        layers[index].locked = !layers[index].locked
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
        if (bottom.locked) {
            onLayerLockedWarning?.invoke()
            return false
        }
        val c = Canvas(bottom.bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            alpha = top.opacity.coerceIn(0, 255)
            xfermode = xferForBlend(top.blendMode)
        }
        if (top.visible) c.drawBitmap(top.bitmap, 0f, 0f, p)
        layers.removeAt(index)
        if (!top.bitmap.isRecycled) top.bitmap.recycle()
        activeLayerIndex = index - 1
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun flattenVisibleLayers(): Boolean {
        if (layers.size <= 1) return false
        val comp = Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        comp.let { dst ->
            Canvas(dst).drawBitmap(getCompositeBitmap(), 0f, 0f, null)
        }
        layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
        layers.clear()
        layers.add(Layer(name = "Flattened", bitmap = comp, opacity = 255, visible = true))
        activeLayerIndex = 0
        undoStore.clearAll()
        invalidateTilesAndComposite()
        syncMemoryAccounting()
        return true
    }

    fun flipLayer(index: Int, horizontal: Boolean) {
        if (index !in layers.indices) return
        val layer = layers[index]
        if (layer.locked) {
            onLayerLockedWarning?.invoke()
            return
        }
        val len = canvasWidth * canvasHeight
        val before = IntArray(len)
        val after = IntArray(len)
        layer.bitmap.getPixels(before, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
        val m = Matrix().apply { if (horizontal) postScale(-1f, 1f) else postScale(1f, -1f) }
        val flipped = Bitmap.createBitmap(layer.bitmap, 0, 0, layer.bitmap.width, layer.bitmap.height, m, true)
        flipped.getPixels(after, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
        if (flipped !== layer.bitmap) {
            layer.bitmap.recycle()
            layer.bitmap = flipped
        }
        undoStore.pushDiff(if (horizontal) "Flip Horizontal" else "Flip Vertical", layer.id, SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight), before, after)
        invalidateTilesAndComposite()
        syncMemoryAccounting()
    }

    fun buildAdjustedPreviewBitmap(
        source: Bitmap,
        invert: Boolean = false,
        brightnessDelta: Float = 0f,
        contrastDelta: Float = 0f,
        saturationMul: Float = 1f,
        hueDeg: Float = 0f,
        grayscale: Boolean = false,
        binarizeThreshold: Int = -1
    ): Bitmap {
        val cm = ColorMatrix()
        if (grayscale) {
            val gs = ColorMatrix().apply { setSaturation(0f) }
            cm.postConcat(gs)
        } else if (saturationMul != 1f) {
            val sat = ColorMatrix().apply { setSaturation(saturationMul.coerceIn(0f, 2f)) }
            cm.postConcat(sat)
        }
        if (contrastDelta != 0f) {
            val scale = (1f + contrastDelta).coerceIn(0.2f, 2.5f)
            val translate = (-0.5f * scale + 0.5f) * 255f + brightnessDelta
            cm.postConcat(ColorMatrix(floatArrayOf(
                scale, 0f, 0f, 0f, translate,
                0f, scale, 0f, 0f, translate,
                0f, 0f, scale, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )))
        } else if (brightnessDelta != 0f) {
            cm.postConcat(ColorMatrix(floatArrayOf(
                1f, 0f, 0f, 0f, brightnessDelta,
                0f, 1f, 0f, 0f, brightnessDelta,
                0f, 0f, 1f, 0f, brightnessDelta,
                0f, 0f, 0f, 1f, 0f
            )))
        }
        if (invert) {
            cm.postConcat(ColorMatrix(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                 0f,-1f, 0f, 0f, 255f,
                 0f, 0f,-1f, 0f, 255f,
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
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(source, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(cm) })
        if (binarizeThreshold in 0..255) {
            val px = IntArray(out.width * out.height)
            out.getPixels(px, 0, out.width, 0, 0, out.width, out.height)
            for (i in px.indices) {
                val a = Color.alpha(px[i])
                if (a < 16) continue
                val lum = (Color.red(px[i]) * 299 + Color.green(px[i]) * 587 + Color.blue(px[i]) * 114) / 1000
                px[i] = if (lum >= binarizeThreshold) Color.argb(a, 255, 255, 255) else Color.argb(a, 0, 0, 0)
            }
            out.setPixels(px, 0, out.width, 0, 0, out.width, out.height)
        }
        return out
    }

    fun applyLayerColorFilter(
        index: Int,
        invert: Boolean = false,
        brightnessDelta: Float = 0f,
        hueDeg: Float = 0f,
        contrastDelta: Float = 0f,
        saturationMul: Float = 1f,
        grayscale: Boolean = false,
        binarizeThreshold: Int = -1
    ) {
        if (index !in layers.indices) return
        val layer = layers[index]
        if (layer.locked) {
            onLayerLockedWarning?.invoke()
            return
        }
        val len = canvasWidth * canvasHeight
        val before = IntArray(len)
        val after = IntArray(len)
        layer.bitmap.getPixels(before, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
        val out = buildAdjustedPreviewBitmap(
            source = layer.bitmap,
            invert = invert,
            brightnessDelta = brightnessDelta,
            contrastDelta = contrastDelta,
            saturationMul = saturationMul,
            hueDeg = hueDeg,
            grayscale = grayscale,
            binarizeThreshold = binarizeThreshold
        )
        out.getPixels(after, 0, canvasWidth, 0, 0, canvasWidth, canvasHeight)
        layer.bitmap.recycle()
        layer.bitmap = out
        undoStore.pushDiff("Color Adjust", layer.id, SketchUndoPolicy.DirtyRect(0, 0, canvasWidth, canvasHeight), before, after)
        invalidateTilesAndComposite()
        syncMemoryAccounting()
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
        discardPendingText()
        discardPendingImage()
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

    fun exportProjectBundle(
        id: String,
        name: String,
        includeHistory: Boolean = false
    ): SketchStorage.ProjectBundle {
        val snaps = layers.map { l ->
            val bos = ByteArrayOutputStream()
            l.bitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)
            SketchStorage.LayerSnapshot(
                id = l.id,
                name = l.name,
                opacity = l.opacity,
                visible = l.visible,
                pngBytes = bos.toByteArray(),
                blendMode = l.blendMode.name,
                alphaLock = l.alphaLock,
                locked = l.locked,
                offsetX = 0,
                offsetY = 0
            )
        }
        val histBytes = if (includeHistory) undoStore.saveHistoryToBytes() else null
        return SketchStorage.ProjectBundle(id, name, canvasWidth, canvasHeight, backgroundColor, backgroundOpacity, snaps, histBytes)
    }

    fun capturePrebuiltSavePayload(id: String, name: String, includeHistory: Boolean): SketchStorage.PrebuiltSavePayload {
        val bundle = exportProjectBundle(id, name, includeHistory)
        val thumb = renderThumbnailJpeg()
        return SketchStorage.PrebuiltSavePayload(id, bundle, thumb)
    }

    fun loadProjectBundle(bundle: SketchStorage.ProjectBundle, historyFile: File? = null) {
        discardSelection()
        discardPendingText()
        discardPendingImage()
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
                Canvas(mut).drawBitmap(decoded, snap.offsetX.toFloat(), snap.offsetY.toFloat(), null)
                decoded.recycle()
                mut
            } else {
                Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
            }
            val mode = runCatching { LayerBlendMode.valueOf(snap.blendMode) }.getOrDefault(LayerBlendMode.NORMAL)
            layers.add(Layer(snap.id, snap.name, bmp, snap.opacity, snap.visible, mode, snap.alphaLock, snap.locked))
        }
        if (layers.isEmpty()) layers.add(createBlankLayer("Layer 1"))
        activeLayerIndex = layers.lastIndex
        undoStore.clearAll()
        if (historyFile != null && historyFile.exists()) {
            undoStore.loadHistoryFromFile(historyFile)
        } else if (bundle.historyBytes != null && bundle.historyBytes.isNotEmpty()) {
            undoStore.loadHistoryFromBytes(bundle.historyBytes)
        }
        invalidateTilesAndComposite()
        syncMemoryAccounting()
    }

    // ---- Disk-Spilled Speedpaint Buffer (zero JPEG heap bloat) ----

    private fun captureSpeedpaintThumbBitmap(): Bitmap? {
        return runCatching {
            val comp = renderFlattenedWithBackground()
            val maxDim = 480
            val s = min(maxDim.toFloat() / comp.width, maxDim.toFloat() / comp.height).coerceAtMost(1f)
            val tw = (comp.width * s).roundToInt().coerceAtLeast(64)
            val th = (comp.height * s).roundToInt().coerceAtLeast(64)
            val thumb = Bitmap.createScaledBitmap(comp, tw, th, true)
            if (thumb !== comp) comp.recycle()
            thumb
        }.getOrNull()
    }

    private fun spillSpeedpaintBitmap(thumb: Bitmap?) {
        if (thumb == null || thumb.isRecycled) return
        runCatching {
            synchronized(speedpaintFiles) {
                while (speedpaintFiles.size >= maxSpeedpaintFrames) {
                    val oldest = speedpaintFiles.removeAt(0)
                    runCatching { oldest.delete() }
                }
                if (!speedpaintDir.exists()) speedpaintDir.mkdirs()
                val f = File(speedpaintDir, "sp_${speedpaintSeq++}.jpg")
                f.outputStream().buffered().use { out ->
                    thumb.compress(Bitmap.CompressFormat.JPEG, 76, out)
                }
                speedpaintFiles.add(f)
            }
        }
        if (!thumb.isRecycled) thumb.recycle()
    }

    fun recordSpeedpaintFrame() {
        val thumb = captureSpeedpaintThumbBitmap()
        spillSpeedpaintBitmap(thumb)
    }

    fun getSpeedpaintFrameCount(): Int = speedpaintFiles.size

    fun decodeSpeedpaintFrame(index: Int): Bitmap? {
        val f = synchronized(speedpaintFiles) { speedpaintFiles.getOrNull(index) } ?: return null
        if (!f.exists()) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    fun clearSpeedpaintFrames() {
        synchronized(speedpaintFiles) {
            speedpaintFiles.forEach { runCatching { it.delete() } }
            speedpaintFiles.clear()
        }
        runCatching { speedpaintDir.deleteRecursively() }
    }

    fun dispose() {
        backgroundExecutor = null
        clearBackedUpTiles()
        discardSelection()
        discardPendingText()
        discardPendingImage()
        clearReferenceImage()
        releaseCachesForBackground()
        layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
        layers.clear()
        undoStore.clearAll()
        clearSpeedpaintFrames()
        memoryManager.clearCallbacks()
        syncMemoryAccounting()
    }
}
