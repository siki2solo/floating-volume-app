package com.example.floatingvolume.sketch

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin non-destructive pixel filter kernels, color-blindness/value-check modes,
 * sticker Outline & Drop Shadow generators, and median-cut 8-color palette extraction.
 */
object SketchLayerFilters {

    enum class ValueCheckMode(val label: String) {
        OFF("Off"),
        GRAYSCALE("Value Gray"),
        DEUTERANOPIA("Deuteranopia"),
        PROTANOPIA("Protanopia")
    }

    fun applyLevels(pixels: IntArray, blackPt: Float, gamma: Float, whitePt: Float): IntArray {
        val b = blackPt.coerceIn(0f, 0.9f)
        val w = whitePt.coerceIn(b + 0.05f, 1f)
        val invGamma = 1f / gamma.coerceIn(0.25f, 3.5f)
        val lut = IntArray(256) { i ->
            val norm = ((i / 255f) - b) / (w - b)
            val clamped = norm.coerceIn(0f, 1f)
            (clamped.pow(invGamma) * 255f).roundToInt().coerceIn(0, 255)
        }
        return IntArray(pixels.size) { idx ->
            val p = pixels[idx]
            val a = (p ushr 24) and 0xFF
            val r = lut[(p ushr 16) and 0xFF]
            val g = lut[(p ushr 8) and 0xFF]
            val bl = lut[p and 0xFF]
            (a shl 24) or (r shl 16) or (g shl 8) or bl
        }
    }

