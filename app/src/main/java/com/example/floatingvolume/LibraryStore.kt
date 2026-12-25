package com.example.floatingvolume

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class LibraryCategory(val id: String, val label: String) {
    DOCS("docs", "Docs"),
    IMAGES("images", "Images"),
    VIDEO("video", "Video"),
    AUDIO("audio", "Audio"),
    AI_GEN("ai_gen", "AI Gen");

    companion object {
        fun fromId(raw: String?): LibraryCategory = values().firstOrNull { it.id == raw } ?: DOCS
    }
}

enum class LibrarySortMode(val id: String, val label: String) {
    NEWEST("newest", "Newest"),
    LARGEST("largest", "Largest"),
    NAME("name", "Name"),
    TYPE("type", "Type");

    companion object {
        fun fromId(raw: String?): LibrarySortMode = values().firstOrNull { it.id == raw } ?: NEWEST
    }
}

data class LibraryEntry(
    val id: String,
    val canonicalPathOrUri: String,
    val title: String,
    val category: LibraryCategory,
    val sourceModule: String,
    val mimeType: String,
    val sizeBytes: Long,
    val createdAtMs: Long,
    val tags: List<String> = emptyList(),
    val isFavorite: Boolean = false,
    val isPrivate: Boolean = false,
    val ragIndexed: Boolean = false,
    val ragChunkCount: Int = 0,
    val sha256: String? = null,
    val durationMs: Long = 0L
) {
    fun toJson(): JSONObject {
        val tagArr = JSONArray()
        tags.forEach { tagArr.put(it) }
        return JSONObject()
            .put("id", id)
            .put("canonicalPathOrUri", canonicalPathOrUri)
            .put("title", title)
            .put("category", category.id)
            .put("sourceModule", sourceModule)
            .put("mimeType", mimeType)
            .put("sizeBytes", sizeBytes)
            .put("createdAtMs", createdAtMs)
            .put("tags", tagArr)
            .put("isFavorite", isFavorite)
            .put("isPrivate", isPrivate)
            .put("ragIndexed", ragIndexed)
            .put("ragChunkCount", ragChunkCount)
            .put("sha256", sha256 ?: "")
            .put("durationMs", durationMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): LibraryEntry? {
            val path = obj.optString("canonicalPathOrUri", "").trim()
            if (path.isEmpty()) return null
            val tagArr = obj.optJSONArray("tags")
            val tags = mutableListOf<String>()
            if (tagArr != null) {
                for (i in 0 until tagArr.length()) {
                    val t = tagArr.optString(i, "").trim().lowercase(Locale.US)
                    if (t.isNotEmpty() && !tags.contains(t)) tags.add(t)
                }
            }
            val sha = obj.optString("sha256", "").trim().ifEmpty { null }
            return LibraryEntry(
                id = obj.optString("id", path.hashCode().toString()),
                canonicalPathOrUri = path,
                title = obj.optString("title", path.substringAfterLast('/')),
                category = LibraryCategory.fromId(obj.optString("category", LibraryCategory.DOCS.id)),
                sourceModule = obj.optString("sourceModule", "import"),
                mimeType = obj.optString("mimeType", "application/octet-stream"),
                sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                createdAtMs = obj.optLong("createdAtMs", 0L),
                tags = tags,
                isFavorite = obj.optBoolean("isFavorite", false),
                isPrivate = obj.optBoolean("isPrivate", false),
                ragIndexed = obj.optBoolean("ragIndexed", false),
                ragChunkCount = obj.optInt("ragChunkCount", 0).coerceAtLeast(0),
                sha256 = sha,
                durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L)
            )
        }
    }
}

