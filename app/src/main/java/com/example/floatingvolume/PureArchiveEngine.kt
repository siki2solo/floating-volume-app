package com.example.floatingvolume

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Zero-dependency archive inspection, integrity test, extraction, and creation engine.
 * Pure JVM Kotlin using only java.util.zip.* and java.io.* (no Android framework dependencies).
 */
object PureArchiveEngine {

    const val DEFAULT_MAX_EXTRACT_BYTES: Long = 2L * 1024L * 1024L * 1024L // 2 GB safety cap
    const val DEFAULT_MAX_ENTRIES: Int = 10_000
    const val MIN_FREE_HEADROOM_BYTES: Long = 16L * 1024L * 1024L // 16 MB safety margin
    const val IO_BUFFER_BYTES: Int = 64 * 1024
    const val TAR_BLOCK_SIZE: Int = 512
    const val ENCRYPTED_ZIP_MESSAGE: String = "Encrypted ZIP — Open with External App"

    enum class ArchiveFormat {
        ZIP,
        GZIP,
        TAR,
        TAR_GZ,
        SEVEN_Z,
        RAR4,
        RAR5,
        BZ2,
        XZ,
        UNKNOWN
    }

    enum class CreateFormat {
        ZIP,
        TAR,
        TAR_GZ,
        GZIP
    }

    enum class ErrorCode {
        NONE,
        ENCRYPTED_ZIP,
        UNSUPPORTED_FORMAT,
        ZIP_SLIP,
        LIMIT_EXCEEDED,
        LOW_STORAGE,
        CORRUPT_ARCHIVE,
        CANCELED,
        IO_ERROR
    }

    class ArchiveSecurityException(message: String) : SecurityException(message)
    class ArchiveEncryptedException(message: String = ENCRYPTED_ZIP_MESSAGE) : IOException(message)
    class ArchiveLimitExceededException(message: String) : IOException(message)
    class ArchiveCanceledException(message: String = "Operation canceled") : IOException(message)

    data class ArchiveEntryInfo(
        val path: String,
        val sizeBytes: Long,
        val isDirectory: Boolean,
        val isLink: Boolean = false,
        val isSkippedLink: Boolean = false,
        val linkTarget: String = ""
    )

    data class ArchiveInspectionResult(
        val format: ArchiveFormat,
        val entries: List<ArchiveEntryInfo>,
        val totalDeclaredBytes: Long,
        val isEncrypted: Boolean = false,
        val skippedLinkCount: Int = 0,
        val truncated: Boolean = false,
        val unsupportedReason: String? = null
    )

    data class ArchiveOperationResult(
        val success: Boolean,
        val format: ArchiveFormat,
        val entryCount: Int = 0,
        val bytesProcessed: Long = 0L,
        val skippedLinkCount: Int = 0,
        val errorCode: ErrorCode = ErrorCode.NONE,
        val message: String = ""
    )

    data class ArchiveSourceItem(
        val archivePath: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val lastModifiedMs: Long = System.currentTimeMillis(),
        val openStream: (() -> InputStream)? = null
    )

    data class SplitApkScanResult(
        val apkCount: Int,
        val obbCount: Int,
        val apkNames: List<String>
    )

    interface ExtractionSink {
        fun ensureDirectory(relativeSegments: List<String>)
        fun openFileOutput(relativeSegments: List<String>, displayName: String): OutputStream
    }

    fun isSupported(format: ArchiveFormat): Boolean =
        format == ArchiveFormat.ZIP ||
            format == ArchiveFormat.GZIP ||
            format == ArchiveFormat.TAR ||
            format == ArchiveFormat.TAR_GZ

    fun formatLabel(format: ArchiveFormat): String = when (format) {
        ArchiveFormat.ZIP -> "ZIP"
        ArchiveFormat.GZIP -> "GZIP"
        ArchiveFormat.TAR -> "TAR"
        ArchiveFormat.TAR_GZ -> "TAR.GZ"
        ArchiveFormat.SEVEN_Z -> "7Z"
        ArchiveFormat.RAR4 -> "RAR"
        ArchiveFormat.RAR5 -> "RAR5"
        ArchiveFormat.BZ2 -> "BZ2"
        ArchiveFormat.XZ -> "XZ"
        ArchiveFormat.UNKNOWN -> "Unknown"
    }

    fun isInstallablePackageName(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return lower.endsWith(".apk") ||
            lower.endsWith(".apks") ||
            lower.endsWith(".xapk") ||
            lower.endsWith(".apkm")
    }

    fun isSplitBundleArchive(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return lower.endsWith(".apks") ||
            lower.endsWith(".xapk") ||
            lower.endsWith(".apkm")
    }

    fun isArchiveExtension(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return lower.endsWith(".zip") ||
            lower.endsWith(".jar") ||
            lower.endsWith(".tar") ||
            lower.endsWith(".gz") ||
            lower.endsWith(".tgz") ||
            lower.endsWith(".tar.gz") ||
            lower.endsWith(".7z") ||
            lower.endsWith(".rar") ||
            lower.endsWith(".bz2") ||
            lower.endsWith(".xz") ||
            lower.endsWith(".apks") ||
            lower.endsWith(".xapk") ||
            lower.endsWith(".apkm")
    }

