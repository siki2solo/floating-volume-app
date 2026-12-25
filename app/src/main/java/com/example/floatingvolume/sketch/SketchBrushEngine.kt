package com.example.floatingvolume.sketch

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 100% pure-Kotlin Brush Tip Engine & Raster Math Kernel (zero android.* imports).
 * Shared by Brush, Recolor (SRC_ATOP), Eraser, Line, Shapes, Resize, Flood Fill, and Pixel-Art Mode.
 */
object SketchBrushEngine {
    const val MAX_TIP_TXT_BYTES = 4 * 1024 * 1024 // 4 MiB import guard

    enum class StampShape {
        CIRCLE,
        SOFT_CIRCLE,
        OVAL_CHISEL,
        SQUARE,
        DIAMOND,
        STAR,
        SCATTER_DOTS,
        CALLIGRAPHY,
        TRIANGLE
    }

    enum class BlendMode {
        SRC_OVER,
        DARKEN,
        LIGHTEN,
        SCREEN
    }

    enum class AngleMode {
        FIXED,
        FOLLOW_STROKE
    }

    enum class Anchor {
        TOP_LEFT, TOP_CENTER, TOP_RIGHT,
        CENTER_LEFT, CENTER, CENTER_RIGHT,
        BOTTOM_LEFT, BOTTOM_CENTER, BOTTOM_RIGHT
    }

    data class DynamicModifier(
        val enabled: Boolean = false,
        val strengthPct: Float = 0f,     // 0..100
        val floorPct: Float = 15f        // 0..100 minimum floor limit
    ) {
        fun evaluate(input01: Float): Float {
            if (!enabled) return 1f
            val clamped = input01.coerceIn(0f, 1f)
            val floor = (floorPct / 100f).coerceIn(0f, 1f)
            val strength = (strengthPct / 100f).coerceIn(0f, 1f)
            val raw = floor + (1f - floor) * clamped
            return (1f - strength) + strength * raw
        }
    }

    data class BrushTipConfig(
        val id: String,
        val name: String,
        val shape: StampShape = StampShape.CIRCLE,
        val blendMode: BlendMode = BlendMode.SRC_OVER,
        val spacingPct: Float = 12f,             // 4..200
        val blurSteps: Int = 0,                  // 0..6
        val angleMode: AngleMode = AngleMode.FIXED,
        val baseAngleDeg: Float = 0f,
        val angleJitterDeg: Float = 0f,          // 0..180
        val startDiameterPct: Float = 100f,      // 5..100
        val startOpacityPct: Float = 100f,       // 5..100
        val diameterJitterPct: Float = 0f,       // 0..80
        val opacityJitterPct: Float = 0f,        // 0..80
        val positionJitterPct: Float = 0f,       // 0..150
        val stabilization: Float = 0.2f,         // 0..0.92
        val lagCompensation: Float = 0.35f,      // 0..1
        val pressureSize: DynamicModifier = DynamicModifier(enabled = true, strengthPct = 75f, floorPct = 20f),
        val pressureOpacity: DynamicModifier = DynamicModifier(enabled = false, strengthPct = 50f, floorPct = 30f),
        val speedSize: DynamicModifier = DynamicModifier(enabled = false, strengthPct = 40f, floorPct = 35f),
        val speedOpacity: DynamicModifier = DynamicModifier(enabled = false, strengthPct = 30f, floorPct = 45f),
        val touchSizeMod: DynamicModifier = DynamicModifier(enabled = false, strengthPct = 35f, floorPct = 40f),
        val isCustom: Boolean = false
    ) {
        fun sanitized(): BrushTipConfig = copy(
            id = id.trim().ifBlank { "custom_tip" }.take(64),
            name = name.trim().ifBlank { "Custom Tip" }.take(48),
            spacingPct = spacingPct.coerceIn(4f, 200f),
            blurSteps = blurSteps.coerceIn(0, 6),
            baseAngleDeg = ((baseAngleDeg % 360f) + 360f) % 360f,
            angleJitterDeg = angleJitterDeg.coerceIn(0f, 180f),
            startDiameterPct = startDiameterPct.coerceIn(5f, 100f),
            startOpacityPct = startOpacityPct.coerceIn(5f, 100f),
            diameterJitterPct = diameterJitterPct.coerceIn(0f, 80f),
            opacityJitterPct = opacityJitterPct.coerceIn(0f, 80f),
            positionJitterPct = positionJitterPct.coerceIn(0f, 150f),
            stabilization = stabilization.coerceIn(0f, 0.92f),
            lagCompensation = lagCompensation.coerceIn(0f, 1f)
        )
    }

    data class StampSample(
        val x: Float,
        val y: Float,
        val diameter: Float,
        val opacity01: Float,
        val angleDeg: Float
    )

    data class StrokeCostEstimate(
        val stampCount: Int,
        val estimatedMs: Float,
        val highLoadWarning: Boolean
    )

