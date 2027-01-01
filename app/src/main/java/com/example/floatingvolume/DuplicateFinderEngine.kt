package com.example.floatingvolume

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Pure-Kotlin O(1)-hash-per-unique-size Duplicate & Stale Junk scanner.
 * Files whose byte length is unique are NEVER hashed, avoiding pointless I/O.
 */
object DuplicateFinderEngine {

    data class FileEntry(
        val path: String,
        val name: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    data class DuplicateGroup(
        val sha256: String,
        val sizeBytes: Long,
        val files: List<FileEntry>
    ) {
        val reclaimableBytes: Long get() = if (files.size > 1) sizeBytes * (files.size - 1) else 0L
    }

    data class JunkScanReport(
        val duplicateGroups: List<DuplicateGroup>,
        val staleApks: List<FileEntry>,
        val oldScreenshots: List<FileEntry>,
        val hashOperationsCount: Int
    )

    fun scanEntries(
        entries: List<FileEntry>,
        nowMs: Long = System.currentTimeMillis(),
        staleThresholdDays: Int = 30,
        hashProvider: (FileEntry) -> String?
    ): JunkScanReport {
        val staleCutoffMs = nowMs - staleThresholdDays.coerceAtLeast(1) * 86_400_000L
        val staleApks = mutableListOf<FileEntry>()
        val oldScreenshots = mutableListOf<FileEntry>()

        for (item in entries) {
            if (item.sizeBytes <= 0L) continue
            val low = item.name.lowercase()
            if (low.endsWith(".apk") || low.endsWith(".apks") || low.endsWith(".xapk")) {
                if (item.lastModifiedMs in 1L..staleCutoffMs) {
                    staleApks.add(item)
                }
            }
            val pathLow = item.path.lowercase()
            if ((pathLow.contains("screenshot") || low.startsWith("screenshot")) &&
                (low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".webp")) &&
                item.lastModifiedMs in 1L..staleCutoffMs
            ) {
                oldScreenshots.add(item)
            }
        }

        val bySize = entries.filter { it.sizeBytes > 0L }.groupBy { it.sizeBytes }
        var hashOps = 0
        val groups = mutableListOf<DuplicateGroup>()
        for ((size, bucket) in bySize) {
            if (bucket.size < 2) continue
            val byHash = LinkedHashMap<String, MutableList<FileEntry>>()
            for (f in bucket) {
                hashOps++
                val digest = hashProvider(f) ?: continue
                byHash.getOrPut(digest) { mutableListOf() }.add(f)
            }
            for ((hash, dupes) in byHash) {
                if (dupes.size >= 2) {
                    groups.add(DuplicateGroup(hash, size, dupes))
                }
            }
        }

        return JunkScanReport(
            duplicateGroups = groups.sortedByDescending { it.reclaimableBytes },
            staleApks = staleApks.sortedByDescending { it.sizeBytes },
            oldScreenshots = oldScreenshots.sortedByDescending { it.sizeBytes },
            hashOperationsCount = hashOps
        )
    }

    fun computeFileSha256(file: File): String? {
        if (!file.exists() || !file.isFile || !file.canRead()) return null
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val r = fis.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                }
            }
            md.digest().joinToString("") { b -> String.format(java.util.Locale.ROOT, "%02x", b.toInt() and 0xFF) }
        }.getOrNull()
    }
}
