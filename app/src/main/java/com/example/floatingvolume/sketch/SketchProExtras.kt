package com.example.floatingvolume.sketch

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure-Kotlin Sketch Pro math helpers:
 * - Catmull-Rom streamline stroke smoothing
 * - 4-point stylus pressure curve evaluator
 * - LayerGroup metadata & clipping-mask stacking resolver
 * - Selection Invert / Grow / Shrink / Feather mask ops
 * - Polygon, Star, Speech Bubble & Arc vertex generators
 * - Smudge & Clone Stamp helpers + History timeline labels
 */
object SketchProExtras {

    data class Pt(val x: Float, val y: Float)

    data class LayerGroup(
        val id: String,
        var name: String,
        var visible: Boolean = true,
        var opacity: Int = 255,
        var collapsed: Boolean = false
    )

    data class PressureCurve4Pt(
        val p0: Float = 0f,
        val p1: Float = 0.33f,
        val p2: Float = 0.67f,
        val p3: Float = 1f
    ) {
        fun evaluate(rawPressure: Float): Float {
            val t = rawPressure.coerceIn(0f, 1f)
            val a = p0.coerceIn(0f, 1f)
            val b = p1.coerceIn(0f, 1f)
            val c = p2.coerceIn(0f, 1f)
            val d = p3.coerceIn(0f, 1f)
            return when {
                t < 1f / 3f -> a + (b - a) * (t * 3f)
                t < 2f / 3f -> b + (c - b) * ((t - 1f / 3f) * 3f)
                else -> c + (d - c) * ((t - 2f / 3f) * 3f)
            }.coerceIn(0f, 1f)
        }

        companion object {
            val SOFT = PressureCurve4Pt(0.05f, 0.55f, 0.85f, 1f)
            val LINEAR = PressureCurve4Pt(0f, 0.33f, 0.67f, 1f)
            val FIRM = PressureCurve4Pt(0f, 0.14f, 0.46f, 1f)
            val INK_SPIKE = PressureCurve4Pt(0f, 0.10f, 0.88f, 1f)
        }
    }

    /**
     * Smooths a polyline via Catmull-Rom spline subdivision, blended by streamlinePct (0..100).
     */
    fun smoothCatmullRom(points: List<Pt>, streamlinePct: Int = 60, subdivisions: Int = 4): List<Pt> {
        if (points.size < 3 || streamlinePct <= 0) return points
        val alpha = (streamlinePct / 100f).coerceIn(0f, 1f)
        val steps = subdivisions.coerceIn(1, 8)
        val out = ArrayList<Pt>(points.size * steps)
        out.add(points.first())
        for (i in 0 until points.lastIndex) {
            val p0 = points[max(0, i - 1)]
            val p1 = points[i]
            val p2 = points[i + 1]
            val p3 = points[min(points.lastIndex, i + 2)]
            for (s in 1..steps) {
                val t = s.toFloat() / steps.toFloat()
                val t2 = t * t
                val t3 = t2 * t
                val cx = 0.5f * ((2f * p1.x) + (-p0.x + p2.x) * t +
                    (2f * p0.x - 5f * p1.x + 4f * p2.x - p3.x) * t2 +
                    (-p0.x + 3f * p1.x - 3f * p2.x + p3.x) * t3)
                val cy = 0.5f * ((2f * p1.y) + (-p0.y + p2.y) * t +
                    (2f * p0.y - 5f * p1.y + 4f * p2.y - p3.y) * t2 +
                    (-p0.y + 3f * p1.y - 3f * p2.y + p3.y) * t3)
                val lx = p1.x + (p2.x - p1.x) * t
                val ly = p1.y + (p2.y - p1.y) * t
                out.add(Pt(lx + (cx - lx) * alpha, ly + (cy - ly) * alpha))
            }
        }
        return out
    }

    /**
     * Resolves stacked clipping mask base-layer indices (-1 if unclipped).
     */
    fun resolveClippingBases(clippedFlags: List<Boolean>): IntArray {
        val out = IntArray(clippedFlags.size) { -1 }
        var lastBase = -1
        for (i in clippedFlags.indices) {
            if (!clippedFlags[i]) {
                lastBase = i
                out[i] = -1
            } else {
                out[i] = lastBase
            }
        }
        return out
    }

