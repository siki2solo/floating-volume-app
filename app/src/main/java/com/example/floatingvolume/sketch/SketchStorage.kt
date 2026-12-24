package com.example.floatingvolume.sketch

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import org.w3c.dom.Element
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Self-contained persistence, interop & export subsystem for Ferrite Sketch:
 * - Internal Saves (up to 3 versions, favorites, rename, duplicate, optional undo history)
 * - Autosaves (.nomedia, configurable retention, auto-open last project)
 * - Single & batch ZIP project import/export
 * - OpenRaster (.ora) import/export (stack.xml via DocumentBuilder + RAM pre-check)
 * - Cropped / fixed-size fragment export
 * - Single-page raster PDF export (android.graphics.pdf.PdfDocument)
 * - MediaStore PNG/JPEG export (zero WRITE_EXTERNAL_STORAGE permission)
 * - Settings .txt import/export
 * - Speedpaint .mp4 timelapse (EGL14 + GLES20 -> MediaCodec surface -> MediaMuxer)
 */
object SketchStorage {
    private const val SAVES_DIR = "ferrite_sketch_saves"
    private const val AUTOSAVES_DIR = "ferrite_sketch_autosaves"
    private const val MAX_VERSIONS_PER_PROJECT = 3
    private const val MAX_ZIP_ENTRY_BYTES = 48L * 1024L * 1024L

    data class SaveMeta(
        val id: String,
        val name: String,
        val width: Int,
        val height: Int,
        val layerCount: Int,
        val updatedAtMs: Long,
        val favorite: Boolean,
        val versionCount: Int,
        val sizeBytes: Long,
        val hasHistory: Boolean,
        val isAutosave: Boolean
    )

    data class LayerSnapshot(
        val id: String,
        val name: String,
        val opacity: Int,
        val visible: Boolean,
        val pngBytes: ByteArray
    )

    data class ProjectBundle(
        val id: String,
        val name: String,
        val width: Int,
        val height: Int,
        val backgroundColor: Int,
        val backgroundOpacity: Int,
        val layers: List<LayerSnapshot>
    )

    fun savesRoot(context: Context): File =
        File(context.filesDir, SAVES_DIR).apply { mkdirs() }

    fun autosavesRoot(context: Context): File =
        File(context.filesDir, AUTOSAVES_DIR).apply {
            mkdirs()
            val nomedia = File(this, ".nomedia")
            if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
        }

