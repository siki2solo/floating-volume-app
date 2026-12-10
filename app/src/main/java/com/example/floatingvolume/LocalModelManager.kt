package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalModelManager(
    private val context: Context,
    private val prefs: SharedPreferences
) {
    data class InstalledModel(
        val name: String,
        val path: String,
        val sizeBytes: Long,
        val isActive: Boolean
    )

    data class CatalogModel(
        val id: String,
        val displayName: String,
        val fileName: String,
        val sizeLabel: String,
        val ramHint: String,
        val downloadUrl: String
    )

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelDownloadFlag = AtomicBoolean(false)

    @Volatile
    var isDownloading: Boolean = false
        private set

    fun getModelsDir(): File {
        val dir = File(context.filesDir, "local_models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getActiveModelPath(): String =
        prefs.getString(KEY_ACTIVE_MODEL_PATH, "")?.trim().orEmpty()

    fun getActiveModelName(): String {
        val path = getActiveModelPath()
        if (path.isNotBlank() && File(path).exists()) {
            return prefs.getString(KEY_ACTIVE_MODEL_NAME, File(path).name) ?: File(path).name
        }
        return "Built-In Instant Offline Engine"
    }

    fun hasActiveModelFile(): Boolean {
        val path = getActiveModelPath()
        return path.isNotBlank() && File(path).exists() && File(path).length() > 1024L
    }

    fun setActiveModel(path: String, displayName: String) {
        prefs.edit()
            .putString(KEY_ACTIVE_MODEL_PATH, path)
            .putString(KEY_ACTIVE_MODEL_NAME, displayName)
            .apply()
    }

    fun clearActiveModel() {
        prefs.edit()
            .putString(KEY_ACTIVE_MODEL_PATH, "")
            .putString(KEY_ACTIVE_MODEL_NAME, "Built-In Instant Offline Engine")
            .apply()
    }

    fun listInstalledModels(): List<InstalledModel> {
        val activePath = getActiveModelPath()
        val files = getModelsDir().listFiles()?.filter { f ->
            f.isFile && (
                f.name.endsWith(".task", ignoreCase = true) ||
                    f.name.endsWith(".bin", ignoreCase = true) ||
                    f.name.endsWith(".litertlm", ignoreCase = true)
                )
        }?.sortedByDescending { it.lastModified() }.orEmpty()

        return files.map { f ->
            InstalledModel(
                name = f.name,
                path = f.absolutePath,
                sizeBytes = f.length(),
                isActive = f.absolutePath == activePath
            )
        }
    }

    fun deleteModel(path: String): Boolean {
        val file = File(path)
        val deleted = try {
            file.exists() && file.delete()
        } catch (_: Exception) {
            false
        }
        if (deleted && getActiveModelPath() == path) {
            val next = listInstalledModels().firstOrNull()
            if (next != null) {
                setActiveModel(next.path, next.name)
            } else {
                clearActiveModel()
            }
        }
        return deleted
    }

    fun importModelFromUri(
        uri: Uri,
        onProgress: (Int) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        ioExecutor.execute {
            try {
                val rawName = resolveFileName(uri) ?: "local_model_${System.currentTimeMillis()}.task"
                val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val finalName = if (
                    safeName.endsWith(".task", ignoreCase = true) ||
                    safeName.endsWith(".bin", ignoreCase = true) ||
                    safeName.endsWith(".litertlm", ignoreCase = true)
                ) {
                    safeName
                } else {
                    "$safeName.task"
                }

                val totalBytes = resolveFileSize(uri)
                val targetFile = File(getModelsDir(), finalName)
                val tempFile = File(getModelsDir(), "$finalName.part")

                val input = context.contentResolver.openInputStream(uri)
                if (input == null) {
                    mainHandler.post { onComplete(false, "Unable to read selected file") }
                    return@execute
                }

                var copied = 0L
                var lastPct = -1
                input.use { src ->
                    FileOutputStream(tempFile).use { dst ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            val read = src.read(buffer)
                            if (read <= 0) break
                            dst.write(buffer, 0, read)
                            copied += read
                            if (totalBytes > 0L) {
                                val pct = ((copied * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    mainHandler.post { onProgress(pct) }
                                }
                            }
                        }
                        dst.flush()
                    }
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }

                setActiveModel(targetFile.absolutePath, targetFile.name)
                mainHandler.post {
                    onProgress(100)
                    onComplete(true, "Imported ${targetFile.name} (${formatSize(targetFile.length())})")
                }
            } catch (e: Exception) {
                mainHandler.post {
                    onComplete(false, "Import failed: ${e.message ?: "unknown error"}")
                }
            }
        }
    }

    fun cancelActiveDownload() {
        cancelDownloadFlag.set(true)
    }

    fun downloadModelFromUrl(
        fileName: String,
        urlString: String,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (isDownloading) {
            mainHandler.post { onComplete(false, "A model download is already running") }
            return
        }
        val trimmedUrl = urlString.trim()
        if (!trimmedUrl.startsWith("https://") && !trimmedUrl.startsWith("http://")) {
            mainHandler.post { onComplete(false, "Enter a valid https:// .task model URL") }
            return
        }

        isDownloading = true
        cancelDownloadFlag.set(false)

        ioExecutor.execute {
            var connection: HttpURLConnection? = null
            val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val targetFile = File(getModelsDir(), safeName)
            val partFile = File(getModelsDir(), "$safeName.part")
            try {
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val url = URL(trimmedUrl)
                connection = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "FloatingVolume-OfflineAI/3.0")
                    if (existingBytes > 0L) {
                        setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                }

                val code = connection.responseCode
                if (code !in 200..299 && code != 206) {
                    isDownloading = false
                    mainHandler.post {
                        onComplete(false, "HTTP $code — check URL or import .task locally")
                    }
                    return@execute
                }

                val appendMode = (code == 206 && existingBytes > 0L)
                val contentLength = connection.contentLengthLong
                val totalExpected = if (contentLength > 0L) {
                    if (appendMode) existingBytes + contentLength else contentLength
                } else {
                    -1L
                }

                var downloaded = if (appendMode) existingBytes else 0L
                var lastPct = -1

                connection.inputStream.use { input ->
                    FileOutputStream(partFile, appendMode).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelDownloadFlag.get()) {
                                isDownloading = false
                                mainHandler.post { onComplete(false, "Download paused/cancelled") }
                                return@execute
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val pct = if (totalExpected > 0L) {
                                ((downloaded * 100L) / totalExpected).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (pct != lastPct || totalExpected <= 0L) {
                                lastPct = pct
                                val label = if (totalExpected > 0L) {
                                    "$pct% (${formatSize(downloaded)} / ${formatSize(totalExpected)})"
                                } else {
                                    formatSize(downloaded)
                                }
                                mainHandler.post { onProgress(pct, label) }
                            }
                        }
                        output.flush()
                    }
                }

                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                setActiveModel(targetFile.absolutePath, targetFile.name)
                isDownloading = false
                mainHandler.post {
                    onProgress(100, "Ready (${formatSize(targetFile.length())})")
                    onComplete(true, "Downloaded ${targetFile.name}")
                }
            } catch (e: Exception) {
                isDownloading = false
                mainHandler.post {
                    onComplete(false, "Download error: ${e.message ?: "network interrupted"}")
                }
            } finally {
                try { connection?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveFileSize(uri: Uri): Long {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else -1L
                } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    companion object {
        const val KEY_ACTIVE_MODEL_PATH = "ai_agent_active_model_path"
        const val KEY_ACTIVE_MODEL_NAME = "ai_agent_active_model_name"

        val CURATED_CATALOG: List<CatalogModel> = listOf(
            CatalogModel(
                id = "qwen25_05b",
                displayName = "Qwen2.5 0.5B Instruct (Compact)",
                fileName = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                sizeLabel = "~520 MB",
                ramHint = "Fast · Works on 4GB+ RAM",
                downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
            ),
            CatalogModel(
                id = "qwen25_15b",
                displayName = "Qwen2.5 1.5B Instruct (Balanced)",
                fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                sizeLabel = "~1.5 GB",
                ramHint = "Smarter · 6GB+ RAM recommended",
                downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
            )
        )

        fun formatSize(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