    /**
     * Detects archive format strictly from magic bytes first, using filename only to distinguish
     * TAR.GZ/TGZ from plain GZIP or when magic bytes are unavailable.
     */
    fun detectFormat(headerBytes: ByteArray, fileName: String = ""): ArchiveFormat {
        val lower = fileName.lowercase(Locale.ROOT)
        fun u(idx: Int): Int = headerBytes[idx].toInt() and 0xFF

        // 7-Zip: 37 7A BC AF 27 1C
        if (headerBytes.size >= 6 &&
            u(0) == 0x37 && u(1) == 0x7A && u(2) == 0xBC && u(3) == 0xAF && u(4) == 0x27 && u(5) == 0x1C
        ) return ArchiveFormat.SEVEN_Z

        // RAR5: 52 61 72 21 1A 07 01 00
        if (headerBytes.size >= 8 &&
            u(0) == 0x52 && u(1) == 0x61 && u(2) == 0x72 && u(3) == 0x21 &&
            u(4) == 0x1A && u(5) == 0x07 && u(6) == 0x01 && u(7) == 0x00
        ) return ArchiveFormat.RAR5

        // RAR4: 52 61 72 21 1A 07 00
        if (headerBytes.size >= 7 &&
            u(0) == 0x52 && u(1) == 0x61 && u(2) == 0x72 && u(3) == 0x21 &&
            u(4) == 0x1A && u(5) == 0x07 && u(6) == 0x00
        ) return ArchiveFormat.RAR4

        // BZip2: 42 5A 68 ("BZh")
        if (headerBytes.size >= 3 && u(0) == 0x42 && u(1) == 0x5A && u(2) == 0x68) {
            return ArchiveFormat.BZ2
        }

        // XZ: FD 37 7A 58 5A 00
        if (headerBytes.size >= 6 &&
            u(0) == 0xFD && u(1) == 0x37 && u(2) == 0x7A && u(3) == 0x58 && u(4) == 0x5A && u(5) == 0x00
        ) return ArchiveFormat.XZ

        // ZIP: PK\x03\x04, PK\x05\x06 (empty), PK\x07\x08 (spanned)
        if (headerBytes.size >= 4 &&
            u(0) == 0x50 && u(1) == 0x4B &&
            ((u(2) == 0x03 && u(3) == 0x04) ||
                (u(2) == 0x05 && u(3) == 0x06) ||
                (u(2) == 0x07 && u(3) == 0x08))
        ) return ArchiveFormat.ZIP

        // GZIP: 1F 8B
        if (headerBytes.size >= 2 && u(0) == 0x1F && u(1) == 0x8B) {
            return if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
                ArchiveFormat.TAR_GZ
            } else {
                ArchiveFormat.GZIP
            }
        }

        // TAR: 512-byte header with ustar magic or valid unsigned checksum
        if (headerBytes.size >= TAR_BLOCK_SIZE && isLikelyTarHeader(headerBytes)) {
            return ArchiveFormat.TAR
        }

