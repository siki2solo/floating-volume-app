package com.example.floatingvolume

import com.example.floatingvolume.sketch.SketchBrushEngine
import com.example.floatingvolume.sketch.SketchMemoryBudget
import com.example.floatingvolume.sketch.SketchStorage
import com.example.floatingvolume.sketch.SketchUndoPolicy
import com.example.floatingvolume.sketch.SketchUndoStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Pure-JVM zero-Robolectric unit tests for Ferrite Sketch v7.1 core engines:
 * - SketchMemoryBudget pressure thresholds, /proc parsers, and canvas allocation guard
 * - SketchUndoPolicy dirty-rect clamping, union, and oldest-first spill selector
 * - SketchUndoStore disk spill, peek/commit pop safety, and binary patch integrity
 * - SketchBrushEngine 16 presets, .txt tip round-trip, 4 MiB guard, scanline flood-fill,
 *   edge-seeded background remover, EXIF orientation matrix spec, SymmetryMode, and computeSampleSize
 * - SketchStorage project ID firewall, OpenRaster stack.xml validation, and settings .txt serialization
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
    fun memoryBudget_estimatesOraBytesAndFormatsReadableSizes() {
        val est = SketchMemoryBudget.estimateOraBytes(1000, 1000, 3)
        assertEquals(12_000_000L, est)
        assertTrue(SketchMemoryBudget.formatBytes(1024L * 1024L).contains("MB"))
        assertTrue(SketchMemoryBudget.formatBytes(512L).contains("B"))
    }

    @Test
    fun undoPolicy_clampsUnionsAndSelectsOldestResidentEntriesToSpill() {
        val r1 = checkNotNull(SketchUndoPolicy.clampRect(-10, -5, 40, 30, 100, 100))
        assertEquals(0, r1.left)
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
    fun undoPolicy_rejectsInvalidCanvasDimensionsAndInvertedRects() {
        assertNull(SketchUndoPolicy.clampRect(10, 10, 5, 5, 100, 100))
        assertNull(SketchUndoPolicy.clampRect(0, 0, 10, 10, 0, 100))
        val single = SketchUndoPolicy.DirtyRect(5, 5, 10, 10)
        assertEquals(single, SketchUndoPolicy.unionRects(single, null))
        assertEquals(single, SketchUndoPolicy.unionRects(null, single))
    }

    @Test
    fun undoStore_spillsToDiskAndSupportsPeekValidateCommitUndoRedo() {
        val tempDir = Files.createTempDirectory("sketch_undo_test").toFile()
        try {
            val store = SketchUndoStore(tempDir, maxSteps = 8)
            val rect = SketchUndoPolicy.DirtyRect(2, 2, 4, 4)
            val before1 = IntArray(16) { 0xFF111111.toInt() }
            val after1 = IntArray(16) { 0xFF222222.toInt() }
            val before2 = IntArray(16) { 0xFF222222.toInt() }
            val after2 = IntArray(16) { 0xFF333333.toInt() }

            store.pushDiff("Stroke 1", "layer_0", rect, before1, after1)
            store.pushDiff("Stroke 2", "layer_0", rect, before2, after2)
            assertEquals(2, store.undoCount)
            assertTrue(store.residentBytes > 0L)

            // Force spill of all entries to disk
            store.spillToBudget(0L)
            assertEquals(0L, store.residentBytes)
            assertTrue(store.diskBytes > 0L)

            // Peek must NOT remove entry until commitUndoPop is called
            val peeked = checkNotNull(store.peekUndo())
            assertEquals(2, store.undoCount)
            val patch = checkNotNull(store.readPatch(peeked))
            assertArrayEquals(before2, patch.beforePixels)
            assertArrayEquals(after2, patch.afterPixels)

            store.commitUndoPop(peeked)
            assertEquals(1, store.undoCount)
            assertEquals(1, store.redoCount)

            val redoEntry = checkNotNull(store.peekRedo())
            store.commitRedoPop(redoEntry)
            assertEquals(2, store.undoCount)
            assertEquals(0, store.redoCount)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun undoStore_enforcesMaxStepsAndClearsRedoOnNewPush() {
        val tempDir = Files.createTempDirectory("sketch_undo_cap_test").toFile()
        try {
            val store = SketchUndoStore(tempDir, maxSteps = 2)
            val rect = SketchUndoPolicy.DirtyRect(0, 0, 2, 2)
            val a = IntArray(4) { 1 }
            val b = IntArray(4) { 2 }
            store.pushDiff("1", "l0", rect, a, b)
            store.pushDiff("2", "l0", rect, a, b)
            store.pushDiff("3", "l0", rect, a, b)
            assertEquals(2, store.undoCount)

            val undone = checkNotNull(store.popUndo())
            assertEquals("3", undone.label)
            assertTrue(store.canRedo())

            store.pushDiff("4", "l0", rect, a, b)
            assertFalse(store.canRedo())
        } finally {
            tempDir.deleteRecursively()
        }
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
        val parsed = checkNotNull(SketchBrushEngine.parseTipFromTxt(txt))
        assertEquals("My Calligraphy", parsed.name)
        assertEquals(SketchBrushEngine.StampShape.CALLIGRAPHY, parsed.shape)
        assertTrue(parsed.isCustom)
        assertEquals(25f, parsed.pressureSize.floorPct, 0.01f)

        val huge = "a".repeat(SketchBrushEngine.MAX_TIP_TXT_BYTES + 16)
        assertNull(SketchBrushEngine.parseTipFromTxt(huge))
    }

    @Test
    fun brushEngine_dynamicModifierEvaluatesFloorAndDisabledMode() {
        val disabled = SketchBrushEngine.DynamicModifier(enabled = false, strengthPct = 100f, floorPct = 10f)
        assertEquals(1.0f, disabled.evaluate(0f), 0.001f)

        val half = SketchBrushEngine.DynamicModifier(enabled = true, strengthPct = 50f, floorPct = 30f)
        assertTrue(half.evaluate(0f) >= 0.30f)
        assertEquals(1.0f, half.evaluate(2.0f), 0.001f)
    }

    @Test
    fun brushEngine_scanlineFloodFillAndEdgeBackgroundRemovalRespectBoundaries() {
        // 5x5 grid with a closed square border separating center (2,2) from exterior corners
        val bg = 0xFFFFFFFF.toInt()
        val border = 0xFF000000.toInt()
        val fill = 0xFF06B6D4.toInt()
        val grid = IntArray(25) { bg }
        for (x in 1..3) {
            grid[1 * 5 + x] = border
            grid[3 * 5 + x] = border
        }
        grid[2 * 5 + 1] = border
        grid[2 * 5 + 3] = border

        // Edge-seeded background removal clears exterior white border without touching trapped center white at (2,2)
        val cleared = SketchBrushEngine.removeEdgeBackground(grid, 5, 5, tolerance0To255 = 10, replacementColor = 0)
        assertEquals(16, cleared)
        assertEquals(bg, grid[2 * 5 + 2])
        assertEquals(0, grid[0])

        // Scanline flood fill starting at trapped center (2,2) only fills (2,2)
        val dst = grid.copyOf()
        val bounds = checkNotNull(SketchBrushEngine.scanlineFloodFill(grid, dst, 5, 5, 2, 2, fill, 5))
        assertEquals(SketchUndoPolicy.DirtyRect(2, 2, 1, 1).width, bounds.width)
        assertEquals(fill, dst[2 * 5 + 2])
        assertEquals(border, dst[1 * 5 + 1])
    }

    @Test
    fun brushEngine_scanlineFloodFillSameColorAndOutOfBoundsAreNoOp() {
        val fill = 0xFF06B6D4.toInt()
        val grid = IntArray(9) { fill }
        val dst = grid.copyOf()
        assertNull(SketchBrushEngine.scanlineFloodFill(grid, dst, 3, 3, 1, 1, fill, 0))
        assertNull(SketchBrushEngine.scanlineFloodFill(grid, dst, 3, 3, -1, 0, 0xFF000000.toInt(), 0))
    }

    @Test
    fun brushEngine_symmetryExifAndSampleSize() {
        val quad = SketchBrushEngine.mirrorPoints(10f, 20f, 100, 80, SketchBrushEngine.SymmetryMode.QUAD)
        assertEquals(4, quad.size)
        assertTrue(quad.contains(Pair(90f, 60f)))

        assertTrue(SketchBrushEngine.exifTransformForOrientation(1).isIdentity)
        val rot90 = SketchBrushEngine.exifTransformForOrientation(6)
        assertEquals(90f, rot90.rotateDeg, 0.01f)
        val transpose = SketchBrushEngine.exifTransformForOrientation(5)
        assertEquals(-1f, transpose.scaleX, 0.01f)

        assertEquals(1, SketchBrushEngine.computeSampleSize(2048, 2048, 4096))
        assertEquals(2, SketchBrushEngine.computeSampleSize(6000, 3000, 4096))
        assertEquals(4, SketchBrushEngine.computeSampleSize(12000, 9000, 4096))
    }

    @Test
    fun brushEngine_exifAllEightOrientationsAreDistinctSpecs() {
        val specs = (1..8).map { SketchBrushEngine.exifTransformForOrientation(it) }
        assertEquals(8, specs.toSet().size)
        assertEquals(180f, specs[2].rotateDeg, 0.01f)
        assertEquals(270f, specs[6].rotateDeg, 0.01f)
        assertEquals(-1f, specs[3].scaleY, 0.01f)
    }

    @Test
    fun brushEngine_symmetryOffMirrorXAndMirrorYCounts() {
        assertEquals(1, SketchBrushEngine.mirrorPoints(12f, 18f, 100, 100, SketchBrushEngine.SymmetryMode.OFF).size)
        val mx = SketchBrushEngine.mirrorPoints(12f, 18f, 100, 100, SketchBrushEngine.SymmetryMode.MIRROR_X)
        assertEquals(listOf(Pair(12f, 18f), Pair(88f, 18f)), mx)
        val my = SketchBrushEngine.mirrorPoints(12f, 18f, 100, 100, SketchBrushEngine.SymmetryMode.MIRROR_Y)
        assertEquals(listOf(Pair(12f, 18f), Pair(12f, 82f)), my)
    }

    @Test
    fun brushEngine_stampsModifiersResizeAndPixelArtMath() {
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

    @Test
    fun storage_validatesProjectIdsSettingsTxtAndOpenRasterStackXml() {
        assertTrue(SketchStorage.isValidProjectId("proj_01-ABC"))
        assertFalse(SketchStorage.isValidProjectId(null))
        assertFalse(SketchStorage.isValidProjectId("../evil"))
        assertFalse(SketchStorage.isValidProjectId("a/b"))
        assertFalse(SketchStorage.isValidProjectId("with space"))

        val txt = SketchStorage.exportSettingsTxt(mapOf("autosaveCount" to "0", "twoFingerZoom" to "true"))
        val parsedSettings = SketchStorage.parseSettingsTxt(txt)
        assertEquals("0", parsedSettings["autosaveCount"])
        assertEquals("true", parsedSettings["twoFingerZoom"])

        val xml = """
            <image version="0.0.3" w="512" h="512">
              <stack>
                <layer name="Ink" src="data/layer_0.png" x="12" y="-4" opacity="0.500" visibility="visible" composite-op="svg:multiply" />
              </stack>
            </image>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val parsedOra = SketchStorage.parseOpenRasterStackXml(xml, availableHeapBytes = 128L * 1024L * 1024L)
        assertEquals(Pair(512, 512), parsedOra.first)
        assertEquals(1, parsedOra.second.size)
        assertEquals("12", parsedOra.second.first().getAttribute("x"))
    }

    @Test
    fun storage_openRasterStackXmlRejectsExcessiveMemoryBudget() {
        val xml = """
            <image version="0.0.3" w="4096" h="4096">
              <stack>
                <layer name="Huge1" src="data/l0.png" />
                <layer name="Huge2" src="data/l1.png" />
              </stack>
            </image>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        var threw = false
        try {
            SketchStorage.parseOpenRasterStackXml(xml, availableHeapBytes = 32L * 1024L * 1024L)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
    }
}
