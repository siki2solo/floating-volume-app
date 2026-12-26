package com.example.floatingvolume.sketch

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin

/**
 * Pure-Kotlin precision aids, snapping rules, straightedge/ellipse guides,
 * radial Mandala symmetry (2..16 slices + mirror), and 5x eyedropper loupe formatting.
 */
object SketchRulersOverlay {

    data class Pt(val x: Float, val y: Float)

    data class StraightedgeRuler(
        var centerX: Float,
        var centerY: Float,
        var angleDeg: Float = 0f,
        var lengthPx: Float = 520f,
        var enabled: Boolean = false
    ) {
        fun snapPointToEdge(x: Float, y: Float): Pt {
            if (!enabled) return Pt(x, y)
            val rad = Math.toRadians(angleDeg.toDouble())
            val ux = cos(rad).toFloat()
            val uy = sin(rad).toFloat()
            val proj = (x - centerX) * ux + (y - centerY) * uy
            val half = lengthPx * 0.5f
            val clamped = proj.coerceIn(-half, half)
            return Pt(centerX + ux * clamped, centerY + uy * clamped)
        }
    }

    data class EllipseGuide(
        var centerX: Float,
        var centerY: Float,
        var radiusX: Float = 180f,
        var radiusY: Float = 180f,
        var enabled: Boolean = false
    ) {
        fun snapPointToRim(x: Float, y: Float): Pt {
            if (!enabled) return Pt(x, y)
            val rx = radiusX.coerceAtLeast(10f)
            val ry = radiusY.coerceAtLeast(10f)
            val angle = atan2(((y - centerY) / ry).toDouble(), ((x - centerX) / rx).toDouble())
            return Pt(
                centerX + (cos(angle) * rx).toFloat(),
                centerY + (sin(angle) * ry).toFloat()
            )
        }
    }

    /**
     * Snaps a vector (dx, dy) from origin to the nearest stepDeg increment (0 disables).
     */
    fun snapAngle(startX: Float, startY: Float, endX: Float, endY: Float, stepDeg: Int): Pt {
        if (stepDeg <= 0) return Pt(endX, endY)
        val dx = endX - startX
        val dy = endY - startY
        val dist = hypot(dx, dy)
        if (dist < 1e-4f) return Pt(endX, endY)
        val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
        val snappedDeg = round(deg / stepDeg.toDouble()) * stepDeg.toDouble()
        val rad = Math.toRadians(snappedDeg)
        return Pt(
            startX + (cos(rad) * dist).toFloat(),
            startY + (sin(rad) * dist).toFloat()
        )
    }

    fun snapToGrid(x: Float, y: Float, gridStepPx: Float, enabled: Boolean): Pt {
        if (!enabled || gridStepPx <= 1f) return Pt(x, y)
        return Pt(
            round(x / gridStepPx) * gridStepPx,
            round(y / gridStepPx) * gridStepPx
        )
    }

    /**
     * Generates N-fold rotational mandala points (2..16 slices) plus optional mirror fold.
     */
    fun mandalaPoints(
        x: Float,
        y: Float,
        centerX: Float,
        centerY: Float,
        rawSlices: Int,
        mirror: Boolean
    ): List<Pt> {
        val slices = rawSlices.coerceIn(2, 16)
        val dx = x - centerX
        val dy = y - centerY
        val out = ArrayList<Pt>(if (mirror) slices * 2 else slices)
        val step = (2.0 * PI) / slices.toDouble()
        for (i in 0 until slices) {
            val a = i * step
            val c = cos(a).toFloat()
            val s = sin(a).toFloat()
            val rx = dx * c - dy * s
            val ry = dx * s + dy * c
            out.add(Pt(centerX + rx, centerY + ry))
            if (mirror) {
                val mx = -dx * c - dy * s
                val my = -dx * s + dy * c
                out.add(Pt(centerX + mx, centerY + my))
            }
        }
        return out
    }

    fun formatHexRgb(argb: Int): String = String.format(java.util.Locale.US, "#%06X", argb and 0xFFFFFF)

    fun formatRotationBadge(rotationDeg: Float): String {
        val norm = ((rotationDeg % 360f) + 360f) % 360f
        val signed = if (norm > 180f) norm - 360f else norm
        return String.format(java.util.Locale.US, "%.0f°", signed)
    }
}
