package com.example.floatingvolume.sketch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Ferrite Sketch Pro (Plan B).
 */
class SketchProTest {

    @Test
    fun catmullRomSmoothing_preservesEndpointsAndSubdivides() {
        val pts = listOf(
            SketchProExtras.Pt(0f, 0f),
            SketchProExtras.Pt(20f, 10f),
            SketchProExtras.Pt(50f, 5f),
            SketchProExtras.Pt(80f, 30f)
        )
        val out = SketchProExtras.smoothCatmullRom(pts, streamlinePct = 60, subdivisions = 4)
        assertTrue(out.size >= pts.size)
        assertEquals(0f, out.first().x, 0.5f)
        assertEquals(80f, out.last().x, 0.5f)
    }

    @Test
    fun gradientLerpAndNormalization_stayClamped() {
        val stops = SketchGradientTool.normalizeStops(
            listOf(
                SketchGradientTool.Stop(1.4f, 0xFFFFFFFF.toInt()),
                SketchGradientTool.Stop(-0.2f, 0xFF000000.toInt())
            )
        )
        assertEquals(0f, stops.first().position, 0.001f)
        assertEquals(1f, stops.last().position, 0.001f)
        val mid = SketchGradientTool.evaluateColorAt(stops, 0.5f)
        val r = (mid shr 16) and 0xFF
        assertTrue(r in 120..135)
    }

    @Test
    fun proceduralGrainTile_isDeterministicAnd128x128() {
        val a = SketchProceduralGrain.generateTile(SketchProceduralGrain.Kind.FINE_PAPER)
        val b = SketchProceduralGrain.generateTile(SketchProceduralGrain.Kind.FINE_PAPER)
        assertEquals(128 * 128, a.size)
        assertTrue(a.contentEquals(b))
    }

    @Test
    fun selectionOps_invertGrowShrinkFeather() {
        val mask = BooleanArray(25)
        mask[12] = true // center of 5x5
        val inv = SketchProExtras.invertSelection(mask)
        assertFalse(inv[12])
        assertEquals(24, inv.count { it })
        val grown = SketchProExtras.growSelection(mask, 5, 5, 1)
        assertTrue(grown.count { it } >= 5)
        val shrunk = SketchProExtras.shrinkSelection(grown, 5, 5, 1)
        assertTrue(shrunk[12])
        val feathered = SketchProExtras.featherSelection(mask, 5, 5, 1)
        assertEquals(25, feathered.size)
        assertTrue(feathered[12] > 0f)
    }

    @Test
    fun mandalaSymmetry_generatesNFoldPoints() {
        val pts = SketchRulersOverlay.mandalaPoints(50f, 50f, 70f, 50f, rawSlices = 6, mirror = false)
        assertEquals(6, pts.size)
    }

    @Test
    fun clippingBases_resolveToNearestNonClippedBelow() {
        val bases = SketchProExtras.resolveClippingBases(listOf(false, true, true, false, true))
        assertEquals(-1, bases[0])
        assertEquals(0, bases[1])
        assertEquals(0, bases[2])
        assertEquals(-1, bases[3])
        assertEquals(3, bases[4])
    }

    @Test
    fun shapesAndPressureCurve_produceValidBounds() {
        val hex = SketchRulersOverlay.formatHexRgb(0xFF06B6D4.toInt())
        assertEquals("#06B6D4", hex)
        val poly = SketchProExtras.polygonVertices(100f, 100f, 50f, 6)
        assertEquals(6, poly.size)
        val star = SketchProExtras.starVertices(100f, 100f, 50f, 5)
        assertEquals(10, star.size)
        val bubble = SketchProExtras.speechBubbleOutline(10f, 10f, 90f, 60f, 30f, 80f)
        assertTrue(bubble.size >= 4)
        val curve = SketchProExtras.PressureCurve4Pt.LINEAR
        assertEquals(0f, curve.evaluate(-1f), 0.01f)
        assertEquals(1f, curve.evaluate(2f), 0.01f)
    }

    @Test
    fun extractPalette_returnsColors() {
        val pixels = IntArray(16) { if (it < 10) 0xFF06B6D4.toInt() else 0xFFF59E0B.toInt() }
        val pal = SketchLayerFilters.extractPalette(pixels, maxColors = 4)
        assertTrue(pal.size >= 2)
    }
}
