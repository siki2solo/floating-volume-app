package com.example.floatingvolume

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded async media thumbnail & APK icon pipeline for Ferrite Files tab (Wave 2).
 * - Runs strictly on FerriteExecutors.ioPool (zero unbounded thread creation).
 * - Byte-budgeted 6 MB LruCache evicted automatically on onTrimMemory().
 * - Generation token cancels stale row binds on navigation/detach.
 * - Zero extra permissions, zero new Gradle dependencies, full error safety.
 */
object FilesThumbnailLoader {
    enum class Kind { IMAGE, VIDEO, AUDIO_ART, PDF, APK }

    private const val MAX_CACHE_BYTES = 6 * 1024 * 1024
    private const val DEFAULT_TARGET_PX = 128

    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(1)

    private val memoryCache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    fun classifyKind(fileName: String, cfg: FilesSettingsConfig): Kind? {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            cfg.thumbImages && ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif") -> Kind.IMAGE
            cfg.thumbVideos && ext in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp") -> Kind.VIDEO
            cfg.thumbAlbumArt && ext in setOf("mp3", "m4a", "flac", "ogg", "opus", "wav", "aac") -> Kind.AUDIO_ART
            cfg.thumbPdf && ext == "pdf" -> Kind.PDF
            cfg.thumbApkIcons && ext == "apk" -> Kind.APK
            else -> null
        }
    }

    fun cancelPending() {
        generation.incrementAndGet()
    }

    fun onTrimMemory(level: Int) {
        val decision = MemoryPressureGuard.decideActions(
            level = level,
            availableRamMb = 0,
            totalRamMb = 0
        )
        when {
            decision.tier == MemoryPressureGuard.PressureTier.CRITICAL ||
                decision.tier == MemoryPressureGuard.PressureTier.BACKGROUND ||
                level == MemoryPressureGuard.CRITICAL_RUNNING_EQUIV -> memoryCache.evictAll()
            decision.trimThumbnails || level >= MemoryPressureGuard.LOW_RAM_RUNNING_LOW_EQUIV ->
                memoryCache.trimToSize(MAX_CACHE_BYTES / 3)
        }
    }

    fun clearCache() {
        cancelPending()
        memoryCache.evictAll()
    }

    fun bindThumbnail(
        context: Context,
        imageView: ImageView,
        file: File,
        kind: Kind,
        squareCrop: Boolean,
        targetPx: Int = DEFAULT_TARGET_PX
    ) {
        val key = "${file.absolutePath}|${file.lastModified()}|${file.length()}|${kind.name}|$squareCrop|$targetPx"
        imageView.tag = key
        imageView.scaleType = if (squareCrop) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER

        memoryCache.get(key)?.takeIf { !it.isRecycled }?.let { cached ->
            imageView.setImageBitmap(cached)
            return
        }

        val gen = generation.get()
        val appCtx = context.applicationContext
        val viewRef = java.lang.ref.WeakReference(imageView)
        FerriteExecutors.ioPool.execute {
            if (generation.get() != gen || viewRef.get() == null) return@execute
            val bmp = runCatching { decodeThumbnail(appCtx, file, kind, targetPx, squareCrop) }.getOrNull() ?: return@execute
            if (generation.get() != gen) {
                if (!bmp.isRecycled) bmp.recycle()
                return@execute
            }
            memoryCache.put(key, bmp)
            mainHandler.post {
                val target = viewRef.get() ?: return@post
                if (generation.get() == gen && target.tag == key && !bmp.isRecycled) {
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun decodeThumbnail(
        context: Context,
        file: File,
        kind: Kind,
        targetPx: Int,
        squareCrop: Boolean
    ): Bitmap? {
        if (!file.exists() || !file.canRead()) return null
        val raw = when (kind) {
            Kind.IMAGE -> decodeSampledImage(file, targetPx)
            Kind.VIDEO -> decodeVideoFrame(file, targetPx)
            Kind.AUDIO_ART -> decodeAudioArt(file, targetPx)
            Kind.PDF -> decodePdfFirstPage(file, targetPx)
            Kind.APK -> decodeApkIcon(context, file, targetPx)
        } ?: return null
        return if (squareCrop) centerCropSquare(raw, targetPx) else raw
    }

    private fun decodeSampledImage(file: File, targetPx: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        val w = opts.outWidth; val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / (sample * 2) >= targetPx || h / (sample * 2) >= targetPx) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
    }

    private fun decodeVideoFrame(file: File, targetPx: Int): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val frame = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(0L)
                ?: return null
            scaleDown(frame, targetPx)
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun decodeAudioArt(file: File, targetPx: Int): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val art = mmr.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(art, 0, art.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while (w / (sample * 2) >= targetPx || h / (sample * 2) >= targetPx) sample *= 2
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeByteArray(art, 0, art.size, decodeOpts) ?: return null
            scaleDown(bmp, targetPx)
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun decodePdfFirstPage(file: File, targetPx: Int): Bitmap? {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        return try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            if (renderer.pageCount <= 0) return null
            renderer.openPage(0).use { page ->
                val scale = targetPx.toFloat() / maxOf(page.width, page.height).coerceAtLeast(1)
                val bw = (page.width * scale).toInt().coerceIn(32, targetPx)
                val bh = (page.height * scale).toInt().coerceIn(32, targetPx)
                val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            }
        } finally {
            runCatching { renderer?.close() }
            runCatching { pfd?.close() }
        }
    }

    private fun decodeApkIcon(context: Context, file: File, targetPx: Int): Bitmap? {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_META_DATA) ?: return null
        val appInfo = info.applicationInfo ?: return null
        appInfo.sourceDir = file.absolutePath
        appInfo.publicSourceDir = file.absolutePath
        val drawable = appInfo.loadIcon(pm) ?: return null
        val bmp = Bitmap.createBitmap(targetPx, targetPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawable.setBounds(0, 0, targetPx, targetPx)
        drawable.draw(c)
        return bmp
    }

    private fun scaleDown(bmp: Bitmap, maxDim: Int): Bitmap {
        val m = maxOf(bmp.width, bmp.height).coerceAtLeast(1)
        if (m <= maxDim) return bmp
        val s = maxDim.toFloat() / m.toFloat()
        val w = (bmp.width * s).toInt().coerceAtLeast(1)
        val h = (bmp.height * s).toInt().coerceAtLeast(1)
        val out = Bitmap.createScaledBitmap(bmp, w, h, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    private fun centerCropSquare(bmp: Bitmap, size: Int): Bitmap {
        val side = minOf(bmp.width, bmp.height).coerceAtLeast(1)
        val x = (bmp.width - side) / 2
        val y = (bmp.height - side) / 2
        val sq = Bitmap.createBitmap(bmp, x, y, side, side)
        if (sq !== bmp) bmp.recycle()
        return if (side == size) sq else Bitmap.createScaledBitmap(sq, size, size, true).also { if (it !== sq) sq.recycle() }
    }
}
