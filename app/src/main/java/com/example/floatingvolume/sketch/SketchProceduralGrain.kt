package com.example.floatingvolume.sketch

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Deterministic 128x128 tileable procedural dual-texture brush grain generator.
 * Pure Kotlin ByteArray output (0 PNGs, ~16 KB only while active).
 */
object SketchProceduralGrain {

    const val TILE_SIZE = 128

    enum class Kind(val label: String) {
        SMOOTH("Smooth"),
        FINE_PAPER("Fine Paper"),
        CANVAS_WEAVE("Canvas Weave"),
        ROUGH_CHARCOAL("Rough Charcoal"),
        HALFTONE_DOTS("Halftone Dots"),
        CROSSHATCH("Crosshatch"),
        SPECKLE("Speckle")
    }

    fun generateTile(kind: Kind, size: Int = TILE_SIZE): ByteArray {
        val s = size.coerceIn(16, 256)
        val out = ByteArray(s * s)
        for (y in 0 until s) {
            for (x in 0 until s) {
                val value = when (kind) {
                    Kind.SMOOTH -> 255
                    Kind.FINE_PAPER -> {
                        val n = hashNoise(x, y, 17) * 0.6f + hashNoise(x / 2, y / 2, 53) * 0.4f
                        (185f + n * 70f).toInt()
                    }
                    Kind.CANVAS_WEAVE -> {
                        val wx = sin(x * 0.785398f)
                        val wy = sin(y * 0.785398f)
                        val weave = if (((x / 4) + (y / 4)) and 1 == 0) wx * 0.65f + wy * 0.35f else wy * 0.65f + wx * 0.35f
                        (195f + weave * 55f).toInt()
                    }
                    Kind.ROUGH_CHARCOAL -> {
                        val coarse = hashNoise(x / 3, y / 3, 91)
                        val fine = hashNoise(x, y, 131)
                        val v = if (coarse * 0.55f + fine * 0.45f > 0.38f) 245f else 55f
                        v.toInt()
                    }
                    Kind.HALFTONE_DOTS -> {
                        val cx = (x % 8) - 3.5f
                        val cy = (y % 8) - 3.5f
                        val d = hypot(cx, cy)
                        if (d <= 2.3f) 255 else 70
                    }
                    Kind.CROSSHATCH -> {
                        val d1 = ((x + y) % 8) == 0
                        val d2 = ((x - y + 256) % 8) == 0
                        when {
                            d1 && d2 -> 255
                            d1 || d2 -> 185
                            else -> 65
                        }
                    }
                    Kind.SPECKLE -> {
                        val r = hashNoise(x, y, 313)
                        if (r > 0.72f) 255 else (110f + r * 60f).toInt()
                    }
                }.coerceIn(0, 255)
                out[y * s + x] = value.toByte()
            }
        }
        return out
    }

    fun sampleGrainFactor(tile: ByteArray, x: Int, y: Int, scalePct: Int, strengthPct: Int, size: Int = TILE_SIZE): Float {
        if (tile.isEmpty() || strengthPct <= 0) return 1f
        val scale = (scalePct / 100f).coerceIn(0.25f, 4f)
        val sx = (((x / scale).toInt() % size) + size) % size
        val sy = (((y / scale).toInt() % size) + size) % size
        val g = (tile[sy * size + sx].toInt() and 0xFF) / 255f
        val strength = (strengthPct / 100f).coerceIn(0f, 1f)
        return (1f - strength) + (strength * g)
    }

    private fun hashNoise(x: Int, y: Int, seed: Int): Float {
        var n = x * 374761393 + y * 668265263 + seed * 2147483647
        n = (n xor (n ushr 13)) * 1274126177
        n = n xor (n ushr 16)
        return ((n and 0x7FFFFFFF).toFloat() / 0x7FFFFFFF.toFloat())
    }
}