    // 16 original preset tips
    val PRESET_TIPS: List<BrushTipConfig> = listOf(
        BrushTipConfig("preset_ink", "Fine Ink", StampShape.CIRCLE, BlendMode.SRC_OVER, spacingPct = 8f, blurSteps = 0, stabilization = 0.25f),
        BrushTipConfig("preset_marker", "Studio Marker", StampShape.OVAL_CHISEL, BlendMode.DARKEN, spacingPct = 10f, baseAngleDeg = 35f, startOpacityPct = 78f),
        BrushTipConfig("preset_air", "Soft Airbrush", StampShape.SOFT_CIRCLE, BlendMode.SRC_OVER, spacingPct = 14f, blurSteps = 5, startOpacityPct = 42f),
        BrushTipConfig("preset_pencil", "Graphite Pencil", StampShape.DIAMOND, BlendMode.DARKEN, spacingPct = 9f, blurSteps = 1, angleJitterDeg = 22f, opacityJitterPct = 24f, positionJitterPct = 6f),
        BrushTipConfig("preset_charcoal", "Charcoal Stick", StampShape.SQUARE, BlendMode.DARKEN, spacingPct = 11f, blurSteps = 2, angleMode = AngleMode.FOLLOW_STROKE, angleJitterDeg = 18f, opacityJitterPct = 35f),
        BrushTipConfig("preset_calligraphy", "Flat Calligraphy", StampShape.CALLIGRAPHY, BlendMode.SRC_OVER, spacingPct = 6f, baseAngleDeg = 42f, startDiameterPct = 95f),
        BrushTipConfig("preset_watercolor", "Wash Round", StampShape.SOFT_CIRCLE, BlendMode.DARKEN, spacingPct = 16f, blurSteps = 4, startOpacityPct = 34f, diameterJitterPct = 10f),
        BrushTipConfig("preset_highlighter", "Glow Highlighter", StampShape.OVAL_CHISEL, BlendMode.LIGHTEN, spacingPct = 8f, baseAngleDeg = 0f, startOpacityPct = 48f),
        BrushTipConfig("preset_neon", "Neon Beam", StampShape.SOFT_CIRCLE, BlendMode.SCREEN, spacingPct = 9f, blurSteps = 3, startOpacityPct = 82f),
        BrushTipConfig("preset_speckle", "Speckle Spray", StampShape.SCATTER_DOTS, BlendMode.SRC_OVER, spacingPct = 28f, positionJitterPct = 90f, diameterJitterPct = 45f, angleJitterDeg = 180f),
        BrushTipConfig("preset_stipple", "Halftone Stipple", StampShape.CIRCLE, BlendMode.SRC_OVER, spacingPct = 46f, diameterJitterPct = 20f, positionJitterPct = 22f),
        BrushTipConfig("preset_star", "Sparkle Star", StampShape.STAR, BlendMode.SCREEN, spacingPct = 58f, angleJitterDeg = 180f, diameterJitterPct = 35f, positionJitterPct = 40f),
        BrushTipConfig("preset_block", "Poster Block", StampShape.SQUARE, BlendMode.SRC_OVER, spacingPct = 10f, angleMode = AngleMode.FOLLOW_STROKE),
        BrushTipConfig("preset_wedge", "Triangle Wedge", StampShape.TRIANGLE, BlendMode.SRC_OVER, spacingPct = 15f, angleMode = AngleMode.FOLLOW_STROKE, angleJitterDeg = 10f),
        BrushTipConfig("preset_chalk", "Dry Chalk", StampShape.DIAMOND, BlendMode.SRC_OVER, spacingPct = 18f, blurSteps = 1, diameterJitterPct = 28f, opacityJitterPct = 42f, positionJitterPct = 16f),
        BrushTipConfig("preset_pixel", "Crisp Pixel", StampShape.SQUARE, BlendMode.SRC_OVER, spacingPct = 12f, blurSteps = 0, stabilization = 0f, pressureSize = DynamicModifier(false, 0f, 100f))
    )

    fun stabilizePoint(
        prevX: Float, prevY: Float,
        rawX: Float, rawY: Float,
        stabilization: Float,
        lagCompensation: Float
    ): Pair<Float, Float> {
        val alpha = (1f - stabilization.coerceIn(0f, 0.92f)).coerceIn(0.08f, 1f)
        val sx = prevX + (rawX - prevX) * alpha
        val sy = prevY + (rawY - prevY) * alpha
        // Lag compensation pulls slightly toward raw pointer to reduce perceived drag
        val lead = lagCompensation.coerceIn(0f, 1f) * 0.28f
        return Pair(sx + (rawX - sx) * lead, sy + (rawY - sy) * lead)
    }

