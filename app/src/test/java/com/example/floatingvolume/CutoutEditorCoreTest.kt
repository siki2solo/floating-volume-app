package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM JUnit 4 suite for CutoutEditorCore (zero Robolectric, zero android.*). */
class CutoutEditorCoreTest {

    @Test
    fun outerPaddingExpandsForBorderGlowAndPolaroid() {
        val cleanNoBorder = CutoutEditorCore.computeOuterPaddingPx("clean", 0f, 3f)
        assertEquals(0f, cleanNoBorder.totalX, 0.01f)

        val cleanBorder = CutoutEditorCore.computeOuterPaddingPx("clean", 39f, 3f)
        assertTrue(cleanBorder.left > 39f)
        assertEquals(cleanBorder.left, cleanBorder.right, 0.01f)

        val glow = CutoutEditorCore.computeOuterPaddingPx("glow", 12f, 3f)
        assertTrue(glow.left >= 54f)

        val polaroid = CutoutEditorCore.computeOuterPaddingPx("polaroid", 12f, 3f)
        assertTrue(polaroid.bottom > polaroid.top * 3f)
    }

    @Test
    fun zoomPanClampsToViewportBounds() {
        val reset = CutoutEditorCore.clampZoomPan(1.0f, 500f, -300f, 400f, 800f)
        assertEquals(1f, reset.scale, 0.001f)
        assertEquals(0f, reset.panX, 0.001f)
        assertEquals(0f, reset.panY, 0.001f)

        val zoomed = CutoutEditorCore.clampZoomPan(6f, 9999f, -9999f, 400f, 800f)
        assertEquals(CutoutEditorCore.MAX_ZOOM, zoomed.scale, 0.001f)
        assertEquals(600f, zoomed.panX, 0.01f)
        assertEquals(-1200f, zoomed.panY, 0.01f)
    }

    @Test
    fun viewToNormHandlesLetterboxingAndInvalidBounds() {
        assertNull(CutoutEditorCore.mapViewToNorm(50f, 50f, 0f, 0f, 0f, 100f))
        val p = CutoutEditorCore.mapViewToNorm(150f, 200f, 50f, 100f, 200f, 400f)
        assertNotNull(p)
        assertEquals(0.5f, p!!.x, 0.001f)
        assertEquals(0.25f, p.y, 0.001f)

        val clamped = CutoutEditorCore.mapViewToNorm(0f, 999f, 50f, 100f, 200f, 400f)!!
        assertEquals(0f, clamped.x, 0.001f)
        assertEquals(1f, clamped.y, 0.001f)
    }

    @Test
    fun sensitiveLineBoxesFilterOnlyPrivateLines() {
        val lines = listOf(
            OcrLineBox("Meeting notes", 10, 10, 200, 40),
            OcrLineBox("Reach me at alice@example.com", 20, 100, 380, 130),
            OcrLineBox("OTP code 482910", 20, 200, 220, 230),
            OcrLineBox("Call +1 (555) 234-5678", 20, 300, 310, 330),
            OcrLineBox("token sk-abc123456789xyz", 20, 400, 350, 430)
        )
        val rects = CutoutEditorCore.filterSensitiveLineBoxes(lines, 1000, 1000)
        assertEquals(4, rects.size)
        assertTrue(rects[0].top >= 0.09f && rects[0].bottom <= 0.14f)
        assertTrue(rects[1].top >= 0.19f && rects[1].bottom <= 0.24f)
    }

    @Test
    fun polaroidPresetRestoresCleanState() {
        val initial = CutoutPresetState("clean", solidBg = false, cornerRadiusDp = 24)
        val (pol, saved) = CutoutEditorCore.applyPresetTransition(initial, null, "polaroid")
        assertEquals("polaroid", pol.preset)
        assertEquals(0, pol.cornerRadiusDp)

        val (back, _) = CutoutEditorCore.applyPresetTransition(pol, saved, "clean")
        assertEquals("clean", back.preset)
        assertFalse(back.solidBg)
        assertEquals(24, back.cornerRadiusDp)
    }

    @Test
    fun undoRedoStackTracksStrokesAndRedacts() {
        val stack = CutoutEditorCore.UndoRedoStack()
        val s1 = CutoutStrokeMark(
            CutoutStrokeKind.PEN,
            0xFF38BDF8.toInt(),
            0.006f,
            listOf(CutoutNormPoint(0.1f, 0.1f), CutoutNormPoint(0.5f, 0.5f))
        )
        val r1 = CutoutNormRect(0.2f, 0.2f, 0.6f, 0.3f)
        stack.push(CutoutEditorAction.AddStroke(s1))
        stack.push(CutoutEditorAction.AddRedact(r1))
        assertEquals(1, stack.strokes().size)
        assertEquals(1, stack.redactRects().size)
        assertTrue(stack.canUndo())
        assertFalse(stack.canRedo())

        stack.undo()
        assertEquals(1, stack.strokes().size)
        assertEquals(0, stack.redactRects().size)
        assertTrue(stack.canRedo())

        stack.redo()
        assertEquals(1, stack.redactRects().size)

        stack.clear()
        assertFalse(stack.hasEdits())
    }
}