    fun invertSelection(mask: BooleanArray): BooleanArray = BooleanArray(mask.size) { !mask[it] }

    fun growSelection(mask: BooleanArray, width: Int, height: Int, radiusPx: Int = 1): BooleanArray {
        val r = radiusPx.coerceIn(1, 8)
        val out = mask.copyOf()
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (mask[y * width + x]) {
                    val y0 = max(0, y - r)
                    val y1 = min(height - 1, y + r)
                    val x0 = max(0, x - r)
                    val x1 = min(width - 1, x + r)
                    for (ny in y0..y1) {
                        for (nx in x0..x1) out[ny * width + nx] = true
                    }
                }
            }
        }
        return out
    }

    fun shrinkSelection(mask: BooleanArray, width: Int, height: Int, radiusPx: Int = 1): BooleanArray {
        val r = radiusPx.coerceIn(1, 8)
        val out = BooleanArray(mask.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var all = true
                val y0 = max(0, y - r)
                val y1 = min(height - 1, y + r)
                val x0 = max(0, x - r)
                val x1 = min(width - 1, x + r)
                if (x - r < 0 || y - r < 0 || x + r >= width || y + r >= height) {
                    all = false
                } else {
                    loop@ for (ny in y0..y1) {
                        for (nx in x0..x1) {
                            if (!mask[ny * width + nx]) {
                                all = false
                                break@loop
                            }
                        }
                    }
                }
                out[y * width + x] = all
            }
        }
        return out
    }

    fun featherSelection(mask: BooleanArray, width: Int, height: Int, radiusPx: Int = 2): FloatArray {
        val r = radiusPx.coerceIn(1, 6)
        val out = FloatArray(mask.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var sum = 0
                var count = 0
                val y0 = max(0, y - r)
                val y1 = min(height - 1, y + r)
                val x0 = max(0, x - r)
                val x1 = min(width - 1, x + r)
                for (ny in y0..y1) {
                    for (nx in x0..x1) {
                        count++
                        if (mask[ny * width + nx]) sum++
                    }
                }
                out[y * width + x] = if (count > 0) sum.toFloat() / count.toFloat() else 0f
            }
        }
        return out
    }

    fun polygonVertices(cx: Float, cy: Float, radius: Float, rawSides: Int): List<Pt> {
        val sides = rawSides.coerceIn(3, 12)
        val r = radius.coerceAtLeast(1f)
        return List(sides) { i ->
            val a = -PI / 2.0 + (2.0 * PI * i) / sides
            Pt(cx + (cos(a) * r).toFloat(), cy + (sin(a) * r).toFloat())
        }
    }

    fun starVertices(cx: Float, cy: Float, outerR: Float, rawPoints: Int, innerRatio: Float = 0.45f): List<Pt> {
        val pts = rawPoints.coerceIn(4, 12)
        val ro = outerR.coerceAtLeast(2f)
        val ri = ro * innerRatio.coerceIn(0.2f, 0.85f)
        return List(pts * 2) { i ->
            val a = -PI / 2.0 + (PI * i) / pts
            val r = if (i % 2 == 0) ro else ri
            Pt(cx + (cos(a) * r).toFloat(), cy + (sin(a) * r).toFloat())
        }
    }

    fun speechBubbleOutline(left: Float, top: Float, right: Float, bottom: Float, tailTipX: Float, tailTipY: Float): List<Pt> {
        val l = min(left, right)
        val r = max(left, right)
        val t = min(top, bottom)
        val b = max(top, bottom)
        val midX = (l + r) * 0.5f
        val baseW = ((r - l) * 0.14f).coerceIn(8f, 48f)
        return listOf(
            Pt(l, t),
            Pt(r, t),
            Pt(r, b),
            Pt(midX + baseW, b),
            Pt(tailTipX, tailTipY),
            Pt(midX - baseW, b),
            Pt(l, b)
        )
    }

    fun smudgeBlendColor(dstArgb: Int, carryArgb: Int, wetnessPct: Int): Int {
        val w = (wetnessPct / 100f).coerceIn(0f, 1f)
        return SketchGradientTool.lerpArgb(dstArgb, carryArgb, w)
    }

    fun formatHistoryLabel(toolName: String, stepNumber: Int): String = "#$stepNumber · $toolName"
}