    fun applyColorBalance(pixels: IntArray, cyanRed: Float, magentaGreen: Float, yellowBlue: Float): IntArray {
        val dr = (cyanRed.coerceIn(-1f, 1f) * 60f).roundToInt()
        val dg = (magentaGreen.coerceIn(-1f, 1f) * 60f).roundToInt()
        val db = (yellowBlue.coerceIn(-1f, 1f) * 60f).roundToInt()
        return IntArray(pixels.size) { idx ->
            val p = pixels[idx]
            val a = (p ushr 24) and 0xFF
            val r = (((p ushr 16) and 0xFF) + dr).coerceIn(0, 255)
            val g = (((p ushr 8) and 0xFF) + dg).coerceIn(0, 255)
            val b = ((p and 0xFF) + db).coerceIn(0, 255)
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    fun applyPosterize(pixels: IntArray, rawLevels: Int): IntArray {
        val levels = rawLevels.coerceIn(2, 16)
        val step = 255f / (levels - 1).toFloat()
        return IntArray(pixels.size) { idx ->
            val p = pixels[idx]
            val a = (p ushr 24) and 0xFF
            val r = (((p ushr 16) and 0xFF) / step).roundToInt().let { (it * step).roundToInt().coerceIn(0, 255) }
            val g = (((p ushr 8) and 0xFF) / step).roundToInt().let { (it * step).roundToInt().coerceIn(0, 255) }
            val b = ((p and 0xFF) / step).roundToInt().let { (it * step).roundToInt().coerceIn(0, 255) }
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    fun applyChromaticOffset(pixels: IntArray, width: Int, height: Int, shiftPx: Int): IntArray {
        val s = shiftPx.coerceIn(-24, 24)
        val out = IntArray(pixels.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val src = pixels[row + x]
                val rx = (x + s).coerceIn(0, width - 1)
                val bx = (x - s).coerceIn(0, width - 1)
                val r = (pixels[row + rx] ushr 16) and 0xFF
                val g = (src ushr 8) and 0xFF
                val b = pixels[row + bx] and 0xFF
                val a = (src ushr 24) and 0xFF
                out[row + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    fun applyOutlineSticker(
        pixels: IntArray,
        width: Int,
        height: Int,
        radiusPx: Int,
        outlineArgb: Int
    ): IntArray {
        val rad = radiusPx.coerceIn(1, 16)
        val out = pixels.copyOf()
        val oa = (outlineArgb ushr 24) and 0xFF
        val or = (outlineArgb ushr 16) and 0xFF
        val og = (outlineArgb ushr 8) and 0xFF
        val ob = outlineArgb and 0xFF
        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val alpha = (pixels[idx] ushr 24) and 0xFF
                if (alpha >= 24) continue
                var found = false
                val y0 = max(0, y - rad)
                val y1 = min(height - 1, y + rad)
                val x0 = max(0, x - rad)
                val x1 = min(width - 1, x + rad)
                loop@ for (ny in y0..y1) {
                    val dy = ny - y
                    for (nx in x0..x1) {
                        val dx = nx - x
                        if (dx * dx + dy * dy <= rad * rad) {
                            if (((pixels[ny * width + nx] ushr 24) and 0xFF) >= 48) {
                                found = true
                                break@loop
                            }
                        }
                    }
                }
                if (found) {
                    out[idx] = (oa shl 24) or (or shl 16) or (og shl 8) or ob
                }
            }
        }
        return out
    }

    fun applyValueCheck(argb: Int, mode: ValueCheckMode): Int {
        if (mode == ValueCheckMode.OFF) return argb
        val a = (argb ushr 24) and 0xFF
        val r = ((argb ushr 16) and 0xFF).toFloat()
        val g = ((argb ushr 8) and 0xFF).toFloat()
        val b = (argb and 0xFF).toFloat()
        return when (mode) {
            ValueCheckMode.GRAYSCALE -> {
                val lum = (0.299f * r + 0.587f * g + 0.114f * b).roundToInt().coerceIn(0, 255)
                (a shl 24) or (lum shl 16) or (lum shl 8) or lum
            }
            ValueCheckMode.DEUTERANOPIA -> {
                val nr = (0.625f * r + 0.375f * g).roundToInt().coerceIn(0, 255)
                val ng = (0.70f * r + 0.30f * g).roundToInt().coerceIn(0, 255)
                val nb = (0.30f * g + 0.70f * b).roundToInt().coerceIn(0, 255)
                (a shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            ValueCheckMode.PROTANOPIA -> {
                val nr = (0.567f * r + 0.433f * g).roundToInt().coerceIn(0, 255)
                val ng = (0.558f * r + 0.442f * g).roundToInt().coerceIn(0, 255)
                val nb = (0.242f * g + 0.758f * b).roundToInt().coerceIn(0, 255)
                (a shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            ValueCheckMode.OFF -> argb
        }
    }

    /**
     * Fast pure-Kotlin quantized palette extraction returning up to maxColors distinct opaque colors.
     */
    fun extractPalette(pixels: IntArray, maxColors: Int = 8): List<Int> {
        val target = maxColors.coerceIn(1, 16)
        val stride = max(1, pixels.size / 4096)
        val bins = HashMap<Int, LongArray>()
        var i = 0
        while (i < pixels.size) {
            val p = pixels[i]
            val a = (p ushr 24) and 0xFF
            if (a >= 32) {
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
                val acc = bins.getOrPut(key) { LongArray(4) }
                acc[0] += r.toLong()
                acc[1] += g.toLong()
                acc[2] += b.toLong()
                acc[3] += 1L
            }
            i += stride
        }
        val ranked = bins.values
            .sortedByDescending { it[3] }
            .map { acc ->
                val c = acc[3].coerceAtLeast(1L)
                val r = (acc[0] / c).toInt().coerceIn(0, 255)
                val g = (acc[1] / c).toInt().coerceIn(0, 255)
                val b = (acc[2] / c).toInt().coerceIn(0, 255)
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        val chosen = mutableListOf<Int>()
        for (col in ranked) {
            if (chosen.size >= target) break
            val distinct = chosen.all { prev -> colorDist(prev, col) >= 28 }
            if (distinct) chosen.add(col)
        }
        for (col in ranked) {
            if (chosen.size >= target) break
            if (!chosen.contains(col)) chosen.add(col)
        }
        return chosen
    }

    private fun colorDist(a: Int, b: Int): Int {
        val dr = abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
        val dg = abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return max(dr, max(dg, db))
    }
}
