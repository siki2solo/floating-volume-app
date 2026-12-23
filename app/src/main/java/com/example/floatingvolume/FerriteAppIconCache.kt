package com.example.floatingvolume

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

/**
 * Pure-Kotlin thread-safe byte-budget LRU cache backed by an access-ordered [LinkedHashMap].
 * Zero Android framework dependency so pure-JVM unit tests verify hit promotion, eviction,
 * and trim behavior directly.
 */
class ByteBudgetLruCache<K, V>(
    val maxBytes: Int,
    private val sizeOf: (V) -> Int
) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var currentBytes: Int = 0
    private var hits: Long = 0L
    private var misses: Long = 0L
    private var evictions: Long = 0L

    @Synchronized
    fun get(key: K): V? {
        val value = map[key]
        if (value != null) {
            hits++
        } else {
            misses++
        }
        return value
    }

    @Synchronized
    fun put(key: K, value: V): V? {
        val itemBytes = maxOf(1, sizeOf(value))
        if (itemBytes > maxBytes) {
            // Do not cache entries larger than total budget; remove stale key if present.
            val stale = map.remove(key)
            if (stale != null) currentBytes = maxOf(0, currentBytes - maxOf(1, sizeOf(stale)))
            return stale
        }
        val previous = map.put(key, value)
        if (previous != null) {
            currentBytes = maxOf(0, currentBytes - maxOf(1, sizeOf(previous)))
        }
        currentBytes += itemBytes
        trimToSizeLocked(maxBytes)
        return previous
    }

    @Synchronized
    fun remove(key: K): V? {
        val removed = map.remove(key)
        if (removed != null) {
            currentBytes = maxOf(0, currentBytes - maxOf(1, sizeOf(removed)))
        }
        return removed
    }

    @Synchronized
    fun trimToSize(targetBytes: Int) {
        trimToSizeLocked(maxOf(0, targetBytes))
    }

    @Synchronized
    fun trimToEmpty() {
        trimToSizeLocked(0)
    }

    private fun trimToSizeLocked(targetBytes: Int) {
        val it = map.entries.iterator()
        while (currentBytes > targetBytes && it.hasNext()) {
            val entry = it.next()
            val bytes = maxOf(1, sizeOf(entry.value))
            it.remove()
            currentBytes = maxOf(0, currentBytes - bytes)
            evictions++
        }
    }

    @Synchronized fun sizeBytes(): Int = currentBytes
    @Synchronized fun entryCount(): Int = map.size
    @Synchronized fun hitCount(): Long = hits
    @Synchronized fun missCount(): Long = misses
    @Synchronized fun evictionCount(): Long = evictions
    @Synchronized fun keysSnapshot(): List<K> = map.keys.toList()
}

/**
 * Shared 4 MB bounded cache for installed-app icons rasterized to compact Bitmaps.
 * Responds to Android onTrimMemory() signals to keep background RAM usage minimal.
 */
object FerriteAppIconCache {
    const val MAX_CACHE_BYTES = 4 * 1024 * 1024 // 4 MB
    private const val DEFAULT_ICON_PX = 96

    // Numeric ComponentCallbacks2 constants duplicated for pure-JVM testability.
    private const val TRIM_LEVEL_RUNNING_LOW = 10
    private const val TRIM_LEVEL_RUNNING_CRITICAL = 15
    private const val TRIM_LEVEL_UI_HIDDEN = 20

    private val cache = ByteBudgetLruCache<String, Bitmap>(MAX_CACHE_BYTES) { bmp ->
        runCatching { bmp.allocationByteCount }.getOrElse { bmp.rowBytes * bmp.height }.coerceAtLeast(1)
    }

    /** Pure-JVM helper computing target byte budget for a given ComponentCallbacks2 trim level. */
    fun resolveTrimTargetBytes(level: Int, maxBytes: Int = MAX_CACHE_BYTES): Int = when {
        level == TRIM_LEVEL_RUNNING_CRITICAL || level >= TRIM_LEVEL_UI_HIDDEN -> 0
        level >= TRIM_LEVEL_RUNNING_LOW -> maxBytes / 4
        else -> maxBytes
    }

    fun getBitmap(packageName: String): Bitmap? {
        val bmp = cache.get(packageName)
        return if (bmp != null && !bmp.isRecycled) bmp else {
            if (bmp != null) cache.remove(packageName)
            null
        }
    }

    fun putBitmap(packageName: String, bitmap: Bitmap) {
        if (packageName.isBlank() || bitmap.isRecycled) return
        cache.put(packageName, bitmap)
    }

    fun getOrLoadBitmap(context: Context, packageName: String, sizePx: Int = DEFAULT_ICON_PX): Bitmap? {
        if (packageName.isBlank()) return null
        val key = "${packageName}@${sizePx}"
        getBitmap(key)?.let { return it }
        val loaded = runCatching {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            rasterizeDrawable(drawable, sizePx)
        }.getOrNull() ?: return null
        putBitmap(key, loaded)
        return loaded
    }

    fun getOrLoadDrawable(context: Context, packageName: String, sizePx: Int = DEFAULT_ICON_PX): Drawable? {
        val bmp = getOrLoadBitmap(context, packageName, sizePx) ?: return null
        return BitmapDrawable(context.resources, bmp)
    }

    private fun rasterizeDrawable(drawable: Drawable, sizePx: Int): Bitmap {
        val clamped = sizePx.coerceIn(24, 192)
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            val src = drawable.bitmap
            if (src.width <= clamped && src.height <= clamped) return src
            return Bitmap.createScaledBitmap(src, clamped, clamped, true)
        }
        val bmp = Bitmap.createBitmap(clamped, clamped, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bmp
    }

    fun onTrimMemory(level: Int) {
        val target = resolveTrimTargetBytes(level, MAX_CACHE_BYTES)
        if (target == 0) {
            cache.trimToEmpty()
        } else {
            cache.trimToSize(target)
        }
    }

    fun clear() {
        cache.trimToEmpty()
    }

    fun sizeBytes(): Int = cache.sizeBytes()
    fun entryCount(): Int = cache.entryCount()
}
