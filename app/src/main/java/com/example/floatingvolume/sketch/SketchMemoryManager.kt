package com.example.floatingvolume.sketch

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import java.io.File
import java.util.Locale

/**
 * Pure-Kotlin RAM budget math so zero-Robolectric JVM tests can verify
 * spill thresholds, byte formatting, and canvas pre-flight RAM checks.
 */
object SketchMemoryBudget {
    enum class Pressure { NORMAL, ELEVATED, CRITICAL }

    data class Snapshot(
        val totalDeviceBytes: Long,
        val availableDeviceBytes: Long,
        val javaHeapMaxBytes: Long,
        val javaHeapUsedBytes: Long,
        val pssBytes: Long,
        val layerBytes: Long,
        val compositeBytes: Long,
        val tileCacheBytes: Long,
        val undoResidentBytes: Long,
        val undoDiskBytes: Long,
        val procMemAvailableBytes: Long?,
        val psiSomeAvg10: Float?,
        val lowMemoryFlag: Boolean
    ) {
        val trackedRamBytes: Long
            get() = layerBytes + compositeBytes + tileCacheBytes + undoResidentBytes

        val heapFreeBytes: Long
            get() = (javaHeapMaxBytes - javaHeapUsedBytes).coerceAtLeast(0L)

        val recommendedUndoBudgetBytes: Long
            get() = computeUndoBudgetBytes(javaHeapMaxBytes, availableDeviceBytes)

        val pressure: Pressure
            get() = evaluatePressure(
                lowMemoryFlag = lowMemoryFlag,
                javaHeapMaxBytes = javaHeapMaxBytes,
                javaHeapUsedBytes = javaHeapUsedBytes,
                availableDeviceBytes = availableDeviceBytes,
                psiSomeAvg10 = psiSomeAvg10
            )
    }

    fun computeUndoBudgetBytes(javaHeapMaxBytes: Long, availableDeviceBytes: Long): Long {
        val heapShare = (javaHeapMaxBytes * 0.22).toLong()
        val devShare = if (availableDeviceBytes > 0L) (availableDeviceBytes * 0.08).toLong() else heapShare
        return minOf(heapShare, devShare).coerceIn(4L * 1024L * 1024L, 64L * 1024L * 1024L)
    }

    fun evaluatePressure(
        lowMemoryFlag: Boolean,
        javaHeapMaxBytes: Long,
        javaHeapUsedBytes: Long,
        availableDeviceBytes: Long,
        psiSomeAvg10: Float?
    ): Pressure {
        if (lowMemoryFlag) return Pressure.CRITICAL
        val heapRatio = if (javaHeapMaxBytes > 0L) javaHeapUsedBytes.toDouble() / javaHeapMaxBytes.toDouble() else 0.0
        val psi = psiSomeAvg10 ?: 0f
        if (heapRatio >= 0.82 || psi >= 25f || (availableDeviceBytes in 1L..(180L * 1024L * 1024L))) {
            return Pressure.CRITICAL
        }
        if (heapRatio >= 0.65 || psi >= 8f || (availableDeviceBytes in 1L..(380L * 1024L * 1024L))) {
            return Pressure.ELEVATED
        }
        return Pressure.NORMAL
    }

    fun canAllocateCanvas(width: Int, height: Int, layerCount: Int, availableHeapBytes: Long): Boolean {
        if (width < 8 || height < 8 || layerCount < 1) return false
        val safeLayers = layerCount.toLong()
        val perLayer = width.toLong() * height.toLong() * 4L
        // Layers + 1 composite buffer + safety margin
        val needed = perLayer * (safeLayers + 1L)
        return needed <= (availableHeapBytes * 0.72).toLong()
    }

    fun estimateOraBytes(width: Int, height: Int, layerCount: Int): Long {
        return width.toLong().coerceAtLeast(1L) *
            height.toLong().coerceAtLeast(1L) *
            4L *
            layerCount.toLong().coerceAtLeast(1L)
    }

    fun parseProcMemAvailableBytes(content: String?): Long? {
        if (content.isNullOrBlank()) return null
        for (line in content.lineSequence()) {
            if (line.startsWith("MemAvailable:")) {
                val kb = line.substringAfter(':').trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()
                if (kb != null && kb > 0L) return kb * 1024L
            }
        }
        return null
    }

    fun parsePsiSomeAvg10(content: String?): Float? {
        if (content.isNullOrBlank()) return null
        val firstLine = content.lineSequence().firstOrNull { it.startsWith("some ") } ?: return null
        val token = firstLine.split(Regex("\\s+")).firstOrNull { it.startsWith("avg10=") } ?: return null
        return token.substringAfter('=').toFloatOrNull()
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }
}

/**
 * Runtime RAM budget monitor for Ferrite Sketch.
 * Allocated strictly while SketchMiniActivity is active; never holds Context statically.
 */
class SketchMemoryManager(context: Context) {
    private val appContext = context.applicationContext