    /** Deterministic hash in [-1, 1] so previews and replays stay stable. */
    private fun hashUnit(seed: Int): Float {
        var n = seed * 747796405 + 2891336453.toInt()
        n = ((n ushr ((n ushr 28) + 4)) xor n) * 277803737
        n = (n ushr 22) xor n
        return ((n and 0x7FFFFFFF).toFloat() / 0x3FFFFFFF.toFloat()) - 1f
    }

    fun generateSegmentStamps(
        tip: BrushTipConfig,
        x0: Float, y0: Float,
        x1: Float, y1: Float,
        baseDiameter: Float,
        baseOpacity01: Float,
        pressure01: Float,
        speedPxPerMs: Float,
        touchSize01: Float,
        seedStart: Int,
        isStrokeStart: Boolean = false
    ): List<StampSample> {
        val cfg = tip.sanitized()
        val dist = hypot(x1 - x0, y1 - y0)
        val stepPx = max(1.0f, baseDiameter * (cfg.spacingPct / 100f))
        val count = max(1, (dist / stepPx).roundToInt())
        val strokeAngle = Math.toDegrees(atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())).toFloat()
        val speedNorm = (speedPxPerMs / 2.5f).coerceIn(0f, 1f)
        val out = ArrayList<StampSample>(count + 1)

