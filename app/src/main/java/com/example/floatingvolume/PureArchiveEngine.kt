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
import java.io.Closeable
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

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
        LZ4,
        ZST,
        ISO,
        CAB,
        DMG,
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
        ArchiveFormat.LZ4 -> "LZ4"
        ArchiveFormat.ZST -> "ZST"
        ArchiveFormat.ISO -> "ISO"
        ArchiveFormat.CAB -> "CAB"
        ArchiveFormat.DMG -> "DMG"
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
            lower.endsWith(".lz4") ||
            lower.endsWith(".zst") ||
            lower.endsWith(".iso") ||
            lower.endsWith(".cab") ||
            lower.endsWith(".dmg") ||
            lower.endsWith(".zip.001") ||
            lower.endsWith(".001") ||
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

        // LZ4 frame: 04 22 4D 18
        if (headerBytes.size >= 4 &&
            u(0) == 0x04 && u(1) == 0x22 && u(2) == 0x4D && u(3) == 0x18
        ) return ArchiveFormat.LZ4

        // ZSTD: 28 B5 2F FD
        if (headerBytes.size >= 4 &&
            u(0) == 0x28 && u(1) == 0xB5 && u(2) == 0x2F && u(3) == 0xFD
        ) return ArchiveFormat.ZST

        // CAB: 4D 53 43 46 ("MSCF")
        if (headerBytes.size >= 4 &&
            u(0) == 0x4D && u(1) == 0x53 && u(2) == 0x43 && u(3) == 0x46
        ) return ArchiveFormat.CAB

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
            lower.endsWith(".zip") || lower.endsWith(".jar") || lower.endsWith(".zip.001") || isSplitBundleArchive(lower) -> ArchiveFormat.ZIP
            lower.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
            lower.endsWith(".rar") -> ArchiveFormat.RAR4
            lower.endsWith(".bz2") -> ArchiveFormat.BZ2
            lower.endsWith(".xz") -> ArchiveFormat.XZ
            lower.endsWith(".lz4") -> ArchiveFormat.LZ4
            lower.endsWith(".zst") -> ArchiveFormat.ZST
            lower.endsWith(".iso") -> ArchiveFormat.ISO
            lower.endsWith(".cab") -> ArchiveFormat.CAB
            lower.endsWith(".dmg") -> ArchiveFormat.DMG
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
        compressionLevel: Int = 6,
        charsetName: String = "UTF-8",
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        var count = 0
        var totalBytes = 0L
        val buf = ByteArray(IO_BUFFER_BYTES)
        val safeCharset = runCatching { java.nio.charset.Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)
        return try {
            ZipOutputStream(BufferedOutputStream(outputStream, IO_BUFFER_BYTES), safeCharset).apply {
                setLevel(compressionLevel.coerceIn(0, 9))
            }.use { zos ->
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
                !pendingPaxPath.isNullOrEmpty() -> pendingPaxPath.orEmpty()
                !pendingLongName.isNullOrEmpty() -> pendingLongName.orEmpty()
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

    // =========================================================================
    // Ferrite v6.6 Wave 1B: Pure-Kotlin WinZip AES-256, ZipCrypto, Raw ZIP CD
    // Reader/Writer, In-Place Edit, Multi-Part .001 Splits & Parallel Deflate
    // =========================================================================

    const val PARALLEL_COMPRESS_THRESHOLD_BYTES: Long = 8L * 1024L * 1024L // 8 MB per-file cap
    const val MAX_PARALLEL_THREADS: Int = 4
    const val ZIP_FLAG_ENCRYPTED: Int = 0x0001
    const val ZIP_FLAG_DATA_DESCRIPTOR: Int = 0x0008
    const val ZIP_FLAG_UTF8: Int = 0x0800
    const val ZIP_METHOD_STORE: Int = 0
    const val ZIP_METHOD_DEFLATE: Int = 8
    const val ZIP_METHOD_WINZIP_AES: Int = 99
    const val WINZIP_AES_EXTRA_ID: Int = 0x9901
    const val WINZIP_AES_AE1: Int = 0x0001
    const val WINZIP_AES_AE2: Int = 0x0002
    const val WINZIP_AES_STRENGTH_128: Int = 0x01
    const val WINZIP_AES_STRENGTH_192: Int = 0x02
    const val WINZIP_AES_STRENGTH_256: Int = 0x03
    const val WINZIP_PBKDF2_ITERATIONS: Int = 1000
    const val WINZIP_HMAC_TAG_BYTES: Int = 10

    private val ZIPCRYPTO_CRC_TABLE: IntArray = IntArray(256).also { table ->
        for (i in 0 until 256) {
            var c = i
            for (j in 0 until 8) {
                c = if ((c and 1) != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1
            }
            table[i] = c
        }
    }

    interface SeekableByteSource : Closeable {
        val length: Long
        fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int = 0, count: Int = buffer.size - bufferOffset): Int
    }

    class FileSeekableSource(val file: File) : SeekableByteSource {
        private val raf = RandomAccessFile(file, "r")
        override val length: Long get() = raf.length()
        override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, count: Int): Int {
            if (offset < 0L || count <= 0 || offset >= length) return -1
            synchronized(raf) {
                raf.seek(offset)
                return raf.read(buffer, bufferOffset, count)
            }
        }
        override fun close() { runCatching { raf.close() } }
    }

    class ByteArraySeekableSource(private val data: ByteArray) : SeekableByteSource {
        override val length: Long get() = data.size.toLong()
        override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, count: Int): Int {
            if (offset < 0L || count <= 0 || offset >= data.size.toLong()) return -1
            val avail = (data.size.toLong() - offset).coerceAtMost(count.toLong()).toInt()
            System.arraycopy(data, offset.toInt(), buffer, bufferOffset, avail)
            return avail
        }
        override fun close() {}
    }

    /**
     * Virtual seekable reader spanning sequential split archive parts (.001, .002, ...).
     * Maps global byte offsets directly to part files with ZERO multi-GB temp copying.
     */
    class MultiPartSeekableSource(val parts: List<File>) : SeekableByteSource {
        private val offsets: LongArray
        private val sizes: LongArray
        private val rafs: Array<RandomAccessFile>
        override val length: Long

        init {
            require(parts.isNotEmpty()) { "Split archive requires at least one part file" }
            offsets = LongArray(parts.size)
            sizes = LongArray(parts.size)
            rafs = Array(parts.size) { i -> RandomAccessFile(parts[i], "r") }
            var acc = 0L
            for (i in parts.indices) {
                offsets[i] = acc
                val len = rafs[i].length().coerceAtLeast(0L)
                sizes[i] = len
                acc += len
            }
            length = acc
        }

        override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, count: Int): Int {
            if (offset < 0L || count <= 0 || offset >= length) return -1
            var pos = offset
            var totalRead = 0
            while (totalRead < count && pos < length) {
                val partIdx = findPartIndex(pos)
                if (partIdx < 0) break
                val localOffset = pos - offsets[partIdx]
                val remainingInPart = sizes[partIdx] - localOffset
                val want = minOf((count - totalRead).toLong(), remainingInPart).toInt()
                val raf = rafs[partIdx]
                val got = synchronized(raf) {
                    raf.seek(localOffset)
                    raf.read(buffer, bufferOffset + totalRead, want)
                }
                if (got <= 0) break
                totalRead += got
                pos += got
            }
            return if (totalRead == 0) -1 else totalRead
        }

        private fun findPartIndex(globalOffset: Long): Int {
            var lo = 0
            var hi = offsets.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val start = offsets[mid]
                val end = start + sizes[mid]
                when {
                    globalOffset < start -> hi = mid - 1
                    globalOffset >= end -> lo = mid + 1
                    else -> return mid
                }
            }
            return -1
        }

        override fun close() {
            rafs.forEach { r -> runCatching { r.close() } }
        }
    }

    /** Safe sequential InputStream concatenating split archive parts without copying to temp disk. */
    class ConcatenatedPartsInputStream(private val partOpeners: List<() -> InputStream>) : InputStream() {
        private var index = 0
        private var current: InputStream? = null

        private fun ensureStream(): InputStream? {
            while (current == null && index < partOpeners.size) {
                current = partOpeners[index++]()
            }
            return current
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val r = read(single, 0, 1)
            return if (r <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            while (true) {
                val stream = ensureStream() ?: return -1
                val r = stream.read(b, off, len)
                if (r > 0) return r
                runCatching { stream.close() }
                current = null
            }
        }

        override fun close() {
            runCatching { current?.close() }
            current = null
            index = partOpeners.size
        }
    }

    enum class ZipEncryptionKind { NONE, ZIPCRYPTO, WINZIP_AES }

    data class WinZipAesMeta(
        val vendorVersion: Int, // 0x0001 (AE-1) or 0x0002 (AE-2)
        val strength: Int,      // 1=128, 2=192, 3=256
        val actualMethod: Int   // 0=STORE, 8=DEFLATE
    ) {
        val keyBytes: Int get() = when (strength) {
            WINZIP_AES_STRENGTH_128 -> 16
            WINZIP_AES_STRENGTH_192 -> 24
            else -> 32
        }
        val saltBytes: Int get() = keyBytes / 2
    }

    data class RawZipCdEntry(
        val name: String,
        val isDirectory: Boolean,
        val versionMadeBy: Int,
        val versionNeeded: Int,
        val flags: Int,
        val compressionMethod: Int,
        val dosTime: Int,
        val dosDate: Int,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val diskNumberStart: Int,
        val internalAttr: Int,
        val externalAttr: Long,
        val localHeaderOffset: Long,
        val extra: ByteArray,
        val comment: ByteArray,
        val aesMeta: WinZipAesMeta?
    ) {
        val encryptionKind: ZipEncryptionKind
            get() = when {
                (flags and ZIP_FLAG_ENCRYPTED) == 0 -> ZipEncryptionKind.NONE
                compressionMethod == ZIP_METHOD_WINZIP_AES && aesMeta != null -> ZipEncryptionKind.WINZIP_AES
                else -> ZipEncryptionKind.ZIPCRYPTO
            }
    }

    data class ZipEditPlan(
        val additions: List<ArchiveSourceItem> = emptyList(),
        val deletions: Set<String> = emptySet(),
        val renames: Map<String, String> = emptyMap(),
        val encryptPassword: String? = null
    )

    data class WinZipDerivedKeys(
        val aesKey: ByteArray,
        val hmacKey: ByteArray,
        val passwordVerify: ByteArray
    )

    /** Returns true if filename matches a first split archive volume (e.g., archive.zip.001). */
    fun isSplitFirstPartName(fileName: String): Boolean {
        return fileName.lowercase(Locale.ROOT).endsWith(".001")
    }

    /** Returns true if filename is a split archive part (.001, .002, ...). */
    fun isSplitPartName(fileName: String): Boolean {
        return Regex("\\.\\d{3}$").containsMatchIn(fileName)
    }

    /** Discovers sequential sibling parts (.001, .002, .003, ...) in the same directory. */
    fun discoverSplitParts(firstPart: File): List<File> {
        val parent = firstPart.parentFile ?: return listOf(firstPart)
        val name = firstPart.name
        val base = if (Regex("\\.\\d{3}$").containsMatchIn(name)) {
            name.substringBeforeLast('.')
        } else {
            return listOf(firstPart)
        }
        val parts = mutableListOf<File>()
        var idx = 1
        while (idx <= 999) {
            val ext = String.format(Locale.US, "%03d", idx)
            val candidate = File(parent, "$base.$ext")
            if (!candidate.exists() || !candidate.isFile) break
            parts.add(candidate)
            idx++
        }
        return if (parts.isNotEmpty()) parts else listOf(firstPart)
    }

    /** Opens a seekable reader automatically spanning .001/.002/... parts if present. */
    fun openSeekableArchive(file: File): Pair<SeekableByteSource, List<File>> {
        if (isSplitFirstPartName(file.name)) {
            val parts = discoverSplitParts(file)
            return MultiPartSeekableSource(parts) to parts
        }
        return FileSeekableSource(file) to listOf(file)
    }

    /**
     * Derives WinZip AES keys via PBKDF2WithHmacSHA1 (1000 iterations):
     *   AES key (keyBytes) + HMAC-SHA1 key (keyBytes) + 2-byte password verification value.
     * For AES-256 (strength 0x03): 32 + 32 + 2 = 66 bytes (528 bits).
     */
    fun deriveWinZipAesKeys(password: String, salt: ByteArray, strength: Int = WINZIP_AES_STRENGTH_256): WinZipDerivedKeys {
        val keyLen = when (strength) {
            WINZIP_AES_STRENGTH_128 -> 16
            WINZIP_AES_STRENGTH_192 -> 24
            else -> 32
        }
        val totalBytes = keyLen * 2 + 2
        val spec = PBEKeySpec(password.toCharArray(), salt, WINZIP_PBKDF2_ITERATIONS, totalBytes * 8)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        spec.clearPassword()
        val aesKey = derived.copyOfRange(0, keyLen)
        val hmacKey = derived.copyOfRange(keyLen, keyLen * 2)
        val pwVerify = derived.copyOfRange(keyLen * 2, totalBytes)
        return WinZipDerivedKeys(aesKey, hmacKey, pwVerify)
    }

    /**
     * Spec-exact WinZip AES-CTR mode using AES/ECB/NoPadding and a 128-bit LITTLE-ENDIAN
     * block counter starting at 1 (counter[0] = 1, incrementing from byte 0).
     * NEVER uses Java's big-endian AES/CTR/NoPadding.
     */
    fun winZipAesCtrTransform(
        aesKey: ByteArray,
        input: ByteArray,
        offset: Int = 0,
        length: Int = input.size - offset,
        initialCounter: Long = 1L
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"))
        val counter = ByteArray(16)
        var init = initialCounter
        for (i in 0 until 8) {
            counter[i] = (init and 0xFFL).toByte()
            init = init ushr 8
        }
        val out = ByteArray(length)
        var pos = 0
        while (pos < length) {
            val keystream = cipher.doFinal(counter)
            val block = minOf(16, length - pos)
            for (i in 0 until block) {
                out[pos + i] = ((input[offset + pos + i].toInt() and 0xFF) xor (keystream[i].toInt() and 0xFF)).toByte()
            }
            pos += block
            // Increment 128-bit counter strictly LITTLE-ENDIAN from byte 0
            for (i in 0 until 16) {
                val next = (counter[i].toInt() and 0xFF) + 1
                counter[i] = (next and 0xFF).toByte()
                if (next <= 0xFF) break
            }
        }
        return out
    }

    /** Computes the WinZip 10-byte truncated HMAC-SHA1 authentication tag strictly over ciphertext. */
    fun computeWinZipHmac10(hmacKey: ByteArray, ciphertext: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(hmacKey, "HmacSHA1"))
        val full = mac.doFinal(ciphertext)
        return full.copyOfRange(0, WINZIP_HMAC_TAG_BYTES)
    }

    /** Encrypts raw file bytes into a WinZip AES-256 AE-2 payload: [salt16][pwVerify2][ciphertext][hmac10]. */
    fun encryptWinZipAes256Payload(
        plainBytes: ByteArray,
        password: String,
        useDeflate: Boolean = true,
        saltOverride: ByteArray? = null,
        vendorVersion: Int = WINZIP_AES_AE2
    ): Pair<ByteArray, WinZipAesMeta> {
        val salt = saltOverride?.also { require(it.size == 16) { "AES-256 salt must be 16 bytes" } }
            ?: ByteArray(16).also { SecureRandom().nextBytes(it) }
        val keys = deriveWinZipAesKeys(password, salt, WINZIP_AES_STRENGTH_256)
        val (compBytes, actualMethod) = if (useDeflate && plainBytes.isNotEmpty()) {
            deflateRawBytes(plainBytes) to ZIP_METHOD_DEFLATE
        } else {
            plainBytes to ZIP_METHOD_STORE
        }
        val ciphertext = winZipAesCtrTransform(keys.aesKey, compBytes)
        val tag10 = computeWinZipHmac10(keys.hmacKey, ciphertext)
        val baos = ByteArrayOutputStream(salt.size + 2 + ciphertext.size + tag10.size)
        baos.write(salt)
        baos.write(keys.passwordVerify)
        baos.write(ciphertext)
        baos.write(tag10)
        return baos.toByteArray() to WinZipAesMeta(vendorVersion, WINZIP_AES_STRENGTH_256, actualMethod)
    }

    /** Decrypts and HMAC-authenticates a WinZip AES payload (supports AE-1 & AE-2). */
    fun decryptWinZipAesPayload(
        encryptedPayload: ByteArray,
        aesMeta: WinZipAesMeta,
        password: String,
        expectedCrc32: Long,
        maxOutBytes: Long = 256L * 1024L * 1024L,
        entryName: String = "entry"
    ): ByteArray {
        val saltLen = aesMeta.saltBytes
        val minLen = saltLen + 2 + WINZIP_HMAC_TAG_BYTES
        if (encryptedPayload.size < minLen) {
            throw IOException("Corrupt WinZip AES payload (truncated header/tag)")
        }
        val salt = encryptedPayload.copyOfRange(0, saltLen)
        val storedVerify = encryptedPayload.copyOfRange(saltLen, saltLen + 2)
        val ctStart = saltLen + 2
        val ctEnd = encryptedPayload.size - WINZIP_HMAC_TAG_BYTES
        val ciphertext = encryptedPayload.copyOfRange(ctStart, ctEnd)
        val storedTag = encryptedPayload.copyOfRange(ctEnd, encryptedPayload.size)

        val keys = deriveWinZipAesKeys(password, salt, aesMeta.strength)
        if (!MessageDigest.isEqual(keys.passwordVerify, storedVerify)) {
            throw ArchiveEncryptedException("Incorrect password")
        }
        val computedTag = computeWinZipHmac10(keys.hmacKey, ciphertext)
        if (!MessageDigest.isEqual(computedTag, storedTag)) {
            throw ArchiveEncryptedException("HMAC verification failed (wrong password or tampered ciphertext)")
        }
        val decryptedComp = winZipAesCtrTransform(keys.aesKey, ciphertext)
        val plain = when (aesMeta.actualMethod) {
            ZIP_METHOD_STORE -> {
                if (decryptedComp.size.toLong() > maxOutBytes) {
                    throw ArchiveLimitExceededException("Entry exceeds uncompressed safety limit: $entryName")
                }
                decryptedComp
            }
            ZIP_METHOD_DEFLATE -> inflateRawBytes(decryptedComp, maxOutBytes, encryptedPayload.size.toLong(), entryName)
            else -> throw IOException("Unsupported WinZip AES compression method: ${aesMeta.actualMethod}")
        }
        // AE-1 requires verifying full uncompressed CRC-32; AE-2 stores CRC = 0 (authenticated by HMAC).
        if (aesMeta.vendorVersion == WINZIP_AES_AE1) {
            val actualCrc = computeCrc32Value(plain)
            if (actualCrc != (expectedCrc32 and 0xFFFFFFFFL)) {
                throw IOException("WinZip AE-1 CRC-32 mismatch")
            }
        }
        return plain
    }

    /** Pure-Kotlin legacy PKWARE ZipCrypto stream state (3 x 32-bit CRC-based keys). */
    class ZipCryptoCipher(password: String) {
        private var k0: Int = 0x12345678
        private var k1: Int = 0x23456789
        private var k2: Int = 0x34567890

        init {
            for (b in password.toByteArray(Charsets.UTF_8)) {
                updateKeys(b.toInt() and 0xFF)
            }
        }

        private fun crc32Step(crc: Int, b: Int): Int =
            ZIPCRYPTO_CRC_TABLE[(crc xor b) and 0xFF] xor (crc ushr 8)

        private fun updateKeys(b: Int) {
            k0 = crc32Step(k0, b and 0xFF)
            k1 = (k1 + (k0 and 0xFF)) * 134775813 + 1
            k2 = crc32Step(k2, k1 ushr 24)
        }

        private fun decryptKeyByte(): Int {
            val temp = (k2 or 2) and 0xFFFF
            return ((temp * (temp xor 1)) ushr 8) and 0xFF
        }

        fun decryptBytes(data: ByteArray): ByteArray {
            val out = ByteArray(data.size)
            for (i in data.indices) {
                val c = (data[i].toInt() and 0xFF) xor decryptKeyByte()
                updateKeys(c)
                out[i] = c.toByte()
            }
            return out
        }

        fun encryptBytes(data: ByteArray): ByteArray {
            val out = ByteArray(data.size)
            for (i in data.indices) {
                val p = data[i].toInt() and 0xFF
                val c = p xor decryptKeyByte()
                updateKeys(p)
                out[i] = c.toByte()
            }
            return out
        }
    }

    /** Encrypts compressed bytes with legacy ZipCrypto (useful for unit tests & interop verification). */
    fun encryptZipCryptoPayload(
        compressedBytes: ByteArray,
        password: String,
        crc32: Long,
        dosTime: Int,
        useDataDescriptorCheck: Boolean = false
    ): ByteArray {
        val cipher = ZipCryptoCipher(password)
        val header = ByteArray(12)
        SecureRandom().nextBytes(header)
        header[11] = if (useDataDescriptorCheck) {
            ((dosTime ushr 8) and 0xFF).toByte()
        } else {
            ((crc32 ushr 24) and 0xFFL).toByte()
        }
        val encHeader = cipher.encryptBytes(header)
        val encBody = cipher.encryptBytes(compressedBytes)
        return encHeader + encBody
    }

    /**
     * Decrypts a legacy ZipCrypto entry, validating header byte 11 (CRC high byte or DOS modTime high byte
     * when GPB bit 3 is set) AND verifying full uncompressed CRC-32 to catch 1-in-256 false matches.
     */
    fun decryptZipCryptoPayload(
        encryptedPayload: ByteArray,
        password: String,
        compressionMethod: Int,
        flags: Int,
        dosTime: Int,
        expectedCrc32: Long,
        maxOutBytes: Long = 256L * 1024L * 1024L,
        entryName: String = "entry"
    ): ByteArray {
        if (encryptedPayload.size < 12) {
            throw IOException("Corrupt ZipCrypto entry (truncated 12-byte header)")
        }
        val cipher = ZipCryptoCipher(password)
        val header = cipher.decryptBytes(encryptedPayload.copyOfRange(0, 12))
        val expectedCheckByte = if ((flags and ZIP_FLAG_DATA_DESCRIPTOR) != 0) {
            (dosTime ushr 8) and 0xFF
        } else {
            ((expectedCrc32 ushr 24) and 0xFFL).toInt()
        }
        if ((header[11].toInt() and 0xFF) != expectedCheckByte) {
            throw ArchiveEncryptedException("Incorrect password")
        }
        val body = cipher.decryptBytes(encryptedPayload.copyOfRange(12, encryptedPayload.size))
        val plain = when (compressionMethod) {
            ZIP_METHOD_STORE -> {
                if (body.size.toLong() > maxOutBytes) {
                    throw ArchiveLimitExceededException("Entry exceeds uncompressed safety limit: $entryName")
                }
                body
            }
            ZIP_METHOD_DEFLATE -> inflateRawBytes(body, maxOutBytes, body.size.toLong(), entryName)
            else -> throw IOException("Unsupported ZipCrypto compression method: $compressionMethod")
        }
        // Full CRC-32 check catches 1-in-256 false header byte matches!
        val actualCrc = computeCrc32Value(plain)
        if (actualCrc != (expectedCrc32 and 0xFFFFFFFFL)) {
            throw ArchiveEncryptedException("Incorrect password (CRC-32 mismatch)")
        }
        return plain
    }

    /** Parses the WinZip 0x9901 extra field payload if present in Local or Central Directory extra bytes. */
    fun parseWinZipAesExtra(extra: ByteArray): WinZipAesMeta? {
        var i = 0
        while (i + 4 <= extra.size) {
            val id = readUInt16LE(extra, i)
            val dataSize = readUInt16LE(extra, i + 2)
            i += 4
            if (i + dataSize > extra.size) break
            if (id == WINZIP_AES_EXTRA_ID && dataSize >= 7) {
                val version = readUInt16LE(extra, i)
                val v0 = extra[i + 2].toInt() and 0xFF
                val v1 = extra[i + 3].toInt() and 0xFF
                if (v0 == 'A'.code && v1 == 'E'.code) {
                    val strength = extra[i + 4].toInt() and 0xFF
                    val actualMethod = readUInt16LE(extra, i + 5)
                    return WinZipAesMeta(version, strength, actualMethod)
                }
            }
            i += dataSize
        }
        return null
    }

    /** Builds the 11-byte WinZip 0x9901 extra field block. */
    fun buildWinZipAesExtra(meta: WinZipAesMeta): ByteArray {
        val out = ByteArray(11)
        writeUInt16LE(out, 0, WINZIP_AES_EXTRA_ID)
        writeUInt16LE(out, 2, 7)
        writeUInt16LE(out, 4, meta.vendorVersion)
        out[6] = 'A'.code.toByte()
        out[7] = 'E'.code.toByte()
        out[8] = meta.strength.toByte()
        writeUInt16LE(out, 9, meta.actualMethod)
        return out
    }

    /** Reads ZIP Central Directory entries via seekable source (supports multi-part .001/.002/...!). */
    fun parseZipCentralDirectory(source: SeekableByteSource): List<RawZipCdEntry> {
        val fileLen = source.length
        if (fileLen < 22L) throw IOException("ZIP archive too short")
        val searchLen = minOf(fileLen, 65535L + 22L).toInt()
        val tailOffset = fileLen - searchLen
        val tail = ByteArray(searchLen)
        readFullyAt(source, tailOffset, tail, 0, searchLen)

        var eocdPos = -1
        for (i in searchLen - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                eocdPos = i
                break
            }
        }
        if (eocdPos < 0) throw IOException("ZIP End of Central Directory not found")

        val totalEntries = readUInt16LE(tail, eocdPos + 10)
        val cdSize = readUInt32LE(tail, eocdPos + 12)
        val cdOffset = readUInt32LE(tail, eocdPos + 16)
        if (cdOffset < 0L || cdOffset + cdSize > fileLen) {
            throw IOException("Corrupt ZIP Central Directory bounds")
        }

        val cdBytes = ByteArray(cdSize.toInt())
        if (cdBytes.isNotEmpty()) {
            readFullyAt(source, cdOffset, cdBytes, 0, cdBytes.size)
        }
        val entries = ArrayList<RawZipCdEntry>(totalEntries)
        var pos = 0
        for (idx in 0 until totalEntries) {
            if (pos + 46 > cdBytes.size) throw IOException("Truncated ZIP Central Directory header")
            if (cdBytes[pos] != 0x50.toByte() || cdBytes[pos + 1] != 0x4B.toByte() ||
                cdBytes[pos + 2] != 0x01.toByte() || cdBytes[pos + 3] != 0x02.toByte()
            ) throw IOException("Invalid ZIP Central Directory signature")
            val versionMadeBy = readUInt16LE(cdBytes, pos + 4)
            val versionNeeded = readUInt16LE(cdBytes, pos + 6)
            val flags = readUInt16LE(cdBytes, pos + 8)
            val method = readUInt16LE(cdBytes, pos + 10)
            val dosTime = readUInt16LE(cdBytes, pos + 12)
            val dosDate = readUInt16LE(cdBytes, pos + 14)
            val crc32 = readUInt32LE(cdBytes, pos + 16)
            val compSize = readUInt32LE(cdBytes, pos + 20)
            val uncompSize = readUInt32LE(cdBytes, pos + 24)
            val nameLen = readUInt16LE(cdBytes, pos + 28)
            val extraLen = readUInt16LE(cdBytes, pos + 30)
            val commentLen = readUInt16LE(cdBytes, pos + 32)
            val diskStart = readUInt16LE(cdBytes, pos + 34)
            val internalAttr = readUInt16LE(cdBytes, pos + 36)
            val externalAttr = readUInt32LE(cdBytes, pos + 38)
            val localOffset = readUInt32LE(cdBytes, pos + 42)
            pos += 46
            if (pos + nameLen + extraLen + commentLen > cdBytes.size) {
                throw IOException("Truncated ZIP Central Directory variable fields")
            }
            val name = String(cdBytes, pos, nameLen, Charsets.UTF_8)
            pos += nameLen
            val extra = cdBytes.copyOfRange(pos, pos + extraLen)
            pos += extraLen
            val comment = cdBytes.copyOfRange(pos, pos + commentLen)
            pos += commentLen
            entries.add(
                RawZipCdEntry(
                    name = name,
                    isDirectory = name.endsWith("/"),
                    versionMadeBy = versionMadeBy,
                    versionNeeded = versionNeeded,
                    flags = flags,
                    compressionMethod = method,
                    dosTime = dosTime,
                    dosDate = dosDate,
                    crc32 = crc32,
                    compressedSize = compSize,
                    uncompressedSize = uncompSize,
                    diskNumberStart = diskStart,
                    internalAttr = internalAttr,
                    externalAttr = externalAttr,
                    localHeaderOffset = localOffset,
                    extra = extra,
                    comment = comment,
                    aesMeta = parseWinZipAesExtra(extra)
                )
            )
        }
        return entries
    }

    /** Resolves exact raw payload byte offset of an entry inside a seekable ZIP source. */
    fun locateZipPayloadOffset(source: SeekableByteSource, entry: RawZipCdEntry): Long {
        val lfh = ByteArray(30)
        readFullyAt(source, entry.localHeaderOffset, lfh, 0, 30)
        if (lfh[0] != 0x50.toByte() || lfh[1] != 0x4B.toByte() ||
            lfh[2] != 0x03.toByte() || lfh[3] != 0x04.toByte()
        ) throw IOException("Invalid Local File Header signature for ${entry.name}")
        val nameLen = readUInt16LE(lfh, 26)
        val extraLen = readUInt16LE(lfh, 28)
        return entry.localHeaderOffset + 30L + nameLen.toLong() + extraLen.toLong()
    }

    /** Lists ZIP entries via Central Directory (supports encrypted AES-256/ZipCrypto & split .001 archives). */
    fun listZipEntriesSeekable(source: SeekableByteSource, maxEntries: Int = DEFAULT_MAX_ENTRIES): ArchiveInspectionResult {
        val cd = parseZipCentralDirectory(source)
        val truncated = cd.size > maxEntries
        var hasEncrypted = false
        var totalDeclared = 0L
        val list = cd.take(maxEntries).map { e ->
            if (e.encryptionKind != ZipEncryptionKind.NONE) hasEncrypted = true
            totalDeclared += e.uncompressedSize.coerceAtLeast(0L)
            ArchiveEntryInfo(
                path = e.name,
                sizeBytes = e.uncompressedSize,
                isDirectory = e.isDirectory
            )
        }
        return ArchiveInspectionResult(
            format = ArchiveFormat.ZIP,
            entries = list,
            totalDeclaredBytes = totalDeclared,
            isEncrypted = hasEncrypted,
            truncated = truncated
        )
    }

    /**
     * Extracts or verifies a seekable ZIP (supports plain, WinZip AES-256 AE-1/AE-2,
     * legacy ZipCrypto, and multi-part .zip.001/.002/... archives) with full Zip-Slip & size guards.
     * Deletes any partial extracted file immediately on HMAC/CRC mismatch or cancellation.
     */
    fun extractZipSeekable(
        source: SeekableByteSource,
        destDir: File?,
        sink: ExtractionSink?,
        password: String? = null,
        availableSpaceBytes: Long = -1L,
        maxTotalBytes: Long = DEFAULT_MAX_EXTRACT_BYTES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        val effectiveSpaceLimit = if (availableSpaceBytes >= 0L) {
            (availableSpaceBytes - MIN_FREE_HEADROOM_BYTES).coerceAtLeast(0L)
        } else Long.MAX_VALUE
        var count = 0
        var totalBytes = 0L
        return try {
            val entries = parseZipCentralDirectory(source)
            for (entry in entries) {
                if (cancelFlag.get()) throw ArchiveCanceledException()
                count++
                if (count > maxEntries) throw ArchiveLimitExceededException("Archive exceeds max entry limit ($maxEntries)")
                val segments = splitSafeSegments(entry.name)
                if (entry.isDirectory) {
                    if (destDir != null) {
                        val dir = resolveSafeDestinationFile(destDir, entry.name)
                        if (!dir.exists()) dir.mkdirs()
                    } else {
                        sink?.ensureDirectory(segments)
                    }
                    onProgress(count, totalBytes, entry.name)
                    continue
                }
                val unixMode = ((entry.externalAttr ushr 16) and 0xF000L).toInt()
                if (unixMode == 0xA000) {
                    // Security guard: skip Unix symlink entries in ZIP archives
                    onProgress(count, totalBytes, entry.name)
                    continue
                }
                val payloadOffset = locateZipPayloadOffset(source, entry)
                val maxSingleCompressedBytes = 256L * 1024L * 1024L
                if (entry.compressedSize < 0L || entry.compressedSize > maxSingleCompressedBytes) {
                    throw ArchiveLimitExceededException("Compressed entry exceeds 256 MB safety cap: ${entry.name}")
                }
                val compBytes = ByteArray(entry.compressedSize.toInt())
                if (compBytes.isNotEmpty()) {
                    readFullyAt(source, payloadOffset, compBytes, 0, compBytes.size)
                }
                val maxSingleEntryBytes = maxTotalBytes.coerceAtMost(256L * 1024L * 1024L)
                val plainBytes = when (entry.encryptionKind) {
                    ZipEncryptionKind.NONE -> when (entry.compressionMethod) {
                        ZIP_METHOD_STORE -> compBytes
                        ZIP_METHOD_DEFLATE -> inflateRawBytes(compBytes, maxSingleEntryBytes, entry.compressedSize, entry.name)
                        else -> throw IOException("Unsupported ZIP compression method: ${entry.compressionMethod}")
                    }
                    ZipEncryptionKind.WINZIP_AES -> {
                        val pw = password ?: throw ArchiveEncryptedException("Password required for AES-256 ZIP")
                        val meta = entry.aesMeta ?: throw IOException("Missing AES metadata for ${entry.name}")
                        decryptWinZipAesPayload(compBytes, meta, pw, entry.crc32, maxSingleEntryBytes, entry.name)
                    }
                    ZipEncryptionKind.ZIPCRYPTO -> {
                        val pw = password ?: throw ArchiveEncryptedException("Password required for encrypted ZIP")
                        decryptZipCryptoPayload(compBytes, pw, entry.compressionMethod, entry.flags, entry.dosTime, entry.crc32, maxSingleEntryBytes, entry.name)
                    }
                }
                val maxSingleBombBytes = 50L * 1024L * 1024L
                if (plainBytes.size.toLong() > maxSingleBombBytes &&
                    entry.compressedSize > 0L &&
                    (plainBytes.size.toLong() / entry.compressedSize) > 100L
                ) {
                    throw ArchiveLimitExceededException("Blocked suspected Zip-Bomb entry: ${entry.name}")
                }
                if (entry.encryptionKind == ZipEncryptionKind.NONE) {
                    val crc = computeCrc32Value(plainBytes)
                    if (crc != (entry.crc32 and 0xFFFFFFFFL)) {
                        throw IOException("CRC-32 mismatch for ${entry.name}")
                    }
                }
                val updated = totalBytes + plainBytes.size.toLong()
                if (updated < 0L || updated > maxTotalBytes) {
                    throw ArchiveLimitExceededException("Archive exceeds uncompressed safety limit")
                }
                if (availableSpaceBytes >= 0L && (destDir != null || sink != null) && updated > effectiveSpaceLimit) {
                    throw ArchiveLimitExceededException("Insufficient free storage space (16 MB safety margin reserved)")
                }
                totalBytes = updated

                var writtenFile: File? = null
                try {
                    when {
                        destDir != null -> {
                            val file = resolveSafeDestinationFile(destDir, entry.name)
                            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                            writtenFile = file
                            file.writeBytes(plainBytes)
                        }
                        sink != null -> {
                            val parentSegs = if (segments.size > 1) segments.dropLast(1) else emptyList()
                            if (parentSegs.isNotEmpty()) sink.ensureDirectory(parentSegs)
                            sink.openFileOutput(parentSegs, segments.last()).use { it.write(plainBytes) }
                        }
                    }
                } catch (t: Throwable) {
                    runCatching { writtenFile?.delete() }
                    throw t
                }
                onProgress(count, totalBytes, entry.name)
            }
            val verb = if (destDir != null || sink != null) "Extracted" else "Verified"
            ArchiveOperationResult(true, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.NONE, message = "$verb $count entry(ies)")
        } catch (c: ArchiveCanceledException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.CANCELED, message = "Operation canceled")
        } catch (e: ArchiveEncryptedException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.ENCRYPTED_ZIP, message = e.message ?: ENCRYPTED_ZIP_MESSAGE)
        } catch (s: ArchiveSecurityException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.ZIP_SLIP, message = s.message ?: "Unsafe path rejected")
        } catch (l: ArchiveLimitExceededException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.LIMIT_EXCEEDED, message = l.message ?: "Limit exceeded")
        } catch (t: Throwable) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.CORRUPT_ARCHIVE, message = t.message ?: t.javaClass.simpleName)
        }
    }

    /**
     * In-place raw ZIP editor: streams untouched entries' raw compressed payload bytes
     * (including untouched WinZip AES-256 & ZipCrypto encrypted entries!) directly to output
     * WITHOUT decompressing/recompressing, applying additions, deletions, and renames.
     */
    fun editZipArchive(
        source: SeekableByteSource,
        outputStream: OutputStream,
        plan: ZipEditPlan,
        cancelFlag: AtomicBoolean = AtomicBoolean(false)
    ): ArchiveOperationResult {
        var count = 0
        var totalBytes = 0L
        return try {
            // Validate all rename targets and addition paths upfront
            val validatedRenames = HashMap<String, String>()
            for ((oldName, newNameRaw) in plan.renames) {
                val safeNew = normalizeArchiveRelativePath(newNameRaw)
                    ?: throw ArchiveSecurityException("Unsafe rename target: $newNameRaw")
                validatedRenames[oldName] = if (oldName.endsWith("/")) "$safeNew/" else safeNew
            }

            val existing = parseZipCentralDirectory(source)
            val trackingOut = CountingOutputStream(BufferedOutputStream(outputStream, IO_BUFFER_BYTES))
            val newCdEntries = mutableListOf<RawZipCdEntry>()
            val buf = ByteArray(IO_BUFFER_BYTES)

            for (entry in existing) {
                if (cancelFlag.get()) throw ArchiveCanceledException()
                val normalizedOrig = entry.name.trimEnd('/')
                if (plan.deletions.contains(entry.name) || plan.deletions.contains(normalizedOrig)) {
                    continue
                }
                val finalName = validatedRenames[entry.name] ?: validatedRenames[normalizedOrig] ?: entry.name
                val finalSafe = normalizeArchiveRelativePath(finalName)
                    ?: throw ArchiveSecurityException("Unsafe entry path: $finalName")
                val outName = if (entry.isDirectory) "$finalSafe/" else finalSafe
                val nameBytes = outName.toByteArray(Charsets.UTF_8)
                val outFlags = if (entry.encryptionKind == ZipEncryptionKind.ZIPCRYPTO) {
                    // Preserve original flags (including bit 3 if check byte used dosTime) for ZipCrypto
                    entry.flags or ZIP_FLAG_UTF8
                } else {
                    (entry.flags and ZIP_FLAG_DATA_DESCRIPTOR.inv()) or ZIP_FLAG_UTF8
                }
                val localOffset = trackingOut.count
                writeLocalFileHeader(
                    out = trackingOut,
                    versionNeeded = entry.versionNeeded,
                    flags = outFlags,
                    method = entry.compressionMethod,
                    dosTime = entry.dosTime,
                    dosDate = entry.dosDate,
                    crc32 = entry.crc32,
                    compSize = entry.compressedSize,
                    uncompSize = entry.uncompressedSize,
                    nameBytes = nameBytes,
                    extra = entry.extra
                )
                if (!entry.isDirectory && entry.compressedSize > 0L) {
                    val payloadOffset = locateZipPayloadOffset(source, entry)
                    var remaining = entry.compressedSize
                    var readPos = payloadOffset
                    while (remaining > 0L) {
                        if (cancelFlag.get()) throw ArchiveCanceledException()
                        val want = minOf(remaining, buf.size.toLong()).toInt()
                        val got = source.readAt(readPos, buf, 0, want)
                        if (got <= 0) throw IOException("Unexpected EOF copying raw entry: ${entry.name}")
                        trackingOut.write(buf, 0, got)
                        readPos += got
                        remaining -= got
                    }
                    totalBytes += entry.compressedSize
                }
                // Preserve trailing data descriptor if ZipCrypto kept GPB bit 3
                if (entry.encryptionKind == ZipEncryptionKind.ZIPCRYPTO && (outFlags and ZIP_FLAG_DATA_DESCRIPTOR) != 0) {
                    writeDataDescriptor(trackingOut, entry.crc32, entry.compressedSize, entry.uncompressedSize)
                }
                newCdEntries.add(
                    entry.copy(
                        name = outName,
                        flags = outFlags,
                        localHeaderOffset = localOffset
                    )
                )
                count++
            }

            // Append newly added entries (plain or WinZip AES-256 AE-2)
            for (src in plan.additions) {
                if (cancelFlag.get()) throw ArchiveCanceledException()
                val written = writePreparedEntry(
                    out = trackingOut,
                    src = src,
                    p = prepareZipEntryBytes(src, plan.encryptPassword)
                )
                newCdEntries.add(written)
                totalBytes += written.compressedSize
                count++
            }

            writeCentralDirectoryAndEocd(trackingOut, newCdEntries)
            trackingOut.flush()
            ArchiveOperationResult(true, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.NONE, message = "Updated ZIP ($count entry(ies))")
        } catch (c: ArchiveCanceledException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.CANCELED, message = "ZIP edit canceled")
        } catch (s: ArchiveSecurityException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.ZIP_SLIP, message = s.message ?: "Unsafe path")
        } catch (t: Throwable) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.IO_ERROR, message = t.message ?: t.javaClass.simpleName)
        }
    }

    /** Atomically edits a local ZIP file via sibling <file>.ferrite_tmp, deleting temp on cancel/failure. */
    fun editZipFileAtomic(
        targetZip: File,
        plan: ZipEditPlan,
        cancelFlag: AtomicBoolean = AtomicBoolean(false)
    ): ArchiveOperationResult {
        val tempFile = File(targetZip.parentFile, "${targetZip.name}.ferrite_tmp")
        val res = try {
            FileSeekableSource(targetZip).use { src ->
                FileOutputStream(tempFile).use { fos ->
                    editZipArchive(src, fos, plan, cancelFlag)
                }
            }
        } catch (t: Throwable) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            return ArchiveOperationResult(false, ArchiveFormat.ZIP, errorCode = ErrorCode.IO_ERROR, message = t.message ?: t.javaClass.simpleName)
        }
        if (!res.success) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            return res
        }
        if (!tempFile.renameTo(targetZip)) {
            val copied = runCatching {
                tempFile.inputStream().use { inp -> FileOutputStream(targetZip).use { out -> inp.copyTo(out) } }
                tempFile.delete()
                true
            }.getOrDefault(false)
            if (!copied) {
                runCatching { if (tempFile.exists()) tempFile.delete() }
                return ArchiveOperationResult(false, ArchiveFormat.ZIP, errorCode = ErrorCode.IO_ERROR, message = "Failed atomic swap of ${targetZip.name}")
            }
        }
        return res
    }

    /**
     * Enhanced ZIP creator supporting optional WinZip AES-256 (AE-2) encryption and
     * OOM-safe bounded parallel deflation (min(cores, 4) threads) for files <= 8 MB.
     * Files > 8 MB (or unknown size) stream sequentially so mobile RAM never spikes.
     */
    fun createZipEnhanced(
        sources: List<ArchiveSourceItem>,
        outputStream: OutputStream,
        password: String? = null,
        useParallel: Boolean = true,
        stageDir: File? = null,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        compressionLevel: Int = Deflater.DEFAULT_COMPRESSION,
        maxThreads: Int = MAX_PARALLEL_THREADS,
        onProgress: (entryCount: Int, bytesProcessed: Long, currentName: String) -> Unit = { _, _, _ -> }
    ): ArchiveOperationResult {
        val usePassword = password?.takeIf { it.isNotEmpty() }
        val safeLevel = if (compressionLevel in 0..9) compressionLevel else Deflater.DEFAULT_COMPRESSION
        val safeMaxThreads = maxThreads.coerceIn(1, MAX_PARALLEL_THREADS)
        val poolSize = if (useParallel && sources.count { !it.isDirectory } >= 2) {
            minOf(Runtime.getRuntime().availableProcessors().coerceAtLeast(1), safeMaxThreads)
        } else 1
        val executor = if (poolSize > 1) Executors.newFixedThreadPool(poolSize) else null
        val stagedFiles = mutableListOf<File>()
        var count = 0
        var totalBytes = 0L
        return try {
            val trackingOut = CountingOutputStream(BufferedOutputStream(outputStream, IO_BUFFER_BYTES))
            val cdEntries = mutableListOf<RawZipCdEntry>()

            // Pre-deflate eligible small files (<= 8 MB) concurrently; keep large files null for sequential streaming.
            val futures = arrayOfNulls<java.util.concurrent.Future<PreparedZipPayload>>(sources.size)
            if (executor != null) {
                for (i in sources.indices) {
                    val src = sources[i]
                    if (!src.isDirectory && src.openStream != null && src.sizeBytes in 0L..PARALLEL_COMPRESS_THRESHOLD_BYTES) {
                        futures[i] = executor.submit(Callable {
                            if (cancelFlag.get()) throw ArchiveCanceledException()
                            prepareZipEntryBytes(src, usePassword, stageDir, stagedFiles, safeLevel)
                        })
                    }
                }
            }

            for (i in sources.indices) {
                if (cancelFlag.get()) throw ArchiveCanceledException()
                val src = sources[i]
                val precomputed = futures[i]?.get()
                val entry: RawZipCdEntry = when {
                    precomputed != null -> {
                        val written = writePreparedEntry(trackingOut, src, precomputed)
                        precomputed.stageFile?.let { runCatching { if (it.exists()) it.delete() } }
                        written
                    }
                    !src.isDirectory && src.openStream != null &&
                        usePassword == null &&
                        (src.sizeBytes < 0L || src.sizeBytes > PARALLEL_COMPRESS_THRESHOLD_BYTES) -> {
                        writeStreamingPlainEntry(trackingOut, src, cancelFlag, safeLevel)
                    }
                    else -> {
                        val prepared = prepareZipEntryBytes(src, usePassword, stageDir, stagedFiles, safeLevel)
                        val written = writePreparedEntry(trackingOut, src, prepared)
                        prepared.stageFile?.let { runCatching { if (it.exists()) it.delete() } }
                        written
                    }
                }
                cdEntries.add(entry)
                totalBytes += entry.uncompressedSize
                count++
                onProgress(count, totalBytes, entry.name)
            }
            writeCentralDirectoryAndEocd(trackingOut, cdEntries)
            trackingOut.flush()
            val encTag = if (usePassword != null) " (AES-256)" else ""
            ArchiveOperationResult(true, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.NONE, message = "Created ZIP$encTag with $count item(s)")
        } catch (c: ArchiveCanceledException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.CANCELED, message = "Compression canceled")
        } catch (s: ArchiveSecurityException) {
            ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.ZIP_SLIP, message = s.message ?: "Unsafe path")
        } catch (t: Throwable) {
            val cause = (t as? java.util.concurrent.ExecutionException)?.cause ?: t
            if (cause is ArchiveCanceledException) {
                ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.CANCELED, message = "Compression canceled")
            } else {
                ArchiveOperationResult(false, ArchiveFormat.ZIP, count, totalBytes, errorCode = ErrorCode.IO_ERROR, message = cause.message ?: cause.javaClass.simpleName)
            }
        } finally {
            runCatching { executor?.shutdownNow() }
            stagedFiles.forEach { f -> runCatching { if (f.exists()) f.delete() } }
        }
    }

    /** Streams a large (> 8 MB) unencrypted file directly to ZIP output using GPB bit 3 + data descriptor (O(64 KB) RAM). */
    private fun writeStreamingPlainEntry(
        out: CountingOutputStream,
        src: ArchiveSourceItem,
        cancelFlag: AtomicBoolean,
        compressionLevel: Int = Deflater.DEFAULT_COMPRESSION
    ): RawZipCdEntry {
        val normalized = normalizeArchiveRelativePath(src.archivePath)
            ?: throw ArchiveSecurityException("Unsafe source path: ${src.archivePath}")
        val (dosTime, dosDate) = toDosTimeDate(src.lastModifiedMs)
        val nameBytes = normalized.toByteArray(Charsets.UTF_8)
        val flags = ZIP_FLAG_UTF8 or ZIP_FLAG_DATA_DESCRIPTOR
        val localOffset = out.count
        writeLocalFileHeader(out, 20, flags, ZIP_METHOD_DEFLATE, dosTime, dosDate, 0L, 0L, 0L, nameBytes, ByteArray(0))

        val crc = CRC32()
        val deflater = Deflater(if (compressionLevel in 0..9) compressionLevel else Deflater.DEFAULT_COMPRESSION, true)
        val inBuf = ByteArray(IO_BUFFER_BYTES)
        val defBuf = ByteArray(IO_BUFFER_BYTES)
        var uncompBytes = 0L
        var compBytes = 0L
        try {
            val openFn = src.openStream ?: throw IOException("Missing stream for ${src.archivePath}")
            openFn.invoke().use { inp ->
                while (true) {
                    if (cancelFlag.get()) throw ArchiveCanceledException()
                    val r = inp.read(inBuf)
                    if (r <= 0) break
                    crc.update(inBuf, 0, r)
                    uncompBytes += r
                    deflater.setInput(inBuf, 0, r)
                    while (!deflater.needsInput()) {
                        val n = deflater.deflate(defBuf)
                        if (n <= 0) break
                        out.write(defBuf, 0, n)
                        compBytes += n
                    }
                }
            }
            deflater.finish()
            while (!deflater.finished()) {
                val n = deflater.deflate(defBuf)
                if (n <= 0) break
                out.write(defBuf, 0, n)
                compBytes += n
            }
        } finally {
            deflater.end()
        }
        val crcVal = crc.value and 0xFFFFFFFFL
        writeDataDescriptor(out, crcVal, compBytes, uncompBytes)
        return RawZipCdEntry(
            name = normalized,
            isDirectory = false,
            versionMadeBy = 20,
            versionNeeded = 20,
            flags = flags,
            compressionMethod = ZIP_METHOD_DEFLATE,
            dosTime = dosTime,
            dosDate = dosDate,
            crc32 = crcVal,
            compressedSize = compBytes,
            uncompressedSize = uncompBytes,
            diskNumberStart = 0,
            internalAttr = 0,
            externalAttr = 0L,
            localHeaderOffset = localOffset,
            extra = ByteArray(0),
            comment = ByteArray(0),
            aesMeta = null
        )
    }

    private data class PreparedZipPayload(
        val name: String,
        val isDirectory: Boolean,
        val flags: Int,
        val method: Int,
        val versionNeeded: Int,
        val crc32: Long,
        val compSize: Long,
        val uncompSize: Long,
        val extra: ByteArray,
        val aesMeta: WinZipAesMeta?,
        val payloadBytes: ByteArray?,
        val stageFile: File? = null
    )

    private fun prepareZipEntryBytes(
        src: ArchiveSourceItem,
        password: String?,
        stageDir: File? = null,
        stagedFiles: MutableList<File>? = null,
        compressionLevel: Int = Deflater.DEFAULT_COMPRESSION
    ): PreparedZipPayload {
        val normalized = normalizeArchiveRelativePath(src.archivePath)
            ?: throw ArchiveSecurityException("Unsafe source path: ${src.archivePath}")
        if (src.isDirectory || src.openStream == null) {
            return PreparedZipPayload(
                name = "$normalized/",
                isDirectory = true,
                flags = ZIP_FLAG_UTF8,
                method = ZIP_METHOD_STORE,
                versionNeeded = 20,
                crc32 = 0L,
                compSize = 0L,
                uncompSize = 0L,
                extra = ByteArray(0),
                aesMeta = null,
                payloadBytes = ByteArray(0)
            )
        }
        val maxInMemoryEntryBytes = 256L * 1024L * 1024L
        if (src.sizeBytes > maxInMemoryEntryBytes) {
            throw ArchiveLimitExceededException("Entry exceeds 256 MB in-memory packaging limit: ${src.archivePath}")
        }
        val rawPlain = src.openStream.invoke().use { inp ->
            val baos = ByteArrayOutputStream(src.sizeBytes.coerceIn(0L, 65_536L).toInt())
            val buf = ByteArray(IO_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxInMemoryEntryBytes) {
                    throw ArchiveLimitExceededException("Entry exceeds 256 MB in-memory packaging limit: ${src.archivePath}")
                }
                baos.write(buf, 0, n)
            }
            baos.toByteArray()
        }
        val uncompLen = rawPlain.size.toLong()
        if (password != null && password.isNotEmpty()) {
            val (encPayload, meta) = encryptWinZipAes256Payload(rawPlain, password, useDeflate = true, vendorVersion = WINZIP_AES_AE2)
            val extra = buildWinZipAesExtra(meta)
            val stageFile = stageDir?.let { dir ->
                dir.mkdirs()
                val f = File(dir, "par_${System.nanoTime()}_${Thread.currentThread().id}.bin")
                f.writeBytes(encPayload)
                stagedFiles?.let { synchronized(it) { it.add(f) } }
                f
            }
            return PreparedZipPayload(
                name = normalized,
                isDirectory = false,
                flags = ZIP_FLAG_ENCRYPTED or ZIP_FLAG_UTF8,
                method = ZIP_METHOD_WINZIP_AES,
                versionNeeded = 51, // WinZip AES spec version needed
                crc32 = 0L, // AE-2 stores CRC-32 = 0
                compSize = encPayload.size.toLong(),
                uncompSize = uncompLen,
                extra = extra,
                aesMeta = meta,
                payloadBytes = if (stageFile == null) encPayload else null,
                stageFile = stageFile
            )
        }
        val crc = computeCrc32Value(rawPlain)
        val comp = deflateRawBytes(rawPlain, compressionLevel)
        val (chosen, method) = if (comp.size < rawPlain.size) comp to ZIP_METHOD_DEFLATE else rawPlain to ZIP_METHOD_STORE
        val stageFile = stageDir?.let { dir ->
            dir.mkdirs()
            val f = File(dir, "par_${System.nanoTime()}_${Thread.currentThread().id}.bin")
            f.writeBytes(chosen)
            stagedFiles?.let { synchronized(it) { it.add(f) } }
            f
        }
        return PreparedZipPayload(
            name = normalized,
            isDirectory = false,
            flags = ZIP_FLAG_UTF8,
            method = method,
            versionNeeded = 20,
            crc32 = crc,
            compSize = chosen.size.toLong(),
            uncompSize = uncompLen,
            extra = ByteArray(0),
            aesMeta = null,
            payloadBytes = if (stageFile == null) chosen else null,
            stageFile = stageFile
        )
    }

    private fun writePreparedEntry(
        out: CountingOutputStream,
        src: ArchiveSourceItem,
        p: PreparedZipPayload
    ): RawZipCdEntry {
        val (dosTime, dosDate) = toDosTimeDate(src.lastModifiedMs)
        val nameBytes = p.name.toByteArray(Charsets.UTF_8)
        val localOffset = out.count
        writeLocalFileHeader(out, p.versionNeeded, p.flags, p.method, dosTime, dosDate, p.crc32, p.compSize, p.uncompSize, nameBytes, p.extra)
        if (!p.isDirectory) {
            if (p.payloadBytes != null) {
                out.write(p.payloadBytes)
            } else if (p.stageFile != null) {
                p.stageFile.inputStream().use { inp -> inp.copyTo(out, IO_BUFFER_BYTES) }
            }
        }
        return RawZipCdEntry(
            name = p.name,
            isDirectory = p.isDirectory,
            versionMadeBy = 20,
            versionNeeded = p.versionNeeded,
            flags = p.flags,
            compressionMethod = p.method,
            dosTime = dosTime,
            dosDate = dosDate,
            crc32 = p.crc32,
            compressedSize = p.compSize,
            uncompressedSize = p.uncompSize,
            diskNumberStart = 0,
            internalAttr = 0,
            externalAttr = if (p.isDirectory) 0x10L else 0L,
            localHeaderOffset = localOffset,
            extra = p.extra,
            comment = ByteArray(0),
            aesMeta = p.aesMeta
        )
    }

    private fun writeLocalFileHeader(
        out: OutputStream,
        versionNeeded: Int,
        flags: Int,
        method: Int,
        dosTime: Int,
        dosDate: Int,
        crc32: Long,
        compSize: Long,
        uncompSize: Long,
        nameBytes: ByteArray,
        extra: ByteArray
    ) {
        val hdr = ByteArray(30)
        hdr[0] = 0x50; hdr[1] = 0x4B; hdr[2] = 0x03; hdr[3] = 0x04
        writeUInt16LE(hdr, 4, versionNeeded)
        writeUInt16LE(hdr, 6, flags)
        writeUInt16LE(hdr, 8, method)
        writeUInt16LE(hdr, 10, dosTime)
        writeUInt16LE(hdr, 12, dosDate)
        writeUInt32LE(hdr, 14, crc32)
        writeUInt32LE(hdr, 18, compSize)
        writeUInt32LE(hdr, 22, uncompSize)
        writeUInt16LE(hdr, 26, nameBytes.size)
        writeUInt16LE(hdr, 28, extra.size)
        out.write(hdr)
        out.write(nameBytes)
        if (extra.isNotEmpty()) out.write(extra)
    }

    private fun writeDataDescriptor(out: OutputStream, crc32: Long, compSize: Long, uncompSize: Long) {
        val dd = ByteArray(16)
        dd[0] = 0x50; dd[1] = 0x4B; dd[2] = 0x07; dd[3] = 0x08
        writeUInt32LE(dd, 4, crc32)
        writeUInt32LE(dd, 8, compSize)
        writeUInt32LE(dd, 12, uncompSize)
        out.write(dd)
    }

    private fun writeCentralDirectoryAndEocd(out: CountingOutputStream, entries: List<RawZipCdEntry>) {
        val cdStart = out.count
        for (e in entries) {
            val nameBytes = e.name.toByteArray(Charsets.UTF_8)
            val hdr = ByteArray(46)
            hdr[0] = 0x50; hdr[1] = 0x4B; hdr[2] = 0x01; hdr[3] = 0x02
            writeUInt16LE(hdr, 4, e.versionMadeBy)
            writeUInt16LE(hdr, 6, e.versionNeeded)
            writeUInt16LE(hdr, 8, e.flags)
            writeUInt16LE(hdr, 10, e.compressionMethod)
            writeUInt16LE(hdr, 12, e.dosTime)
            writeUInt16LE(hdr, 14, e.dosDate)
            writeUInt32LE(hdr, 16, e.crc32)
            writeUInt32LE(hdr, 20, e.compressedSize)
            writeUInt32LE(hdr, 24, e.uncompressedSize)
            writeUInt16LE(hdr, 28, nameBytes.size)
            writeUInt16LE(hdr, 30, e.extra.size)
            writeUInt16LE(hdr, 32, e.comment.size)
            writeUInt16LE(hdr, 34, e.diskNumberStart)
            writeUInt16LE(hdr, 36, e.internalAttr)
            writeUInt32LE(hdr, 38, e.externalAttr)
            writeUInt32LE(hdr, 42, e.localHeaderOffset)
            out.write(hdr)
            out.write(nameBytes)
            if (e.extra.isNotEmpty()) out.write(e.extra)
            if (e.comment.isNotEmpty()) out.write(e.comment)
        }
        val cdSize = out.count - cdStart
        val eocd = ByteArray(22)
        eocd[0] = 0x50; eocd[1] = 0x4B; eocd[2] = 0x05; eocd[3] = 0x06
        writeUInt16LE(eocd, 8, entries.size)
        writeUInt16LE(eocd, 10, entries.size)
        writeUInt32LE(eocd, 12, cdSize)
        writeUInt32LE(eocd, 16, cdStart)
        out.write(eocd)
    }

    private fun deflateRawBytes(raw: ByteArray, compressionLevel: Int = Deflater.DEFAULT_COMPRESSION): ByteArray {
        val deflater = Deflater(if (compressionLevel in 0..9) compressionLevel else Deflater.DEFAULT_COMPRESSION, true)
        return try {
            deflater.setInput(raw)
            deflater.finish()
            val baos = ByteArrayOutputStream(raw.size.coerceAtLeast(16))
            val buf = ByteArray(8 * 1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                baos.write(buf, 0, n)
            }
            baos.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateRawBytes(
        compressed: ByteArray,
        maxOutBytes: Long = 256L * 1024L * 1024L,
        compressedSizeHint: Long = compressed.size.toLong(),
        entryName: String = "entry"
    ): ByteArray {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(compressed)
            val baos = ByteArrayOutputStream(compressed.size.coerceAtLeast(16))
            val buf = ByteArray(8 * 1024)
            var outTotal = 0L
            val bombThreshold = 50L * 1024L * 1024L
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    outTotal += n.toLong()
                    if (outTotal > maxOutBytes) {
                        throw ArchiveLimitExceededException("Entry exceeds uncompressed safety limit: $entryName")
                    }
                    if (outTotal > bombThreshold && compressedSizeHint > 0L && (outTotal / compressedSizeHint) > 100L) {
                        throw ArchiveLimitExceededException("Blocked suspected Zip-Bomb entry: $entryName")
                    }
                    baos.write(buf, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    throw IOException("Truncated or corrupt DEFLATE stream for $entryName")
                }
            }
            baos.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun computeCrc32Value(bytes: ByteArray): Long {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value and 0xFFFFFFFFL
    }

    private fun toDosTimeDate(epochMs: Long): Pair<Int, Int> {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = if (epochMs > 0L) epochMs else System.currentTimeMillis()
        val year = (cal.get(java.util.Calendar.YEAR) - 1980).coerceIn(0, 127)
        val month = cal.get(java.util.Calendar.MONTH) + 1
        val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val min = cal.get(java.util.Calendar.MINUTE)
        val sec = cal.get(java.util.Calendar.SECOND) / 2
        val dosDate = (year shl 9) or (month shl 5) or day
        val dosTime = (hour shl 11) or (min shl 5) or sec
        return dosTime to dosDate
    }

    private fun readFullyAt(source: SeekableByteSource, offset: Long, dst: ByteArray, dstOff: Int, count: Int) {
        var total = 0
        while (total < count) {
            val got = source.readAt(offset + total, dst, dstOff + total, count - total)
            if (got <= 0) throw IOException("Unexpected EOF at offset ${offset + total}")
            total += got
        }
    }

    private fun writeUInt16LE(b: ByteArray, offset: Int, v: Int) {
        b[offset] = (v and 0xFF).toByte()
        b[offset + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun writeUInt32LE(b: ByteArray, offset: Int, v: Long) {
        b[offset] = (v and 0xFFL).toByte()
        b[offset + 1] = ((v ushr 8) and 0xFFL).toByte()
        b[offset + 2] = ((v ushr 16) and 0xFFL).toByte()
        b[offset + 3] = ((v ushr 24) and 0xFFL).toByte()
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var count: Long = 0L
            private set
        override fun write(b: Int) { delegate.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { delegate.write(b, off, len); count += len }
        override fun flush() { delegate.flush() }
        override fun close() { delegate.close() }
    }

}