    @Volatile var layerBytes: Long = 0L
    @Volatile var compositeBytes: Long = 0L
    @Volatile var tileCacheBytes: Long = 0L
    @Volatile var undoResidentBytes: Long = 0L
    @Volatile var undoDiskBytes: Long = 0L

    private var onReleaseCaches: (() -> Unit)? = null
    private var onSpillUndo: ((targetBytes: Long) -> Unit)? = null

    fun bindCallbacks(releaseCaches: () -> Unit, spillUndo: (Long) -> Unit) {
        onReleaseCaches = releaseCaches
        onSpillUndo = spillUndo
    }

    fun clearCallbacks() {
        onReleaseCaches = null
        onSpillUndo = null
    }

    fun snapshot(): SketchMemoryBudget.Snapshot {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(mi) }

        val rt = Runtime.getRuntime()
        val heapMax = rt.maxMemory()
        val heapUsed = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)

        val dbg = Debug.MemoryInfo()
        runCatching { Debug.getMemoryInfo(dbg) }
        val pssBytes = dbg.totalPss.toLong().coerceAtLeast(0L) * 1024L

        val procAvail = runCatching {
            val f = File("/proc/meminfo")
            if (f.canRead()) SketchMemoryBudget.parseProcMemAvailableBytes(f.readText()) else null
        }.getOrNull()

        val psiAvg10 = runCatching {
            val f = File("/proc/pressure/memory")
            if (f.canRead()) SketchMemoryBudget.parsePsiSomeAvg10(f.readText()) else null
        }.getOrNull()

        return SketchMemoryBudget.Snapshot(
            totalDeviceBytes = mi.totalMem.coerceAtLeast(0L),
            availableDeviceBytes = mi.availMem.coerceAtLeast(0L),
            javaHeapMaxBytes = heapMax,
            javaHeapUsedBytes = heapUsed,
            pssBytes = pssBytes,
            layerBytes = layerBytes,
            compositeBytes = compositeBytes,
            tileCacheBytes = tileCacheBytes,
            undoResidentBytes = undoResidentBytes,
            undoDiskBytes = undoDiskBytes,
            procMemAvailableBytes = procAvail,
            psiSomeAvg10 = psiAvg10,
            lowMemoryFlag = mi.lowMemory
        )
    }

    fun enforceBudget() {
        val snap = snapshot()
        val budget = snap.recommendedUndoBudgetBytes
        when (snap.pressure) {
            SketchMemoryBudget.Pressure.CRITICAL -> {
                onSpillUndo?.invoke((budget / 3L).coerceAtLeast(0L))
                onReleaseCaches?.invoke()
            }
            SketchMemoryBudget.Pressure.ELEVATED -> {
                onSpillUndo?.invoke((budget * 2L / 3L).coerceAtLeast(0L))
            }
            SketchMemoryBudget.Pressure.NORMAL -> {
                if (undoResidentBytes > budget) {
                    onSpillUndo?.invoke(budget)
                }
            }
        }
    }

    fun releaseCaches() {
        onReleaseCaches?.invoke()
        onSpillUndo?.invoke(0L)
    }

    fun buildReportText(): String {
        val s = snapshot()
        return buildString {
            appendLine("Pressure: ${s.pressure.name}")
            appendLine("Tracked Sketch RAM: ${SketchMemoryBudget.formatBytes(s.trackedRamBytes)}")
            appendLine("  Layers: ${SketchMemoryBudget.formatBytes(s.layerBytes)}")
            appendLine("  Composite cache: ${SketchMemoryBudget.formatBytes(s.compositeBytes)}")
            appendLine("  Tile render cache: ${SketchMemoryBudget.formatBytes(s.tileCacheBytes)}")
            appendLine("  Resident undo: ${SketchMemoryBudget.formatBytes(s.undoResidentBytes)}")
            appendLine("Undo spilled to cacheDir: ${SketchMemoryBudget.formatBytes(s.undoDiskBytes)}")
            appendLine("Java heap: ${SketchMemoryBudget.formatBytes(s.javaHeapUsedBytes)} / ${SketchMemoryBudget.formatBytes(s.javaHeapMaxBytes)}")
            appendLine("Process PSS: ${SketchMemoryBudget.formatBytes(s.pssBytes)}")
            appendLine("Device available: ${SketchMemoryBudget.formatBytes(s.availableDeviceBytes)} / ${SketchMemoryBudget.formatBytes(s.totalDeviceBytes)}")
            if (s.procMemAvailableBytes != null) {
                appendLine("/proc/meminfo MemAvailable: ${SketchMemoryBudget.formatBytes(s.procMemAvailableBytes)}")
            }
            if (s.psiSomeAvg10 != null) {
                appendLine("Memory PSI avg10: ${String.format(Locale.US, "%.2f", s.psiSomeAvg10)}%")
            }
            appendLine("Auto-spill undo budget: ${SketchMemoryBudget.formatBytes(s.recommendedUndoBudgetBytes)}")
        }.trimEnd()
    }
}
