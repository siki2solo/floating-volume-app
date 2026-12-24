package com.example.floatingvolume.sketch

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

/**
 * Pure-Kotlin dirty rectangle geometry and spill policy for zero-Robolectric unit tests.
 */
object SketchUndoPolicy {
    enum class StorageState { RESIDENT, UNLOADED }

    data class DirtyRect(val left: Int, val top: Int, val width: Int, val height: Int) {
        val right: Int get() = left + width
        val bottom: Int get() = top + height
        val areaPx: Long get() = width.toLong().coerceAtLeast(0L) * height.toLong().coerceAtLeast(0L)
        val estimatedRgbaBytes: Long get() = areaPx * 4L

        fun isValid(): Boolean = width > 0 && height > 0
    }

    fun clampRect(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        canvasWidth: Int,
        canvasHeight: Int
    ): DirtyRect? {
        if (canvasWidth <= 0 || canvasHeight <= 0) return null
        val l = left.coerceIn(0, canvasWidth)
        val t = top.coerceIn(0, canvasHeight)
        val r = right.coerceIn(0, canvasWidth)
        val b = bottom.coerceIn(0, canvasHeight)
        if (r <= l || b <= t) return null
        return DirtyRect(l, t, r - l, b - t)
    }

    fun unionRects(a: DirtyRect?, b: DirtyRect?): DirtyRect? {
        if (a == null) return b
        if (b == null) return a
        val l = minOf(a.left, b.left)
        val t = minOf(a.top, b.top)
        val r = maxOf(a.right, b.right)
        val bt = maxOf(a.bottom, b.bottom)
        return DirtyRect(l, t, r - l, bt - t)
    }

    /**
     * Returns indices to spill from oldest to newest until residentBytes <= budgetBytes.
     */
    fun selectIndicesToSpill(
        states: List<StorageState>,
        byteSizes: List<Long>,
        budgetBytes: Long,
        keepNewestCount: Int = 1
    ): List<Int> {
        var total = 0L
        for (i in states.indices) {
            if (states[i] == StorageState.RESIDENT) total += byteSizes.getOrElse(i) { 0L }
        }
        if (total <= budgetBytes) return emptyList()
        val maxIdx = (states.size - keepNewestCount).coerceAtLeast(0)
        val chosen = mutableListOf<Int>()
        for (i in 0 until maxIdx) {
            if (total <= budgetBytes) break
            if (states[i] == StorageState.RESIDENT) {
                chosen.add(i)
                total -= byteSizes.getOrElse(i) { 0L }
            }
        }
        return chosen
    }
}

/**
 * Dirty-rectangle before/after diff undo/redo stack with automatic RAM -> cacheDir spill.
 * Also supports optional save/load serialization for Internal Saves.
 */
