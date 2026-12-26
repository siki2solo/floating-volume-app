package com.example.floatingvolume.sketch

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Multi-stop procedural gradient engine (Linear, Radial, Sweep/Conical, Reflected)
 * with 2..5 color+opacity stops, presets, and optional ordered Bayer-style dithering.
 */
object SketchGradientTool {

    enum class Mode(val label: String) {
        LINEAR("Linear"),
        RADIAL("Radial"),
        SWEEP("Sweep"),
        REFLECTED("Reflected")
    }

    data class Stop(val position: Float, val argb: Int)

    data class Preset(val id: String, val label: String, val stops: List<Stop>)

    val PRESETS: List<Preset> = listOf(
        Preset(
            "sky", "Sky",
            listOf(Stop(0f, 0xFF0EA5E9.toInt()), Stop(0.6f, 0xFF7DD3FC.toInt()), Stop(1f, 0xFFE0F2FE.toInt()))
        ),
        Preset(
            "sunset", "Sunset",
            listOf(Stop(0f, 0xFF4C1D95.toInt()), Stop(0.45f, 0xFFDB2777.toInt()), Stop(1f, 0xFFF59E0B.toInt()))
        ),
        Preset(
            "neon_cyan", "Neon Cyan",
            listOf(Stop(0f, 0xFF020617.toInt()), Stop(0.5f, 0xFF06B6D4.toInt()), Stop(1f, 0xFF67E8F9.toInt()))
        ),
        Preset(
            "bw_fade", "B&W Fade",
            listOf(Stop(0f, 0xFF000000.toInt()), Stop(1f, 0xFFFFFFFF.toInt()))
        ),
        Preset(
            "fg_clear", "FG → Clear",
            listOf(Stop(0f, 0xFF06B6D4.toInt()), Stop(1f, 0x0006B6D4))
        )
    )

    fun normalizeStops(stops: List<Stop>): List<Stop> {
        if (stops.isEmpty()) return PRESETS[0].stops
        val clamped = stops.take(5).map { Stop(it.position.coerceIn(0f, 1f), it.argb) }
            .sortedBy { it.position }
        return if (clamped.size == 1) listOf(clamped[0], clamped[0].copy(position = 1f)) else clamped
    }

    fun evaluateColorAt(rawStops: List<Stop>, rawT: Float): Int {
        val stops = normalizeStops(rawStops)
        val t = rawT.coerceIn(0f, 1f)
        if (t <= stops.first().position) return stops.first().argb
        if (t >= stops.last().position) return stops.last().argb
        for (i in 0 until stops.lastIndex) {
            val a = stops[i]
            val b = stops[i + 1]
            if (t in a.position..b.position) {
                val span = (b.position - a.position).coerceAtLeast(1e-5f)
                val f = ((t - a.position) / span).coerceIn(0f, 1f)
                return lerpArgb(a.argb, b.argb, f)
            }
        }
        return stops.last().argb
    }

    fun sampleT(
        mode: Mode,
        x: Float,
        y: Float,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float
    ): Float {
        val dx = endX - startX
        val dy = endY - startY
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-4f) return 0f
        return when (mode) {
            Mode.LINEAR -> {
                (((x - startX) * dx + (y - startY) * dy) / lenSq).coerceIn(0f, 1f)
            }
            Mode.RADIAL -> {
                val radius = hypot(dx, dy).coerceAtLeast(1f)
                (hypot(x - startX, y - startY) / radius).coerceIn(0f, 1f)
            }
            Mode.SWEEP -> {
                val baseAngle = atan2(dy.toDouble(), dx.toDouble())
                val curAngle = atan2((y - startY).toDouble(), (x - startX).toDouble())
                var delta = curAngle - baseAngle
                while (delta < 0.0) delta += 2.0 * PI
                while (delta >= 2.0 * PI) delta -= 2.0 * PI
                (delta / (2.0 * PI)).toFloat().coerceIn(0f, 1f)
            }
            Mode.REFLECTED -> {
                val proj = ((x - startX) * dx + (y - startY) * dy) / lenSq
                val mirrored = abs(proj)
                val period = mirrored % 2f
                (if (period > 1f) 2f - period else period).coerceIn(0f, 1f)
            }
        }
    }

    fun renderToPixels(
        width: Int,
        height: Int,
        mode: Mode,
        stops: List<Stop>,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        dither: Boolean = true
    ): IntArray {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val norm = normalizeStops(stops)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                var t = sampleT(mode, x.toFloat(), y.toFloat(), startX, startY, endX, endY)
                if (dither) {
                    val bayer = (((x and 1) shl 1) or (y and 1)) - 1.5f
                    t = (t + bayer * (1f / 512f)).coerceIn(0f, 1f)
                }
                out[rowOff + x] = evaluateColorAt(norm, t)
            }
        }
        return out
    }

    fun lerpArgb(c0: Int, c1: Int, f: Float): Int {
        val a0 = (c0 ushr 24) and 0xFF
        val r0 = (c0 ushr 16) and 0xFF
        val g0 = (c0 ushr 8) and 0xFF
        val b0 = c0 and 0xFF
        val a1 = (c1 ushr 24) and 0xFF
        val r1 = (c1 ushr 16) and 0xFF
        val g1 = (c1 ushr 8) and 0xFF
        val b1 = c1 and 0xFF
        val a = (a0 + (a1 - a0) * f).toInt().coerceIn(0, 255)
        val r = (r0 + (r1 - r0) * f).toInt().coerceIn(0, 255)
        val g = (g0 + (g1 - g0) * f).toInt().coerceIn(0, 255)
        val b = (b0 + (b1 - b0) * f).toInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}
