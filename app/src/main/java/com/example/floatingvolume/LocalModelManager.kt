package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified GGUF model catalog & resumable downloader shared by the Models tab,
 * Offline Chat, and the Floating AI Search Orb. Supports 5 curated public-mirror
 * GGUF models plus local BYOM .gguf imports verified against GGUF magic 0x47475546.
 */
class LocalModelManager(
    private val context: Context,
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        context.applicationContext,
        context.applicationContext.getSharedPreferences("floating_volume_prefs", Context.MODE_PRIVATE)
    )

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

    data class ModelPreset(
        val id: String,
        val title: String,
        val fileName: String,
        val sizeLabel: String,
        val estimatedRamMb: Int,
        val contextWindow: Int,
        val capabilities: String,
        val mirrorUrls: List<String>,
        val mmprojFileName: String? = null,
        val mmprojSizeLabel: String? = null,
        val mmprojMirrorUrls: List<String> = emptyList(),
        val supportsVision: Boolean = false,
        val isByom: Boolean = false
    )

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelDownloadFlag = AtomicBoolean(false)

    @Volatile
    var isDownloading: Boolean = false
        private set

    fun getModelsDir(): File {
        val dir = File(context.filesDir, "asm_models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getModelFile(preset: ModelPreset): File = File(getModelsDir(), preset.fileName)

    fun getMmprojFile(preset: ModelPreset): File? {
        val dir = getModelsDir()
        val explicit = preset.mmprojFileName?.trim()
        if (!explicit.isNullOrEmpty()) {
            val f = File(dir, explicit)
            if (f.exists() && f.length() > 4096L && hasValidGgufMagic(f)) {
                return f
            }
        }
        val baseHint = preset.fileName
            .removeSuffix(".gguf")
            .substringBefore("-Q")
            .substringBefore("-q")
            .lowercase()
        val files = dir.listFiles()?.filter { f ->
            f.isFile &&
                f.name.endsWith(".gguf", ignoreCase = true) &&
                f.name.contains("mmproj", ignoreCase = true) &&
                f.length() > 4096L &&
                hasValidGgufMagic(f)
        }.orEmpty()
        return files.firstOrNull { baseHint.length >= 4 && it.name.lowercase().contains(baseHint) }
            ?: if (preset.supportsVision || preset.isByom && files.size == 1) files.firstOrNull() else null
    }

    fun isMmprojInstalled(preset: ModelPreset): Boolean = getMmprojFile(preset) != null

    fun isModelInstalled(preset: ModelPreset): Boolean {
        val f = getModelFile(preset)
        return f.exists() && f.length() > 4096L && hasValidGgufMagic(f)
    }

    fun getAllModelsIncludingByom(): List<ModelPreset> {
        val curatedNames = CURATED_PRESETS.map { it.fileName }.toSet()
        val curatedMmprojNames = CURATED_PRESETS.mapNotNull { it.mmprojFileName }.toSet()
        val byomList = getModelsDir().listFiles()?.filter { f ->
            f.isFile &&
                f.name.endsWith(".gguf", ignoreCase = true) &&
                !curatedNames.contains(f.name) &&
                !curatedMmprojNames.contains(f.name) &&
                !f.name.contains("mmproj", ignoreCase = true)
        }?.sortedByDescending { it.lastModified() }?.map { f ->
            val mb = (f.length() / (1024L * 1024L)).toInt().coerceAtLeast(1)
            val isVisionHint = f.name.contains("qwen3.5", ignoreCase = true) ||
                f.name.contains("internvl", ignoreCase = true) ||
                f.name.contains("vl", ignoreCase = true)
            ModelPreset(
                id = "byom_${f.name.hashCode()}",
                title = f.name.removeSuffix(".gguf"),
                fileName = f.name,
                sizeLabel = formatSize(f.length()),
                estimatedRamMb = (mb * 1.25).toInt().coerceAtLeast(180),
                contextWindow = 2048,
                capabilities = if (isVisionHint) "Local BYOM · Vision + GGUF" else "Local BYOM · GGUF",
                mirrorUrls = emptyList(),
                supportsVision = isVisionHint,
                isByom = true
            )
        }.orEmpty()
        return CURATED_PRESETS + byomList
    }

    fun findPresetForPath(path: String): ModelPreset {
        val file = File(path)
        val match = getAllModelsIncludingByom().firstOrNull { it.fileName == file.name }
        if (match != null) return match
        val mb = (file.length() / (1024L * 1024L)).toInt().coerceAtLeast(1)
        return ModelPreset(
            id = "local_${file.name.hashCode()}",
            title = file.name.removeSuffix(".gguf"),
            fileName = file.name,
            sizeLabel = formatSize(file.length()),
            estimatedRamMb = (mb * 1.25).toInt().coerceAtLeast(180),
            contextWindow = 1536,
            capabilities = "ARM64 NEON · GGUF",
            mirrorUrls = emptyList(),
            isByom = true
        )
    }

    fun getActiveModelPath(): String {
        val stored = prefs.getString(KEY_ACTIVE_MODEL_PATH, "")?.trim().orEmpty()
        if (stored.isNotBlank() && File(stored).exists()) return stored
        val firstInstalled = listInstalledModels().firstOrNull()
        return firstInstalled?.path ?: ""
    }

    fun getActiveModelName(): String {
        val path = getActiveModelPath()
        if (path.isNotBlank() && File(path).exists()) {
            return prefs.getString(KEY_ACTIVE_MODEL_NAME, File(path).name) ?: File(path).name
        }
        return "Built-In Instant Offline Engine"
    }

    fun hasActiveModelFile(): Boolean {
        val path = getActiveModelPath()
        return path.isNotBlank() && File(path).exists() && File(path).length() > 4096L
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
        val activePath = prefs.getString(KEY_ACTIVE_MODEL_PATH, "")?.trim().orEmpty()
        val files = getModelsDir().listFiles()?.filter { f ->
            f.isFile && f.name.endsWith(".gguf", ignoreCase = true) && f.length() > 4096L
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

    fun deleteModel(preset: ModelPreset): Boolean {
        val file = getModelFile(preset)
        val part = File(getModelsDir(), "${preset.fileName}.part")
        if (part.exists()) runCatching { part.delete() }
        val mmName = preset.mmprojFileName
        if (!mmName.isNullOrBlank()) {
            val mmFile = File(getModelsDir(), mmName)
            val mmPart = File(getModelsDir(), "${mmName}.part")
            if (mmFile.exists()) runCatching { mmFile.delete() }
            if (mmPart.exists()) runCatching { mmPart.delete() }
        }
        return deleteModel(file.absolutePath)
    }

    fun deleteModel(path: String): Boolean {
        val file = File(path)
        val deleted = try {
            file.exists() && file.delete()
        } catch (_: Exception) {
            false
        }
        if (deleted && prefs.getString(KEY_ACTIVE_MODEL_PATH, "") == path) {
            val next = listInstalledModels().firstOrNull()
            if (next != null) {
                setActiveModel(next.path, next.name)
            } else {
                clearActiveModel()
            }
        }
        return deleted
    }

    fun importByomGgufAsync(uri: Uri, onComplete: (Boolean, String) -> Unit) {
        importModelFromUri(uri, onProgress = {}, onComplete = onComplete)
    }

    fun importModelFromUri(
        uri: Uri,
        onProgress: (Int) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        ioExecutor.execute {
            try {
                val rawName = resolveFileName(uri) ?: "custom_model_${System.currentTimeMillis()}.gguf"
                val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val finalName = if (safeName.endsWith(".gguf", ignoreCase = true)) safeName else "$safeName.gguf"

                val totalBytes = resolveFileSize(uri)
                val targetFile = File(getModelsDir(), finalName)
                val tempFile = File(getModelsDir(), "$finalName.part")

                val input = context.contentResolver.openInputStream(uri)
                if (input == null) {
                    mainHandler.post { onComplete(false, "Unable to open selected .gguf file") }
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

                if (!hasValidGgufMagic(tempFile)) {
                    tempFile.delete()
                    mainHandler.post {
                        onComplete(false, "Invalid GGUF file (missing 0x47475546 GGUF magic header)")
                    }
                    return@execute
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

    fun cancelDownload() {
        cancelDownloadFlag.set(true)
    }

    fun cancelActiveDownload() {
        cancelDownloadFlag.set(true)
    }

    fun downloadModelAsync(
        preset: ModelPreset,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (preset.mirrorUrls.isEmpty()) {
            mainHandler.post { onComplete(false, "No download mirror configured for ${preset.title}") }
            return
        }
        if (isDownloading) {
            mainHandler.post { onComplete(false, "A GGUF model download is already active") }
            return
        }
        val mmName = preset.mmprojFileName
        val hasVisionPair = preset.supportsVision && !mmName.isNullOrBlank() && preset.mmprojMirrorUrls.isNotEmpty()
        isDownloading = true
        cancelDownloadFlag.set(false)

        ioExecutor.execute {
            val weightsSpan = if (hasVisionPair) 76 else 100
            val (weightsFile, weightsErr) = downloadFileFromMirrorsSync(
                fileName = preset.fileName,
                mirrors = preset.mirrorUrls,
                progressBase = 0,
                progressSpan = weightsSpan,
                stageLabel = "Model",
                onProgress = onProgress
            )
            if (weightsFile == null) {
                isDownloading = false
                mainHandler.post { onComplete(false, weightsErr) }
                return@execute
            }

            if (hasVisionPair && mmName != null) {
                val (mmFile, mmErr) = downloadFileFromMirrorsSync(
                    fileName = mmName,
                    mirrors = preset.mmprojMirrorUrls,
                    progressBase = weightsSpan,
                    progressSpan = 100 - weightsSpan,
                    stageLabel = "Vision mmproj",
                    onProgress = onProgress
                )
                if (mmFile == null) {
                    setActiveModel(weightsFile.absolutePath, weightsFile.name)
                    isDownloading = false
                    mainHandler.post {
                        onComplete(true, "Model ready (vision projector skipped: $mmErr)")
                    }
                    return@execute
                }
            }

            setActiveModel(weightsFile.absolutePath, weightsFile.name)
            isDownloading = false
            mainHandler.post {
                onProgress(100, if (hasVisionPair) "Verified GGUF + Vision mmproj" else "Verified GGUF (${formatSize(weightsFile.length())})")
                onComplete(true, if (hasVisionPair) "Downloaded ${preset.title} + Vision mmproj" else "Downloaded ${weightsFile.name}")
            }
        }
    }

    fun downloadModelFromUrl(
        fileName: String,
        urlString: String,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        val trimmedUrl = urlString.trim()
        if (!trimmedUrl.startsWith("https://") && !trimmedUrl.startsWith("http://")) {
            mainHandler.post { onComplete(false, "Enter a valid https:// .gguf model URL") }
            return
        }
        downloadFromMirrors(fileName, listOf(trimmedUrl), onProgress, onComplete)
    }

    private fun downloadFromMirrors(
        fileName: String,
        mirrors: List<String>,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (isDownloading) {
            mainHandler.post { onComplete(false, "A GGUF model download is already active") }
            return
        }
        isDownloading = true
        cancelDownloadFlag.set(false)

        ioExecutor.execute {
            val (targetFile, err) = downloadFileFromMirrorsSync(
                fileName = fileName,
                mirrors = mirrors,
                progressBase = 0,
                progressSpan = 100,
                stageLabel = "GGUF",
                onProgress = onProgress
            )
            isDownloading = false
            if (targetFile != null) {
                if (!targetFile.name.contains("mmproj", ignoreCase = true)) {
                    setActiveModel(targetFile.absolutePath, targetFile.name)
                }
                mainHandler.post {
                    onProgress(100, "Verified GGUF (${formatSize(targetFile.length())})")
                    onComplete(true, "Downloaded ${targetFile.name}")
                }
            } else {
                mainHandler.post { onComplete(false, err) }
            }
        }
    }

    private fun downloadFileFromMirrorsSync(
        fileName: String,
        mirrors: List<String>,
        progressBase: Int,
        progressSpan: Int,
        stageLabel: String,
        onProgress: (Int, String) -> Unit
    ): Pair<File?, String> {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(getModelsDir(), safeName)
        if (targetFile.exists() && targetFile.length() > 4096L && hasValidGgufMagic(targetFile)) {
            mainHandler.post {
                onProgress((progressBase + progressSpan).coerceIn(0, 100), "$stageLabel already installed")
            }
            return targetFile to ""
        }

        val partFile = File(getModelsDir(), "$safeName.part")
        var lastError = "Network unavailable"

        for ((mirrorIdx, mirrorUrl) in mirrors.withIndex()) {
            if (cancelDownloadFlag.get()) {
                return null to "Download paused (partial file kept for resume)"
            }
            var connection: HttpURLConnection? = null
            try {
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val mirrorTag = if (mirrorUrl.contains("hf-mirror")) "Mirror" else "HF"
                mainHandler.post {
                    onProgress(progressBase, "$stageLabel: Connecting $mirrorTag (${mirrorIdx + 1}/${mirrors.size})...")
                }
                connection = (URL(mirrorUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 35_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "FloatingVolume-ARM64-GGUF/5.0")
                    if (existingBytes > 0L) {
                        setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                }

                val code = connection.responseCode
                if (code !in 200..299 && code != 206) {
                    lastError = "HTTP $code from $mirrorTag"
                    continue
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
                                return null to "Download paused (resumable)"
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val localPct = if (totalExpected > 0L) {
                                ((downloaded * 100L) / totalExpected).toInt().coerceIn(0, 100)
                            } else 0
                            val mappedPct = (progressBase + ((localPct * progressSpan) / 100)).coerceIn(0, 100)
                            if (mappedPct != lastPct || totalExpected <= 0L) {
                                lastPct = mappedPct
                                val label = if (totalExpected > 0L) {
                                    "$stageLabel ${localPct}% · ${formatSize(downloaded)} / ${formatSize(totalExpected)} ($mirrorTag)"
                                } else {
                                    "$stageLabel · ${formatSize(downloaded)} ($mirrorTag)"
                                }
                                mainHandler.post { onProgress(mappedPct, label) }
                            }
                        }
                        output.flush()
                    }
                }

                if (!hasValidGgufMagic(partFile)) {
                    partFile.delete()
                    lastError = "Mirror returned non-GGUF payload"
                    continue
                }

                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                return targetFile to ""
            } catch (e: Exception) {
                lastError = e.message ?: "network interrupted"
            } finally {
                try { connection?.disconnect() } catch (_: Exception) {}
            }
        }

        return null to "Download failed: $lastError"
    }

    private fun hasValidGgufMagic(file: File): Boolean {
        return try {
            if (!file.exists() || file.length() < 8L) return false
            val header = ByteArray(4)
            FileInputStream(file).use { fis ->
                if (fis.read(header) < 4) return false
            }
            header[0] == 'G'.code.toByte() &&
                header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() &&
                header[3] == 'F'.code.toByte()
        } catch (_: Exception) {
            false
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

        val CURATED_PRESETS: List<ModelPreset> = listOf(
            ModelPreset(
                id = "qwen3_5_0_8b_q4_k_m_asm",
                title = "Qwen3.5 0.8B Multimodal (Q4_K_M + Vision)",
                fileName = "Qwen3.5-0.8B-Q4_K_M.gguf",
                sizeLabel = "540 MB",
                estimatedRamMb = 760,
                contextWindow = 2048,
                capabilities = "Best General + OCR · DeltaNet · Vision",
                mirrorUrls = listOf(
                    "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
                    "https://hf-mirror.com/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf"
                ),
                mmprojFileName = "Qwen3.5-0.8B-mmproj-BF16.gguf",
                mmprojSizeLabel = "175 MB",
                mmprojMirrorUrls = listOf(
                    "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-BF16.gguf",
                    "https://hf-mirror.com/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-BF16.gguf",
                    "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-F16.gguf"
                ),
                supportsVision = true
            ),
            ModelPreset(
                id = "internvl3_5_1b_q4_k_m_asm",
                title = "InternVL3.5 1B Vision/Doc (Q4_K_M)",
                fileName = "OpenGVLab_InternVL3_5-1B-Q4_K_M.gguf",
                sizeLabel = "690 MB",
                estimatedRamMb = 920,
                contextWindow = 2048,
                capabilities = "Vision/Doc Heavy · High-Res OCR · VLM",
                mirrorUrls = listOf(
                    "https://huggingface.co/bartowski/OpenGVLab_InternVL3_5-1B-GGUF/resolve/main/OpenGVLab_InternVL3_5-1B-Q4_K_M.gguf",
                    "https://hf-mirror.com/bartowski/OpenGVLab_InternVL3_5-1B-GGUF/resolve/main/OpenGVLab_InternVL3_5-1B-Q4_K_M.gguf"
                ),
                mmprojFileName = "mmproj-OpenGVLab_InternVL3_5-1B-f16.gguf",
                mmprojSizeLabel = "280 MB",
                mmprojMirrorUrls = listOf(
                    "https://huggingface.co/bartowski/OpenGVLab_InternVL3_5-1B-GGUF/resolve/main/mmproj-OpenGVLab_InternVL3_5-1B-f16.gguf",
                    "https://hf-mirror.com/bartowski/OpenGVLab_InternVL3_5-1B-GGUF/resolve/main/mmproj-OpenGVLab_InternVL3_5-1B-f16.gguf",
                    "https://huggingface.co/bartowski/OpenGVLab_InternVL3_5-1B-GGUF/resolve/main/mmproj-OpenGVLab_InternVL3_5-1B-bf16.gguf"
                ),
                supportsVision = true
            ),
            ModelPreset(
                id = "smollm2_135m_q4_k_m_asm",
                title = "SmolLM2 135M (Q4_K_M · Ultra-Fast)",
                fileName = "SmolLM2-135M-Instruct-Q4_K_M.gguf",
                sizeLabel = "105 MB",
                estimatedRamMb = 165,
                contextWindow = 1536,
                capabilities = "Ultra-Fast · Low RAM",
                mirrorUrls = listOf(
                    "https://huggingface.co/bartowski/SmolLM2-135M-Instruct-GGUF/resolve/main/SmolLM2-135M-Instruct-Q4_K_M.gguf",
                    "https://hf-mirror.com/bartowski/SmolLM2-135M-Instruct-GGUF/resolve/main/SmolLM2-135M-Instruct-Q4_K_M.gguf"
                )
            ),
            ModelPreset(
                id = "qwen2_5_0_5b_q4_k_m_asm",
                title = "Qwen2.5 0.5B Instruct (Q4_K_M)",
                fileName = "Qwen2.5-0.5B-Instruct-Q4_K_M.gguf",
                sizeLabel = "398 MB",
                estimatedRamMb = 520,
                contextWindow = 1536,
                capabilities = "Balanced · Chat · RAG",
                mirrorUrls = listOf(
                    "https://huggingface.co/bartowski/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-0.5B-Instruct-Q4_K_M.gguf",
                    "https://hf-mirror.com/bartowski/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-0.5B-Instruct-Q4_K_M.gguf"
                )
            ),
            ModelPreset(
                id = "qwen3_0_6b_q8_0_asm",
                title = "Qwen3 0.6B Thinking (Q8_0 · NEON)",
                fileName = "Qwen3-0.6B-Q8_0.gguf",
                sizeLabel = "639 MB",
                estimatedRamMb = 710,
                contextWindow = 1536,
                capabilities = "Thinking · Q8_0 · RAG",
                mirrorUrls = listOf(
                    "https://huggingface.co/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf",
                    "https://hf-mirror.com/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf",
                    "https://huggingface.co/bartowski/Qwen_Qwen3-0.6B-GGUF/resolve/main/Qwen_Qwen3-0.6B-Q8_0.gguf"
                )
            ),
            ModelPreset(
                id = "llama_3_2_1b_q4_k_m_asm",
                title = "Llama 3.2 1B Instruct (Q4_K_M)",
                fileName = "Llama-3.2-1B-Instruct-Q4_K_M.gguf",
                sizeLabel = "808 MB",
                estimatedRamMb = 1050,
                contextWindow = 2048,
                capabilities = "Strong 1B · Chat · RAG",
                mirrorUrls = listOf(
                    "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf",
                    "https://hf-mirror.com/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf"
                )
            ),
            ModelPreset(
                id = "gemma_4_e2b_q4_k_m_asm",
                title = "Gemma 4 E2B IT (Q4_K_M · Auto-Fit)",
                fileName = "gemma-4-E2B-it-Q4_K_M.gguf",
                sizeLabel = "3.11 GB",
                estimatedRamMb = 3450,
                contextWindow = 2048,
                capabilities = "Thinking · Auto-Fit Ctx",
                mirrorUrls = listOf(
                    "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf",
                    "https://hf-mirror.com/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf"
                )
            )
        )

        val CURATED_CATALOG: List<CatalogModel> = CURATED_PRESETS.map { p ->
            CatalogModel(
                id = p.id,
                displayName = p.title,
                fileName = p.fileName,
                sizeLabel = p.sizeLabel,
                ramHint = "~${p.estimatedRamMb} MB RAM · ${p.capabilities}",
                downloadUrl = p.mirrorUrls.firstOrNull().orEmpty()
            )
        }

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
