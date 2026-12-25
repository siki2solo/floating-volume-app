package com.example.floatingvolume.sketch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin LZW GIF89a animated timelapse encoder (zero native deps, zero Android framework in core encode()).
 * Uses a 256-color global color table (6x6x6 uniform RGB cube + 40-step grayscale ramp) + NETSCAPE2.0 looping.
 */
object GifTimelapseEncoder {

    private val PALETTE_RGB: IntArray = IntArray(256).apply {
        var idx = 0
        val levels = intArrayOf(0, 51, 102, 153, 204, 255)
        for (r in levels) {
            for (g in levels) {
                for (b in levels) {
                    this[idx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        // Remaining 40 slots -> grayscale ramp
        for (i in 0 until 40) {
            val v = (i * 255) / 39
            this[idx++] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
    }

    fun buildGlobalColorTable(): ByteArray {
        val out = ByteArray(256 * 3)
        for (i in 0 until 256) {
            val c = PALETTE_RGB[i]
            out[i * 3] = ((c ushr 16) and 0xFF).toByte()
            out[i * 3 + 1] = ((c ushr 8) and 0xFF).toByte()
            out[i * 3 + 2] = (c and 0xFF).toByte()
        }
        return out
    }

    fun quantizeArgbToIndex(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        // Fast uniform 6x6x6 lookup vs gray ramp check
        if (abs(r - g) <= 8 && abs(g - b) <= 8) {
            val lum = (r + g + b) / 3
            val gIdx = (lum * 39 / 255).coerceIn(0, 39)
            return 216 + gIdx
        }
        val ri = ((r + 25) / 51).coerceIn(0, 5)
        val gi = ((g + 25) / 51).coerceIn(0, 5)
        val bi = ((b + 25) / 51).coerceIn(0, 5)
        return ri * 36 + gi * 6 + bi
    }

    /**
     * Encodes an array of palette indices [0..255] using standard GIF LZW variable-bit-width codes.
     */
    fun lzwEncodeIndices(indices: ByteArray, minCodeSize: Int = 8): List<ByteArray> {
        val clearCode = 1 shl minCodeSize
        val eoiCode = clearCode + 1
        var codeSize = minCodeSize + 1
        var nextCode = eoiCode + 1
        var maxCodeLimit = (1 shl codeSize) - 1

        // Compact 8192-slot open-addressed hash table (~64 KB total) instead of a 4 MB flattened trie
        val hashSize = 8192
        val hashMask = hashSize - 1
        val hashKeys = IntArray(hashSize) { -1 }
        val hashVals = IntArray(hashSize) { -1 }

        val packedStream = ByteArrayOutputStream()
        var bitAcc = 0
        var bitCount = 0

        fun writeBits(code: Int, width: Int) {
            bitAcc = bitAcc or (code shl bitCount)
            bitCount += width
            while (bitCount >= 8) {
                packedStream.write(bitAcc and 0xFF)
                bitAcc = bitAcc ushr 8
                bitCount -= 8
            }
        }

        fun resetDict() {
            hashKeys.fill(-1)
            hashVals.fill(-1)
            codeSize = minCodeSize + 1
            nextCode = eoiCode + 1
            maxCodeLimit = (1 shl codeSize) - 1
        }

        fun lookupSlot(key: Int): Int {
            var slot = ((key * 0x9E3779B1.toInt()) ushr 19) and hashMask
            while (hashKeys[slot] != -1 && hashKeys[slot] != key) {
                slot = (slot + 1) and hashMask
            }
            return slot
        }

        writeBits(clearCode, codeSize)
        if (indices.isEmpty()) {
            writeBits(eoiCode, codeSize)
        } else {
            var prefix = indices[0].toInt() and 0xFF
            for (i in 1 until indices.size) {
                val k = indices[i].toInt() and 0xFF
                val key = (prefix shl 8) or k
                val slot = lookupSlot(key)
                if (hashKeys[slot] == key) {
                    prefix = hashVals[slot]
                } else {
                    writeBits(prefix, codeSize)
                    if (nextCode < 4096) {
                        hashKeys[slot] = key
                        hashVals[slot] = nextCode
                        if (nextCode > maxCodeLimit && codeSize < 12) {
                            codeSize++
                            maxCodeLimit = (1 shl codeSize) - 1
                        }
                        nextCode++
                    } else {
                        writeBits(clearCode, codeSize)
                        resetDict()
                    }
                    prefix = k
                }
            }
            writeBits(prefix, codeSize)
            writeBits(eoiCode, codeSize)
        }

        if (bitCount > 0) {
            packedStream.write(bitAcc and 0xFF)
        }

        val raw = packedStream.toByteArray()
        val subBlocks = ArrayList<ByteArray>((raw.size / 255) + 1)
        var off = 0
        while (off < raw.size) {
            val chunk = min(255, raw.size - off)
            subBlocks.add(raw.copyOfRange(off, off + chunk))
            off += chunk
        }
        return subBlocks
    }

    /**
     * Pure-JVM entry point: takes frames of (ARGB pixels, Pair(w, h)) normalized to frameW x frameH.
     */
    fun encodeRgbFrames(
        frames: List<Pair<IntArray, Pair<Int, Int>>>,
        frameW: Int,
        frameH: Int,
        delayCs: Int = 10
    ): ByteArray {
        val safeW = frameW.coerceIn(1, 2048)
        val safeH = frameH.coerceIn(1, 2048)
        val safeDelay = delayCs.coerceIn(2, 600)
        val bos = ByteArrayOutputStream()

        // Header
        bos.write("GIF89a".toByteArray(Charsets.US_ASCII))
        // Logical Screen Descriptor
        writeShortLE(bos, safeW)
        writeShortLE(bos, safeH)
        bos.write(0xF7) // Global Color Table flag=1, colorRes=7, sort=0, size=7 (2^(7+1)=256)
        bos.write(0)    // Background color index
        bos.write(0)    // Pixel aspect ratio
        // Global Color Table (256 * 3)
        bos.write(buildGlobalColorTable())

        // NETSCAPE2.0 looping Application Extension (loop forever = 0)
        bos.write(0x21)
        bos.write(0xFF)
        bos.write(11)
        bos.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        bos.write(3)
        bos.write(1)
        writeShortLE(bos, 0)
        bos.write(0)

        for ((pixels, dims) in frames) {
            val srcW = dims.first.coerceAtLeast(1)
            val srcH = dims.second.coerceAtLeast(1)
            val idxBuf = ByteArray(safeW * safeH)
            for (y in 0 until safeH) {
                val sy = ((y.toLong() * srcH) / safeH).toInt().coerceIn(0, srcH - 1)
                val rowDst = y * safeW
                val rowSrc = sy * srcW
                for (x in 0 until safeW) {
                    val sx = ((x.toLong() * srcW) / safeW).toInt().coerceIn(0, srcW - 1)
                    val p = if (rowSrc + sx < pixels.size) pixels[rowSrc + sx] else 0xFF0C0E12.toInt()
                    idxBuf[rowDst + x] = quantizeArgbToIndex(p).toByte()
                }
            }

            // Graphic Control Extension
            bos.write(0x21)
            bos.write(0xF9)
            bos.write(4)
            bos.write(0x04) // Disposal = do not dispose
            writeShortLE(bos, safeDelay)
            bos.write(0) // Transparent color index (unused)
            bos.write(0) // Block terminator

            // Image Descriptor
            bos.write(0x2C)
            writeShortLE(bos, 0)
            writeShortLE(bos, 0)
            writeShortLE(bos, safeW)
            writeShortLE(bos, safeH)
            bos.write(0) // Local color table flag = 0

            // Image Data (LZW minimum code size = 8)
            bos.write(8)
            val blocks = lzwEncodeIndices(idxBuf, 8)
            for (blk in blocks) {
                bos.write(blk.size)
                bos.write(blk)
            }
            bos.write(0) // End of image data sub-blocks
        }

        // GIF Trailer
        bos.write(0x3B)
        return bos.toByteArray()
    }

    private fun writeShortLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    /**
     * Android Bitmap wrapper for Sketch speedpaint frames. Releases decoded bitmaps after quantization.
     */
    fun exportSpeedpaintGif(
        framesProvider: (Int) -> Bitmap?,
        frameCount: Int,
        outFile: File,
        targetLongEdge: Int = 360,
        delayCs: Int = 10,
        cancelFlag: AtomicBoolean,
        onProgress: (Int, Int) -> Unit
    ): Boolean {
        if (frameCount <= 0) return false
        var success = false
        val encodedFrames = ArrayList<Pair<IntArray, Pair<Int, Int>>>(frameCount)
        var targetW = 360
        var targetH = 360
        var workBmp: Bitmap? = null
        try {
            val first = framesProvider(0) ?: return false
            val srcW = first.width.coerceAtLeast(1)
            val srcH = first.height.coerceAtLeast(1)
            val maxEdge = targetLongEdge.coerceIn(180, 640)
            val scale = min(maxEdge.toFloat() / srcW, maxEdge.toFloat() / srcH).coerceAtMost(1f)
            targetW = (srcW * scale).roundToInt().coerceIn(48, maxEdge)
            targetH = (srcH * scale).roundToInt().coerceIn(48, maxEdge)

            val work = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            workBmp = work
            val canvas = Canvas(work)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            val dst = RectF()

            for (i in 0 until frameCount) {
                if (cancelFlag.get()) return false
                val bmp = if (i == 0) first else framesProvider(i)
                if (bmp == null || bmp.isRecycled) continue
                canvas.drawColor(Color.rgb(12, 14, 18))
                val s = min(targetW.toFloat() / bmp.width, targetH.toFloat() / bmp.height)
                val dw = bmp.width * s
                val dh = bmp.height * s
                dst.set((targetW - dw) / 2f, (targetH - dh) / 2f, (targetW + dw) / 2f, (targetH + dh) / 2f)
                canvas.drawBitmap(bmp, null, dst, paint)
                if (!bmp.isRecycled) bmp.recycle()

                val px = IntArray(targetW * targetH)
                work.getPixels(px, 0, targetW, 0, 0, targetW, targetH)
                encodedFrames.add(px to (targetW to targetH))
                onProgress(i + 1, frameCount)
            }
            if (encodedFrames.isEmpty() || cancelFlag.get()) return false
            val gifBytes = encodeRgbFrames(encodedFrames, targetW, targetH, delayCs)
            FileOutputStream(outFile).buffered().use { it.write(gifBytes) }
            success = outFile.exists() && outFile.length() > 32L
            return success
        } catch (_: Throwable) {
            return false
        } finally {
            workBmp?.let { if (!it.isRecycled) it.recycle() }
            if (!success) {
                runCatching { outFile.delete() }
            }
        }
    }
}