    fun listProjects(context: Context, includeAutosaves: Boolean = false): List<SaveMeta> {
        val result = mutableListOf<SaveMeta>()
        fun collect(root: File, auto: Boolean) {
            root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
                val metaFile = File(dir, "meta.properties")
                if (!metaFile.exists()) return@forEach
                val map = parseProps(metaFile)
                val vCount = (1..MAX_VERSIONS_PER_PROJECT).count { File(dir, "v$it.zip").exists() }
                val totalBytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                result.add(
                    SaveMeta(
                        id = dir.name,
                        name = map["name"] ?: dir.name,
                        width = map["width"]?.toIntOrNull() ?: 1080,
                        height = map["height"]?.toIntOrNull() ?: 1080,
                        layerCount = map["layers"]?.toIntOrNull() ?: 1,
                        updatedAtMs = map["updatedAt"]?.toLongOrNull() ?: dir.lastModified(),
                        favorite = map["favorite"]?.toBooleanStrictOrNull() ?: false,
                        versionCount = vCount.coerceAtLeast(1),
                        sizeBytes = totalBytes,
                        hasHistory = File(dir, "history.fsh").exists(),
                        isAutosave = auto
                    )
                )
            }
        }
        collect(savesRoot(context), auto = false)
        if (includeAutosaves) collect(autosavesRoot(context), auto = true)
        return result.sortedWith(compareByDescending<SaveMeta> { it.favorite }.thenByDescending { it.updatedAtMs })
    }

    fun saveProject(
        context: Context,
        projectId: String?,
        name: String,
        engine: SketchEngine,
        saveHistory: Boolean,
        isAutosave: Boolean = false,
        maxAutosaves: Int = 6
    ): SaveMeta? {
        return runCatching {
            val id = projectId?.takeIf { it.isNotBlank() } ?: ("sk_" + UUID.randomUUID().toString().take(8))
            val root = if (isAutosave) autosavesRoot(context) else savesRoot(context)
            val dir = File(root, id).apply { mkdirs() }
            val existingProps = parseProps(File(dir, "meta.properties"))

            // Rotate up to 3 versions: v2 -> v3, v1 -> v2, new -> v1
            val v3 = File(dir, "v3.zip")
            val v2 = File(dir, "v2.zip")
            val v1 = File(dir, "v1.zip")
            if (v2.exists()) { v3.delete(); v2.renameTo(v3) }
            if (v1.exists()) { v2.delete(); v1.renameTo(v2) }

            val bundle = engine.exportProjectBundle(id, name.trim().ifBlank { "Untitled Sketch" })
            FileOutputStream(v1).use { writeBundleZip(bundle, it) }

            val histFile = File(dir, "history.fsh")
            if (saveHistory) {
                engine.undoStore.saveHistoryToFile(histFile)
            }

            val updatedAt = System.currentTimeMillis()
            val fav = existingProps["favorite"]?.toBooleanStrictOrNull() ?: false
            writeProps(
                File(dir, "meta.properties"),
                mapOf(
                    "name" to bundle.name,
                    "width" to bundle.width.toString(),
                    "height" to bundle.height.toString(),
                    "layers" to bundle.layers.size.toString(),
                    "updatedAt" to updatedAt.toString(),
                    "favorite" to fav.toString()
                )
            )

            if (isAutosave) pruneAutosaves(context, maxAutosaves)
            listProjects(context, includeAutosaves = isAutosave).firstOrNull { it.id == id }
        }.getOrNull()
    }

    private fun pruneAutosaves(context: Context, keepCount: Int) {
        val dirs = autosavesRoot(context).listFiles()?.filter { it.isDirectory }
            ?.sortedByDescending { it.lastModified() } ?: return
        val limit = keepCount.coerceIn(1, 20)
        if (dirs.size > limit) {
            dirs.drop(limit).forEach { runCatching { it.deleteRecursively() } }
        }
    }

    fun loadProject(
        context: Context,
        projectId: String,
        version: Int = 1,
        isAutosave: Boolean = false
    ): Pair<ProjectBundle, File?>? {
        val root = if (isAutosave) autosavesRoot(context) else savesRoot(context)
        val dir = File(root, projectId)
        val zipFile = File(dir, "v${version.coerceIn(1, MAX_VERSIONS_PER_PROJECT)}.zip")
        if (!zipFile.exists()) return null
        val bundle = FileInputStream(zipFile).use { readBundleZip(it) } ?: return null
        val histFile = File(dir, "history.fsh").takeIf { it.exists() }
        return Pair(bundle, histFile)
    }

    fun toggleFavorite(context: Context, projectId: String): Boolean {
        val metaFile = File(File(savesRoot(context), projectId), "meta.properties")
        if (!metaFile.exists()) return false
        val map = parseProps(metaFile).toMutableMap()
        val next = !(map["favorite"]?.toBooleanStrictOrNull() ?: false)
        map["favorite"] = next.toString()
        writeProps(metaFile, map)
        return next
    }

    fun renameProject(context: Context, projectId: String, newName: String): Boolean {
        val clean = newName.trim().take(60)
        if (clean.isEmpty()) return false
        val metaFile = File(File(savesRoot(context), projectId), "meta.properties")
        if (!metaFile.exists()) return false
        val map = parseProps(metaFile).toMutableMap()
        map["name"] = clean
        map["updatedAt"] = System.currentTimeMillis().toString()
        writeProps(metaFile, map)
        return true
    }

    fun duplicateProject(context: Context, projectId: String): Boolean {
        val src = File(savesRoot(context), projectId)
        if (!src.exists()) return false
        val newId = "sk_" + UUID.randomUUID().toString().take(8)
        val dst = File(savesRoot(context), newId)
        return runCatching {
            src.copyRecursively(dst, overwrite = true)
            val metaFile = File(dst, "meta.properties")
            val map = parseProps(metaFile).toMutableMap()
            map["name"] = (map["name"] ?: "Sketch") + " Copy"
            map["updatedAt"] = System.currentTimeMillis().toString()
            writeProps(metaFile, map)
            true
        }.getOrDefault(false)
    }

    fun clearProjectHistory(context: Context, projectId: String): Boolean {
        val hist = File(File(savesRoot(context), projectId), "history.fsh")
        return if (hist.exists()) hist.delete() else true
    }

    fun deleteProject(context: Context, projectId: String, isAutosave: Boolean = false): Boolean {
        val root = if (isAutosave) autosavesRoot(context) else savesRoot(context)
        val dir = File(root, projectId)
        return dir.exists() && dir.deleteRecursively()
    }

    fun writeBundleZip(bundle: ProjectBundle, output: OutputStream) {
        ZipOutputStream(BufferedOutputStream(output)).use { zos ->
            val manifest = buildString {
                appendLine("id=${bundle.id}")
                appendLine("name=${bundle.name}")
                appendLine("width=${bundle.width}")
                appendLine("height=${bundle.height}")
                appendLine("backgroundColor=${bundle.backgroundColor}")
                appendLine("backgroundOpacity=${bundle.backgroundOpacity}")
                appendLine("layerCount=${bundle.layers.size}")
                bundle.layers.forEachIndexed { i, l ->
                    appendLine("layer.$i.id=${l.id}")
                    appendLine("layer.$i.name=${l.name.replace("=", " ")}")
                    appendLine("layer.$i.opacity=${l.opacity}")
                    appendLine("layer.$i.visible=${l.visible}")
                    appendLine("layer.$i.file=layers/layer_$i.png")
                }
            }.toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry("project.properties"))
            zos.write(manifest)
            zos.closeEntry()
            bundle.layers.forEachIndexed { i, l ->
                zos.putNextEntry(ZipEntry("layers/layer_$i.png"))
                zos.write(l.pngBytes)
                zos.closeEntry()
            }
        }
    }

    fun readBundleZip(input: java.io.InputStream): ProjectBundle? {
        return runCatching {
            val entries = mutableMapOf<String, ByteArray>()
            ZipInputStream(BufferedInputStream(input)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val safeName = entry.name.replace('\\', '/')
                    if (!entry.isDirectory && !safeName.contains("..") && !safeName.startsWith("/")) {
                        val bos = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0L
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_ZIP_ENTRY_BYTES) throw SecurityException("Entry exceeds size cap")
                            bos.write(buf, 0, n)
                        }
                        entries[safeName] = bos.toByteArray()
                    }
                    entry = zis.nextEntry
                }
            }
            val propsBytes = entries["project.properties"] ?: return null
            val map = parsePropsString(String(propsBytes, Charsets.UTF_8))
            val count = (map["layerCount"]?.toIntOrNull() ?: 0).coerceIn(1, 32)
            val layers = mutableListOf<LayerSnapshot>()
            for (i in 0 until count) {
                val path = map["layer.$i.file"] ?: "layers/layer_$i.png"
                val png = entries[path] ?: continue
                layers.add(
                    LayerSnapshot(
                        id = map["layer.$i.id"] ?: "l_$i",
                        name = map["layer.$i.name"] ?: "Layer ${i + 1}",
                        opacity = (map["layer.$i.opacity"]?.toIntOrNull() ?: 255).coerceIn(0, 255),
                        visible = map["layer.$i.visible"]?.toBooleanStrictOrNull() ?: true,
                        pngBytes = png
                    )
                )
            }
            if (layers.isEmpty()) return null
            ProjectBundle(
                id = map["id"] ?: ("imp_" + UUID.randomUUID().toString().take(8)),
                name = map["name"] ?: "Imported Sketch",
                width = (map["width"]?.toIntOrNull() ?: 1080).coerceIn(8, 4096),
                height = (map["height"]?.toIntOrNull() ?: 1080).coerceIn(8, 4096),
                backgroundColor = map["backgroundColor"]?.toIntOrNull() ?: Color.TRANSPARENT,
                backgroundOpacity = (map["backgroundOpacity"]?.toIntOrNull() ?: 255).coerceIn(0, 255),
                layers = layers
            )
        }.getOrNull()
    }

    fun exportBatchZip(context: Context, output: OutputStream): Int {
        val projects = listProjects(context, includeAutosaves = false)
        var count = 0
        ZipOutputStream(BufferedOutputStream(output)).use { zos ->
            projects.forEach { meta ->
                val v1 = File(File(savesRoot(context), meta.id), "v1.zip")
                if (!v1.exists()) return@forEach
                val safeTitle = meta.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)
                zos.putNextEntry(ZipEntry("${safeTitle}_${meta.id}.zip"))
                v1.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
                count++
            }
        }
        return count
    }

    fun exportOpenRaster(bundle: ProjectBundle, output: OutputStream) {
        ZipOutputStream(BufferedOutputStream(output)).use { zos ->
            // OpenRaster requires uncompressed mimetype entry first
            val mime = "image/openraster".toByteArray(Charsets.US_ASCII)
            val mimeEntry = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                compressedSize = mime.size.toLong()
                val crc = java.util.zip.CRC32()
                crc.update(mime)
                this.crc = crc.value
            }
            zos.putNextEntry(mimeEntry)
            zos.write(mime)
            zos.closeEntry()

            val stackXml = buildString {
                appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
                appendLine("""<image version="0.0.3" w="${bundle.width}" h="${bundle.height}">""")
                appendLine("""  <stack>""")
                // Top layer first in ORA stack.xml
                bundle.layers.asReversed().forEachIndexed { idx, l ->
                    val safeName = l.name.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
                    val op = String.format(Locale.US, "%.3f", l.opacity / 255f)
                    val vis = if (l.visible) "visible" else "hidden"
                    appendLine("""    <layer name="$safeName" src="data/layer_$idx.png" opacity="$op" visibility="$vis" />""")
                }
                appendLine("""  </stack>""")
                appendLine("""</image>""")
            }.toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry("stack.xml"))
            zos.write(stackXml)
            zos.closeEntry()

            bundle.layers.asReversed().forEachIndexed { idx, l ->
                zos.putNextEntry(ZipEntry("data/layer_$idx.png"))
                zos.write(l.pngBytes)
                zos.closeEntry()
            }
        }
    }

    fun importOpenRaster(input: java.io.InputStream, availableHeapBytes: Long): Result<ProjectBundle> {
        return runCatching {
            val entries = mutableMapOf<String, ByteArray>()
            ZipInputStream(BufferedInputStream(input)).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    val safe = e.name.replace('\\', '/')
                    if (!e.isDirectory && !safe.contains("..") && !safe.startsWith("/")) {
                        val bos = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0L
                        while (true) {
                            val r = zis.read(buf)
                            if (r <= 0) break
                            total += r
                            if (total > MAX_ZIP_ENTRY_BYTES) throw SecurityException("ORA entry exceeds safe limit")
                            bos.write(buf, 0, r)
                        }
                        entries[safe] = bos.toByteArray()
                    }
                    e = zis.nextEntry
                }
            }
            val xmlBytes = entries["stack.xml"] ?: error("Missing stack.xml in .ora archive")
            val factory = DocumentBuilderFactory.newInstance().apply {
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                isExpandEntityReferences = false
            }
            val doc = factory.newDocumentBuilder().parse(xmlBytes.inputStream())
            val root = doc.documentElement
            val w = root.getAttribute("w").toIntOrNull()?.coerceIn(8, 4096) ?: 1080
            val h = root.getAttribute("h").toIntOrNull()?.coerceIn(8, 4096) ?: 1080
            val layerNodes = doc.getElementsByTagName("layer")
            val layerCount = layerNodes.length.coerceAtLeast(1)
            val estBytes = SketchMemoryBudget.estimateOraBytes(w, h, layerCount)
            if (estBytes > (availableHeapBytes * 0.72).toLong()) {
                error("ORA exceeds safe RAM budget (${SketchMemoryBudget.formatBytes(estBytes)})")
            }
            val parsed = mutableListOf<LayerSnapshot>()
            for (i in 0 until layerNodes.length) {
                val el = layerNodes.item(i) as? Element ?: continue
                val src = el.getAttribute("src")
                val png = entries[src] ?: continue
                val name = el.getAttribute("name").ifBlank { "Layer ${i + 1}" }
                val op = ((el.getAttribute("opacity").toFloatOrNull() ?: 1f).coerceIn(0f, 1f) * 255f).toInt()
                val vis = el.getAttribute("visibility") != "hidden"
                parsed.add(LayerSnapshot(UUID.randomUUID().toString(), name, op, vis, png))
            }
            if (parsed.isEmpty()) error("No valid layers found in .ora")
            // ORA lists top layer first; reverse to bottom-to-top internal stack
            ProjectBundle(
                id = "ora_" + UUID.randomUUID().toString().take(8),
                name = "ORA Import",
                width = w,
                height = h,
                backgroundColor = Color.TRANSPARENT,
                backgroundOpacity = 255,
                layers = parsed.reversed()
            )
        }
    }

    fun exportMediaStoreImage(
        context: Context,
        bitmap: Bitmap,
        baseName: String,
        asJpeg: Boolean,
        jpegQuality: Int = 92
    ): Uri? {
        val ext = if (asJpeg) "jpg" else "png"
        val mime = if (asJpeg) "image/jpeg" else "image/png"
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeBase = baseName.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "ferrite_sketch" }
        val fileName = "${safeBase}_$stamp.$ext"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FerriteSketch")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return runCatching {
            resolver.openOutputStream(uri)?.use { out ->
                val fmt = if (asJpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
                val ok = bitmap.compress(fmt, if (asJpeg) jpegQuality.coerceIn(40, 100) else 100, out)
                if (!ok) error("Bitmap compress returned false")
            } ?: error("Could not open MediaStore stream")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        }.onFailure {
            runCatching { resolver.delete(uri, null, null) }
        }.getOrNull()
    }

    fun exportFragment(
        fullBitmap: Bitmap,
        cropRect: Rect,
        outputWidth: Int?,
        outputHeight: Int?,
        nearestNeighbor: Boolean
    ): Bitmap {
        val safe = Rect(
            cropRect.left.coerceIn(0, fullBitmap.width - 1),
            cropRect.top.coerceIn(0, fullBitmap.height - 1),
            cropRect.right.coerceIn(1, fullBitmap.width),
            cropRect.bottom.coerceIn(1, fullBitmap.height)
        )
        val cw = (safe.width()).coerceAtLeast(1)
        val ch = (safe.height()).coerceAtLeast(1)
        val cropped = Bitmap.createBitmap(fullBitmap, safe.left, safe.top, cw, ch)
        if (outputWidth == null || outputHeight == null || (outputWidth == cw && outputHeight == ch)) {
            return cropped
        }
        val scaled = Bitmap.createScaledBitmap(
            cropped,
            outputWidth.coerceAtLeast(8),
            outputHeight.coerceAtLeast(8),
            !nearestNeighbor
        )
        if (scaled !== cropped) cropped.recycle()
        return scaled
    }

    fun exportSinglePagePdf(bitmap: Bitmap, output: OutputStream): Boolean {
        val pdf = PdfDocument()
        return try {
            val info = PdfDocument.PageInfo.Builder(bitmap.width, bitmap.height, 1).create()
            val page = pdf.startPage(info)
            page.canvas.drawColor(Color.WHITE)
            page.canvas.drawBitmap(bitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            pdf.finishPage(page)
            pdf.writeTo(output)
            true
        } catch (_: Throwable) {
            false
        } finally {
            pdf.close()
        }
    }

    fun exportSettingsTxt(values: Map<String, String>): String = buildString {
        appendLine("# FERRITE_SKETCH_SETTINGS_V1")
        values.toSortedMap().forEach { (k, v) -> appendLine("$k=$v") }
    }

    fun parseSettingsTxt(raw: String): Map<String, String> = parsePropsString(raw)

    /**
     * Speedpaint .mp4 timelapse exporter using EGL14 + GLES20 texture blit -> MediaCodec Surface -> MediaMuxer.
     * Plays back recorded composite snapshots cleanly with progress and cancellation support.
     */
    fun exportSpeedpaintMp4(
        framesProvider: (index: Int) -> Bitmap?,
        frameCount: Int,
        outFile: File,
        width: Int,
        height: Int,
        fps: Int = 15,
        cancelFlag: AtomicBoolean,
        onProgress: (Int, Int) -> Unit
    ): Boolean {
        if (frameCount <= 0) return false
        val encW = ((width.coerceIn(256, 1280) + 15) / 16) * 16
        val encH = ((height.coerceIn(256, 1280) + 15) / 16) * 16
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: Surface? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var muxerStarted = false
        var trackIndex = -1
        var program = 0
        var texId = 0

        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 2_200_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = encoder.createInputSurface()
            encoder.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // EGL14 setup bound to MediaCodec input surface
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val vers = IntArray(2)
            EGL14.eglInitialize(eglDisplay, vers, 0, vers, 1)
            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

            // Minimal GLES20 textured quad shader
            val vs = """
                attribute vec4 aPos;
                attribute vec2 aTex;
                varying vec2 vTex;
                void main() { gl_Position = aPos; vTex = aTex; }
            """.trimIndent()
            val fs = """
                precision mediump float;
                varying vec2 vTex;
                uniform sampler2D uTex;
                void main() { gl_FragColor = texture2D(uTex, vTex); }
            """.trimIndent()
            program = compileProgram(vs, fs)
            val posHandle = GLES20.glGetAttribLocation(program, "aPos")
            val texHandle = GLES20.glGetAttribLocation(program, "aTex")
            val quadVerts = floatBufferOf(
                -1f, -1f, 0f, 1f,
                 1f, -1f, 1f, 1f,
                -1f,  1f, 0f, 0f,
                 1f,  1f, 1f, 0f
            )
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            texId = textures[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val bufInfo = MediaCodec.BufferInfo()
            val frameDurationNs = 1_000_000_000L / fps.coerceIn(1, 60)

            fun drain(endOfStream: Boolean) {
                if (endOfStream) encoder?.signalEndOfInputStream()
                while (true) {
                    val outIdx = encoder?.dequeueOutputBuffer(bufInfo, 10_000) ?: break
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) error("Muxer already started")
                            trackIndex = muxer!!.addTrack(encoder!!.outputFormat)
                            muxer!!.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val outBuf = encoder!!.getOutputBuffer(outIdx)
                            if (outBuf != null && bufInfo.size > 0 && muxerStarted) {
                                outBuf.position(bufInfo.offset)
                                outBuf.limit(bufInfo.offset + bufInfo.size)
                                muxer!!.writeSampleData(trackIndex, outBuf, bufInfo)
                            }
                            encoder!!.releaseOutputBuffer(outIdx, false)
                            if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                    }
                }
            }

            GLES20.glViewport(0, 0, encW, encH)
            for (i in 0 until frameCount) {
                if (cancelFlag.get()) return false
                val frame = framesProvider(i) ?: continue
                val fit = Bitmap.createScaledBitmap(frame, encW, encH, true)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUseProgram(program)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, fit, 0)
                quadVerts.position(0)
                GLES20.glEnableVertexAttribArray(posHandle)
                GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 16, quadVerts)
                quadVerts.position(2)
                GLES20.glEnableVertexAttribArray(texHandle)
                GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 16, quadVerts)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, i.toLong() * frameDurationNs)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                if (fit !== frame) fit.recycle()
                if (!frame.isRecycled) frame.recycle()
                drain(false)
                onProgress(i + 1, frameCount)
            }
            drain(true)
            muxerStarted
        } catch (_: Throwable) {
            runCatching { outFile.delete() }
            false
        } finally {
            runCatching { if (texId != 0) GLES20.glDeleteTextures(1, intArrayOf(texId), 0) }
            runCatching { if (program != 0) GLES20.glDeleteProgram(program) }
            runCatching {
                if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            }
            runCatching { inputSurface?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    private fun compileProgram(vsSrc: String, fsSrc: String): Int {
        val vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER).also {
            GLES20.glShaderSource(it, vsSrc)
            GLES20.glCompileShader(it)
        }
        val fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER).also {
            GLES20.glShaderSource(it, fsSrc)
            GLES20.glCompileShader(it)
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }
    }

    private fun floatBufferOf(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(values)
            position(0)
        }

    private fun parseProps(file: File): Map<String, String> =
        if (!file.exists()) emptyMap() else runCatching { parsePropsString(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyMap())

    private fun parsePropsString(raw: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@forEach
            val idx = t.indexOf('=')
            if (idx > 0) out[t.substring(0, idx).trim()] = t.substring(idx + 1).trim()
        }
        return out
    }

    private fun writeProps(file: File, map: Map<String, String>) {
        val text = buildString {
            map.forEach { (k, v) -> appendLine("$k=$v") }
        }
        file.writeText(text, Charsets.UTF_8)
    }
}
