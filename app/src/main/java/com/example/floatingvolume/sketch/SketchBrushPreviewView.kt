package com.example.floatingvolume.sketch

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared StampShape renderer for live Brush Tip Studio single-stamp preview and S-curve stroke header.
 */
object SketchStampPreviewDrawer {
    fun drawShape(
        canvas: Canvas,
        shape: SketchBrushEngine.StampShape,
        x: Float,
        y: Float,
        diameter: Float,
        angleDeg: Float,
        paint: Paint,
        path: Path,
        rect: RectF
    ) {
        val r = (diameter / 2f).coerceAtLeast(1f)
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(angleDeg)
        when (shape) {
            SketchBrushEngine.StampShape.CIRCLE,
            SketchBrushEngine.StampShape.SOFT_CIRCLE -> canvas.drawCircle(0f, 0f, r, paint)
            SketchBrushEngine.StampShape.OVAL_CHISEL -> {
                rect.set(-r, -r * 0.45f, r, r * 0.45f)
                canvas.drawOval(rect, paint)
            }
            SketchBrushEngine.StampShape.SQUARE -> canvas.drawRect(-r, -r, r, r, paint)
            SketchBrushEngine.StampShape.CALLIGRAPHY -> canvas.drawRect(-r, -r * 0.24f, r, r * 0.24f, paint)
            SketchBrushEngine.StampShape.DIAMOND -> {
                path.reset()
                path.moveTo(0f, -r); path.lineTo(r * 0.85f, 0f)
                path.lineTo(0f, r); path.lineTo(-r * 0.85f, 0f); path.close()
                canvas.drawPath(path, paint)
            }
            SketchBrushEngine.StampShape.TRIANGLE -> {
                path.reset()
                path.moveTo(0f, -r); path.lineTo(r, r * 0.85f)
                path.lineTo(-r, r * 0.85f); path.close()
                canvas.drawPath(path, paint)
            }
            SketchBrushEngine.StampShape.STAR -> {
                path.reset()
                for (i in 0 until 10) {
                    val ang = Math.toRadians(i * 36.0 - 90.0)
                    val rad = if (i % 2 == 0) r else r * 0.42f
                    val px = (cos(ang) * rad).toFloat()
                    val py = (sin(ang) * rad).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                canvas.drawPath(path, paint)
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

    fun drawChecker(canvas: Canvas, w: Float, h: Float, isDark: Boolean, brightness01: Float, paintA: Paint, paintB: Paint) {
        val base = if (isDark) (18 + (brightness01 * 28f).toInt()) else (210 + (brightness01 * 40f).toInt())
        val alt = (base - 14).coerceIn(8, 250)
        paintA.color = Color.rgb(base.coerceIn(8, 250), base.coerceIn(8, 250), (base + 4).coerceIn(8, 255))
        paintB.color = Color.rgb(alt, alt, (alt + 4).coerceIn(8, 255))
        canvas.drawRect(0f, 0f, w, h, paintA)
        val cell = 14f
        var y = 0f
        var row = 0
        while (y < h) {
            var x = if (row % 2 == 0) 0f else cell
            while (x < w) {
                canvas.drawRect(x, y, min(w, x + cell), min(h, y + cell), paintB)
                x += cell * 2f
            }
            y += cell
            row++
        }
    }
}

/**
 * True-shape single brush stamp preview (honors StampShape, blurSteps, baseAngleDeg & pixelArt).
 */
class SketchSingleStampPreviewView(context: Context) : View(context) {
    var tip: SketchBrushEngine.BrushTipConfig = SketchBrushEngine.PRESET_TIPS.first()
        set(value) { field = value; invalidate() }
    var colorArgb: Int = Color.parseColor("#38BDF8")
        set(value) { field = value; invalidate() }
    var opacityPct: Int = 100
        set(value) { field = value; invalidate() }
    var isDarkTheme: Boolean = true
        set(value) { field = value; invalidate() }
    var checkerBrightness: Int = 50
        set(value) { field = value; invalidate() }
    var pixelArtMode: Boolean = false
        set(value) { field = value; invalidate() }

    private val pA = Paint()
    private val pB = Paint()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
    private val path = Path()
    private val rect = RectF()
    private var cachedBlurSteps = -1
    private var cachedBlur: BlurMaskFilter? = null

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 2f || h <= 2f) return
        SketchStampPreviewDrawer.drawChecker(canvas, w, h, isDarkTheme, checkerBrightness / 100f, pA, pB)
        val dia = min(w, h) * 0.56f
        val cfg = if (pixelArtMode) tip.copy(shape = SketchBrushEngine.StampShape.SQUARE, blurSteps = 0) else tip
        paint.isAntiAlias = !pixelArtMode
        paint.color = if (Color.alpha(colorArgb) == 0) Color.parseColor("#38BDF8") else colorArgb
        paint.alpha = ((opacityPct.coerceIn(5, 100) / 100f) * (cfg.startOpacityPct / 100f) * 255f).roundToInt().coerceIn(20, 255)
        if (cfg.blurSteps > 0) {
            if (cachedBlurSteps != cfg.blurSteps) {
                cachedBlurSteps = cfg.blurSteps
                cachedBlur = BlurMaskFilter((dia * 0.08f * cfg.blurSteps).coerceAtLeast(1.2f), BlurMaskFilter.Blur.NORMAL)
            }
            paint.maskFilter = cachedBlur
        } else {
            paint.maskFilter = null
        }
        val angle = if (cfg.angleMode == SketchBrushEngine.AngleMode.FOLLOW_STROKE) 0f else cfg.baseAngleDeg
        SketchStampPreviewDrawer.drawShape(canvas, cfg.shape, w / 2f, h / 2f, dia, angle, paint, path, rect)
        border.color = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        canvas.drawRect(1f, 1f, w - 1f, h - 1f, border)
    }
}

/**
 * Live pressure-tapered S-curve stroke preview over checkerboard using SketchBrushEngine.generateSegmentStamps().
 */
class SketchStrokePreviewView(context: Context) : View(context) {
    var tip: SketchBrushEngine.BrushTipConfig = SketchBrushEngine.PRESET_TIPS.first()
        set(value) { field = value; invalidate() }
    var colorArgb: Int = Color.parseColor("#38BDF8")
        set(value) { field = value; invalidate() }
    var diameterPx: Float = 16f
        set(value) { field = value; invalidate() }
    var opacityPct: Int = 100
        set(value) { field = value; invalidate() }
    var isDarkTheme: Boolean = true
        set(value) { field = value; invalidate() }
    var checkerBrightness: Int = 50
        set(value) { field = value; invalidate() }
    var pixelArtMode: Boolean = false
        set(value) { field = value; invalidate() }
    var pixelArtAntiAlias: Boolean = false
        set(value) { field = value; invalidate() }

    private val pA = Paint()
    private val pB = Paint()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
    private val path = Path()
    private val rect = RectF()
    private var cachedBlurKey = -1
    private var cachedBlur: BlurMaskFilter? = null

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 4f || h <= 4f) return
        SketchStampPreviewDrawer.drawChecker(canvas, w, h, isDarkTheme, checkerBrightness / 100f, pA, pB)

        val cfg = if (pixelArtMode) tip.copy(shape = SketchBrushEngine.StampShape.SQUARE, blurSteps = 0, spacingPct = 10f) else tip
        val baseDia = diameterPx.coerceIn(2f, min(w, h) * 0.44f)
        val baseOp = opacityPct.coerceIn(5, 100) / 100f
        paint.isAntiAlias = if (pixelArtMode) pixelArtAntiAlias else true
        paint.color = if (Color.alpha(colorArgb) == 0) Color.parseColor("#94A3B8") else colorArgb
        if (cfg.blurSteps > 0) {
            val key = cfg.blurSteps * 1000 + baseDia.toInt()
            if (cachedBlurKey != key) {
                cachedBlurKey = key
                cachedBlur = BlurMaskFilter((baseDia * 0.14f * cfg.blurSteps).coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
            }
            paint.maskFilter = cachedBlur
        } else {
            paint.maskFilter = null
        }

        val padX = w * 0.08f
        val spanX = (w - padX * 2f).coerceAtLeast(20f)
        val midY = h * 0.5f
        val amp = h * 0.27f
        val segs = 14
        var prevX = padX
        var prevY = midY
        var seed = 11
        for (i in 1..segs) {
            val t = i.toFloat() / segs.toFloat()
            val nx = padX + spanX * t
            val ny = midY - sin(t * 2.0 * PI).toFloat() * amp
            val pressure = (0.28f + 0.72f * sin(t * PI).toFloat()).coerceIn(0.15f, 1f)
            val samples = SketchBrushEngine.generateSegmentStamps(
                tip = cfg,
                x0 = prevX, y0 = prevY, x1 = nx, y1 = ny,
                baseDiameter = baseDia,
                baseOpacity01 = baseOp,
                pressure01 = pressure,
                speedPxPerMs = 0.35f,
                touchSize01 = 0.5f,
                seedStart = seed,
                isStrokeStart = (i == 1)
            )
            seed += samples.size + 1
            for (s in samples) {
                paint.alpha = (s.opacity01 * 255f).roundToInt().coerceIn(8, 255)
                SketchStampPreviewDrawer.drawShape(canvas, cfg.shape, s.x, s.y, s.diameter, s.angleDeg, paint, path, rect)
            }
            prevX = nx; prevY = ny
        }

        border.color = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        canvas.drawRect(1f, 1f, w - 1f, h - 1f, border)
    }
}
