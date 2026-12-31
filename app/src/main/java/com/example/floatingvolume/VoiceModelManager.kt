package com.example.floatingvolume

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

enum class AsrStorageLocation(val label: String) {
    PRIVATE("Private"),
    SHARED("Shared"),
    NONE("Not installed")
}

enum class AsrDownloadPhase {
    IDLE,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    EXTRACTING,
    COMPLETE,
    ERROR,
    CANCELLED
}

data class AsrDownloadProgress(
    val presetId: String,
    val phase: AsrDownloadPhase,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedMbPerSec: Double = 0.0,
    val currentFileLabel: String = "",
    val error: String? = null
) {
    val percent: Int
        get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
}

data class ResolvedAsrModel(
    val preset: AsrModelPreset,
    val location: AsrStorageLocation,
    val path: File,
    val validation: AsrBundleValidation
)

/**
 * Unified dual-storage Voice ASR model manager with resumable HTTPS Range downloads,
 * strict redirect + ModelUrlPolicy checks, ZIP-slip extraction, multi-file manifests,
 * SAF OpenDocument import, and Duress session protection.
 */
class VoiceModelManager(context: Context) {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val pausedFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()
    private val progressMap = ConcurrentHashMap<String, AsrDownloadProgress>()

    fun privateModelsDir(): File = File(appContext.noBackupFilesDir, PRIVATE_ASR_DIR_NAME)

    fun sharedModelsDir(): File = File(Environment.getExternalStorageDirectory(), VoiceLabCore.SHARED_ASR_DIR_REL_PATH)

    fun getProgress(presetId: String): AsrDownloadProgress? = progressMap[presetId]

    fun isDownloading(presetId: String): Boolean {
        val p = progressMap[presetId]?.phase ?: return false
        return p == AsrDownloadPhase.DOWNLOADING || p == AsrDownloadPhase.VERIFYING || p == AsrDownloadPhase.EXTRACTING
    }

    /**
     * Resolves a preset across Private (primary) and Shared (fallback) storage.
     */
    fun resolvePreset(preset: AsrModelPreset): ResolvedAsrModel? {
        if (AppLockManager.isDuressSessionActive()) return null
        val privDir = privateModelsDir()
        val privVal = VoiceLabCore.validatePresetDirectory(preset, privDir)
        if (privVal.state == AsrInstallState.READY) {
            return ResolvedAsrModel(preset, AsrStorageLocation.PRIVATE, File(privDir, preset.localEntryName), privVal)
        }
        val sharedDir = sharedModelsDir()
        val sharedVal = VoiceLabCore.validatePresetDirectory(preset, sharedDir)
        if (sharedVal.state == AsrInstallState.READY) {
            return ResolvedAsrModel(preset, AsrStorageLocation.SHARED, File(sharedDir, preset.localEntryName), sharedVal)
        }
        return null
    }

    /**
     * Returns validation + storage location badge for UI listing.
     */
    fun inspectPreset(preset: AsrModelPreset): Pair<AsrStorageLocation, AsrBundleValidation> {
        if (AppLockManager.isDuressSessionActive()) {
            return AsrStorageLocation.NONE to VoiceLabCore.validatePresetInstall(preset, emptyMap())
        }
        val privDir = privateModelsDir()
        val privVal = VoiceLabCore.validatePresetDirectory(preset, privDir)
        if (privVal.state == AsrInstallState.READY) return AsrStorageLocation.PRIVATE to privVal

        val sharedDir = sharedModelsDir()
        val sharedVal = VoiceLabCore.validatePresetDirectory(preset, sharedDir)
        if (sharedVal.state == AsrInstallState.READY) return AsrStorageLocation.SHARED to sharedVal

        if (privVal.state == AsrInstallState.INCOMPLETE) return AsrStorageLocation.PRIVATE to privVal
        if (sharedVal.state == AsrInstallState.INCOMPLETE) return AsrStorageLocation.SHARED to sharedVal
        return AsrStorageLocation.NONE to privVal
    }

