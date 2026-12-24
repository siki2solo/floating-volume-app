package com.example.floatingvolume

import com.example.floatingvolume.sketch.SketchBrushEngine
import com.example.floatingvolume.sketch.SketchMemoryBudget
import com.example.floatingvolume.sketch.SketchUndoPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM zero-Robolectric unit tests for Ferrite Sketch core math:
 * - SketchMemoryBudget pressure thresholds, /proc parsers, and canvas allocation guard
 * - SketchUndoPolicy dirty-rect clamping, union, and oldest-first spill selector
 * - SketchBrushEngine 16 presets, modifiers, .txt tip round-trip, 4 MiB guard,
 *   flood-fill tolerance, resize anchors, arrow heads, and pixel-art scaling
 */
class SketchTest {

    @Test
    fun memoryBudget_evaluatesPressureAndParsesProcMetrics() {
        assertEquals(
            SketchMemoryBudget.Pressure.NORMAL,
            SketchMemoryBudget.evaluatePressure(false, 256L * 1024 * 1024, 64L * 1024 * 1024, 1500L * 1024 * 1024, 1.2f)
        )
        assertEquals(
            SketchMemoryBudget.Pressure.ELEVATED,
            SketchMemoryBudget.evaluatePressure(false, 256L * 1024 * 1024, 180L * 1024 * 1024, 600L * 1024 * 1024, 2.0f)
        )
        assertEquals(
            SketchMemoryBudget.Pressure.CRITICAL,
            SketchMemoryBudget.evaluatePressure(true, 256L * 1024 * 1024, 32L * 1024 * 1024, 1000L * 1024 * 1024, 0.0f)
        )
        assertEquals(2048L * 1024L, SketchMemoryBudget.parseProcMemAvailableBytes("MemTotal: 4096 kB\nMemAvailable: 2048 kB"))
        assertEquals(12.34f, SketchMemoryBudget.parsePsiSomeAvg10("some avg10=12.34 avg60=5.00 avg300=1.00 total=100") ?: -1f, 0.01f)
        assertTrue(SketchMemoryBudget.canAllocateCanvas(1080, 1080, 2, 128L * 1024 * 1024))
        assertFalse(SketchMemoryBudget.canAllocateCanvas(4096, 4096, 4, 64L * 1024 * 1024))
        assertFalse(SketchMemoryBudget.canAllocateCanvas(4, 4, 1, 128L * 1024 * 1024))
    }

    @Test
    fun undoPolicy_clampsUnionsAndSelectsOldestResidentEntriesToSpill() {
        val r1 = SketchUndoPolicy.clampRect(-10, -5, 40, 30, 100, 100)
        assertNotNull(r1)
        assertEquals(0, r1!!.left)
        assertEquals(0, r1.top)
        assertEquals(40, r1.width)
        assertEquals(30, r1.height)
        assertNull(SketchUndoPolicy.clampRect(120, 10, 150, 40, 100, 100))

        val u = SketchUndoPolicy.unionRects(r1, SketchUndoPolicy.DirtyRect(20, 20, 50, 40))
        assertEquals(SketchUndoPolicy.DirtyRect(0, 0, 70, 60), u)

        val states = listOf(
            SketchUndoPolicy.StorageState.RESIDENT,
            SketchUndoPolicy.StorageState.UNLOADED,
            SketchUndoPolicy.StorageState.RESIDENT,
            SketchUndoPolicy.StorageState.RESIDENT
        )
        val sizes = listOf(100L, 100L, 100L, 100L)
        val toSpill = SketchUndoPolicy.selectIndicesToSpill(states, sizes, budgetBytes = 150L, keepNewestCount = 1)
        assertEquals(listOf(0, 2), toSpill)
    }

    @Test
    fun brushEngine_has16Presets_roundTripsTxt_andRejectsOversizedTip() {
        assertEquals(16, SketchBrushEngine.PRESET_TIPS.size)
        val orig = SketchBrushEngine.PRESET_TIPS[5].copy(
            name = "My Calligraphy",
            spacingPct = 9f,
            pressureSize = SketchBrushEngine.DynamicModifier(true, 80f, 25f)
        )
        val txt = SketchBrushEngine.serializeTipToTxt(orig)
        val parsed = SketchBrushEngine.parseTipFromTxt(txt)
        assertNotNull(parsed)
        assertEquals("My Calligraphy", parsed!!.name)
        assertEquals(SketchBrushEngine.StampShape.CALLIGRAPHY, parsed.shape)
        assertTrue(parsed.isCustom)
        assertEquals(25f, parsed.pressureSize.floorPct, 0.01f)

        // Reject > 4 MiB payload
        val huge = "a".repeat(SketchBrushEngine.MAX_TIP_TXT_BYTES + 16)
        assertNull(SketchBrushEngine.parseTipFromTxt(huge))
    }

    @Test
    fun brushEngine_stampsModifiersResizeFloodFillAndPixelArtMath() {
        val mod = SketchBrushEngine.DynamicModifier(enabled = true, strengthPct = 100f, floorPct = 20f)
        assertEquals(0.20f, mod.evaluate(0f), 0.01f)
        assertEquals(1.00f, mod.evaluate(1f), 0.01f)

        val stamps = SketchBrushEngine.generateSegmentStamps(
            SketchBrushEngine.PRESET_TIPS.first(),
            0f, 0f, 100f, 0f, 20f, 1f, 0.8f, 0.5f, 0.5f, 1, true
        )
        assertTrue(stamps.size >= 5)

        assertTrue(SketchBrushEngine.colorsWithinTolerance(0xFF808080.toInt(), 0xFF85827D.toInt(), 10))
        assertFalse(SketchBrushEngine.colorsWithinTolerance(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 10))

        val resize = SketchBrushEngine.computeResizePlacement(
            oldW = 100, oldH = 100, reqW = 200, reqH = 100,
            anchor = SketchBrushEngine.Anchor.CENTER, lockAspect = false, scaleContent = false
        )
        assertEquals(200, resize.newWidth)
        assertEquals(50, resize.offsetX)
        assertEquals(0, resize.offsetY)

        assertEquals(Pair(128, 128), SketchBrushEngine.computePixelArtExportSize(32, 32, 4))
        assertEquals("50 px", SketchBrushEngine.formatDimensionPx(0f, 0f, 30f, 40f))
        assertTrue(SketchBrushEngine.computeHexGridCenters(200, 200, 32f).isNotEmpty())
        val (p1, p2) = SketchBrushEngine.computeArrowHeadPoints(0f, 0f, 100f, 0f, 20f)
        assertTrue(p1.first < 100f && p2.first < 100f)
    }
}