        val startFactor = if (isStrokeStart) 1f else 0f
        for (i in 0 until count) {
            val t = if (count <= 1) 1f else i.toFloat() / (count - 1).toFloat()
            val seed = seedStart + i * 17
            val hD = hashUnit(seed)
            val hO = hashUnit(seed + 5)
            val hX = hashUnit(seed + 11)
            val hY = hashUnit(seed + 13)
            val hA = hashUnit(seed + 19)

            var dMul = cfg.pressureSize.evaluate(pressure01) *
                cfg.speedSize.evaluate(1f - speedNorm) *
                cfg.touchSizeMod.evaluate(touchSize01)
            if (isStrokeStart) {
                val sd = cfg.startDiameterPct / 100f
                dMul *= sd + (1f - sd) * t
            }
            dMul *= (1f + hD * (cfg.diameterJitterPct / 100f))
            val diameter = (baseDiameter * dMul).coerceAtLeast(1f)

            var oMul = baseOpacity01 *
                cfg.pressureOpacity.evaluate(pressure01) *
                cfg.speedOpacity.evaluate(1f - speedNorm)
            if (isStrokeStart && startFactor > 0f) {
                val so = cfg.startOpacityPct / 100f
                oMul *= so + (1f - so) * t
            }
            oMul *= (1f + hO * (cfg.opacityJitterPct / 100f))
            val opacity = oMul.coerceIn(0.02f, 1f)

            val jitterPx = baseDiameter * (cfg.positionJitterPct / 100f)
            val px = x0 + (x1 - x0) * t + hX * jitterPx
            val py = y0 + (y1 - y0) * t + hY * jitterPx

            val baseA = if (cfg.angleMode == AngleMode.FOLLOW_STROKE) strokeAngle else cfg.baseAngleDeg
            val angle = baseA + hA * cfg.angleJitterDeg
            out.add(StampSample(px, py, diameter, opacity, angle))
        }
        return out
    }

    fun estimateStrokeCost(tip: BrushTipConfig, baseDiameter: Float, strokeLengthPx: Float): StrokeCostEstimate {
        val cfg = tip.sanitized()
        val step = max(1f, baseDiameter * (cfg.spacingPct / 100f))
        val stamps = (strokeLengthPx / step).roundToInt().coerceAtLeast(1)
        val perStampCost = 0.012f * (1f + cfg.blurSteps * 0.45f) * (1f + (baseDiameter / 80f))
        val ms = stamps * perStampCost
        return StrokeCostEstimate(stamps, ms, highLoadWarning = ms > 16f || stamps > 450)
    }

    fun serializeTipToTxt(tip: BrushTipConfig): String {
        val c = tip.sanitized()
        return buildString {
            appendLine("# FERRITE_SKETCH_TIP_V1")
            appendLine("id=${c.id}")
            appendLine("name=${c.name}")
            appendLine("shape=${c.shape.name}")
            appendLine("blendMode=${c.blendMode.name}")
            appendLine("spacingPct=${c.spacingPct}")
            appendLine("blurSteps=${c.blurSteps}")
            appendLine("angleMode=${c.angleMode.name}")
            appendLine("baseAngleDeg=${c.baseAngleDeg}")
            appendLine("angleJitterDeg=${c.angleJitterDeg}")
            appendLine("startDiameterPct=${c.startDiameterPct}")
            appendLine("startOpacityPct=${c.startOpacityPct}")
            appendLine("diameterJitterPct=${c.diameterJitterPct}")
            appendLine("opacityJitterPct=${c.opacityJitterPct}")
            appendLine("positionJitterPct=${c.positionJitterPct}")
            appendLine("stabilization=${c.stabilization}")
            appendLine("lagCompensation=${c.lagCompensation}")
            appendLine("pressureSize=${c.pressureSize.enabled},${c.pressureSize.strengthPct},${c.pressureSize.floorPct}")
            appendLine("pressureOpacity=${c.pressureOpacity.enabled},${c.pressureOpacity.strengthPct},${c.pressureOpacity.floorPct}")
            appendLine("speedSize=${c.speedSize.enabled},${c.speedSize.strengthPct},${c.speedSize.floorPct}")
            appendLine("speedOpacity=${c.speedOpacity.enabled},${c.speedOpacity.strengthPct},${c.speedOpacity.floorPct}")
            appendLine("touchSizeMod=${c.touchSizeMod.enabled},${c.touchSizeMod.strengthPct},${c.touchSizeMod.floorPct}")
        }
    }

    fun parseTipFromTxt(raw: String): BrushTipConfig? {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_TIP_TXT_BYTES) return null
        val map = mutableMapOf<String, String>()
        for (line in raw.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val idx = t.indexOf('=')
            if (idx <= 0) continue
            map[t.substring(0, idx).trim()] = t.substring(idx + 1).trim()
        }
        val name = map["name"] ?: return null
        fun parseMod(key: String, def: DynamicModifier): DynamicModifier {
            val parts = map[key]?.split(',') ?: return def
            if (parts.size != 3) return def
            return DynamicModifier(
                enabled = parts[0].toBooleanStrictOrNull() ?: def.enabled,
                strengthPct = (parts[1].toFloatOrNull() ?: def.strengthPct).coerceIn(0f, 100f),
                floorPct = (parts[2].toFloatOrNull() ?: def.floorPct).coerceIn(0f, 100f)
            )
        }
        return BrushTipConfig(
            id = map["id"] ?: "custom_${name.hashCode()}",
            name = name,
            shape = runCatching { StampShape.valueOf(map["shape"] ?: "") }.getOrDefault(StampShape.CIRCLE),
            blendMode = runCatching { BlendMode.valueOf(map["blendMode"] ?: "") }.getOrDefault(BlendMode.SRC_OVER),
            spacingPct = map["spacingPct"]?.toFloatOrNull() ?: 12f,
            blurSteps = map["blurSteps"]?.toIntOrNull() ?: 0,
            angleMode = runCatching { AngleMode.valueOf(map["angleMode"] ?: "") }.getOrDefault(AngleMode.FIXED),
            baseAngleDeg = map["baseAngleDeg"]?.toFloatOrNull() ?: 0f,
            angleJitterDeg = map["angleJitterDeg"]?.toFloatOrNull() ?: 0f,
            startDiameterPct = map["startDiameterPct"]?.toFloatOrNull() ?: 100f,
            startOpacityPct = map["startOpacityPct"]?.toFloatOrNull() ?: 100f,
            diameterJitterPct = map["diameterJitterPct"]?.toFloatOrNull() ?: 0f,
            opacityJitterPct = map["opacityJitterPct"]?.toFloatOrNull() ?: 0f,
            positionJitterPct = map["positionJitterPct"]?.toFloatOrNull() ?: 0f,
            stabilization = map["stabilization"]?.toFloatOrNull() ?: 0.2f,
            lagCompensation = map["lagCompensation"]?.toFloatOrNull() ?: 0.35f,
            pressureSize = parseMod("pressureSize", DynamicModifier(true, 75f, 20f)),
            pressureOpacity = parseMod("pressureOpacity", DynamicModifier(false, 50f, 30f)),
            speedSize = parseMod("speedSize", DynamicModifier(false, 40f, 35f)),
            speedOpacity = parseMod("speedOpacity", DynamicModifier(false, 30f, 45f)),
            touchSizeMod = parseMod("touchSizeMod", DynamicModifier(false, 35f, 40f)),
            isCustom = true
        ).sanitized()
    }

    // ---- Pure-Kotlin geometry, flood fill, resize & pixel-art helpers ----

    fun colorsWithinTolerance(argbA: Int, argbB: Int, tolerance0To255: Int): Boolean {
        val tol = tolerance0To255.coerceIn(0, 255)
        val da = abs(((argbA ushr 24) and 0xFF) - ((argbB ushr 24) and 0xFF))
        val dr = abs(((argbA ushr 16) and 0xFF) - ((argbB ushr 16) and 0xFF))
        val dg = abs(((argbA ushr 8) and 0xFF) - ((argbB ushr 8) and 0xFF))
        val db = abs((argbA and 0xFF) - (argbB and 0xFF))
        return max(max(da, dr), max(dg, db)) <= tol
    }

    data class ResizePlacement(
        val newWidth: Int,
        val newHeight: Int,
        val offsetX: Int,
        val offsetY: Int,
        val summary: String
    )

    fun computeResizePlacement(
        oldW: Int,
        oldH: Int,
        reqW: Int,
        reqH: Int,
        anchor: Anchor,
        lockAspect: Boolean,
        scaleContent: Boolean
    ): ResizePlacement {
        val safeOldW = oldW.coerceAtLeast(8)
        val safeOldH = oldH.coerceAtLeast(8)
        val targetW = reqW.coerceAtLeast(8)
        val targetH = if (lockAspect) {
            ((targetW.toDouble() * safeOldH.toDouble()) / safeOldW.toDouble()).roundToInt().coerceAtLeast(8)
        } else {
            reqH.coerceAtLeast(8)
        }
        val dx = targetW - safeOldW
        val dy = targetH - safeOldH
        val ox = when (anchor) {
            Anchor.TOP_LEFT, Anchor.CENTER_LEFT, Anchor.BOTTOM_LEFT -> 0
            Anchor.TOP_CENTER, Anchor.CENTER, Anchor.BOTTOM_CENTER -> dx / 2
            Anchor.TOP_RIGHT, Anchor.CENTER_RIGHT, Anchor.BOTTOM_RIGHT -> dx
        }
        val oy = when (anchor) {
            Anchor.TOP_LEFT, Anchor.TOP_CENTER, Anchor.TOP_RIGHT -> 0
            Anchor.CENTER_LEFT, Anchor.CENTER, Anchor.CENTER_RIGHT -> dy / 2
            Anchor.BOTTOM_LEFT, Anchor.BOTTOM_CENTER, Anchor.BOTTOM_RIGHT -> dy
        }
        val verb = if (scaleContent) "Scale artwork" else when {
            dx >= 0 && dy >= 0 -> "Extend canvas"
            dx <= 0 && dy <= 0 -> "Crop canvas"
            else -> "Crop & extend"
        }
        return ResizePlacement(targetW, targetH, ox, oy, "$verb: ${safeOldW}x${safeOldH} -> ${targetW}x${targetH} px")
    }

    fun computeArrowHeadPoints(
        x0: Float, y0: Float,
        x1: Float, y1: Float,
        headLen: Float,
        halfAngleDeg: Float = 28f
    ): Pair<Pair<Float, Float>, Pair<Float, Float>> {
        val baseAngle = atan2((y0 - y1).toDouble(), (x0 - x1).toDouble())
        val delta = halfAngleDeg * PI / 180.0
        val p1 = Pair((x1 + cos(baseAngle + delta) * headLen).toFloat(), (y1 + sin(baseAngle + delta) * headLen).toFloat())
        val p2 = Pair((x1 + cos(baseAngle - delta) * headLen).toFloat(), (y1 + sin(baseAngle - delta) * headLen).toFloat())
        return Pair(p1, p2)
    }

    fun computePixelArtExportSize(canvasW: Int, canvasH: Int, integerScale: Int): Pair<Int, Int> {
        val s = integerScale.coerceIn(1, 32)
        return Pair(canvasW.coerceAtLeast(8) * s, canvasH.coerceAtLeast(8) * s)
    }

    fun formatDimensionPx(x0: Float, y0: Float, x1: Float, y1: Float): String {
        val d = sqrt((x1 - x0) * (x1 - x0) + (y1 - y0) * (y1 - y0))
        return "${d.roundToInt()} px"
    }

    fun computeHexGridCenters(width: Int, height: Int, cellSize: Float): List<Pair<Float, Float>> {
        val r = cellSize.coerceAtLeast(8f)
        val dx = r * 1.5f
        val dy = (r * sqrt(3.0)).toFloat()
        val pts = mutableListOf<Pair<Float, Float>>()
        var col = 0
        var x = 0f
        while (x <= width + r && pts.size < 4000) {
            val yOffset = if (col % 2 == 1) dy / 2f else 0f
            var y = yOffset
            while (y <= height + r && pts.size < 4000) {
                pts.add(Pair(x, y))
                y += dy
            }
            x += dx
            col++
        }
        return pts
    }

    enum class SymmetryMode {
        OFF,
        MIRROR_X,
        MIRROR_Y,
        QUAD
    }

    fun mirrorPoints(
        x: Float,
        y: Float,
        canvasW: Int,
        canvasH: Int,
        mode: SymmetryMode
    ): List<Pair<Float, Float>> {
        val mx = canvasW.toFloat() - x
        val my = canvasH.toFloat() - y
        return when (mode) {
            SymmetryMode.OFF -> listOf(Pair(x, y))
            SymmetryMode.MIRROR_X -> listOf(Pair(x, y), Pair(mx, y))
            SymmetryMode.MIRROR_Y -> listOf(Pair(x, y), Pair(x, my))
            SymmetryMode.QUAD -> listOf(Pair(x, y), Pair(mx, y), Pair(x, my), Pair(mx, my))
        }
    }

    data class FloodFillBounds(val minX: Int, val minY: Int, val maxX: Int, val maxY: Int) {
        val width: Int get() = (maxX - minX + 1).coerceAtLeast(1)
        val height: Int get() = (maxY - minY + 1).coerceAtLeast(1)
    }

    /**
     * Non-recursive primitive IntArray scanline flood fill (zero boxed ArrayDeque allocations).
     */
    fun scanlineFloodFill(
        refPx: IntArray,
        dstPx: IntArray,
        w: Int,
        h: Int,
        seedX: Int,
        seedY: Int,
        fillColor: Int,
        tolerance0To255: Int,
        compareAgainstSeedColor: Boolean = true,
        overrideSeedColor: Int? = null
    ): FloodFillBounds? {
        if (w <= 0 || h <= 0 || refPx.size < w * h || dstPx.size < w * h) return null
        if (seedX !in 0 until w || seedY !in 0 until h) return null
        val seedColor = overrideSeedColor ?: refPx[seedY * w + seedX]
        if (compareAgainstSeedColor && colorsWithinTolerance(seedColor, fillColor, 0)) {
            return null
        }

        val visited = BooleanArray(w * h)
        var sp = 0
        var stack = IntArray(max(256, min(w * h, 4096) * 2))
        fun pushSpan(x: Int, y: Int) {
            if (sp + 2 > stack.size) {
                stack = stack.copyOf(stack.size * 2)
            }
            stack[sp++] = x
            stack[sp++] = y
        }

        pushSpan(seedX, seedY)
        var minX = seedX
        var maxX = seedX
        var minY = seedY
        var maxY = seedY
        var touched = false

        while (sp > 0) {
            val sy = stack[--sp]
            val sx = stack[--sp]
            if (sy !in 0 until h || sx !in 0 until w) continue
            val rowOff = sy * w
            if (visited[rowOff + sx] || !colorsWithinTolerance(refPx[rowOff + sx], seedColor, tolerance0To255)) {
                continue
            }

            var lx = sx
            while (lx > 0 && !visited[rowOff + lx - 1] && colorsWithinTolerance(refPx[rowOff + lx - 1], seedColor, tolerance0To255)) {
                lx--
            }
            var rx = sx
            while (rx + 1 < w && !visited[rowOff + rx + 1] && colorsWithinTolerance(refPx[rowOff + rx + 1], seedColor, tolerance0To255)) {
                rx++
            }

            if (lx < minX) minX = lx
            if (rx > maxX) maxX = rx
            if (sy < minY) minY = sy
            if (sy > maxY) maxY = sy

            var spanAbove = false
            var spanBelow = false
            for (x in lx..rx) {
                val idx = rowOff + x
                visited[idx] = true
                dstPx[idx] = fillColor
                touched = true

                if (sy > 0) {
                    val upMatch = !visited[idx - w] && colorsWithinTolerance(refPx[idx - w], seedColor, tolerance0To255)
                    if (!spanAbove && upMatch) {
                        pushSpan(x, sy - 1)
                        spanAbove = true
                    } else if (spanAbove && !upMatch) {
                        spanAbove = false
                    }
                }
                if (sy + 1 < h) {
                    val downMatch = !visited[idx + w] && colorsWithinTolerance(refPx[idx + w], seedColor, tolerance0To255)
                    if (!spanBelow && downMatch) {
                        pushSpan(x, sy + 1)
                        spanBelow = true
                    } else if (spanBelow && !downMatch) {
                        spanBelow = false
                    }
                }
            }
        }
        return if (touched) FloodFillBounds(minX, minY, maxX, maxY) else null
    }

    /**
     * Edge-seeded background removal: flood-fills strictly from the image border inward so interior
     * enclosed white highlights (like eyes or reflections) remain untouched.
     */
    fun removeEdgeBackground(
        px: IntArray,
        w: Int,
        h: Int,
        tolerance0To255: Int = 34,
        replacementColor: Int = 0
    ): Int {
        if (w <= 0 || h <= 0 || px.size < w * h) return 0
        val corners = intArrayOf(
            px[0],
            px[w - 1],
            px[(h - 1) * w],
            px[(h - 1) * w + (w - 1)]
        )
        // Pick most common corner color as edge background key
        var keyColor = corners[0]
        var bestScore = -1
        for (c in corners) {
            var score = 0
            for (other in corners) if (colorsWithinTolerance(c, other, tolerance0To255)) score++
            if (score > bestScore) {
                bestScore = score
                keyColor = c
            }
        }
        val ref = px.copyOf()
        val visited = BooleanArray(w * h)
        var sp = 0
        var stack = IntArray(max(256, (w + h) * 4))
        fun pushSeed(x: Int, y: Int) {
            val idx = y * w + x
            if (visited[idx]) return
            if (!colorsWithinTolerance(ref[idx], keyColor, tolerance0To255)) return
            if (sp + 2 > stack.size) stack = stack.copyOf(stack.size * 2)
            stack[sp++] = x
            stack[sp++] = y
        }
        for (x in 0 until w) {
            pushSeed(x, 0)
            pushSeed(x, h - 1)
        }
        for (y in 0 until h) {
            pushSeed(0, y)
            pushSeed(w - 1, y)
        }
        var cleared = 0
        while (sp > 0) {
            val sy = stack[--sp]
            val sx = stack[--sp]
            val rowOff = sy * w
            if (visited[rowOff + sx] || !colorsWithinTolerance(ref[rowOff + sx], keyColor, tolerance0To255)) continue
            var lx = sx
            while (lx > 0 && !visited[rowOff + lx - 1] && colorsWithinTolerance(ref[rowOff + lx - 1], keyColor, tolerance0To255)) lx--
            var rx = sx
            while (rx + 1 < w && !visited[rowOff + rx + 1] && colorsWithinTolerance(ref[rowOff + rx + 1], keyColor, tolerance0To255)) rx++
            var above = false
            var below = false
            for (x in lx..rx) {
                val idx = rowOff + x
                visited[idx] = true
                if (px[idx] != replacementColor) {
                    px[idx] = replacementColor
                    cleared++
                }
                if (sy > 0) {
                    val m = !visited[idx - w] && colorsWithinTolerance(ref[idx - w], keyColor, tolerance0To255)
                    if (!above && m) {
                        if (sp + 2 > stack.size) stack = stack.copyOf(stack.size * 2)
                        stack[sp++] = x; stack[sp++] = sy - 1; above = true
                    } else if (above && !m) above = false
                }
                if (sy + 1 < h) {
                    val m = !visited[idx + w] && colorsWithinTolerance(ref[idx + w], keyColor, tolerance0To255)
                    if (!below && m) {
                        if (sp + 2 > stack.size) stack = stack.copyOf(stack.size * 2)
                        stack[sp++] = x; stack[sp++] = sy + 1; below = true
                    } else if (below && !m) below = false
                }
            }
        }
        return cleared
    }

    data class ExifTransformSpec(val rotateDeg: Float, val scaleX: Float, val scaleY: Float) {
        val isIdentity: Boolean get() = rotateDeg == 0f && scaleX == 1f && scaleY == 1f
    }

    /**
     * Pure EXIF orientation transform mapping (constants match androidx/android ExifInterface 1..8).
     */
    fun exifTransformForOrientation(orientation: Int): ExifTransformSpec = when (orientation) {
        2 -> ExifTransformSpec(0f, -1f, 1f)     // FLIP_HORIZONTAL
        3 -> ExifTransformSpec(180f, 1f, 1f)    // ROTATE_180
        4 -> ExifTransformSpec(0f, 1f, -1f)     // FLIP_VERTICAL
        5 -> ExifTransformSpec(90f, -1f, 1f)    // TRANSPOSE
        6 -> ExifTransformSpec(90f, 1f, 1f)     // ROTATE_90
        7 -> ExifTransformSpec(270f, -1f, 1f)   // TRANSVERSE
        8 -> ExifTransformSpec(270f, 1f, 1f)    // ROTATE_270
        else -> ExifTransformSpec(0f, 1f, 1f)
    }

    fun computeSampleSize(srcW: Int, srcH: Int, maxEdge: Int = 4096): Int {
        if (srcW <= 0 || srcH <= 0 || maxEdge <= 0) return 1
        var sample = 1
        var w = srcW
        var h = srcH
        while (max(w, h) > maxEdge && sample < 64) {
            sample *= 2
            w /= 2
            h /= 2
        }
        return sample
    }

    // ---- v7.2 Pure-Kotlin Perspective Rulers, Cubic Bezier, Comic Grids & Stylus Tilt ----

    enum class PerspectiveMode {
        OFF,
        ONE_POINT,
        TWO_POINT
    }

    data class Point2D(val x: Float, val y: Float)

    data class PanelRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

    fun computePerspectiveRays(
        vpX: Float,
        vpY: Float,
        canvasW: Int,
        canvasH: Int,
        rayCount: Int = 12
    ): List<Pair<Point2D, Point2D>> {
        val count = rayCount.coerceIn(4, 36)
        val diag = sqrt((canvasW * canvasW + canvasH * canvasH).toDouble()).toFloat().coerceAtLeast(100f) * 1.4f
        val rays = ArrayList<Pair<Point2D, Point2D>>(count)
        for (i in 0 until count) {
            val angle = (2.0 * PI * i) / count.toDouble()
            val ex = vpX + (cos(angle) * diag).toFloat()
            val ey = vpY + (sin(angle) * diag).toFloat()
            rays.add(Point2D(vpX, vpY) to Point2D(ex, ey))
        }
        return rays
    }

    /**
     * Snaps segment endpoint (x1, y1) toward the nearest ray from VP1 (or VP2 in 2-point mode),
     * or vertical/horizontal guides if closer than the vanishing point rays.
     */
    fun snapPointToPerspective(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        vp1X: Float,
        vp1Y: Float,
        vp2X: Float? = null,
        vp2Y: Float? = null
    ): Pair<Float, Float> {
        val segDx = x1 - x0
        val segDy = y1 - y0
        val segLen = sqrt(segDx * segDx + segDy * segDy)
        if (segLen < 2f) return x1 to y1

        var bestDirX = 1f
        var bestDirY = 0f
        var bestAbsDot = -1f

        fun considerDir(dx: Float, dy: Float) {
            val len = sqrt(dx * dx + dy * dy)
            if (len < 1e-4f) return
            val nx = dx / len
            val ny = dy / len
            val dot = (segDx * nx + segDy * ny) / segLen
            val ad = abs(dot)
            if (ad > bestAbsDot) {
                bestAbsDot = ad
                val sign = if (dot >= 0f) 1f else -1f
                bestDirX = nx * sign
                bestDirY = ny * sign
            }
        }

        considerDir(vp1X - x0, vp1Y - y0)
        if (vp2X != null && vp2Y != null) {
            considerDir(vp2X - x0, vp2Y - y0)
            // Vertical architectural edge in 2-point perspective
            considerDir(0f, 1f)
        } else {
            // Horizontal & vertical edges in 1-point perspective
            considerDir(1f, 0f)
            considerDir(0f, 1f)
        }

        val proj = segDx * bestDirX + segDy * bestDirY
        return (x0 + bestDirX * proj) to (y0 + bestDirY * proj)
    }

    fun sampleCubicBezier(
        p0: Point2D,
        c1: Point2D,
        c2: Point2D,
        p1: Point2D,
        steps: Int = 24
    ): List<Point2D> {
        val n = steps.coerceIn(4, 96)
        val out = ArrayList<Point2D>(n + 1)
        for (i in 0..n) {
            val t = i.toFloat() / n.toFloat()
            val u = 1f - t
            val tt = t * t
            val uu = u * u
            val uuu = uu * u
            val ttt = tt * t
            val x = uuu * p0.x + 3f * uu * t * c1.x + 3f * u * tt * c2.x + ttt * p1.x
            val y = uuu * p0.y + 3f * uu * t * c1.y + 3f * u * tt * c2.y + ttt * p1.y
            out.add(Point2D(x, y))
        }
        return out
    }

    fun computeComicPanels(
        canvasW: Int,
        canvasH: Int,
        panelCount: Int,
        gutterPx: Float = 18f,
        marginPx: Float = 24f
    ): List<PanelRect> {
        val w = canvasW.toFloat().coerceAtLeast(64f)
        val h = canvasH.toFloat().coerceAtLeast(64f)
        val m = marginPx.coerceIn(0f, min(w, h) * 0.15f)
        val g = gutterPx.coerceIn(2f, min(w, h) * 0.08f)
        val innerW = (w - m * 2f).coerceAtLeast(20f)
        val innerH = (h - m * 2f).coerceAtLeast(20f)
        val out = ArrayList<PanelRect>()
        when (panelCount) {
            2 -> {
                val ph = (innerH - g) / 2f
                out.add(PanelRect(m, m, m + innerW, m + ph))
                out.add(PanelRect(m, m + ph + g, m + innerW, m + innerH))
            }
            3 -> {
                val topH = (innerH - g) * 0.45f
                val botH = innerH - g - topH
                val halfW = (innerW - g) / 2f
                out.add(PanelRect(m, m, m + innerW, m + topH))
                out.add(PanelRect(m, m + topH + g, m + halfW, m + topH + g + botH))
                out.add(PanelRect(m + halfW + g, m + topH + g, m + innerW, m + topH + g + botH))
            }
            6 -> {
                val colW = (innerW - g) / 2f
                val rowH = (innerH - g * 2f) / 3f
                for (r in 0 until 3) {
                    val top = m + r * (rowH + g)
                    out.add(PanelRect(m, top, m + colW, top + rowH))
                    out.add(PanelRect(m + colW + g, top, m + innerW, top + rowH))
                }
            }
            else -> { // 4-panel classic 2x2 grid
                val colW = (innerW - g) / 2f
                val rowH = (innerH - g) / 2f
                out.add(PanelRect(m, m, m + colW, m + rowH))
                out.add(PanelRect(m + colW + g, m, m + innerW, m + rowH))
                out.add(PanelRect(m, m + rowH + g, m + colW, m + innerH))
                out.add(PanelRect(m + colW + g, m + rowH + g, m + innerW, m + innerH))
            }
        }
        return out
    }

    fun computeTiltBrushAngle(baseAngleDeg: Float, tiltRad: Float, orientationRad: Float): Float {
        if (tiltRad <= 0.08f) return baseAngleDeg
        val orientDeg = (orientationRad * 180.0 / PI).toFloat()
        val weight = ((tiltRad - 0.08f) / 1.1f).coerceIn(0f, 1f)
        return baseAngleDeg * (1f - weight) + orientDeg * weight
    }
}