        // Ambiguous header fallback by filename extension only for non-external magic mismatches
        return when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            lower.endsWith(".tar") -> ArchiveFormat.TAR
            lower.endsWith(".gz") -> ArchiveFormat.GZIP
            lower.endsWith(".zip") || lower.endsWith(".jar") || isSplitBundleArchive(lower) -> ArchiveFormat.ZIP
            lower.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
            lower.endsWith(".rar") -> ArchiveFormat.RAR4
            lower.endsWith(".bz2") -> ArchiveFormat.BZ2
            lower.endsWith(".xz") -> ArchiveFormat.XZ
            else -> ArchiveFormat.UNKNOWN
        }
    }

    /**
     * Reads leading bytes and peeks inside GZIP streams to distinguish TAR.GZ from plain GZIP
     * even if the filename lacks a .tar.gz / .tgz extension.
     */
    fun detectFormatFromProvider(streamProvider: () -> InputStream, fileName: String = ""): ArchiveFormat {
        val header = readHeaderBytes(streamProvider, TAR_BLOCK_SIZE)
        val initial = detectFormat(header, fileName)
        if (initial == ArchiveFormat.GZIP) {
            val innerIsTar = runCatching {
                streamProvider().use { raw ->
                    GZIPInputStream(BufferedInputStream(raw, 8192)).use { gz ->
                        val inner = readFullyUpTo(gz, TAR_BLOCK_SIZE)
                        inner.size >= TAR_BLOCK_SIZE && isLikelyTarHeader(inner)
                    }
                }
            }.getOrDefault(false)
            if (innerIsTar) return ArchiveFormat.TAR_GZ
        }
        return initial
    }

    /**
     * Checks a ZIP local file header (30+ bytes) for GPB encryption bit 0 (0x0001).
     */
    fun isZipLocalHeaderEncrypted(headerBytes: ByteArray): Boolean {
        if (headerBytes.size < 8) return false
        val s0 = headerBytes[0].toInt() and 0xFF
        val s1 = headerBytes[1].toInt() and 0xFF
        val s2 = headerBytes[2].toInt() and 0xFF
        val s3 = headerBytes[3].toInt() and 0xFF
        if (s0 != 0x50 || s1 != 0x4B || s2 != 0x03 || s3 != 0x04) return false
        val flags = (headerBytes[6].toInt() and 0xFF) or ((headerBytes[7].toInt() and 0xFF) shl 8)
        return (flags and 0x0001) != 0
    }

    /**
     * Scans sequential ZIP local file headers from an InputStream to detect GPB bit 0 (0x0001).
     */
    fun detectEncryptedZip(streamProvider: () -> InputStream, maxHeadersToCheck: Int = 64): Boolean {
        return runCatching {
            streamProvider().use { raw ->
                val bis = BufferedInputStream(raw, 16 * 1024)
                val header = ByteArray(30)
                var checked = 0
                while (checked < maxHeadersToCheck) {
                    val got = readExactOrEof(bis, header, 30)
                    if (got < 30) break
                    val s0 = header[0].toInt() and 0xFF
                    val s1 = header[1].toInt() and 0xFF
                    val s2 = header[2].toInt() and 0xFF
                    val s3 = header[3].toInt() and 0xFF
                    if (s0 != 0x50 || s1 != 0x4B || s2 != 0x03 || s3 != 0x04) break
                    val flags = (header[6].toInt() and 0xFF) or ((header[7].toInt() and 0xFF) shl 8)
                    if ((flags and 0x0001) != 0) return@use true
                    checked++
                    // If data descriptor bit (0x0008) is set, compressedSize in local header is 0/deferred; stop safely.
                    if ((flags and 0x0008) != 0) break
                    val compressedSize = readUInt32LE(header, 18)
                    val nameLen = readUInt16LE(header, 26)
                    val extraLen = readUInt16LE(header, 28)
                    val skipBytes = nameLen.toLong() + extraLen.toLong() + compressedSize
                    if (skipBytes < 0L || !skipFully(bis, skipBytes)) break
                }
                false
            }
        }.getOrDefault(false)
    }

    /**
     * Computes a 512-byte TAR header checksum strictly using unsigned bytes (b.toInt() and 0xFF).
     */
    fun computeTarHeaderChecksum(header: ByteArray): Long {
        require(header.size >= TAR_BLOCK_SIZE) { "TAR header must be at least 512 bytes" }
        var sum = 0L
        for (i in 0 until TAR_BLOCK_SIZE) {
            sum += if (i in 148 until 156) 32L else (header[i].toInt() and 0xFF).toLong()
        }
        return sum
    }

    fun verifyTarHeaderChecksum(header: ByteArray): Boolean {
        if (header.size < TAR_BLOCK_SIZE || isAllZeroBlock(header)) return false
        val stored = parseTarOctal(header, 148, 8)
        if (stored < 0L) return false
        return computeTarHeaderChecksum(header) == stored
    }

    fun isLikelyTarHeader(header: ByteArray): Boolean {
        if (header.size < TAR_BLOCK_SIZE || isAllZeroBlock(header)) return false
        val hasUstarMagic = header[257] == 'u'.code.toByte() &&
            header[258] == 's'.code.toByte() &&
            header[259] == 't'.code.toByte() &&
            header[260] == 'a'.code.toByte() &&
            header[261] == 'r'.code.toByte()
        val checksumOk = verifyTarHeaderChecksum(header)
        return checksumOk || (hasUstarMagic && parseTarOctal(header, 124, 12) >= 0L)
    }

    fun validatePathSegment(segment: String): Boolean {
        if (segment.isEmpty()) return false
        if (segment == "." || segment == "..") return false
        if (segment.contains('/') || segment.contains('\\') || segment.contains('\u0000')) return false
        return true
    }

    /**
     * Normalizes an archive entry path and strictly rejects traversal (..), leading /,
     * Windows drive prefixes, null bytes, and empty/invalid segments.
     */
    fun normalizeArchiveRelativePath(rawEntryPath: String): String? {
        if (rawEntryPath.contains('\u0000')) return null
        var path = rawEntryPath.replace('\\', '/').trim()
        if (path.isEmpty()) return null
        // Reject absolute Unix paths and Windows drive-letter paths
        if (path.startsWith("/")) return null
        if (path.length >= 2 && path[0].isLetter() && path[1] == ':') return null
        // Strip safe leading "./" prefix produced by tar tools
        while (path.startsWith("./")) {
            path = path.removePrefix("./")
        }
        // Strip trailing slashes for directories
        while (path.endsWith("/")) {
            path = path.dropLast(1)
        }
        if (path.isEmpty() || path == ".") return null
        val segments = path.split('/')
        for (seg in segments) {
            if (!validatePathSegment(seg)) return null
        }
        return segments.joinToString("/")
    }

    fun splitSafeSegments(rawEntryPath: String): List<String> {
        val normalized = normalizeArchiveRelativePath(rawEntryPath)
            ?: throw ArchiveSecurityException("Unsafe archive path rejected: $rawEntryPath")
        return normalized.split('/')
    }

    fun resolveSafeDestinationFile(destDir: File, rawEntryPath: String): File {
        val normalized = normalizeArchiveRelativePath(rawEntryPath)
            ?: throw ArchiveSecurityException("Unsafe archive path rejected: $rawEntryPath")
        val canonicalRoot = destDir.canonicalFile
        val resolved = File(canonicalRoot, normalized).canonicalFile
        val rootPrefix = if (canonicalRoot.path.endsWith(File.separator)) {
            canonicalRoot.path
        } else {
            canonicalRoot.path + File.separator
        }
        if (resolved.path != canonicalRoot.path && !resolved.path.startsWith(rootPrefix)) {
            throw ArchiveSecurityException("Zip-Slip path escape rejected: $rawEntryPath")
        }
        return resolved
    }

    fun stripGzipExtension(fileName: String): String {
        val clean = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "extracted_file" }
        val lower = clean.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".gz") && clean.length > 3 -> clean.dropLast(3)
            lower.endsWith(".tgz") && clean.length > 4 -> clean.dropLast(4) + ".tar"
            else -> "${clean}.out"
        }
    }

    fun inspectSplitApkArchive(inputStream: InputStream, maxEntries: Int = 1024): SplitApkScanResult {
        val apkNames = mutableListOf<String>()
        var obbCount = 0
        ZipInputStream(BufferedInputStream(inputStream, IO_BUFFER_BYTES)).use { zis ->
            var entry = zis.nextEntry
            var count = 0
            while (entry != null && count < maxEntries) {
                count++
                if (!entry.isDirectory) {
                    val lower = entry.name.lowercase(Locale.ROOT)
                    when {
                        lower.endsWith(".apk") -> apkNames.add(entry.name.substringAfterLast('/'))
                        lower.endsWith(".obb") -> obbCount++
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return SplitApkScanResult(apkCount = apkNames.size, obbCount = obbCount, apkNames = apkNames)
    }

    fun listEntries(
        streamProvider: () -> InputStream,
        fileName: String,
        maxEntries: Int = DEFAULT_MAX_ENTRIES
    ): ArchiveInspectionResult {
        val format = detectFormatFromProvider(streamProvider, fileName)
        if (!isSupported(format)) {
            val label = formatLabel(format)
            return ArchiveInspectionResult(
                format = format,
                entries = emptyList(),
                totalDeclaredBytes = 0L,
                unsupportedReason = if (format == ArchiveFormat.UNKNOWN) {
                    "Unrecognized archive format — open with an external app."
                } else {
                    "$label format is not supported in zero-dependency mode — open with an external app."
                }
            )
        }

        if (format == ArchiveFormat.ZIP) {
            if (detectEncryptedZip(streamProvider)) {
                return ArchiveInspectionResult(
                    format = ArchiveFormat.ZIP,
                    entries = emptyList(),
                    totalDeclaredBytes = 0L,
                    isEncrypted = true,
                    unsupportedReason = ENCRYPTED_ZIP_MESSAGE
                )
            }
            val entries = mutableListOf<ArchiveEntryInfo>()
            var totalBytes = 0L
            var truncated = false
            streamProvider().use { raw ->
                ZipInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (entries.size >= maxEntries) {
                            truncated = true
                            break
                        }
                        val sz = entry.size.coerceAtLeast(0L)
                        totalBytes += sz
                        entries.add(
                            ArchiveEntryInfo(
                                path = entry.name,
                                sizeBytes = entry.size,
                                isDirectory = entry.isDirectory
                            )
                        )
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            return ArchiveInspectionResult(
                format = ArchiveFormat.ZIP,
                entries = entries,
                totalDeclaredBytes = totalBytes,
                truncated = truncated
            )
        }

        if (format == ArchiveFormat.GZIP) {
            val innerName = stripGzipExtension(fileName)
            return ArchiveInspectionResult(
                format = ArchiveFormat.GZIP,
                entries = listOf(
                    ArchiveEntryInfo(
                        path = innerName,
                        sizeBytes = -1L,
                        isDirectory = false
                    )
                ),
                totalDeclaredBytes = 0L
            )
        }

        // TAR or TAR_GZ
        val entries = mutableListOf<ArchiveEntryInfo>()
        var totalBytes = 0L
        var skippedLinks = 0
        var truncated = false
        streamProvider().use { raw ->
            val tarStream: InputStream = if (format == ArchiveFormat.TAR_GZ) {
                GZIPInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES))
            } else {
                BufferedInputStream(raw, IO_BUFFER_BYTES)
            }
            tarStream.use { input ->
                iterateTarEntries(input, skipPayload = true) { header ->
                    if (entries.size >= maxEntries) {
                        truncated = true
                        return@iterateTarEntries false
                    }
                    val isLink = header.isLink
                    if (isLink) skippedLinks++
                    totalBytes += header.sizeBytes.coerceAtLeast(0L)
                    entries.add(
                        ArchiveEntryInfo(
                            path = header.path,
                            sizeBytes = header.sizeBytes,
                            isDirectory = header.isDirectory,
                            isLink = isLink,
                            isSkippedLink = isLink,
                            linkTarget = header.linkName
                        )
                    )
                    true
                }
            }
        }
        return ArchiveInspectionResult(
            format = format,
            entries = entries,
            totalDeclaredBytes = totalBytes,
            skippedLinkCount = skippedLinks,
            truncated = truncated
        )
    }

    fun testIntegrity(
        streamProvider: () -> InputStream,
        fileName: String,
        maxTotalBytes: Long = DEFAULT_MAX_EXTRACT_BYTES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        return runOperation(
            streamProvider = streamProvider,
            fileName = fileName,
            sink = null,
            localDestDir = null,
            availableSpaceBytes = -1L,
            maxTotalBytes = maxTotalBytes,
            maxEntries = maxEntries,
            cancelFlag = cancelFlag,
            onProgress = onProgress
        )
    }

    fun extractToDirectory(
        streamProvider: () -> InputStream,
        fileName: String,
        destDir: File,
        availableSpaceBytes: Long = -1L,
        maxTotalBytes: Long = DEFAULT_MAX_EXTRACT_BYTES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        if (!destDir.exists()) destDir.mkdirs()
        return runOperation(
            streamProvider = streamProvider,
            fileName = fileName,
            sink = null,
            localDestDir = destDir,
            availableSpaceBytes = availableSpaceBytes,
            maxTotalBytes = maxTotalBytes,
            maxEntries = maxEntries,
            cancelFlag = cancelFlag,
            onProgress = onProgress
        )
    }

    fun extractToSink(
        streamProvider: () -> InputStream,
        fileName: String,
        sink: ExtractionSink,
        availableSpaceBytes: Long = -1L,
        maxTotalBytes: Long = DEFAULT_MAX_EXTRACT_BYTES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        return runOperation(
            streamProvider = streamProvider,
            fileName = fileName,
            sink = sink,
            localDestDir = null,
            availableSpaceBytes = availableSpaceBytes,
            maxTotalBytes = maxTotalBytes,
            maxEntries = maxEntries,
            cancelFlag = cancelFlag,
            onProgress = onProgress
        )
    }

    fun createZip(
        sources: List<ArchiveSourceItem>,
        outputStream: OutputStream,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        var count = 0
        var totalBytes = 0L
        val buf = ByteArray(IO_BUFFER_BYTES)
        return try {
            ZipOutputStream(BufferedOutputStream(outputStream, IO_BUFFER_BYTES)).use { zos ->
                for (src in sources) {
                    if (cancelFlag.get()) throw ArchiveCanceledException()
                    val normalized = normalizeArchiveRelativePath(src.archivePath)
                        ?: throw ArchiveSecurityException("Unsafe source path: ${src.archivePath}")
                    if (src.isDirectory) {
                        val entry = ZipEntry("$normalized/").apply { time = src.lastModifiedMs }
                        zos.putNextEntry(entry)
                        zos.closeEntry()
                        count++
                        onProgress(count, totalBytes, normalized)
                    } else {
                        val open = src.openStream ?: continue
                        val entry = ZipEntry(normalized).apply { time = src.lastModifiedMs }
                        zos.putNextEntry(entry)
                        open().use { input ->
                            while (true) {
                                if (cancelFlag.get()) throw ArchiveCanceledException()
                                val r = input.read(buf)
                                if (r <= 0) break
                                zos.write(buf, 0, r)
                                totalBytes += r
                            }
                        }
                        zos.closeEntry()
                        count++
                        onProgress(count, totalBytes, normalized)
                    }
                }
            }
            ArchiveOperationResult(
                success = true,
                format = ArchiveFormat.ZIP,
                entryCount = count,
                bytesProcessed = totalBytes,
                message = "Created ZIP with $count item(s)"
            )
        } catch (c: ArchiveCanceledException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.CANCELED, message = "Compression canceled")
        } catch (s: ArchiveSecurityException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.ZIP_SLIP, message = s.message ?: "Unsafe path")
        } catch (t: Throwable) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.IO_ERROR, message = t.message ?: t.javaClass.simpleName)
        }
    }

    fun createTar(
        sources: List<ArchiveSourceItem>,
        outputStream: OutputStream,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        return createTarInternal(sources, outputStream, gzip = false, cancelFlag = cancelFlag, onProgress = onProgress)
    }

    fun createTarGz(
        sources: List<ArchiveSourceItem>,
        outputStream: OutputStream,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        return createTarInternal(sources, outputStream, gzip = true, cancelFlag = cancelFlag, onProgress = onProgress)
    }

    fun createGzip(
        source: ArchiveSourceItem,
        outputStream: OutputStream,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        if (source.isDirectory || source.openStream == null) {
            return ArchiveOperationResult(
                success = false,
                format = ArchiveFormat.GZIP,
                errorCode = ErrorCode.UNSUPPORTED_FORMAT,
                message = "GZIP supports a single file only. Use TAR.GZ or ZIP for folders."
            )
        }
        var totalBytes = 0L
        val buf = ByteArray(IO_BUFFER_BYTES)
        return try {
            GZIPOutputStream(BufferedOutputStream(outputStream, IO_BUFFER_BYTES)).use { gzos ->
                source.openStream.invoke().use { input ->
                    while (true) {
                        if (cancelFlag.get()) throw ArchiveCanceledException()
                        val r = input.read(buf)
                        if (r <= 0) break
                        gzos.write(buf, 0, r)
                        totalBytes += r
                        onProgress(1, totalBytes, source.archivePath)
                    }
                }
            }
            ArchiveOperationResult(
                success = true,
                format = ArchiveFormat.GZIP,
                entryCount = 1,
                bytesProcessed = totalBytes,
                message = "Created GZIP archive"
            )
        } catch (c: ArchiveCanceledException) {
            ArchiveOperationResult(false, ArchiveFormat.GZIP, 0, totalBytes, errorCode = ErrorCode.CANCELED, message = "Compression canceled")
        } catch (t: Throwable) {
            ArchiveOperationResult(false, ArchiveFormat.GZIP, 0, totalBytes, errorCode = ErrorCode.IO_ERROR, message = t.message ?: t.javaClass.simpleName)
        }
    }

    private fun createTarInternal(
        sources: List<ArchiveSourceItem>,
        outputStream: OutputStream,
        gzip: Boolean,
        cancelFlag: AtomicBoolean,
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit
    ): ArchiveOperationResult {
        val format = if (gzip) ArchiveFormat.TAR_GZ else ArchiveFormat.TAR
        var count = 0
        var totalBytes = 0L
        val buf = ByteArray(IO_BUFFER_BYTES)
        return try {
            val sink: OutputStream = if (gzip) {
                GZIPOutputStream(BufferedOutputStream(outputStream, IO_BUFFER_BYTES))
            } else {
                BufferedOutputStream(outputStream, IO_BUFFER_BYTES)
            }
            sink.use { out ->
                for (src in sources) {
                    if (cancelFlag.get()) throw ArchiveCanceledException()
                    val normalized = normalizeArchiveRelativePath(src.archivePath)
                        ?: throw ArchiveSecurityException("Unsafe source path: ${src.archivePath}")
                    if (src.isDirectory) {
                        writeTarEntryHeader(out, "$normalized/", 0L, isDirectory = true, mtimeSec = src.lastModifiedMs / 1000L)
                        count++
                        onProgress(count, totalBytes, normalized)
                    } else {
                        val open = src.openStream ?: continue
                        val payloadBytes = if (src.sizeBytes >= 0L) {
                            writeTarEntryHeader(out, normalized, src.sizeBytes, isDirectory = false, mtimeSec = src.lastModifiedMs / 1000L)
                            var written = 0L
                            open().use { input ->
                                while (true) {
                                    if (cancelFlag.get()) throw ArchiveCanceledException()
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    out.write(buf, 0, r)
                                    written += r
                                }
                            }
                            if (written != src.sizeBytes) {
                                throw IOException("File size changed while archiving $normalized (expected ${src.sizeBytes}, got $written)")
                            }
                            written
                        } else {
                            // Buffer unknown-size SAF stream up to safety limit so TAR header size is exact
                            val baos = ByteArrayOutputStream()
                            var written = 0L
                            open().use { input ->
                                while (true) {
                                    if (cancelFlag.get()) throw ArchiveCanceledException()
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    written += r
                                    if (written > 128L * 1024L * 1024L) {
                                        throw ArchiveLimitExceededException("Unknown-size stream exceeds 128 MB TAR buffer limit")
                                    }
                                    baos.write(buf, 0, r)
                                }
                            }
                            val data = baos.toByteArray()
                            writeTarEntryHeader(out, normalized, data.size.toLong(), isDirectory = false, mtimeSec = src.lastModifiedMs / 1000L)
                            out.write(data)
                            data.size.toLong()
                        }
                        writeTarPadding(out, payloadBytes)
                        totalBytes += payloadBytes
                        count++
                        onProgress(count, totalBytes, normalized)
                    }
                }
                // Two 512-byte zero blocks terminate a valid TAR archive
                val zeroBlock = ByteArray(TAR_BLOCK_SIZE)
                out.write(zeroBlock)
                out.write(zeroBlock)
            }
            ArchiveOperationResult(
                success = true,
                format = format,
                entryCount = count,
                bytesProcessed = totalBytes,
                message = "Created ${formatLabel(format)} with $count item(s)"
            )
        } catch (c: ArchiveCanceledException) {
            ArchiveOperationResult(false, format, count, totalBytes, errorCode = ErrorCode.CANCELED, message = "Compression canceled")
        } catch (s: ArchiveSecurityException) {
            ArchiveOperationResult(false, format, count, totalBytes, errorCode = ErrorCode.ZIP_SLIP, message = s.message ?: "Unsafe path")
        } catch (l: ArchiveLimitExceededException) {
            ArchiveOperationResult(false, format, count, totalBytes, errorCode = ErrorCode.LIMIT_EXCEEDED, message = l.message ?: "Limit exceeded")
        } catch (t: Throwable) {
            ArchiveOperationResult(false, format, count, totalBytes, errorCode = ErrorCode.IO_ERROR, message = t.message ?: t.javaClass.simpleName)
        }
    }

    private fun runOperation(
        streamProvider: () -> InputStream,
        fileName: String,
        sink: ExtractionSink?,
        localDestDir: File?,
        availableSpaceBytes: Long,
        maxTotalBytes: Long,
        maxEntries: Int,
        cancelFlag: AtomicBoolean,
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit
    ): ArchiveOperationResult {
        val format = detectFormatFromProvider(streamProvider, fileName)
        if (!isSupported(format)) {
            return ArchiveOperationResult(
                success = false,
                format = format,
                errorCode = ErrorCode.UNSUPPORTED_FORMAT,
                message = "${formatLabel(format)} is not supported in zero-dependency mode — open with an external app."
            )
        }

        val effectiveSpaceLimit = if (availableSpaceBytes >= 0L) {
            (availableSpaceBytes - MIN_FREE_HEADROOM_BYTES).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }

        var count = 0
        var totalBytes = 0L
        var skippedLinks = 0
        val buf = ByteArray(IO_BUFFER_BYTES)

        fun enforceLimits(nextBytes: Long) {
            if (cancelFlag.get()) throw ArchiveCanceledException()
            val updated = totalBytes + nextBytes
            if (updated < 0L || updated > maxTotalBytes) {
                throw ArchiveLimitExceededException("Archive exceeds uncompressed safety limit (${maxTotalBytes / (1024L * 1024L)} MB)")
            }
            if (availableSpaceBytes >= 0L && (localDestDir != null || sink != null) && updated > effectiveSpaceLimit) {
                throw ArchiveLimitExceededException("Insufficient free storage space (16 MB safety margin reserved)")
            }
            totalBytes = updated
        }

        fun streamToTarget(input: InputStream, targetOut: OutputStream?, currentName: String) {
            while (true) {
                if (cancelFlag.get()) throw ArchiveCanceledException()
                val r = input.read(buf)
                if (r <= 0) break
                enforceLimits(r.toLong())
                targetOut?.write(buf, 0, r)
                onProgress(count, totalBytes, currentName)
            }
        }

        return try {
            when (format) {
                ArchiveFormat.ZIP -> {
                    if (detectEncryptedZip(streamProvider)) {
                        throw ArchiveEncryptedException(ENCRYPTED_ZIP_MESSAGE)
                    }
                    streamProvider().use { raw ->
                        ZipInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES)).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                if (cancelFlag.get()) throw ArchiveCanceledException()
                                count++
                                if (count > maxEntries) {
                                    throw ArchiveLimitExceededException("Archive exceeds max entry limit ($maxEntries)")
                                }
                                val entryName = entry.name
                                // Always validate path security even during integrity test
                                val segments = splitSafeSegments(entryName)
                                if (entry.isDirectory) {
                                    if (localDestDir != null) {
                                        val dir = resolveSafeDestinationFile(localDestDir, entryName)
                                        if (!dir.exists()) dir.mkdirs()
                                    } else {
                                        sink?.ensureDirectory(segments)
                                    }
                                    onProgress(count, totalBytes, entryName)
                                } else {
                                    val out: OutputStream? = when {
                                        localDestDir != null -> {
                                            val file = resolveSafeDestinationFile(localDestDir, entryName)
                                            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                                            BufferedOutputStream(file.outputStream(), IO_BUFFER_BYTES)
                                        }
                                        sink != null -> {
                                            val parentSegs = if (segments.size > 1) segments.dropLast(1) else emptyList()
                                            if (parentSegs.isNotEmpty()) sink.ensureDirectory(parentSegs)
                                            BufferedOutputStream(sink.openFileOutput(parentSegs, segments.last()), IO_BUFFER_BYTES)
                                        }
                                        else -> null
                                    }
                                    out.use { streamToTarget(zis, it, entryName) }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    }
                }
                ArchiveFormat.GZIP -> {
                    val innerName = stripGzipExtension(fileName)
                    val segments = splitSafeSegments(innerName)
                    count = 1
                    streamProvider().use { raw ->
                        GZIPInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES)).use { gzis ->
                            val out: OutputStream? = when {
                                localDestDir != null -> {
                                    val file = resolveSafeDestinationFile(localDestDir, innerName)
                                    file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                                    BufferedOutputStream(file.outputStream(), IO_BUFFER_BYTES)
                                }
                                sink != null -> {
                                    BufferedOutputStream(sink.openFileOutput(emptyList(), segments.last()), IO_BUFFER_BYTES)
                                }
                                else -> null
                            }
                            out.use { streamToTarget(gzis, it, innerName) }
                        }
                    }
                }
                ArchiveFormat.TAR, ArchiveFormat.TAR_GZ -> {
                    streamProvider().use { raw ->
                        val tarIn: InputStream = if (format == ArchiveFormat.TAR_GZ) {
                            GZIPInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES))
                        } else {
                            BufferedInputStream(raw, IO_BUFFER_BYTES)
                        }
                        tarIn.use { input ->
                            iterateTarEntries(input, skipPayload = false) { header ->
                                if (cancelFlag.get()) throw ArchiveCanceledException()
                                count++
                                if (count > maxEntries) {
                                    throw ArchiveLimitExceededException("Archive exceeds max entry limit ($maxEntries)")
                                }
                                if (header.isLink) {
                                    // Explicitly skip TAR symlinks and hardlinks so Zip-Slip cannot be bypassed
                                    skippedLinks++
                                    skipFully(input, header.paddedSizeBytes)
                                    onProgress(count, totalBytes, "[skipped link] ${header.path}")
                                    return@iterateTarEntries true
                                }
                                val segments = splitSafeSegments(header.path)
                                if (header.isDirectory) {
                                    if (localDestDir != null) {
                                        val dir = resolveSafeDestinationFile(localDestDir, header.path)
                                        if (!dir.exists()) dir.mkdirs()
                                    } else {
                                        sink?.ensureDirectory(segments)
                                    }
                                    skipFully(input, header.paddedSizeBytes)
                                    onProgress(count, totalBytes, header.path)
                                } else {
                                    val out: OutputStream? = when {
                                        localDestDir != null -> {
                                            val file = resolveSafeDestinationFile(localDestDir, header.path)
                                            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                                            BufferedOutputStream(file.outputStream(), IO_BUFFER_BYTES)
                                        }
                                        sink != null -> {
                                            val parentSegs = if (segments.size > 1) segments.dropLast(1) else emptyList()
                                            if (parentSegs.isNotEmpty()) sink.ensureDirectory(parentSegs)
                                            BufferedOutputStream(sink.openFileOutput(parentSegs, segments.last()), IO_BUFFER_BYTES)
                                        }
                                        else -> null
                                    }
                                    out.use { target ->
                                        var remaining = header.sizeBytes
                                        while (remaining > 0L) {
                                            if (cancelFlag.get()) throw ArchiveCanceledException()
                                            val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                            val r = input.read(buf, 0, toRead)
                                            if (r <= 0) throw IOException("Unexpected EOF inside TAR entry: ${header.path}")
                                            enforceLimits(r.toLong())
                                            target?.write(buf, 0, r)
                                            remaining -= r
                                            onProgress(count, totalBytes, header.path)
                                        }
                                    }
                                    val padding = header.paddedSizeBytes - header.sizeBytes
                                    if (padding > 0L) skipFully(input, padding)
                                }
                                true
                            }
                        }
                    }
                }
                else -> throw IOException("Unsupported format")
            }

            val linkNote = if (skippedLinks > 0) " ($skippedLinks link(s) skipped safely)" else ""
            val actionVerb = if (localDestDir != null || sink != null) "Extracted" else "Verified"
            ArchiveOperationResult(
                success = true,
                format = format,
                entryCount = count,
                bytesProcessed = totalBytes,
                skippedLinkCount = skippedLinks,
                errorCode = ErrorCode.NONE,
                message = "$actionVerb $count entry(ies)$linkNote"
            )
        } catch (c: ArchiveCanceledException) {
            ArchiveOperationResult(false, format, count, totalBytes, skippedLinks, ErrorCode.CANCELED, "Operation canceled")
        } catch (e: ArchiveEncryptedException) {
            ArchiveOperationResult(false, format, count, totalBytes, skippedLinks, ErrorCode.ENCRYPTED_ZIP, ENCRYPTED_ZIP_MESSAGE)
        } catch (s: ArchiveSecurityException) {
            ArchiveOperationResult(false, format, count, totalBytes, skippedLinks, ErrorCode.ZIP_SLIP, s.message ?: "Unsafe path rejected")
        } catch (l: ArchiveLimitExceededException) {
            val code = if (l.message?.contains("storage space", ignoreCase = true) == true) ErrorCode.LOW_STORAGE else ErrorCode.LIMIT_EXCEEDED
            ArchiveOperationResult(false, format, count, totalBytes, skippedLinks, code, l.message ?: "Limit exceeded")
        } catch (z: java.util.zip.ZipException) {
            val msg = z.message.orEmpty()
            if (msg.contains("encrypted", ignoreCase = true)) {
                ArchiveOperationResult(false, format, count, totalBytes, skippedLinks, ErrorCode.ENCRYPTED_ZIP, ENCRYPTED_ZIP_MESSAGE)
            } else {
                ArchiveOperationResult(false, format, count, totalBytes, skippedLinks, ErrorCode.CORRUPT_ARCHIVE, "Corrupt archive: $msg")
            }
        } catch (t: Throwable) {
            ArchiveOperationResult(false, format, count, totalBytes, skippedLinks, ErrorCode.IO_ERROR, t.message ?: t.javaClass.simpleName)
        }
    }

    private data class TarHeader(
        val path: String,
        val sizeBytes: Long,
        val paddedSizeBytes: Long,
        val typeFlag: Byte,
        val isDirectory: Boolean,
        val isLink: Boolean,
        val linkName: String
    )

    private fun iterateTarEntries(
        input: InputStream,
        skipPayload: Boolean,
        onEntry: (TarHeader) -> Boolean
    ) {
        val headerBuf = ByteArray(TAR_BLOCK_SIZE)
        var pendingLongName: String? = null
        var pendingPaxPath: String? = null
        while (true) {
            val got = readExactOrEof(input, headerBuf, TAR_BLOCK_SIZE)
            if (got == 0 || isAllZeroBlock(headerBuf)) break
            if (got < TAR_BLOCK_SIZE) throw IOException("Truncated TAR header block")
            if (!verifyTarHeaderChecksum(headerBuf)) {
                throw IOException("Invalid TAR header checksum")
            }

            val size = parseTarOctal(headerBuf, 124, 12).coerceAtLeast(0L)
            val paddedSize = ((size + TAR_BLOCK_SIZE - 1L) / TAR_BLOCK_SIZE) * TAR_BLOCK_SIZE
            val typeFlag = headerBuf[156]

            // GNU LongLink filename override (typeflag == 'L')
            if (typeFlag == 'L'.code.toByte()) {
                val raw = readPayloadAsBytes(input, size, 64 * 1024)
                val pad = paddedSize - size
                if (pad > 0L) skipFully(input, pad)
                pendingLongName = String(raw, Charsets.UTF_8).trimEnd('\u0000')
                continue
            }

            // Basic PAX extended header (typeflag == 'x') for path= override
            if (typeFlag == 'x'.code.toByte()) {
                val raw = readPayloadAsBytes(input, size, 128 * 1024)
                val pad = paddedSize - size
                if (pad > 0L) skipFully(input, pad)
                val paxPath = parsePaxPathOverride(String(raw, Charsets.UTF_8))
                if (!paxPath.isNullOrEmpty()) pendingPaxPath = paxPath
                continue
            }

            val baseName = readTarString(headerBuf, 0, 100)
            val ustarMagic = readTarString(headerBuf, 257, 5)
            val prefix = if (ustarMagic == "ustar") readTarString(headerBuf, 345, 155) else ""
            val combinedName = when {
                !pendingPaxPath.isNullOrEmpty() -> pendingPaxPath!!
                !pendingLongName.isNullOrEmpty() -> pendingLongName!!
                prefix.isNotEmpty() -> "$prefix/$baseName"
                else -> baseName
            }
            pendingPaxPath = null
            pendingLongName = null

            val isDir = typeFlag == '5'.code.toByte() || combinedName.endsWith("/")
            val isLink = typeFlag == '1'.code.toByte() || typeFlag == '2'.code.toByte()
            val linkName = if (isLink) readTarString(headerBuf, 157, 100) else ""

            val keepGoing = onEntry(
                TarHeader(
                    path = combinedName,
                    sizeBytes = if (isDir || isLink) 0L else size,
                    paddedSizeBytes = if (isDir || isLink) 0L else paddedSize,
                    typeFlag = typeFlag,
                    isDirectory = isDir,
                    isLink = isLink,
                    linkName = linkName
                )
            )
            if (!keepGoing) break
            if (skipPayload && !isDir && !isLink && paddedSize > 0L) {
                skipFully(input, paddedSize)
            }
        }
    }

    private fun parsePaxPathOverride(paxText: String): String? {
        var idx = 0
        while (idx < paxText.length) {
            val spaceIdx = paxText.indexOf(' ', idx)
            if (spaceIdx <= idx) break
            val recLen = paxText.substring(idx, spaceIdx).toIntOrNull() ?: break
            val endIdx = (idx + recLen).coerceAtMost(paxText.length)
            if (endIdx <= spaceIdx + 1) break
            val record = paxText.substring(spaceIdx + 1, endIdx).trimEnd('\n')
            if (record.startsWith("path=")) {
                return record.removePrefix("path=")
            }
            idx = endIdx
        }
        return null
    }

    private fun writeTarEntryHeader(
        out: OutputStream,
        rawPath: String,
        sizeBytes: Long,
        isDirectory: Boolean,
        mtimeSec: Long
    ) {
        val pathBytes = rawPath.toByteArray(Charsets.UTF_8)
        if (pathBytes.size > 100) {
            // Emit GNU LongLink header ('L') for paths exceeding 100 UTF-8 bytes
            val namePayload = pathBytes + byteArrayOf(0)
            val longHeader = buildTarHeaderBlock(
                name = "././@LongLink",
                sizeBytes = namePayload.size.toLong(),
                typeFlag = 'L'.code.toByte(),
                mtimeSec = mtimeSec,
                modeOctal = "0000644"
            )
            out.write(longHeader)
            out.write(namePayload)
            writeTarPadding(out, namePayload.size.toLong())
        }
        val shortName = if (pathBytes.size > 100) {
            String(pathBytes.copyOfRange(0, 100), Charsets.UTF_8)
        } else rawPath
        val header = buildTarHeaderBlock(
            name = shortName,
            sizeBytes = if (isDirectory) 0L else sizeBytes,
            typeFlag = if (isDirectory) '5'.code.toByte() else '0'.code.toByte(),
            mtimeSec = mtimeSec,
            modeOctal = if (isDirectory) "0000755" else "0000644"
        )
        out.write(header)
    }

    private fun buildTarHeaderBlock(
        name: String,
        sizeBytes: Long,
        typeFlag: Byte,
        mtimeSec: Long,
        modeOctal: String
    ): ByteArray {
        val header = ByteArray(TAR_BLOCK_SIZE)
        writeAsciiBytes(header, 0, 100, name)
        writeAsciiBytes(header, 100, 8, modeOctal)
        writeAsciiBytes(header, 108, 8, "0000000")
        writeAsciiBytes(header, 116, 8, "0000000")
        writeTarOctal(header, 124, 12, sizeBytes.coerceAtLeast(0L))
        writeTarOctal(header, 136, 12, mtimeSec.coerceAtLeast(0L))
        // Checksum field filled with spaces while computing checksum
        for (i in 148 until 156) header[i] = 32
        header[156] = typeFlag
        // USTAR magic + version
        writeAsciiBytes(header, 257, 6, "ustar")
        header[263] = '0'.code.toByte()
        header[264] = '0'.code.toByte()
        val checksum = computeTarHeaderChecksum(header)
        val octalChecksum = String.format(Locale.US, "%06o\u0000 ", checksum)
        writeAsciiBytes(header, 148, 8, octalChecksum)
        return header
    }

    private fun writeTarPadding(out: OutputStream, sizeBytes: Long) {
        val rem = (sizeBytes % TAR_BLOCK_SIZE).toInt()
        if (rem != 0) {
            out.write(ByteArray(TAR_BLOCK_SIZE - rem))
        }
    }

    private fun writeAsciiBytes(target: ByteArray, offset: Int, length: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val copyLen = minOf(bytes.size, length)
        System.arraycopy(bytes, 0, target, offset, copyLen)
    }

    private fun writeTarOctal(target: ByteArray, offset: Int, length: Int, value: Long) {
        val formatted = String.format(Locale.US, "%0${length - 1}o\u0000", value)
        writeAsciiBytes(target, offset, length, formatted)
    }

    private fun parseTarOctal(bytes: ByteArray, offset: Int, length: Int): Long {
        var result = 0L
        var sawDigit = false
        for (i in offset until offset + length) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) break
            if (b == 32) {
                if (sawDigit) break
                continue
            }
            if (b in '0'.code..'7'.code) {
                sawDigit = true
                result = (result shl 3) + (b - '0'.code)
            } else {
                return -1L
            }
        }
        return if (sawDigit) result else 0L
    }

    private fun readTarString(bytes: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = (offset + length).coerceAtMost(bytes.size)
        while (end < limit && bytes[end] != 0.toByte()) end++
        return String(bytes, offset, end - offset, Charsets.UTF_8)
    }

    private fun isAllZeroBlock(block: ByteArray): Boolean {
        for (i in 0 until minOf(block.size, TAR_BLOCK_SIZE)) {
            if (block[i] != 0.toByte()) return false
        }
        return true
    }

    private fun readHeaderBytes(streamProvider: () -> InputStream, maxBytes: Int): ByteArray {
        return runCatching {
            streamProvider().use { readFullyUpTo(it, maxBytes) }
        }.getOrDefault(ByteArray(0))
    }

    private fun readFullyUpTo(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArray(maxBytes)
        val got = readExactOrEof(input, out, maxBytes)
        return if (got == maxBytes) out else out.copyOf(got)
    }

    private fun readExactOrEof(input: InputStream, target: ByteArray, count: Int): Int {
        var total = 0
        while (total < count) {
            val r = input.read(target, total, count - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    private fun readPayloadAsBytes(input: InputStream, size: Long, maxAllowed: Int): ByteArray {
        if (size < 0L || size > maxAllowed.toLong()) {
            throw ArchiveLimitExceededException("TAR metadata entry exceeds safety cap ($maxAllowed bytes)")
        }
        val out = ByteArray(size.toInt())
        val got = readExactOrEof(input, out, out.size)
        if (got < out.size) throw IOException("Truncated TAR metadata entry")
        return out
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long): Boolean {
        var remaining = bytesToSkip
        val scratch = ByteArray(minOf(IO_BUFFER_BYTES.toLong(), remaining.coerceAtLeast(1L)).toInt())
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val r = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (r <= 0) return false
                remaining -= r
            }
        }
        return true
    }

    private fun readUInt16LE(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or ((b[offset + 1].toInt() and 0xFF) shl 8)

    private fun readUInt32LE(b: ByteArray, offset: Int): Long =
        (b[offset].toLong() and 0xFFL) or
            ((b[offset + 1].toLong() and 0xFFL) shl 8) or
            ((b[offset + 2].toLong() and 0xFFL) shl 16) or
            ((b[offset + 3].toLong() and 0xFFL) shl 24)
}