class LibraryStore(
    private val loadJson: () -> String,
    private val saveJson: (String) -> Unit,
    private val isDuressActive: () -> Boolean = { false },
    private val fileExistsCheck: (String) -> Boolean = { path ->
        path.startsWith("content://") || File(path).exists()
    }
) {
    private val entriesByPath = linkedMapOf<String, LibraryEntry>()
    private var loaded = false

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val raw = runCatching { loadJson() }.getOrDefault("")
        if (raw.isBlank()) return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val entry = LibraryEntry.fromJson(obj) ?: continue
                entriesByPath[normalizeKey(entry.canonicalPathOrUri)] = entry
            }
        }.onFailure {
            entriesByPath.clear()
        }
    }

    @Synchronized
    private fun persistLocked() {
        val arr = JSONArray()
        entriesByPath.values.forEach { arr.put(it.toJson()) }
        saveJson(arr.toString())
    }

    @Synchronized
    fun registerOrUpdate(entry: LibraryEntry): Boolean {
        if (isDuressActive()) return false // Strictly block indexing real files in duress sessions
        ensureLoaded()
        val key = normalizeKey(entry.canonicalPathOrUri)
        if (key.isEmpty()) return false
        val existing = entriesByPath[key]
        val merged = if (existing != null) {
            entry.copy(
                id = existing.id,
                isFavorite = existing.isFavorite || entry.isFavorite,
                isPrivate = existing.isPrivate || entry.isPrivate,
                tags = (existing.tags + entry.tags).map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.distinct(),
                ragIndexed = entry.ragIndexed || existing.ragIndexed,
                ragChunkCount = maxOf(entry.ragChunkCount, existing.ragChunkCount)
            )
        } else {
            entry.copy(
                canonicalPathOrUri = key,
                tags = entry.tags.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.distinct()
            )
        }
        entriesByPath[key] = merged
        persistLocked()
        return true
    }

    @Synchronized
    fun query(
        category: LibraryCategory? = null,
        searchQuery: String = "",
        tagFilter: String? = null,
        favoritesOnly: Boolean = false,
        includePrivate: Boolean = false,
        privateOnly: Boolean = false,
        sortMode: LibrarySortMode = LibrarySortMode.NEWEST
    ): List<LibraryEntry> {
        if (isDuressActive()) return emptyList() // Strict duress empty decoy
        ensureLoaded()
        val q = searchQuery.trim().lowercase(Locale.US)
        val tag = tagFilter?.trim()?.lowercase(Locale.US).orEmpty()

        val filtered = entriesByPath.values.filter { entry ->
            if (privateOnly && !entry.isPrivate) return@filter false
            if (!privateOnly && !includePrivate && entry.isPrivate) return@filter false
            if (category != null && entry.category != category) return@filter false
            if (favoritesOnly && !entry.isFavorite) return@filter false
            if (tag.isNotEmpty() && !entry.tags.contains(tag)) return@filter false
            if (q.isNotEmpty()) {
                val haystack = "${entry.title} ${entry.sourceModule} ${entry.tags.joinToString(" ")}".lowercase(Locale.US)
                if (!haystack.contains(q)) return@filter false
            }
            true
        }

        return when (sortMode) {
            LibrarySortMode.NEWEST -> filtered.sortedByDescending { it.createdAtMs }
            LibrarySortMode.LARGEST -> filtered.sortedByDescending { it.sizeBytes }
            LibrarySortMode.NAME -> filtered.sortedBy { it.title.lowercase(Locale.US) }
            LibrarySortMode.TYPE -> filtered.sortedWith(compareBy({ it.category.id }, { it.title.lowercase(Locale.US) }))
        }
    }

    @Synchronized
    fun allTags(includePrivate: Boolean = false): List<String> {
        if (isDuressActive()) return emptyList()
        ensureLoaded()
        return entriesByPath.values
            .filter { includePrivate || !it.isPrivate }
            .flatMap { it.tags }
            .distinct()
            .sorted()
    }

    @Synchronized
    fun setFavorite(canonicalPathOrUri: String, favorite: Boolean): Boolean {
        if (isDuressActive()) return false
        ensureLoaded()
        val key = normalizeKey(canonicalPathOrUri)
        val existing = entriesByPath[key] ?: return false
        entriesByPath[key] = existing.copy(isFavorite = favorite)
        persistLocked()
        return true
    }

    @Synchronized
    fun setPrivate(canonicalPathOrUri: String, isPrivate: Boolean): Boolean {
        if (isDuressActive()) return false
        ensureLoaded()
        val key = normalizeKey(canonicalPathOrUri)
        val existing = entriesByPath[key] ?: return false
        entriesByPath[key] = existing.copy(isPrivate = isPrivate)
        persistLocked()
        return true
    }

    @Synchronized
    fun rename(canonicalPathOrUri: String, newTitle: String): Boolean {
        if (isDuressActive()) return false
        ensureLoaded()
        val clean = newTitle.trim()
        if (clean.isEmpty()) return false
        val key = normalizeKey(canonicalPathOrUri)
        val existing = entriesByPath[key] ?: return false
        entriesByPath[key] = existing.copy(title = clean.take(120))
        persistLocked()
        return true
    }

    @Synchronized
    fun setTags(canonicalPathOrUri: String, newTags: List<String>): Boolean {
        if (isDuressActive()) return false
        ensureLoaded()
        val key = normalizeKey(canonicalPathOrUri)
        val existing = entriesByPath[key] ?: return false
        entriesByPath[key] = existing.copy(
            tags = newTags.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.distinct().take(12)
        )
        persistLocked()
        return true
    }

    @Synchronized
    fun syncRagStatus(canonicalPathOrUri: String, indexed: Boolean, chunkCount: Int): Boolean {
        if (isDuressActive()) return false
        ensureLoaded()
        val key = normalizeKey(canonicalPathOrUri)
        val existing = entriesByPath[key] ?: return false
        entriesByPath[key] = existing.copy(
            ragIndexed = indexed,
            ragChunkCount = if (indexed) chunkCount.coerceAtLeast(0) else 0
        )
        persistLocked()
        return true
    }

    @Synchronized
    fun remove(canonicalPathOrUri: String): Boolean {
        if (isDuressActive()) return false
        ensureLoaded()
        val removed = entriesByPath.remove(normalizeKey(canonicalPathOrUri)) != null
        if (removed) persistLocked()
        return removed
    }

    @Synchronized
    fun pruneMissingFiles(): Int {
        if (isDuressActive()) return 0
        ensureLoaded()
        val toRemove = entriesByPath.keys.filter { !fileExistsCheck(it) }
        toRemove.forEach { entriesByPath.remove(it) }
        if (toRemove.isNotEmpty()) persistLocked()
        return toRemove.size
    }

    @Synchronized
    fun totalBytes(): Long {
        if (isDuressActive()) return 0L
        ensureLoaded()
        return entriesByPath.values.sumOf { it.sizeBytes }
    }

    @Synchronized
    fun countByCategory(): Map<LibraryCategory, Int> {
        if (isDuressActive()) return emptyMap()
        ensureLoaded()
        return LibraryCategory.values().associateWith { cat ->
            entriesByPath.values.count { it.category == cat && !it.isPrivate }
        }
    }

    private fun normalizeKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("content://")) {
            trimmed
        } else {
            runCatching { File(trimmed).canonicalPath }.getOrDefault(trimmed)
        }
    }

    companion object {
        const val PREF_LIBRARY_INDEX_JSON = "ferrite_v73_library_index_json"
    }
}