    fun scanAllReadyIds(): List<String> {
        if (AppLockManager.isDuressSessionActive()) return emptyList()
        return VoiceLabCore.CURATED_PRESETS.filter { resolvePreset(it) != null }.map { it.id }
    }

    fun totalPrivateBytes(): Long {
        if (AppLockManager.isDuressSessionActive()) return 0L
        val dir = privateModelsDir()
        if (!dir.exists()) return 0L
        return runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length().coerceAtLeast(0L) }
        }.getOrDefault(0L)
    }

    fun availableFreeSpaceBytes(): Long {
        val dir = privateModelsDir()
        if (!dir.exists()) runCatching { dir.mkdirs() }
        val probe = if (dir.exists()) dir else appContext.filesDir
        return runCatching { StatFs(probe.absolutePath).availableBytes.coerceAtLeast(0L) }.getOrDefault(0L)
    }

    fun getPartialBytes(preset: AsrModelPreset): Long {
        val baseDir = privateModelsDir()
        if (!baseDir.exists()) return 0L
        return runCatching {
            when (preset.packageType) {
                AsrPackageType.SINGLE_FILE -> File(baseDir, "${preset.localEntryName}.part").takeIf { it.isFile }?.length() ?: 0L
                AsrPackageType.ZIP_BUNDLE -> File(baseDir, "${preset.localEntryName}.zip.part").takeIf { it.isFile }?.length() ?: 0L
                AsrPackageType.MULTI_FILE_MANIFEST -> {
                    val destDir = File(baseDir, preset.localEntryName)
                    if (!destDir.exists()) 0L
                    else destDir.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.sumOf { it.length().coerceAtLeast(0L) }
                }
            }
        }.getOrDefault(0L)
    }

    fun installedModelCount(): Int = listInstalledPresetIds().size

    fun pauseDownload(presetId: String) {
        pausedFlags[presetId]?.set(true)
        val conn = activeConnections[presetId]
        if (conn != null) {
            FerriteExecutors.executeIo { runCatching { conn.disconnect() } }
        }
    }

    fun cancelDownload(presetId: String) {
        activeFlags[presetId]?.set(false)
        pausedFlags[presetId]?.set(false)
        val conn = activeConnections.remove(presetId)
        if (conn != null) {
            FerriteExecutors.executeIo { runCatching { conn.disconnect() } }
        }
        val prev = progressMap[presetId]
        progressMap[presetId] = AsrDownloadProgress(
            presetId = presetId,
            phase = AsrDownloadPhase.CANCELLED,
            downloadedBytes = prev?.downloadedBytes ?: 0L,
            totalBytes = prev?.totalBytes ?: 0L
        )
    }

    fun deletePreset(preset: AsrModelPreset, onDone: ((Boolean) -> Unit)? = null) {
        if (AppLockManager.isDuressSessionActive()) {
            onDone?.invoke(false)
            return
        }
        cancelDownload(preset.id)
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            var removed = false
            listOf(privateModelsDir(), sharedModelsDir()).forEach { base ->
                val baseCanonical = runCatching { base.canonicalPath }.getOrNull() ?: return@forEach
                if (VoiceLabCore.isSafeZipEntryPath(baseCanonical, preset.localEntryName)) {
                    val target = File(base, preset.localEntryName)
                    if (target.exists()) {
                        val ok = if (target.isDirectory) target.deleteRecursively() else target.delete()
                        if (ok) removed = true
                    }
                    val part = File(base, "${preset.localEntryName}.part")
                    if (part.isFile) part.delete()
                }
            }
            progressMap.remove(preset.id)
            mainHandler.post { onDone?.invoke(removed) }
        }
    }

    /**
     * Starts or resumes a preset download directly into Private storage (noBackupFilesDir/asr_models).
     * Never follows insecure redirects; validates every URL via ModelUrlPolicy and SharedMicFanOutCore CDN allowlist.
     */
    fun startOrResumeDownload(
        preset: AsrModelPreset,
        isFullEdition: Boolean,
        onProgress: (AsrDownloadProgress) -> Unit
    ) {
        if (AppLockManager.isDuressSessionActive()) {
            emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.ERROR, error = "Unavailable in protected session"))
            return
        }
        if (preset.nativeOnly && !isFullEdition) {
            emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.ERROR, error = "Full edition native engine required"))
            return
        }
        if (preset.importFirst) {
            emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.ERROR, error = "Import-first preset; use Import button"))
            return
        }
        if (isDownloading(preset.id)) return

        val running = AtomicBoolean(true)
        val paused = AtomicBoolean(false)
        activeFlags[preset.id] = running
        pausedFlags[preset.id] = paused

        val extraHosts = if (preset.importFirst && !preset.downloadUrl.isNullOrBlank()) {
            runCatching { URL(preset.downloadUrl).host?.lowercase(Locale.US) }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { setOf(it) } ?: emptySet()
        } else {
            emptySet()
        }

        // Emit immediate status before network I/O so UI never appears stuck
        emit(
            onProgress,
            AsrDownloadProgress(
                presetId = preset.id,
                phase = AsrDownloadPhase.DOWNLOADING,
                currentFileLabel = "Connecting…"
            )
        )

        val scheduled = FerriteExecutors.executeVoiceDownload {
            try {
                val baseDir = privateModelsDir()
                if (!baseDir.exists() && !baseDir.mkdirs()) {
                    throw IllegalStateException("Could not create private asr_models directory")
                }
                val baseCanonical = baseDir.canonicalPath
                require(VoiceLabCore.isSafeZipEntryPath(baseCanonical, preset.localEntryName)) {
                    "Invalid local entry name"
                }

                // Pre-flight StatFs free-space check before opening any HTTPS stream
                val expectedBytes = when (preset.packageType) {
                    AsrPackageType.MULTI_FILE_MANIFEST -> preset.manifestFiles.sumOf { it.expectedBytes.coerceAtLeast(0L) }
                    else -> estimatePresetBytes(preset)
                }
                val existingPart = getPartialBytes(preset)
                val remainingEstimate = if (expectedBytes > 0L) (expectedBytes - existingPart).coerceAtLeast(0L) else 0L
                val availBytes = runCatching { StatFs(baseDir.absolutePath).availableBytes.coerceAtLeast(0L) }.getOrDefault(Long.MAX_VALUE)
                val spaceCheck = SharedMicFanOutCore.hasEnoughFreeSpace(
                    availableBytes = availBytes,
                    expectedModelBytes = remainingEstimate,
                    isZipBundle = preset.packageType == AsrPackageType.ZIP_BUNDLE
                )
                if (!spaceCheck.allowed) {
                    throw IllegalStateException(spaceCheck.message)
                }

                when (preset.packageType) {
                    AsrPackageType.SINGLE_FILE -> {
                        val url = preset.downloadUrl ?: throw IllegalStateException("No download URL configured")
                        val dest = File(baseDir, preset.localEntryName)
                        downloadSingleFileWithResume(
                            presetId = preset.id,
                            urlString = url,
                            destFile = dest,
                            expectedSha256 = null,
                            displayLabel = preset.localEntryName,
                            extraAllowedHosts = extraHosts,
                            running = running,
                            paused = paused,
                            baseDownloaded = 0L,
                            totalEstimate = 0L,
                            onProgress = onProgress
                        )
                    }
                    AsrPackageType.ZIP_BUNDLE -> {
                        val url = preset.downloadUrl ?: throw IllegalStateException("No archive URL configured")
                        val tmpZip = File(baseDir, "${preset.localEntryName}.zip")
                        downloadSingleFileWithResume(
                            presetId = preset.id,
                            urlString = url,
                            destFile = tmpZip,
                            expectedSha256 = null,
                            displayLabel = "${preset.localEntryName}.zip",
                            extraAllowedHosts = extraHosts,
                            running = running,
                            paused = paused,
                            baseDownloaded = 0L,
                            totalEstimate = 0L,
                            onProgress = onProgress
                        )
                        if (!running.get() || paused.get()) return@executeVoiceDownload
                        emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.EXTRACTING, currentFileLabel = "Extracting archive…"))
                        val destDir = File(baseDir, preset.localEntryName)
                        if (destDir.exists()) destDir.deleteRecursively()
                        if (!destDir.mkdirs()) throw IllegalStateException("Could not create bundle directory")
                        extractZipStrict(tmpZip, destDir, destDir.canonicalPath)
                        flattenSingleWrapperIfNeeded(preset, baseDir, destDir)
                        tmpZip.delete()
                    }
                    AsrPackageType.MULTI_FILE_MANIFEST -> {
                        require(preset.manifestFiles.isNotEmpty()) { "Preset manifest is empty" }
                        val destDir = File(baseDir, preset.localEntryName)
                        if (!destDir.exists() && !destDir.mkdirs()) {
                            throw IllegalStateException("Could not create manifest directory")
                        }
                        val destCanonical = destDir.canonicalPath
                        val totalExpected = preset.manifestFiles.sumOf { it.expectedBytes.coerceAtLeast(0L) }
                        var doneBytes = 0L
                        for (mf in preset.manifestFiles) {
                            if (!running.get() || paused.get()) return@executeVoiceDownload
                            require(VoiceLabCore.isSafeZipEntryPath(destCanonical, mf.relativePath)) {
                                "Unsafe manifest file path: ${mf.relativePath}"
                            }
                            val target = File(destDir, mf.relativePath)
                            if (target.isFile && target.length() > 0L) {
                                if (mf.sha256.isNullOrBlank() || sha256Hex(target).equals(mf.sha256, ignoreCase = true)) {
                                    doneBytes += target.length()
                                    continue
                                }
                            }
                            target.parentFile?.mkdirs()
                            val fetched = downloadSingleFileWithResume(
                                presetId = preset.id,
                                urlString = mf.url,
                                destFile = target,
                                expectedSha256 = mf.sha256,
                                displayLabel = mf.relativePath,
                                extraAllowedHosts = extraHosts,
                                running = running,
                                paused = paused,
                                baseDownloaded = doneBytes,
                                totalEstimate = totalExpected,
                                onProgress = onProgress
                            )
                            doneBytes += fetched
                        }
                    }
                }

                if (!running.get() || paused.get()) return@executeVoiceDownload

                emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.VERIFYING, currentFileLabel = "Verifying files…"))
                val validation = VoiceLabCore.validatePresetDirectory(preset, baseDir)
                if (validation.state != AsrInstallState.READY) {
                    throw IllegalStateException("Missing files: ${validation.missingFiles.joinToString(", ")}")
                }
                emit(
                    onProgress,
                    AsrDownloadProgress(
                        presetId = preset.id,
                        phase = AsrDownloadPhase.COMPLETE,
                        downloadedBytes = validation.totalBytes,
                        totalBytes = validation.totalBytes,
                        currentFileLabel = "Ready (Private)"
                    )
                )
            } catch (t: Throwable) {
                if (!running.get()) {
                    emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.CANCELLED))
                } else if (paused.get()) {
                    val prev = progressMap[preset.id]
                    emit(
                        onProgress,
                        AsrDownloadProgress(
                            presetId = preset.id,
                            phase = AsrDownloadPhase.PAUSED,
                            downloadedBytes = prev?.downloadedBytes ?: 0L,
                            totalBytes = prev?.totalBytes ?: 0L,
                            currentFileLabel = "Paused"
                        )
                    )
                } else {
                    val partialBytes = getPartialBytes(preset)
                    val baseErr = LogScrubber.scrub(formatDownloadFailure(t))
                    val safeMsg = if (partialBytes > 0L) {
                        val mb = String.format(Locale.US, "%.1f", partialBytes / (1024.0 * 1024.0))
                        "$baseErr — saved $mb MB (.part); tap Retry to resume"
                    } else {
                        baseErr
                    }
                    emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.ERROR, downloadedBytes = partialBytes, error = safeMsg))
                }
            } finally {
                activeConnections.remove(preset.id)?.let { runCatching { it.disconnect() } }
                activeFlags.remove(preset.id)
                pausedFlags.remove(preset.id)
            }
        }
        if (!scheduled) {
            activeFlags.remove(preset.id)
            pausedFlags.remove(preset.id)
            emit(onProgress, AsrDownloadProgress(preset.id, AsrDownloadPhase.ERROR, error = "Download queue busy — try again"))
        }
    }

    /**
     * Imports a user-selected SAF Uri (single .bin or .zip bundle) into Shared Ferrite/asr_models
     * (or Private if shared directory is not writable).
     */
    fun importFromUri(
        preset: AsrModelPreset,
        uri: Uri,
        onComplete: (Result<ResolvedAsrModel>) -> Unit
    ) {
        if (AppLockManager.isDuressSessionActive()) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("Unavailable in protected session"))) }
            return
        }
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            val res = runCatching {
                val baseDir = pickWritableImportBaseDir()
                val baseCanonical = baseDir.canonicalPath
                require(VoiceLabCore.isSafeZipEntryPath(baseCanonical, preset.localEntryName)) {
                    "Invalid target entry"
                }
                val displayName = queryDisplayName(uri)
                val isZip = displayName.endsWith(".zip", ignoreCase = true) || preset.packageType == AsrPackageType.ZIP_BUNDLE
                val resolver = appContext.contentResolver
                val inp = resolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open selected document")

                if (preset.packageType == AsrPackageType.SINGLE_FILE) {
                    val dest = File(baseDir, preset.localEntryName)
                    val tmp = File(baseDir, "${preset.localEntryName}.part")
                    inp.use { src ->
                        FileOutputStream(tmp).use { out ->
                            src.copyTo(out)
                            runCatching { out.fd.sync() }
                        }
                    }
                    if (dest.exists()) dest.delete()
                    if (!tmp.renameTo(dest)) {
                        tmp.delete()
                        throw IllegalStateException("Atomic rename failed")
                    }
                } else if (isZip) {
                    val tmpZip = File(baseDir, "${preset.localEntryName}.import.zip")
                    inp.use { src ->
                        FileOutputStream(tmpZip).use { out ->
                            src.copyTo(out)
                            runCatching { out.fd.sync() }
                        }
                    }
                    val destDir = File(baseDir, preset.localEntryName)
                    if (destDir.exists()) destDir.deleteRecursively()
                    if (!destDir.mkdirs()) {
                        tmpZip.delete()
                        throw IllegalStateException("Could not create bundle directory")
                    }
                    try {
                        extractZipStrict(tmpZip, destDir, destDir.canonicalPath)
                        flattenSingleWrapperIfNeeded(preset, baseDir, destDir)
                    } finally {
                        tmpZip.delete()
                    }
                } else {
                    inp.close()
                    throw IllegalArgumentException("Select a .zip bundle archive for ${preset.title}")
                }
                val validation = VoiceLabCore.validatePresetDirectory(preset, baseDir)
                if (validation.state != AsrInstallState.READY) {
                    throw IllegalStateException("Missing files: ${validation.missingFiles.joinToString(", ")}")
                }
                val loc = if (baseDir.canonicalPath == privateModelsDir().canonicalPath) {
                    AsrStorageLocation.PRIVATE
                } else {
                    AsrStorageLocation.SHARED
                }
                ResolvedAsrModel(preset, loc, File(baseDir, preset.localEntryName), validation)
            }
            mainHandler.post { onComplete(res) }
        }
    }

    private fun downloadSingleFileWithResume(
        presetId: String,
        urlString: String,
        destFile: File,
        expectedSha256: String?,
        displayLabel: String,
        extraAllowedHosts: Set<String>,
        running: AtomicBoolean,
        paused: AtomicBoolean,
        baseDownloaded: Long,
        totalEstimate: Long,
        onProgress: (AsrDownloadProgress) -> Unit
    ): Long {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        var existingLen = if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
        var conn: HttpURLConnection? = null
        try {
            emit(
                onProgress,
                AsrDownloadProgress(
                    presetId = presetId,
                    phase = AsrDownloadPhase.DOWNLOADING,
                    downloadedBytes = baseDownloaded + existingLen,
                    totalBytes = totalEstimate,
                    currentFileLabel = "Connecting… $displayLabel"
                )
            )
            conn = openValidatedHttpsConnection(presetId, urlString, existingLen, extraAllowedHosts, running, paused)
            if (!running.get() || paused.get()) {
                return handleInterruptState(presetId, partFile, running, paused, baseDownloaded + existingLen, totalEstimate, displayLabel, onProgress)
            }
            var code = conn.responseCode
            if (code == 416) {
                // Range not satisfiable: delete stale .part and retry once cleanly from byte 0
                partFile.delete()
                existingLen = 0L
                activeConnections.remove(presetId)
                runCatching { conn.disconnect() }
                conn = openValidatedHttpsConnection(presetId, urlString, 0L, extraAllowedHosts, running, paused)
                if (!running.get() || paused.get()) {
                    return handleInterruptState(presetId, partFile, running, paused, baseDownloaded, totalEstimate, displayLabel, onProgress)
                }
                code = conn.responseCode
            }
            val finalCode = code
            if (finalCode == HttpURLConnection.HTTP_OK && existingLen > 0L) {
                // Server ignored Range header; restart clean by truncating .part
                existingLen = 0L
            }
            if (finalCode !in listOf(HttpURLConnection.HTTP_OK, HttpURLConnection.HTTP_PARTIAL)) {
                val host = runCatching { conn.url?.host }.getOrNull().orEmpty().ifBlank { "host" }
                throw IllegalStateException("HTTP $finalCode from $host ($displayLabel)")
            }
            val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: 0L
            val fileTotal = if (finalCode == HttpURLConnection.HTTP_PARTIAL && contentLen > 0L) {
                existingLen + contentLen
            } else {
                contentLen
            }
            val reportedTotal = if (totalEstimate > 0L) totalEstimate else fileTotal

            val startedNs = System.nanoTime()
            var writtenThisSession = 0L
            var totalSoFar = existingLen
            var lastReportMs = 0L

            conn.inputStream.use { inp ->
                RandomAccessFile(partFile, "rw").use { raf ->
                    if (finalCode == HttpURLConnection.HTTP_PARTIAL) {
                        raf.seek(existingLen)
                    } else {
                        raf.setLength(0L)
                    }
                    val buf = ByteArray(32 * 1024)
                    while (running.get() && !paused.get()) {
                        val read = inp.read(buf)
                        if (read <= 0) break
                        raf.write(buf, 0, read)
                        writtenThisSession += read
                        totalSoFar += read
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastReportMs >= 160L) {
                            lastReportMs = nowMs
                            val elapsedSec = ((System.nanoTime() - startedNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                            val speedMb = (writtenThisSession / (1024.0 * 1024.0)) / elapsedSec
                            emit(
                                onProgress,
                                AsrDownloadProgress(
                                    presetId = presetId,
                                    phase = AsrDownloadPhase.DOWNLOADING,
                                    downloadedBytes = baseDownloaded + totalSoFar,
                                    totalBytes = reportedTotal,
                                    speedMbPerSec = speedMb,
                                    currentFileLabel = displayLabel
                                )
                            )
                        }
                    }
                    runCatching { raf.fd.sync() }
                }
            }

            if (!running.get() || paused.get()) {
                return handleInterruptState(presetId, partFile, running, paused, baseDownloaded + totalSoFar, reportedTotal, displayLabel, onProgress)
            }

            if (!expectedSha256.isNullOrBlank()) {
                emit(onProgress, AsrDownloadProgress(presetId, AsrDownloadPhase.VERIFYING, baseDownloaded + totalSoFar, reportedTotal, currentFileLabel = "SHA-256 $displayLabel"))
                val actual = sha256Hex(partFile)
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    partFile.delete()
                    throw IllegalStateException("SHA-256 mismatch for $displayLabel")
                }
            }

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                throw IllegalStateException("Atomic rename failed for $displayLabel")
            }
            return destFile.length()
        } finally {
            if (conn != null) {
                activeConnections.remove(presetId, conn)
                runCatching { conn.disconnect() }
            }
        }
    }

    private fun handleInterruptState(
        presetId: String,
        partFile: File,
        running: AtomicBoolean,
        paused: AtomicBoolean,
        downloadedBytes: Long,
        totalBytes: Long,
        displayLabel: String,
        onProgress: (AsrDownloadProgress) -> Unit
    ): Long {
        if (!running.get()) {
            partFile.delete()
            emit(onProgress, AsrDownloadProgress(presetId, AsrDownloadPhase.CANCELLED))
            return 0L
        }
        if (paused.get()) {
            emit(
                onProgress,
                AsrDownloadProgress(
                    presetId = presetId,
                    phase = AsrDownloadPhase.PAUSED,
                    downloadedBytes = downloadedBytes,
                    totalBytes = totalBytes,
                    currentFileLabel = "Paused · $displayLabel"
                )
            )
            return downloadedBytes
        }
        return downloadedBytes
    }

    private fun openValidatedHttpsConnection(
        presetId: String,
        initialUrl: String,
        rangeStart: Long,
        extraAllowedHosts: Set<String>,
        running: AtomicBoolean,
        paused: AtomicBoolean
    ): HttpURLConnection {
        var currentUrl = initialUrl.trim()
        var hops = 0
        while (hops <= MAX_REDIRECTS) {
            if (!running.get() || paused.get()) {
                throw IllegalStateException("Download interrupted")
            }
            require(ModelUrlPolicy.isAllowedModelUrl(currentUrl)) {
                "Blocked URL by ModelUrlPolicy"
            }
            require(SharedMicFanOutCore.isAllowedAsrDownloadUrl(currentUrl, extraAllowedHosts)) {
                val h = runCatching { URL(currentUrl).host }.getOrNull().orEmpty().ifBlank { "host" }
                "Host not in ASR CDN allowlist: $h"
            }
            val parsed = URL(currentUrl)
            require(parsed.protocol.equals("https", ignoreCase = true)) {
                "Only HTTPS downloads are permitted for Voice ASR models"
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("User-Agent", "Ferrite-Android-VoiceLab/8.0")
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            activeConnections[presetId] = conn
            val code = conn.responseCode
            if (code in REDIRECT_CODES) {
                val loc = conn.getHeaderField("Location").orEmpty().trim()
                activeConnections.remove(presetId, conn)
                runCatching { conn.disconnect() }
                require(loc.isNotEmpty()) { "Redirect missing Location header from ${parsed.host}" }
                currentUrl = URL(parsed, loc).toString()
                hops++
                continue
            }
            return conn
        }
        throw IllegalStateException("Too many redirects (> $MAX_REDIRECTS)")
    }

    private fun formatDownloadFailure(t: Throwable): String {
        val raw = t.message?.trim().orEmpty()
        val kind = t.javaClass.simpleName
        return when {
            raw.isNotEmpty() -> if (t is javax.net.ssl.SSLException) "TLS error: $raw" else raw
            t is java.net.SocketTimeoutException -> "Connection timed out"
            t is java.net.UnknownHostException -> "Cannot resolve host"
            t is javax.net.ssl.SSLException -> "TLS handshake failed"
            else -> "Download failed ($kind)"
        }
    }

    private fun extractZipStrict(zipFile: File, destDir: File, destCanonical: String) {
        var fileCount = 0
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            val buf = ByteArray(16 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                require(VoiceLabCore.isSafeZipEntryPath(destCanonical, name)) {
                    "Rejected unsafe archive entry"
                }
                val outFile = File(destDir, name)
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    fileCount++
                    require(fileCount <= VoiceLabCore.MAX_ARCHIVE_FILES) {
                        "Archive exceeds max file count"
                    }
                    outFile.parentFile?.mkdirs()
                    var written = 0L
                    FileOutputStream(outFile).use { fos ->
                        var read = zis.read(buf)
                        while (read > 0) {
                            written += read
                            require(written <= VoiceLabCore.MAX_ARCHIVE_ENTRY_BYTES) {
                                "Archive entry exceeds size cap"
                            }
                            fos.write(buf, 0, read)
                            read = zis.read(buf)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun flattenSingleWrapperIfNeeded(preset: AsrModelPreset, baseDir: File, destDir: File) {
        val children = destDir.listFiles().orEmpty()
        if (children.size == 1 && children[0].isDirectory) {
            val checkBefore = VoiceLabCore.validatePresetDirectory(preset, baseDir)
            if (checkBefore.state != AsrInstallState.READY) {
                val wrapper = children[0]
                val wrapperCanonical = wrapper.canonicalPath
                val destCanonical = destDir.canonicalPath
                wrapper.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.canonicalPath.removePrefix(wrapperCanonical).trimStart(File.separatorChar)
                    require(VoiceLabCore.isSafeZipEntryPath(destCanonical, rel)) { "Unsafe nested path" }
                    val dst = File(destDir, rel)
                    dst.parentFile?.mkdirs()
                    f.copyTo(dst, overwrite = true)
                }
                wrapper.deleteRecursively()
            }
        }
    }

    private fun pickWritableImportBaseDir(): File {
        val shared = sharedModelsDir()
        if ((shared.exists() || shared.mkdirs()) && shared.canWrite()) {
            return shared
        }
        val priv = privateModelsDir()
        if (!priv.exists() && !priv.mkdirs()) {
            throw IllegalStateException("No writable ASR model storage available")
        }
        return priv
    }

    private fun queryDisplayName(uri: Uri): String {
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }.orEmpty()
        }.getOrDefault("")
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { fis ->
            var r = fis.read(buf)
            while (r > 0) {
                md.update(buf, 0, r)
                r = fis.read(buf)
            }
        }
        return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun emit(cb: (AsrDownloadProgress) -> Unit, progress: AsrDownloadProgress) {
        progressMap[progress.presetId] = progress
        mainHandler.post { cb(progress) }
    }

    companion object {
        const val PRIVATE_ASR_DIR_NAME = "asr_models"
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private fun estimatePresetBytes(preset: AsrModelPreset): Long {
            val raw = preset.sizeLabel.trim().uppercase(Locale.US)
            val m = Regex("""(d+(?:.d+)?)s*(GB|MB|KB)""").find(raw) ?: return 0L
            val num = m.groupValues[1].toDoubleOrNull() ?: return 0L
            return when (m.groupValues[2]) {
                "GB" -> (num * 1024.0 * 1024.0 * 1024.0).toLong()
                "MB" -> (num * 1024.0 * 1024.0).toLong()
                "KB" -> (num * 1024.0).toLong()
                else -> 0L
            }.coerceAtLeast(0L)
        }
    }
}
