package com.example.floatingvolume.sketch

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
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

    fun peekUndo(): Entry? = undoStack.lastOrNull()

    fun commitUndoPop(entry: Entry) {
        val idx = undoStack.lastIndexOf(entry)
        if (idx >= 0) {
            undoStack.removeAt(idx)
            redoStack.add(entry)
        }
    }

    fun peekRedo(): Entry? = redoStack.lastOrNull()

    fun commitRedoPop(entry: Entry) {
        val idx = redoStack.lastIndexOf(entry)
        if (idx >= 0) {
            redoStack.removeAt(idx)
            undoStack.add(entry)
        }
    }

    fun popUndo(): Entry? {
        val entry = peekUndo() ?: return null
        commitUndoPop(entry)
        return entry
    }

    fun popRedo(): Entry? {
        val entry = peekRedo() ?: return null
        commitRedoPop(entry)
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
                val pxCountLong = w.toLong() * h.toLong()
                if (w !in 1..4096 || h !in 1..4096 || pxCountLong !in 1L..(4096L * 4096L)) {
                    return null
                }
                val len = pxCountLong.toInt()
                val byteLen = len * 4
                val beforeBytes = ByteArray(byteLen)
                val afterBytes = ByteArray(byteLen)
                dis.readFully(beforeBytes)
                dis.readFully(afterBytes)
                val before = IntArray(len)
                val after = IntArray(len)
                ByteBuffer.wrap(beforeBytes).asIntBuffer().get(before)
                ByteBuffer.wrap(afterBytes).asIntBuffer().get(after)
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
            val len = patch.width * patch.height
            val bBuf = ByteBuffer.allocate(len * 4)
            bBuf.asIntBuffer().put(patch.beforePixels)
            val aBuf = ByteBuffer.allocate(len * 4)
            aBuf.asIntBuffer().put(patch.afterPixels)
            DataOutputStream(outFile.outputStream().buffered()).use { dos ->
                dos.writeInt(patch.width)
                dos.writeInt(patch.height)
                dos.write(bBuf.array())
                dos.write(aBuf.array())
            }
            entry.diskFile = outFile
            entry.diskBytes = outFile.length()
            entry.residentPatch = null
            entry.ramBytes = 0L
            entry.state = SketchUndoPolicy.StorageState.UNLOADED
        }
    }

    fun saveHistoryToBytes(maxSavedSteps: Int = 20): ByteArray? {
        return runCatching {
            val bos = ByteArrayOutputStream()
            if (saveHistoryToStream(bos, maxSavedSteps)) bos.toByteArray() else null
        }.getOrNull()
    }

    fun saveHistoryToFile(targetFile: File, maxSavedSteps: Int = 20): Boolean {
        return runCatching {
            targetFile.outputStream().buffered().use { out ->
                saveHistoryToStream(out, maxSavedSteps)
            }
        }.getOrDefault(false)
    }

    private fun saveHistoryToStream(out: OutputStream, maxSavedSteps: Int): Boolean {
        val valid = undoStack.takeLast(maxSavedSteps.coerceAtLeast(0)).mapNotNull { e ->
            readPatch(e)?.let { patch -> e to patch }
        }
        DataOutputStream(out).use { dos ->
            dos.writeInt(0x46534831) // "FSH1"
            dos.writeInt(valid.size)
            valid.forEach { (e, patch) ->
                dos.writeUTF(e.label)
                dos.writeUTF(e.layerId)
                dos.writeInt(e.rect.left)
                dos.writeInt(e.rect.top)
                dos.writeInt(e.rect.width)
                dos.writeInt(e.rect.height)
                val bBytes = encodePixelsPng(patch.beforePixels, patch.width, patch.height)
                val aBytes = encodePixelsPng(patch.afterPixels, patch.width, patch.height)
                dos.writeInt(bBytes.size)
                dos.write(bBytes)
                dos.writeInt(aBytes.size)
                dos.write(aBytes)
            }
        }
        return true
    }

    fun loadHistoryFromBytes(bytes: ByteArray): Boolean {
        if (bytes.size > 8 * 1024 * 1024) return false
        return loadHistoryFromStream(ByteArrayInputStream(bytes))
    }

    fun loadHistoryFromFile(sourceFile: File): Boolean {
        if (!sourceFile.exists() || sourceFile.length() > 8 * 1024 * 1024) return false
        return runCatching {
            sourceFile.inputStream().buffered().use { loadHistoryFromStream(it) }
        }.getOrDefault(false)
    }

    private fun loadHistoryFromStream(input: InputStream): Boolean {
        clearAll()
        return runCatching {
            DataInputStream(input).use { dis ->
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
                    val pxCount = w.toLong() * h.toLong()
                    if (w !in 1..4096 || h !in 1..4096 || pxCount !in 1L..(4096L * 4096L)) return false
                    val bLen = dis.readInt()
                    if (bLen <= 0 || bLen > 8 * 1024 * 1024) return false
                    val bBytes = ByteArray(bLen)
                    dis.readFully(bBytes)
                    val aLen = dis.readInt()
                    if (aLen <= 0 || aLen > 8 * 1024 * 1024) return false
                    val aBytes = ByteArray(aLen)
                    dis.readFully(aBytes)
                    val before = decodePixelsPng(bBytes, w, h) ?: return false
                    val after = decodePixelsPng(aBytes, w, h) ?: return false
                    val rect = SketchUndoPolicy.DirtyRect(l, t, w, h)
                    pushDiff(label, layerId, rect, before, after)
                }
            }
            true
        }.onFailure {
            clearAll()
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