class SketchUndoStore(
    cacheRootDir: File,
    private val maxSteps: Int = 48
) {
    private val spillDir = File(cacheRootDir, "ferrite_sketch_undo").apply { mkdirs() }

    data class PatchData(
        val width: Int,
        val height: Int,
        val beforePixels: IntArray,
        val afterPixels: IntArray
    )

    class Entry(
        val id: String,
        val label: String,
        val layerId: String,
        val rect: SketchUndoPolicy.DirtyRect,
        var state: SketchUndoPolicy.StorageState,
        var residentPatch: PatchData?,
        var diskFile: File?,
        var ramBytes: Long,
        var diskBytes: Long
    )

    private val undoStack = mutableListOf<Entry>()
    private val redoStack = mutableListOf<Entry>()

    val undoCount: Int get() = undoStack.size
    val redoCount: Int get() = redoStack.size
    val residentBytes: Long
        get() = (undoStack.sumOf { if (it.state == SketchUndoPolicy.StorageState.RESIDENT) it.ramBytes else 0L } +
            redoStack.sumOf { if (it.state == SketchUndoPolicy.StorageState.RESIDENT) it.ramBytes else 0L })
    val diskBytes: Long
        get() = (undoStack.sumOf { it.diskBytes } + redoStack.sumOf { it.diskBytes })

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun pushDiff(
        label: String,
        layerId: String,
        rect: SketchUndoPolicy.DirtyRect,
        beforePixels: IntArray,
        afterPixels: IntArray
    ) {
        if (!rect.isValid()) return
        val expected = rect.width * rect.height
        if (beforePixels.size != expected || afterPixels.size != expected) return

        // New edit invalidates redo branch
        clearRedo()

        val bytes = expected.toLong() * 8L // before + after IntArrays
        val entry = Entry(
            id = UUID.randomUUID().toString(),
            label = label,
            layerId = layerId,
            rect = rect,
            state = SketchUndoPolicy.StorageState.RESIDENT,
            residentPatch = PatchData(rect.width, rect.height, beforePixels, afterPixels),
            diskFile = null,
            ramBytes = bytes,
            diskBytes = 0L
        )
        undoStack.add(entry)
        while (undoStack.size > maxSteps) {
            val dropped = undoStack.removeAt(0)
            disposeEntry(dropped)
        }
    }

    fun popUndo(): Entry? {
        if (undoStack.isEmpty()) return null
        val entry = undoStack.removeAt(undoStack.lastIndex)
        redoStack.add(entry)
        return entry
    }

    fun popRedo(): Entry? {
        if (redoStack.isEmpty()) return null
        val entry = redoStack.removeAt(redoStack.lastIndex)
        undoStack.add(entry)
        return entry
    }

    fun readPatch(entry: Entry): PatchData? {
        entry.residentPatch?.let { return it }
        val file = entry.diskFile ?: return null
        if (!file.exists()) return null
        return runCatching {
            DataInputStream(file.inputStream().buffered()).use { dis ->
                val w = dis.readInt()
                val h = dis.readInt()
                val len = w * h
                val before = IntArray(len)
                val after = IntArray(len)
                for (i in 0 until len) before[i] = dis.readInt()
                for (i in 0 until len) after[i] = dis.readInt()
                PatchData(w, h, before, after)
            }
        }.getOrNull()
    }

    fun spillToBudget(budgetBytes: Long) {
        val all = undoStack + redoStack
        val indices = SketchUndoPolicy.selectIndicesToSpill(
            states = all.map { it.state },
            byteSizes = all.map { it.ramBytes },
            budgetBytes = budgetBytes,
            keepNewestCount = if (budgetBytes <= 0L) 0 else 1
        )
        indices.forEach { idx ->
            val e = all.getOrNull(idx) ?: return@forEach
            spillEntry(e)
        }
    }

    private fun spillEntry(entry: Entry) {
        if (entry.state == SketchUndoPolicy.StorageState.UNLOADED) return
        val patch = entry.residentPatch ?: return
        runCatching {
            if (!spillDir.exists()) spillDir.mkdirs()
            val outFile = File(spillDir, "u_${entry.id}.bin")
            DataOutputStream(outFile.outputStream().buffered()).use { dos ->
                dos.writeInt(patch.width)
                dos.writeInt(patch.height)
                for (p in patch.beforePixels) dos.writeInt(p)
                for (p in patch.afterPixels) dos.writeInt(p)
            }
            entry.diskFile = outFile
            entry.diskBytes = outFile.length()
            entry.residentPatch = null
            entry.ramBytes = 0L
            entry.state = SketchUndoPolicy.StorageState.UNLOADED
        }
    }

    fun saveHistoryToFile(targetFile: File, maxSavedSteps: Int = 20): Boolean {
        return runCatching {
            val entries = undoStack.takeLast(maxSavedSteps)
            DataOutputStream(targetFile.outputStream().buffered()).use { dos ->
                dos.writeInt(0x46534831) // "FSH1"
                dos.writeInt(entries.size)
                entries.forEach { e ->
                    val patch = readPatch(e) ?: return@forEach
                    dos.writeUTF(e.label)
                    dos.writeUTF(e.layerId)
                    dos.writeInt(e.rect.left)
                    dos.writeInt(e.rect.top)
                    dos.writeInt(e.rect.width)
                    dos.writeInt(e.rect.height)
                    // Store as compressed PNG pair to stay tiny on disk
                    val bBytes = encodePixelsPng(patch.beforePixels, patch.width, patch.height)
                    val aBytes = encodePixelsPng(patch.afterPixels, patch.width, patch.height)
                    dos.writeInt(bBytes.size)
                    dos.write(bBytes)
                    dos.writeInt(aBytes.size)
                    dos.write(aBytes)
                }
            }
            true
        }.getOrDefault(false)
    }

    fun loadHistoryFromFile(sourceFile: File): Boolean {
        if (!sourceFile.exists()) return false
        clearAll()
        return runCatching {
            DataInputStream(sourceFile.inputStream().buffered()).use { dis ->
                val magic = dis.readInt()
                if (magic != 0x46534831) return false
                val count = dis.readInt().coerceIn(0, maxSteps)
                repeat(count) {
                    val label = dis.readUTF()
                    val layerId = dis.readUTF()
                    val l = dis.readInt()
                    val t = dis.readInt()
                    val w = dis.readInt()
                    val h = dis.readInt()
                    val bLen = dis.readInt()
                    if (bLen <= 0 || bLen > 8 * 1024 * 1024) return false
                    val bBytes = ByteArray(bLen)
                    dis.readFully(bBytes)
                    val aLen = dis.readInt()
                    if (aLen <= 0 || aLen > 8 * 1024 * 1024) return false
                    val aBytes = ByteArray(aLen)
                    dis.readFully(aBytes)
                    val before = decodePixelsPng(bBytes, w, h) ?: return@repeat
                    val after = decodePixelsPng(aBytes, w, h) ?: return@repeat
                    val rect = SketchUndoPolicy.DirtyRect(l, t, w, h)
                    pushDiff(label, layerId, rect, before, after)
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun encodePixelsPng(pixels: IntArray, w: Int, h: Int): ByteArray {
        val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun decodePixelsPng(bytes: ByteArray, w: Int, h: Int): IntArray? {
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return try {
            if (bmp.width != w || bmp.height != h) return null
            val out = IntArray(w * h)
            bmp.getPixels(out, 0, w, 0, 0, w, h)
            out
        } finally {
            bmp.recycle()
        }
    }

    private fun disposeEntry(entry: Entry) {
        entry.residentPatch = null
        entry.ramBytes = 0L
        entry.diskFile?.let { runCatching { it.delete() } }
        entry.diskFile = null
        entry.diskBytes = 0L
    }

    fun clearRedo() {
        redoStack.forEach { disposeEntry(it) }
        redoStack.clear()
    }

    fun clearAll() {
        undoStack.forEach { disposeEntry(it) }
        undoStack.clear()
        clearRedo()
        runCatching {
            spillDir.listFiles()?.forEach { if (it.isFile) it.delete() }
        }
    }
}
