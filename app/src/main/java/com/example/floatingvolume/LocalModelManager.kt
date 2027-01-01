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
 * Unified v6.0.1 Triple-Engine model catalog & resumable downloader shared by the Models tab,
 * Offline Chat, and the Floating AI Search Orb. Supports the curated 6-slot role-based lineup
 * (.litertlm + .gguf + paired mmproj-F16.gguf) plus BYOM .gguf / .litertlm imports and optional
 * Hugging Face Bearer token authentication for gated models (FunctionGemma 270M).
 */
class LocalModelManager(
    private val context: Context,
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        context.applicationContext,
        FloatingVolumeService.openCanonicalPrefs(context.applicationContext)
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
        val isByom: Boolean = false,
        val roleTag: String = "BYOM",
        val engineRoute: EngineRoute = EngineRoute.LLAMACPP_GGUF,
        val workspaceTier: String = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
        val supportsAudio: Boolean = false,
        val supportsTools: Boolean = false,
        val requiresHfToken: Boolean = false,
        val ramTag: String? = null,
        val isDeltaNet: Boolean = false,
        val isLfm3: Boolean = false,
        val isMicroSlot: Boolean = false,
        val expectedSha256: String? = null,
        val hfPageUrl: String = "",
        val chipTag: String = ChipTargetTag.GENERIC.id
    )

    enum class ModelTierBadge(val label: String, val speedHint: String) {
        TINY("Tiny", "~28-45 tok/s"),
        BALANCED("Balanced", "~12-24 tok/s"),
        QUALITY("Quality", "~5-11 tok/s")
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelDownloadFlag = AtomicBoolean(false)

    @Volatile
    var isDownloading: Boolean = false
        private set

    @Volatile
    var activeDownloadTargetNames: Set<String> = emptySet()
        private set

    @Volatile
    var activeImportTargetName: String? = null
        private set

    fun isTargetTransferActive(fileName: String): Boolean =
        activeDownloadTargetNames.contains(fileName) || activeImportTargetName == fileName

    fun sanitizeDownloadFileName(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    fun getActiveDownloadPartNames(): Set<String> {
        val combined = linkedSetOf<String>()
        activeDownloadTargetNames.forEach { combined.add("$it.part") }
        activeImportTargetName?.let { combined.add("$it.part") }
        return combined
    }

    fun getModelsDir(): File {
        val dir = File(context.filesDir, "asm_models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getModelFile(preset: ModelPreset): File = File(getModelsDir(), preset.fileName)

    fun getHfToken(): String = prefs.getString(ModelProfileRegistry.PREF_HF_TOKEN, "")?.trim().orEmpty()

    fun saveHfToken(token: String) {
        prefs.edit().putString(ModelProfileRegistry.PREF_HF_TOKEN, token.trim()).apply()
    }

    fun getPinnedModelId(): String = prefs.getString(ModelProfileRegistry.PREF_PINNED_MODEL_ID, "")?.trim().orEmpty()

    fun setPinnedModelId(modelId: String) {
        prefs.edit().putString(ModelProfileRegistry.PREF_PINNED_MODEL_ID, modelId.trim()).apply()
    }

    fun getIdleAutoUnloadMinutes(): Int = prefs.getInt(KEY_IDLE_AUTO_UNLOAD_MINUTES, 5)

    fun setIdleAutoUnloadMinutes(minutes: Int) {
        val safe = if (minutes <= 0) 0 else minutes.coerceIn(1, 60)
        prefs.edit().putInt(KEY_IDLE_AUTO_UNLOAD_MINUTES, safe).apply()
    }

    fun recommendModelTier(preset: ModelPreset, deviceRamMb: Int, freeStorageMb: Long): ModelTierBadge =
        recommendModelTierForSpecs(preset.estimatedRamMb, deviceRamMb, freeStorageMb)

    fun getMmprojFile(preset: ModelPreset): File? {
        if (preset.fileName.endsWith(".litertlm", ignoreCase = true)) return null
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
            ?: if (preset.supportsVision || (preset.isByom && files.size == 1)) files.firstOrNull() else null
    }

    fun isMmprojInstalled(preset: ModelPreset): Boolean = getMmprojFile(preset) != null

    fun isModelInstalled(preset: ModelPreset): Boolean {
        val f = getModelFile(preset)
        return isValidModelPayload(f)
    }

    fun isValidModelPayload(file: File): Boolean {
        if (!file.exists() || file.length() <= 4096L) return false
        return when {
            file.name.endsWith(".gguf", ignoreCase = true) -> hasValidGgufMagic(file)
            file.name.endsWith(".litertlm", ignoreCase = true) ||
                file.name.endsWith(".task", ignoreCase = true) ||
                file.name.endsWith(".tflite", ignoreCase = true) -> !looksLikeHtmlError(file)
            else -> false
        }
    }

    fun getAllModelsIncludingByom(): List<ModelPreset> {
        val curatedNames = CURATED_PRESETS.map { it.fileName }.toSet()
        val curatedMmprojNames = CURATED_PRESETS.mapNotNull { it.mmprojFileName }.toSet()
        val byomList = getModelsDir().listFiles()?.filter { f ->
            f.isFile &&
                (f.name.endsWith(".gguf", ignoreCase = true) || f.name.endsWith(".litertlm", ignoreCase = true)) &&
                !curatedNames.contains(f.name) &&
                !curatedMmprojNames.contains(f.name) &&
                !f.name.contains("mmproj", ignoreCase = true) &&
                isValidModelPayload(f)
        }?.sortedByDescending { it.lastModified() }?.map { f ->
            val mb = (f.length() / (1024L * 1024L)).toInt().coerceAtLeast(1)
            val route = ModelProfileRegistry.detectEngineRoute(f.name)
            val isVisionHint = f.name.contains("qwen3.5", ignoreCase = true) ||
                f.name.contains("gemma-4", ignoreCase = true) ||
                f.name.contains("vision", ignoreCase = true) ||
                f.name.contains("vl", ignoreCase = true)
            val isAudioHint = ModelProfileRegistry.supportsNativeAudio(f.name)
            val isDeltaNet = ModelProfileRegistry.isDeltaNetModel(f.name)
            val isLfm3 = ModelProfileRegistry.isLfm3Model(f.name)
            val fmtLabel = if (route == EngineRoute.LITERT_CHAT) "LiteRT" else if (route == EngineRoute.MEDIAPIPE_EMBEDDER) "Embedder" else "GGUF"
            ModelPreset(
                id = "byom_${f.name.hashCode()}",
                title = f.name.removeSuffix(".gguf").removeSuffix(".litertlm"),
                fileName = f.name,
                sizeLabel = formatSize(f.length()),
                estimatedRamMb = (mb * 1.22).toInt().coerceAtLeast(180),
                contextWindow = if (mb > 1400) 4096 else 2048,
                capabilities = "Local BYOM · $fmtLabel" +
                    (if (isVisionHint) " · Vision" else "") +
                    (if (isAudioHint) " · Audio" else ""),
                mirrorUrls = emptyList(),
                supportsVision = isVisionHint,
                isByom = true,
                roleTag = if (route == EngineRoute.MEDIAPIPE_EMBEDDER) "RAG Embedder" else "BYOM",
                engineRoute = route,
                workspaceTier = if (mb >= 1600) ModelProfileRegistry.WORKSPACE_3GB_STANDARD else ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                supportsAudio = isAudioHint,
                supportsTools = isLfm3 || f.name.contains("gemma-4", ignoreCase = true) || f.name.contains("qwen3.5", ignoreCase = true) || f.name.contains("functiongemma", ignoreCase = true),
                isDeltaNet = isDeltaNet,
                isLfm3 = isLfm3,
                isMicroSlot = route == EngineRoute.MEDIAPIPE_EMBEDDER || f.name.contains("functiongemma", ignoreCase = true)
            )
        }.orEmpty()
        return CURATED_PRESETS + byomList
    }

    fun findPresetForPath(path: String): ModelPreset {
        val file = File(path)
        val match = getAllModelsIncludingByom().firstOrNull { it.fileName == file.name }
        if (match != null) return match
        val mb = (file.length() / (1024L * 1024L)).toInt().coerceAtLeast(1)
        val route = ModelProfileRegistry.detectEngineRoute(file.name)
        return ModelPreset(
            id = "local_${file.name.hashCode()}",
            title = file.name.removeSuffix(".gguf").removeSuffix(".litertlm"),
            fileName = file.name,
            sizeLabel = formatSize(file.length()),
            estimatedRamMb = (mb * 1.22).toInt().coerceAtLeast(180),
            contextWindow = 2048,
            capabilities = if (route == EngineRoute.LITERT_CHAT) "LiteRT-LM 0.19.1" else "ARM64 NEON · GGUF",
            mirrorUrls = emptyList(),
            isByom = true,
            roleTag = "BYOM",
            engineRoute = route,
            supportsAudio = ModelProfileRegistry.supportsNativeAudio(file.name),
            isDeltaNet = ModelProfileRegistry.isDeltaNetModel(file.name),
            isLfm3 = ModelProfileRegistry.isLfm3Model(file.name)
        )
    }

    fun getActiveModelPath(): String {
        val pinnedId = getPinnedModelId()
        if (pinnedId.isNotBlank()) {
            val pinnedPreset = getAllModelsIncludingByom().firstOrNull {
                it.id == pinnedId && it.engineRoute != EngineRoute.MEDIAPIPE_EMBEDDER && isModelInstalled(it)
            }
            if (pinnedPreset != null) return getModelFile(pinnedPreset).absolutePath
        }
        val stored = prefs.getString(KEY_ACTIVE_MODEL_PATH, "")?.trim().orEmpty()
        if (stored.isNotBlank() && File(stored).exists()) {
            val route = ModelProfileRegistry.detectEngineRoute(File(stored).name)
            if (route != EngineRoute.MEDIAPIPE_EMBEDDER) return stored
        }
        val firstInstalled = listInstalledModels().firstOrNull {
            ModelProfileRegistry.detectEngineRoute(it.name) != EngineRoute.MEDIAPIPE_EMBEDDER
        }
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
        return path.isNotBlank() && isValidModelPayload(File(path))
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
            f.isFile &&
                (f.name.endsWith(".gguf", ignoreCase = true) || f.name.endsWith(".litertlm", ignoreCase = true)) &&
                !f.name.contains("mmproj", ignoreCase = true) &&
                isValidModelPayload(f)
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
                val safeName = sanitizeDownloadFileName(rawName)
                val isLiteRt = safeName.endsWith(".litertlm", ignoreCase = true) ||
                    safeName.endsWith(".task", ignoreCase = true) ||
                    safeName.endsWith(".tflite", ignoreCase = true)
                val finalName = when {
                    safeName.endsWith(".gguf", ignoreCase = true) -> safeName
                    isLiteRt -> safeName
                    else -> "$safeName.gguf"
                }

                activeImportTargetName = finalName
                val totalBytes = resolveFileSize(uri)
                val targetFile = File(getModelsDir(), finalName)
                val tempFile = File(getModelsDir(), "$finalName.part")

                val input = context.contentResolver.openInputStream(uri)
                if (input == null) {
                    activeImportTargetName = null
                    mainHandler.post { onComplete(false, "Unable to open selected model file") }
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

                val valid = if (finalName.endsWith(".gguf", ignoreCase = true)) {
                    hasValidGgufMagic(tempFile)
                } else {
                    tempFile.length() > 4096L && !looksLikeHtmlError(tempFile)
                }
                if (!valid) {
                    tempFile.delete()
                    activeImportTargetName = null
                    mainHandler.post {
                        val reason = if (finalName.endsWith(".gguf", ignoreCase = true)) {
                            "Invalid GGUF file (missing 0x47475546 GGUF magic header)"
                        } else {
                            "Invalid LiteRT-LM file (corrupt or HTML error payload)"
                        }
                        onComplete(false, reason)
                    }
                    return@execute
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }

                if (!targetFile.name.contains("mmproj", ignoreCase = true) &&
                    ModelProfileRegistry.detectEngineRoute(targetFile.name) != EngineRoute.MEDIAPIPE_EMBEDDER
                ) {
                    setActiveModel(targetFile.absolutePath, targetFile.name)
                }
                activeImportTargetName = null
                mainHandler.post {
                    onProgress(100)
                    onComplete(true, "Imported ${targetFile.name} (${formatSize(targetFile.length())})")
                }
            } catch (e: Exception) {
                activeImportTargetName = null
                mainHandler.post {
                    onComplete(false, "Import failed: ${e.message ?: "unknown error"}")
                }
            } finally {
                activeImportTargetName = null
            }
        }
    }

    fun cancelDownload() {
        cancelDownloadFlag.set(true)
    }

    fun cancelActiveDownload() {
        cancelDownloadFlag.set(true)
    }

    fun downloadMmprojOnlyAsync(
        preset: ModelPreset,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        val mmName = preset.mmprojFileName
        if (mmName.isNullOrBlank() || preset.mmprojMirrorUrls.isEmpty()) {
            mainHandler.post { onComplete(false, "No vision mmproj configured for ${preset.title}") }
            return
        }
        downloadFromMirrors(mmName, preset.mmprojMirrorUrls, onProgress, onComplete)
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
            mainHandler.post { onComplete(false, "A model download is already active") }
            return
        }
        val mmName = preset.mmprojFileName
        val hasVisionPair = preset.engineRoute == EngineRoute.LLAMACPP_GGUF &&
            preset.supportsVision &&
            !mmName.isNullOrBlank() &&
            preset.mmprojMirrorUrls.isNotEmpty()
        isDownloading = true
        val targets = linkedSetOf(sanitizeDownloadFileName(preset.fileName))
        if (hasVisionPair && mmName != null) {
            targets.add(sanitizeDownloadFileName(mmName))
        }
        activeDownloadTargetNames = targets.toSet()
        cancelDownloadFlag.set(false)

        ioExecutor.execute {
            try {
                val weightsSpan = if (hasVisionPair) 76 else 100
                val (weightsFile, weightsErr) = downloadFileFromMirrorsSync(
                    fileName = preset.fileName,
                    mirrors = preset.mirrorUrls,
                    progressBase = 0,
                    progressSpan = weightsSpan,
                    stageLabel = preset.roleTag,
                    onProgress = onProgress
                )
                if (weightsFile == null) {
                    activeDownloadTargetNames = emptySet()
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
                        stageLabel = "Vision mmproj-F16",
                        onProgress = onProgress
                    )
                    if (mmFile == null) {
                        setActiveModel(weightsFile.absolutePath, weightsFile.name)
                        activeDownloadTargetNames = emptySet()
                        isDownloading = false
                        mainHandler.post {
                            onComplete(true, "Model ready (mmproj-F16 skipped: $mmErr)")
                        }
                        return@execute
                    }
                }

                if (preset.engineRoute != EngineRoute.MEDIAPIPE_EMBEDDER) {
                    setActiveModel(weightsFile.absolutePath, weightsFile.name)
                }
                activeDownloadTargetNames = emptySet()
                isDownloading = false
                val fmtLabel = if (preset.fileName.endsWith(".litertlm", ignoreCase = true)) "LiteRT-LM" else "GGUF"
                mainHandler.post {
                    onProgress(100, if (hasVisionPair) "Verified GGUF + mmproj-F16" else "Verified $fmtLabel (${formatSize(weightsFile.length())})")
                    onComplete(true, if (hasVisionPair) "Downloaded ${preset.title} + mmproj-F16" else "Downloaded ${weightsFile.name}")
                }
            } finally {
                activeDownloadTargetNames = emptySet()
                isDownloading = false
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
        when (val check = ModelUrlPolicy.evaluateModelUrl(trimmedUrl)) {
            is ModelUrlPolicy.UrlCheckResult.Rejected -> {
                mainHandler.post { onComplete(false, check.reason) }
                return
            }
            is ModelUrlPolicy.UrlCheckResult.Allowed -> {
                downloadFromMirrors(fileName, listOf(check.normalizedUrl), onProgress, onComplete)
            }
        }
    }

    private fun downloadFromMirrors(
        fileName: String,
        mirrors: List<String>,
        onProgress: (Int, String) -> Unit,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (isDownloading) {
            mainHandler.post { onComplete(false, "A model download is already active") }
            return
        }
        isDownloading = true
        activeDownloadTargetNames = setOf(sanitizeDownloadFileName(fileName))
        cancelDownloadFlag.set(false)

        ioExecutor.execute {
            try {
                val isLiteRt = fileName.endsWith(".litertlm", ignoreCase = true)
                val (targetFile, err) = downloadFileFromMirrorsSync(
                    fileName = fileName,
                    mirrors = mirrors,
                    progressBase = 0,
                    progressSpan = 100,
                    stageLabel = if (isLiteRt) "LiteRT-LM" else "GGUF",
                    onProgress = onProgress
                )
                activeDownloadTargetNames = emptySet()
                isDownloading = false
                if (targetFile != null) {
                    if (!targetFile.name.contains("mmproj", ignoreCase = true) &&
                        ModelProfileRegistry.detectEngineRoute(targetFile.name) != EngineRoute.MEDIAPIPE_EMBEDDER
                    ) {
                        setActiveModel(targetFile.absolutePath, targetFile.name)
                    }
                    mainHandler.post {
                        onProgress(100, "Verified ${targetFile.name} (${formatSize(targetFile.length())})")
                        onComplete(true, "Downloaded ${targetFile.name}")
                    }
                } else {
                    mainHandler.post { onComplete(false, err) }
                }
            } finally {
                activeDownloadTargetNames = emptySet()
                isDownloading = false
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
        val safeName = sanitizeDownloadFileName(fileName)
        val targetFile = File(getModelsDir(), safeName)
        if (isValidModelPayload(targetFile)) {
            mainHandler.post {
                onProgress((progressBase + progressSpan).coerceIn(0, 100), "$stageLabel already installed")
            }
            return targetFile to ""
        }

        val partFile = File(getModelsDir(), "$safeName.part")
        var lastError = "Network unavailable"
        val hfToken = getHfToken()
        val expectsGguf = safeName.endsWith(".gguf", ignoreCase = true)

        for ((mirrorIdx, mirrorUrl) in mirrors.withIndex()) {
            if (cancelDownloadFlag.get()) {
                return null to "Download paused (partial file kept for resume)"
            }
            var connection: HttpURLConnection? = null
            try {
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val isHfHost = ModelUrlPolicy.isAllowedHfPageUrl(mirrorUrl)
                val mirrorTag = if (URL(mirrorUrl).host.equals("hf-mirror.com", ignoreCase = true)) "Mirror" else "HF"
                mainHandler.post {
                    onProgress(progressBase, "$stageLabel: Connecting $mirrorTag (${mirrorIdx + 1}/${mirrors.size})...")
                }
                val initialParsed = URL(mirrorUrl)
                val initialHost = initialParsed.host.lowercase(java.util.Locale.ROOT)
                val initialProto = initialParsed.protocol.lowercase(java.util.Locale.ROOT)
                if (initialProto != "https" && initialProto != "http") {
                    lastError = "Unsupported URL scheme"
                    continue
                }
                var activeUrl = mirrorUrl
                var redirectsLeft = 5
                var activeConn: HttpURLConnection? = null
                var code = -1
                while (true) {
                    val curParsed = URL(activeUrl)
                    val curHost = curParsed.host.lowercase(java.util.Locale.ROOT)
                    val curProto = curParsed.protocol.lowercase(java.util.Locale.ROOT)
                    if (initialProto == "https" && curProto != "https") {
                        lastError = "Blocked insecure HTTPS->HTTP redirect"
                        activeConn?.disconnect()
                        activeConn = null
                        break
                    }
                    if (ModelUrlPolicy.evaluateModelUrl(activeUrl) !is ModelUrlPolicy.UrlCheckResult.Allowed) {
                        lastError = "Blocked disallowed redirect target"
                        activeConn?.disconnect()
                        activeConn = null
                        break
                    }
                    val sameOriginHost = curHost == initialHost
                    activeConn = (curParsed.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 20_000
                        readTimeout = 45_000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "Ferrite-v7.7-Android")
                        if (hfToken.isNotBlank() && isHfHost && sameOriginHost && ModelUrlPolicy.isAllowedHfPageUrl(activeUrl)) {
                            setRequestProperty("Authorization", "Bearer $hfToken")
                        }
                        if (existingBytes > 0L) {
                            setRequestProperty("Range", "bytes=$existingBytes-")
                        }
                    }
                    code = activeConn.responseCode
                    if (code in listOf(301, 302, 303, 307, 308)) {
                        val location = activeConn.getHeaderField("Location")?.trim().orEmpty()
                        activeConn.disconnect()
                        activeConn = null
                        if (location.isBlank() || redirectsLeft <= 0) {
                            lastError = "Too many or empty redirects"
                            break
                        }
                        activeUrl = URL(curParsed, location).toString()
                        redirectsLeft--
                        continue
                    }
                    break
                }
                connection = activeConn
                if (connection == null) {
                    continue
                }
                if (code == 401 || code == 403) {
                    lastError = "HF_TOKEN_REQUIRED"
                    continue
                }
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

                val payloadOk = if (expectsGguf) {
                    hasValidGgufMagic(partFile)
                } else {
                    partFile.length() > 4096L && !looksLikeHtmlError(partFile)
                }
                if (!payloadOk) {
                    partFile.delete()
                    lastError = if (expectsGguf) "Mirror returned non-GGUF payload" else "Mirror returned invalid LiteRT-LM payload"
                    continue
                }
                val expectedSha = CURATED_PRESETS.firstOrNull {
                    it.fileName == safeName || it.mmprojFileName == safeName
                }?.expectedSha256
                if (!expectedSha.isNullOrBlank()) {
                    val actualSha = computeFileSha256(partFile)
                    if (!verifyOptionalSha256(actualSha, expectedSha)) {
                        partFile.delete()
                        lastError = "SHA-256 verification failed"
                        continue
                    }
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

        return if (lastError == "HF_TOKEN_REQUIRED") {
            null to "HF_TOKEN_REQUIRED"
        } else {
            null to "Download failed: $lastError"
        }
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

    private fun looksLikeHtmlError(file: File): Boolean {
        return try {
            if (!file.exists() || file.length() < 16L) return true
            val buf = ByteArray(64)
            val n = FileInputStream(file).use { it.read(buf) }
            if (n <= 0) return true
            val head = String(buf, 0, n, Charsets.UTF_8).trimStart().lowercase()
            head.startsWith("<!doctype") || head.startsWith("<html") || head.startsWith("{\"error")
        } catch (_: Exception) {
            true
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
        const val KEY_IDLE_AUTO_UNLOAD_MINUTES = "ai_agent_idle_auto_unload_min"

        fun recommendModelTierForSpecs(
            estimatedModelRamMb: Int,
            deviceRamMb: Int,
            freeStorageMb: Long
        ): ModelTierBadge {
            val tightRam = deviceRamMb > 0 && estimatedModelRamMb > (deviceRamMb * 0.42f)
            val lowDisk = freeStorageMb in 1L..2400L
            return when {
                estimatedModelRamMb <= 850 || lowDisk -> ModelTierBadge.TINY
                tightRam || estimatedModelRamMb <= 2100 -> ModelTierBadge.BALANCED
                else -> ModelTierBadge.QUALITY
            }
        }

        fun buildRangeRequestHeader(existingBytes: Long): Pair<String, String>? {
            if (existingBytes <= 0L) return null
            return "Range" to "bytes=$existingBytes-"
        }

        fun verifyOptionalSha256(actualHex: String?, expectedHex: String?): Boolean {
            val exp = expectedHex?.trim()?.lowercase().orEmpty()
            if (exp.isEmpty()) return true
            val act = actualHex?.trim()?.lowercase().orEmpty()
            return act.length == 64 && act == exp
        }

        fun computeFileSha256(file: File): String? {
            if (!file.exists() || !file.isFile) return null
            return try {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                FileInputStream(file).use { fis ->
                    while (true) {
                        val r = fis.read(buf)
                        if (r <= 0) break
                        md.update(buf, 0, r)
                    }
                }
                md.digest().joinToString("") { b -> String.format(java.util.Locale.ROOT, "%02x", b.toInt() and 0xFF) }
            } catch (_: Exception) {
                null
            }
        }

        fun shouldAutoUnload(lastInteractionMs: Long, nowMs: Long, idleMinutes: Int): Boolean {
            if (idleMinutes <= 0 || lastInteractionMs <= 0L) return false
            return (nowMs - lastInteractionMs) >= idleMinutes * 60_000L
        }

        /**
         * Zero-bloat v5.4 role-based 6-slot lineup (no redundant/legacy models):
         * Slot 1: Action Router — FunctionGemma 270M (.litertlm, gated HF token)
         * Slot 2: RAG Embedder — EmbeddingGemma 2 Text 270M & Text+Vision 440M (MediaPipe UniversalEmbedder)
         * Slot 3: 1GB Compact — Qwen3.5-0.8B (Q4_K_M.gguf + pinned mmproj-F16.gguf)
         * Slot 4: Fast Reasoning — Liquid LFM3-1.7B (.litertlm, LiteRT-LM 0.19.1 + LFM3 guards)
         * Slot 5: All-in-One — Gemma 4 E2B (.litertlm, Text + Vision + CPU Audio + Thinking + Tools)
         * Slot 6: Flagship — Qwen3.5-4B (GGUF) & Gemma 4 E4B (.litertlm, 12 GB+ RAM Only)
         */
        val CURATED_PRESETS: List<ModelPreset> = listOf(
            ModelPreset(
                id = "gemma_4_e2b_litert",
                title = "Gemma 4 E2B (All-in-One)",
                fileName = "gemma-4-E2B-it.litertlm",
                sizeLabel = "2.58 GB",
                estimatedRamMb = 2850,
                contextWindow = 4096,
                capabilities = "Text · Vision · Native CPU Audio · Thinking · Tools",
                mirrorUrls = listOf(
                    "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
                    "https://hf-mirror.com/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
                ),
                supportsVision = true,
                roleTag = "All-in-One",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                supportsAudio = true,
                supportsTools = true
            ),
            ModelPreset(
                id = "qwen3_5_0_8b_q4_k_m_asm",
                title = "Qwen3.5-0.8B (Q4_K_M + Vision)",
                fileName = "Qwen3.5-0.8B-Q4_K_M.gguf",
                sizeLabel = "560 MB",
                estimatedRamMb = 760,
                contextWindow = 2048,
                capabilities = "Apache 2.0 · Text · Vision (mmproj-F16) · Thinking · Tools · DeltaNet",
                mirrorUrls = listOf(
                    "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
                    "https://hf-mirror.com/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf"
                ),
                mmprojFileName = "mmproj-F16.gguf",
                mmprojSizeLabel = "175 MB",
                mmprojMirrorUrls = listOf(
                    "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-F16.gguf",
                    "https://hf-mirror.com/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-F16.gguf"
                ),
                supportsVision = true,
                roleTag = "1GB Compact",
                engineRoute = EngineRoute.LLAMACPP_GGUF,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                supportsTools = true,
                isDeltaNet = true
            ),
            ModelPreset(
                id = "lfm3_1_7b_litert",
                title = "Liquid LFM3-1.7B (LiteRT)",
                fileName = "LFM3-1.7B_mixed_int4_ekv2048.litertlm",
                sizeLabel = "1.44 GB",
                estimatedRamMb = 1620,
                contextWindow = 2048,
                capabilities = "Native <think> ON · XML Tools · Hybrid Conv + Attn",
                mirrorUrls = listOf(
                    "https://huggingface.co/litert-community/LFM3-1.7B-LiteRT/resolve/main/LFM3-1.7B_mixed_int4_ekv2048.litertlm",
                    "https://hf-mirror.com/litert-community/LFM3-1.7B-LiteRT/resolve/main/LFM3-1.7B_mixed_int4_ekv2048.litertlm"
                ),
                roleTag = "Fast Reasoning",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                supportsTools = true,
                isLfm3 = true
            ),
            ModelPreset(
                id = "functiongemma_270m_litert",
                title = "FunctionGemma 270M (Mobile Actions)",
                fileName = "functiongemma-mobile-actions_q8_ekv1024.litertlm",
                sizeLabel = "289 MB",
                estimatedRamMb = 360,
                contextWindow = 1024,
                capabilities = "Instant Device-Action & Orb Intent Parser · Micro-Slot",
                mirrorUrls = listOf(
                    "https://huggingface.co/litert-community/functiongemma-270m-it/resolve/main/functiongemma-mobile-actions_q8_ekv1024.litertlm",
                    "https://hf-mirror.com/litert-community/functiongemma-270m-it/resolve/main/functiongemma-mobile-actions_q8_ekv1024.litertlm"
                ),
                roleTag = "Action Router",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                supportsTools = true,
                requiresHfToken = true,
                isMicroSlot = true
            ),
            ModelPreset(
                id = "embeddinggemma_2_text_270m",
                title = "EmbeddingGemma 2 Text 270M",
                fileName = "embeddinggemma-2-text-270m.litertlm",
                sizeLabel = "165 MB",
                estimatedRamMb = 240,
                contextWindow = 2048,
                capabilities = "MediaPipe UniversalEmbedder · L2 Cosine Local Text RAG",
                mirrorUrls = listOf(
                    "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/main/embeddinggemma-2-text-270m.litertlm",
                    "https://hf-mirror.com/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/main/embeddinggemma-2-text-270m.litertlm"
                ),
                roleTag = "RAG Embedder",
                engineRoute = EngineRoute.MEDIAPIPE_EMBEDDER,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                isMicroSlot = true
            ),
            ModelPreset(
                id = "embeddinggemma_2_text_vision_440m",
                title = "EmbeddingGemma 2 Text+Vision 440M",
                fileName = "embeddinggemma-2-text-vision-440m.litertlm",
                sizeLabel = "388 MB",
                estimatedRamMb = 480,
                contextWindow = 2048,
                capabilities = "MediaPipe UniversalEmbedder · Multimodal Text + Smart Screenshot RAG",
                mirrorUrls = listOf(
                    "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm/resolve/main/embeddinggemma-2-text-vision-440m.litertlm",
                    "https://hf-mirror.com/litert-community/embeddinggemma-2-text-vision-440m-litert-lm/resolve/main/embeddinggemma-2-text-vision-440m.litertlm"
                ),
                supportsVision = true,
                roleTag = "RAG Embedder",
                engineRoute = EngineRoute.MEDIAPIPE_EMBEDDER,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                isMicroSlot = true
            ),
            ModelPreset(
                id = "qwen3_5_4b_q4_k_m_asm",
                title = "Qwen3.5-4B (Q4_K_M · Math/Code)",
                fileName = "Qwen3.5-4B-Q4_K_M.gguf",
                sizeLabel = "2.70 GB",
                estimatedRamMb = 3150,
                contextWindow = 4096,
                capabilities = "Top Math, Coding & Deep Reasoning · Thinking · DeltaNet",
                mirrorUrls = listOf(
                    "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
                    "https://hf-mirror.com/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf"
                ),
                roleTag = "Flagship",
                engineRoute = EngineRoute.LLAMACPP_GGUF,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                supportsTools = true,
                isDeltaNet = true
            ),
            ModelPreset(
                id = "gemma_4_e4b_litert",
                title = "Gemma 4 E4B (Flagship All-in-One)",
                fileName = "gemma-4-E4B-it.litertlm",
                sizeLabel = "3.70 GB",
                estimatedRamMb = 4350,
                contextWindow = 4096,
                capabilities = "Flagship Text · Vision · Native CPU Audio · Thinking · Tools",
                mirrorUrls = listOf(
                    "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
                    "https://hf-mirror.com/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm"
                ),
                supportsVision = true,
                roleTag = "Flagship",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                supportsAudio = true,
                supportsTools = true,
                ramTag = "12 GB+ RAM Only"
            ),
            // --- v7.3 Late-2026 Catalog (verified HF repo pages; paste direct .gguf/.litertlm URL to download) ---
            ModelPreset(
                id = "mnn_pocket_0_3b_litert",
                title = "MNN-Pocket-0.3B (NPU Pocket)",
                fileName = "MNN-Pocket-0.3B.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 620,
                contextWindow = 2048,
                capabilities = "Ultra-Fast Pocket · Snapdragon NPU / GPU",
                mirrorUrls = emptyList(),
                roleTag = "NPU Pocket",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                isMicroSlot = true,
                ramTag = "4 GB+ RAM",
                hfPageUrl = "https://huggingface.co/litert-community/MNN-Pocket-0.3B",
                chipTag = ChipTargetTag.QUALCOMM_NPU.id
            ),
            ModelPreset(
                id = "qwen3_5_0_8b_litert",
                title = "Qwen3.5-0.8B (.litertlm)",
                fileName = "Qwen3.5-0.8B.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 1050,
                contextWindow = 4096,
                capabilities = "Native LiteRT GPU/NPU Alternative to GGUF · Thinking",
                mirrorUrls = emptyList(),
                roleTag = "Compact",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                supportsTools = true,
                ramTag = "6 GB+ RAM",
                hfPageUrl = "https://huggingface.co/litert-community",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "lfm3_vl_2b_litert",
                title = "LFM3-VL-2B (Compact Vision)",
                fileName = "LFM3-VL-2B.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 1850,
                contextWindow = 4096,
                capabilities = "Text · Vision · Hybrid Thinking",
                mirrorUrls = emptyList(),
                supportsVision = true,
                roleTag = "Vision",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                isLfm3 = true,
                ramTag = "6 GB+ RAM",
                hfPageUrl = "https://huggingface.co/litert-community/LFM3-VL-2B-LiteRT",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "minicpm5_2b_litert",
                title = "MiniCPM5-2B (Edge Code/VL)",
                fileName = "MiniCPM5-2B.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 1950,
                contextWindow = 8192,
                capabilities = "Code · Tools · Long Context · Thinking",
                mirrorUrls = emptyList(),
                supportsVision = true,
                supportsTools = true,
                roleTag = "Code & Tools",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                ramTag = "6 GB+ RAM",
                hfPageUrl = "https://huggingface.co/litert-community/MiniCPM5-2B",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "embeddinggemma_2_740m",
                title = "EmbeddingGemma 2 740M (Omni RAG)",
                fileName = "embeddinggemma-2-740m.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 920,
                contextWindow = 8192,
                capabilities = "Text · Image · Audio · Video 768-dim Embeddings",
                mirrorUrls = emptyList(),
                supportsVision = true,
                supportsAudio = true,
                roleTag = "RAG Embedder",
                engineRoute = EngineRoute.MEDIAPIPE_EMBEDDER,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                ramTag = "6 GB+ RAM",
                hfPageUrl = "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "qwen3_asr_slot",
                title = "Qwen3-ASR (Offline Voice STT)",
                fileName = "qwen3-asr.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 950,
                contextWindow = 2048,
                capabilities = "Offline Neural Speech-to-Text · Voice Loop Slot",
                mirrorUrls = emptyList(),
                supportsAudio = true,
                roleTag = "Voice ASR",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                ramTag = "6 GB+ RAM",
                hfPageUrl = "https://huggingface.co/Qwen",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "kokoro_qwen3_tts_slot",
                title = "Kokoro / Qwen3-TTS (Offline Voice)",
                fileName = "kokoro-tts.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 650,
                contextWindow = 1024,
                capabilities = "Offline Neural Text-to-Speech · Voice Loop Slot",
                mirrorUrls = emptyList(),
                supportsAudio = true,
                roleTag = "Voice TTS",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_1GB_COMPACT,
                isMicroSlot = true,
                ramTag = "4 GB+ RAM",
                hfPageUrl = "https://huggingface.co/hexgrad",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "medgemma_2_e4b_litert",
                title = "MedGemma 2 E4B (Specialist)",
                fileName = "medgemma-2-e4b.litertlm",
                sizeLabel = "Open Card",
                estimatedRamMb = 4400,
                contextWindow = 4096,
                capabilities = "Health Domain Multimodal · Requires LiteRT-LM 0.20+",
                mirrorUrls = emptyList(),
                supportsVision = true,
                roleTag = "Specialist",
                engineRoute = EngineRoute.LITERT_CHAT,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                ramTag = "12 GB+ RAM Only",
                hfPageUrl = "https://huggingface.co/litert-community",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "qwen3_5_9b_gguf",
                title = "Qwen3.5-9B (Flagship GGUF)",
                fileName = "Qwen3.5-9B-Q4_K_M.gguf",
                sizeLabel = "Open Card",
                estimatedRamMb = 6400,
                contextWindow = 8192,
                capabilities = "Deep Reasoning · Coding · Thinking",
                mirrorUrls = emptyList(),
                supportsTools = true,
                roleTag = "Flagship",
                engineRoute = EngineRoute.LLAMACPP_GGUF,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                isDeltaNet = true,
                ramTag = "16 GB RAM Only",
                hfPageUrl = "https://huggingface.co/unsloth",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "ministral_3_8b_gguf",
                title = "Ministral 3 (8B Flagship)",
                fileName = "Ministral-3-8B-Q4_K_M.gguf",
                sizeLabel = "Open Card",
                estimatedRamMb = 5800,
                contextWindow = 8192,
                capabilities = "Fast Instruction · Tool Calling · Multilingual",
                mirrorUrls = emptyList(),
                supportsTools = true,
                roleTag = "Flagship",
                engineRoute = EngineRoute.LLAMACPP_GGUF,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                ramTag = "12–16 GB RAM",
                hfPageUrl = "https://huggingface.co/mistralai",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "granite_4_2_8b_gguf",
                title = "Granite 4.2 8B (Tool Calling)",
                fileName = "Granite-4.2-8B-Q4_K_M.gguf",
                sizeLabel = "Open Card",
                estimatedRamMb = 5600,
                contextWindow = 8192,
                capabilities = "Enterprise Tool Calling · Structured JSON",
                mirrorUrls = emptyList(),
                supportsTools = true,
                roleTag = "Tools",
                engineRoute = EngineRoute.LLAMACPP_GGUF,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                ramTag = "12–16 GB RAM",
                hfPageUrl = "https://huggingface.co/ibm-granite",
                chipTag = ChipTargetTag.GENERIC.id
            ),
            ModelPreset(
                id = "tiny_aya_multilingual",
                title = "Tiny Aya (Multilingual / Indic)",
                fileName = "tiny-aya-multilingual.gguf",
                sizeLabel = "Open Card",
                estimatedRamMb = 2900,
                contextWindow = 4096,
                capabilities = "Multilingual · Indic Languages · Compact",
                mirrorUrls = emptyList(),
                roleTag = "Multilingual",
                engineRoute = EngineRoute.LLAMACPP_GGUF,
                workspaceTier = ModelProfileRegistry.WORKSPACE_3GB_STANDARD,
                ramTag = "8 GB+ RAM",
                hfPageUrl = "https://huggingface.co/CohereForAI",
                chipTag = ChipTargetTag.GENERIC.id
            )
        )

        fun inspectModelFile(file: File): ModelMetadataReport {
            val isVerified = CURATED_PRESETS.any {
                it.fileName.equals(file.name, ignoreCase = true) && it.mirrorUrls.isNotEmpty()
            }
            return ModelMetadataInspector.inspectFile(file, isVerifiedCatalog = isVerified)
        }

        fun checkDifferentialUpdateAvailable(@Suppress("UNUSED_PARAMETER") file: File): Boolean = false

        val CURATED_CATALOG: List<CatalogModel> = CURATED_PRESETS.map { p ->
            CatalogModel(
                id = p.id,
                displayName = p.title,
                fileName = p.fileName,
                sizeLabel = p.sizeLabel,
                ramHint = "${p.roleTag} · ~${p.estimatedRamMb} MB RAM · ${p.capabilities}",
                downloadUrl = p.mirrorUrls.firstOrNull().orEmpty()
            )
        }

        fun formatSize(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
