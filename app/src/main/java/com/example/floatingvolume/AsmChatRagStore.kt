package com.example.floatingvolume

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.floatingvolume.data.engine.EmbeddingGemmaEngineImpl
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.math.ln

data class AsmChatSession(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val messageCount: Int
)

data class AsmChatMessageRecord(
    val id: String,
    val sessionId: String,
    val role: String,
    val content: String,
    val thinking: String? = null,
    val attachmentLabel: String? = null,
    val ragSources: List<String> = emptyList(),
    val modelLabel: String? = null,
    val tokensPerSec: Float = 0f,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class AsmRagDocument(
    val id: String,
    val title: String,
    val chunkCount: Int,
    val charCount: Int,
    val createdAtMs: Long,
    val enabled: Boolean = true,
    val docType: String = "text"
)

data class AsmRagIngestResult(
    val document: AsmRagDocument,
    val isDuplicate: Boolean
)

data class AsmRagHit(
    val docTitle: String,
    val chunkText: String,
    val score: Double,
    val usedVector: Boolean = false
)

/**
 * Native SQLite store (zero Room/KSP overhead) persisting multi-session chat history
 * (shared between Chat tab and Floating Agent Orb) and offline RAG documents indexed
 * with EmbeddingGemma 2 UniversalEmbedder L2-normalized vectors + BM25 lexical fallback.
 */
class AsmChatRagStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.setForeignKeyConstraintsEnabled(true) }
        runCatching { db.enableWriteAheadLogging() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS chat_sessions (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS chat_messages (
                id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                thinking TEXT,
                attachment_label TEXT,
                rag_sources TEXT,
                model_label TEXT,
                tps REAL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_session ON chat_messages(session_id, created_at)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS rag_documents (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                chunk_count INTEGER NOT NULL,
                char_count INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                doc_type TEXT NOT NULL DEFAULT 'text',
                content_sha256 TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_rag_doc_sha256 ON rag_documents(content_sha256)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS rag_chunks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                doc_id TEXT NOT NULL,
                doc_title TEXT NOT NULL,
                chunk_index INTEGER NOT NULL,
                body TEXT NOT NULL,
                embedding_blob BLOB
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_rag_doc ON rag_chunks(doc_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
        if (oldVersion < 2) {
            runCatching { db.execSQL("ALTER TABLE rag_documents ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1") }
            runCatching { db.execSQL("ALTER TABLE rag_documents ADD COLUMN doc_type TEXT NOT NULL DEFAULT 'text'") }
            runCatching { db.execSQL("ALTER TABLE rag_chunks ADD COLUMN embedding_blob BLOB") }
        }
        if (oldVersion < 3) {
            runCatching { db.execSQL("ALTER TABLE rag_documents ADD COLUMN content_sha256 TEXT") }
            runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_rag_doc_sha256 ON rag_documents(content_sha256)") }
        }
    }

    fun ensureDefaultSession(): AsmChatSession {
        val existing = listSessions()
        if (existing.isNotEmpty()) return existing.first()
        return createSession("New Offline Chat")
    }

    fun getSessionById(sessionId: String): AsmChatSession? {
        return listSessions().firstOrNull { it.id == sessionId }
    }

    fun createSession(title: String = "New Offline Chat"): AsmChatSession {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val cleanTitle = title.trim().ifEmpty { "New Offline Chat" }.take(64)
        writableDatabase.insert(
            "chat_sessions",
            null,
            ContentValues().apply {
                put("id", id)
                put("title", cleanTitle)
                put("created_at", now)
                put("updated_at", now)
            }
        )
        return AsmChatSession(id, cleanTitle, now, now, 0)
    }

    fun listSessions(): List<AsmChatSession> {
        val out = mutableListOf<AsmChatSession>()
        val sql = """
            SELECT s.id, s.title, s.created_at, s.updated_at,
                   (SELECT COUNT(*) FROM chat_messages m WHERE m.session_id = s.id) AS msg_cnt
            FROM chat_sessions s
            ORDER BY s.updated_at DESC
        """.trimIndent()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AsmChatSession(
                        id = c.getString(0),
                        title = c.getString(1),
                        createdAtMs = c.getLong(2),
                        updatedAtMs = c.getLong(3),
                        messageCount = c.getInt(4)
                    )
                )
            }
        }
        return out
    }

    fun deleteSession(sessionId: String) {
        val db = writableDatabase
        db.delete("chat_messages", "session_id = ?", arrayOf(sessionId))
        db.delete("chat_sessions", "id = ?", arrayOf(sessionId))
    }

    fun deleteMessagesFrom(sessionId: String, createdAtInclusiveMs: Long) {
        writableDatabase.delete(
            "chat_messages",
            "session_id = ? AND created_at >= ?",
            arrayOf(sessionId, createdAtInclusiveMs.toString())
        )
    }

    fun renameSessionIfDefault(sessionId: String, firstPrompt: String) {
        val snippet = firstPrompt.trim().replace("\\s+".toRegex(), " ").take(42)
        if (snippet.isEmpty()) return
        val db = writableDatabase
        db.update(
            "chat_sessions",
            ContentValues().apply {
                put("title", snippet)
                put("updated_at", System.currentTimeMillis())
            },
            "id = ? AND (title = ? OR title = ? OR title = ?)",
            arrayOf(sessionId, "New Offline Chat", "Offline Chat", "Floating Orb Chat")
        )
    }

    fun saveMessage(msg: AsmChatMessageRecord) {
        val db = writableDatabase
        db.insertWithOnConflict(
            "chat_messages",
            null,
            ContentValues().apply {
                put("id", msg.id)
                put("session_id", msg.sessionId)
                put("role", msg.role)
                put("content", msg.content)
                put("thinking", msg.thinking)
                put("attachment_label", msg.attachmentLabel)
                put("rag_sources", msg.ragSources.joinToString("|"))
                put("model_label", msg.modelLabel)
                put("tps", msg.tokensPerSec)
                put("created_at", msg.createdAtMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        db.update(
            "chat_sessions",
            ContentValues().apply { put("updated_at", msg.createdAtMs) },
            "id = ?",
            arrayOf(msg.sessionId)
        )
    }

    fun appendMessage(sessionId: String, role: String, content: String, modelLabel: String? = null) {
        saveMessage(
            AsmChatMessageRecord(
                id = UUID.randomUUID().toString(),
                sessionId = sessionId,
                role = role,
                content = content,
                modelLabel = modelLabel
            )
        )
    }

    fun getMessages(sessionId: String): List<AsmChatMessageRecord> {
        val out = mutableListOf<AsmChatMessageRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, session_id, role, content, thinking, attachment_label, rag_sources, model_label, tps, created_at
            FROM chat_messages
            WHERE session_id = ?
            ORDER BY created_at ASC
            """.trimIndent(),
            arrayOf(sessionId)
        ).use { c ->
            while (c.moveToNext()) {
                val sourcesRaw = c.getString(6).orEmpty()
                val sources = if (sourcesRaw.isBlank()) emptyList() else sourcesRaw.split("|").filter { it.isNotBlank() }
                out.add(
                    AsmChatMessageRecord(
                        id = c.getString(0),
                        sessionId = c.getString(1),
                        role = c.getString(2),
                        content = c.getString(3),
                        thinking = c.getString(4)?.takeIf { it.isNotBlank() },
                        attachmentLabel = c.getString(5)?.takeIf { it.isNotBlank() },
                        ragSources = sources,
                        modelLabel = c.getString(7)?.takeIf { it.isNotBlank() },
                        tokensPerSec = c.getFloat(8),
                        createdAtMs = c.getLong(9)
                    )
                )
            }
        }
        return out
    }

    fun hasEnabledRagDocuments(): Boolean {
        return readableDatabase.rawQuery(
            "SELECT 1 FROM rag_documents WHERE enabled = 1 LIMIT 1",
            null
        ).use { c -> c.moveToFirst() }
    }

    fun ingestTextDocument(
        title: String,
        fullText: String,
        embedFn: ((String) -> FloatArray?)? = null
    ): AsmRagDocument = ingestTextDocumentWithStatus(title, fullText, embedFn).document

    fun ingestTextDocumentWithStatus(
        title: String,
        fullText: String,
        embedFn: ((String) -> FloatArray?)? = null
    ): AsmRagIngestResult {
        val cleanTitle = title.trim().ifEmpty { "note.txt" }.take(80)
        val normalized = fullText.replace("\r\n".toRegex(), "\n").trim()
        val digest = computeSha256Text("text:" + normalized.replace("\\s+".toRegex(), " "))
        val now = System.currentTimeMillis()
        val db = writableDatabase

        findDocumentBySha256(db, digest)?.let { existing ->
            db.update(
                "rag_documents",
                ContentValues().apply {
                    put("created_at", now)
                    put("enabled", 1)
                },
                "id = ?",
                arrayOf(existing.id)
            )
            return AsmRagIngestResult(existing.copy(createdAtMs = now, enabled = true), isDuplicate = true)
        }

        val chunks = splitIntoChunks(normalized, chunkChars = 520, overlapChars = 80)
        // Compute embeddings BEFORE opening the SQLite write transaction so WAL readers never stall
        val chunkEmbeddings = chunks.map { chunk -> embedFn?.invoke(chunk) }
        val docId = UUID.randomUUID().toString()
        db.beginTransaction()
        try {
            db.insert(
                "rag_documents",
                null,
                ContentValues().apply {
                    put("id", docId)
                    put("title", cleanTitle)
                    put("chunk_count", chunks.size)
                    put("char_count", normalized.length)
                    put("created_at", now)
                    put("enabled", 1)
                    put("doc_type", "text")
                    put("content_sha256", digest)
                }
            )
            chunks.forEachIndexed { idx, chunk ->
                val vec = chunkEmbeddings[idx]
                db.insert(
                    "rag_chunks",
                    null,
                    ContentValues().apply {
                        put("doc_id", docId)
                        put("doc_title", cleanTitle)
                        put("chunk_index", idx)
                        put("body", chunk)
                        if (vec != null && vec.isNotEmpty()) {
                            put("embedding_blob", encodeFloatArray(vec))
                        }
                    }
                )
            }
            pruneOldestDocumentsLocked(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return AsmRagIngestResult(
            AsmRagDocument(docId, cleanTitle, chunks.size, normalized.length, now, true, "text"),
            isDuplicate = false
        )
    }

    fun ingestImageDocument(
        title: String,
        captionOrOcr: String,
        imageEmbedding: FloatArray?,
        imageFile: File? = null
    ): AsmRagDocument = ingestImageDocumentWithStatus(title, captionOrOcr, imageEmbedding, imageFile).document

    fun ingestImageDocumentWithStatus(
        title: String,
        captionOrOcr: String,
        imageEmbedding: FloatArray?,
        imageFile: File? = null
    ): AsmRagIngestResult {
        val cleanTitle = title.trim().ifEmpty { "SmartShot" }.take(80)
        val body = captionOrOcr.trim().ifEmpty { "Indexed Smart Screenshot: $cleanTitle" }
        val digest = computeSha256Image(imageFile, cleanTitle, body)
        val now = System.currentTimeMillis()
        val db = writableDatabase

        findDocumentBySha256(db, digest)?.let { existing ->
            db.update(
                "rag_documents",
                ContentValues().apply {
                    put("created_at", now)
                    put("enabled", 1)
                },
                "id = ?",
                arrayOf(existing.id)
            )
            return AsmRagIngestResult(existing.copy(createdAtMs = now, enabled = true), isDuplicate = true)
        }

        val docId = UUID.randomUUID().toString()
        db.beginTransaction()
        try {
            db.insert(
                "rag_documents",
                null,
                ContentValues().apply {
                    put("id", docId)
                    put("title", cleanTitle)
                    put("chunk_count", 1)
                    put("char_count", body.length)
                    put("created_at", now)
                    put("enabled", 1)
                    put("doc_type", "image")
                    put("content_sha256", digest)
                }
            )
            db.insert(
                "rag_chunks",
                null,
                ContentValues().apply {
                    put("doc_id", docId)
                    put("doc_title", cleanTitle)
                    put("chunk_index", 0)
                    put("body", body)
                    if (imageEmbedding != null && imageEmbedding.isNotEmpty()) {
                        put("embedding_blob", encodeFloatArray(imageEmbedding))
                    }
                }
            )
            pruneOldestDocumentsLocked(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return AsmRagIngestResult(
            AsmRagDocument(docId, cleanTitle, 1, body.length, now, true, "image"),
            isDuplicate = false
        )
    }

    private fun findDocumentBySha256(db: SQLiteDatabase, digest: String): AsmRagDocument? {
        if (digest.isBlank()) return null
        return db.rawQuery(
            "SELECT id, title, chunk_count, char_count, created_at, enabled, doc_type FROM rag_documents WHERE content_sha256 = ? LIMIT 1",
            arrayOf(digest)
        ).use { c ->
            if (!c.moveToFirst()) null else AsmRagDocument(
                id = c.getString(0),
                title = c.getString(1),
                chunkCount = c.getInt(2),
                charCount = c.getInt(3),
                createdAtMs = c.getLong(4),
                enabled = c.getInt(5) != 0,
                docType = c.getString(6) ?: "text"
            )
        }
    }

    /**
     * Enforces MAX_RAG_DOCUMENTS (200) inside the active write transaction,
     * explicitly deleting both pruned rag_chunks and rag_documents rows.
     */
    private fun pruneOldestDocumentsLocked(db: SQLiteDatabase) {
        val staleIds = mutableListOf<String>()
        db.rawQuery(
            "SELECT id FROM rag_documents ORDER BY created_at DESC LIMIT -1 OFFSET ?",
            arrayOf(MAX_RAG_DOCUMENTS.toString())
        ).use { c ->
            while (c.moveToNext()) {
                staleIds.add(c.getString(0))
            }
        }
        for (staleId in staleIds) {
            db.delete("rag_chunks", "doc_id = ?", arrayOf(staleId))
            db.delete("rag_documents", "id = ?", arrayOf(staleId))
        }
    }

    private fun computeSha256Text(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun computeSha256Image(imageFile: File?, title: String, fallbackCaption: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("img:".toByteArray(Charsets.UTF_8))
        if (imageFile != null && imageFile.exists() && imageFile.length() > 0L) {
            val hashedBytes = runCatching {
                val buf = ByteArray(8192)
                FileInputStream(imageFile).use { fis ->
                    var read = fis.read(buf)
                    while (read > 0) {
                        md.update(buf, 0, read)
                        read = fis.read(buf)
                    }
                }
                true
            }.getOrDefault(false)
            if (hashedBytes) {
                return md.digest().joinToString("") { "%02x".format(it) }
            }
            md.update("${imageFile.absolutePath}|${imageFile.length()}|".toByteArray(Charsets.UTF_8))
        }
        md.update("$title|$fallbackCaption".toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun setDocumentEnabled(docId: String, enabled: Boolean) {
        writableDatabase.update(
            "rag_documents",
            ContentValues().apply { put("enabled", if (enabled) 1 else 0) },
            "id = ?",
            arrayOf(docId)
        )
    }

    fun listRagDocuments(): List<AsmRagDocument> {
        val out = mutableListOf<AsmRagDocument>()
        readableDatabase.rawQuery(
            "SELECT id, title, chunk_count, char_count, created_at, enabled, doc_type FROM rag_documents ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AsmRagDocument(
                        id = c.getString(0),
                        title = c.getString(1),
                        chunkCount = c.getInt(2),
                        charCount = c.getInt(3),
                        createdAtMs = c.getLong(4),
                        enabled = c.getInt(5) != 0,
                        docType = c.getString(6) ?: "text"
                    )
                )
            }
        }
        return out
    }

    fun deleteRagDocument(docId: String) {
        val db = writableDatabase
        db.delete("rag_chunks", "doc_id = ?", arrayOf(docId))
        db.delete("rag_documents", "id = ?", arrayOf(docId))
    }

    fun getDocumentCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM rag_documents", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun clearAllRagDocuments() {
        val db = writableDatabase
        db.delete("rag_chunks", null, null)
        db.delete("rag_documents", null, null)
    }

    /**
     * Hybrid Vector + BM25 offline retrieval across enabled RAG documents.
     * Uses EmbeddingGemma 2 L2-normalized cosine similarity when queryEmbedding & chunk vectors exist,
     * falling back cleanly to BM25 lexical scoring otherwise.
     */
    fun searchTopChunks(
        query: String,
        topK: Int = 3,
        queryEmbedding: FloatArray? = null
    ): List<AsmRagHit> {
        val qTerms = tokenize(query).distinct()
        if (qTerms.isEmpty() && queryEmbedding == null) return emptyList()

        data class RawChunk(
            val docTitle: String,
            val body: String,
            val tokens: List<String>,
            val vec: FloatArray?
        )

        val docs = mutableListOf<RawChunk>()
        val sql = """
            SELECT c.doc_title, c.body, c.embedding_blob
            FROM rag_chunks c
            INNER JOIN rag_documents d ON d.id = c.doc_id
            WHERE d.enabled = 1
        """.trimIndent()

        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val body = c.getString(1)
                val blob = c.getBlob(2)
                val vec = if (blob != null && blob.size >= 4) decodeFloatArray(blob) else null
                docs.add(RawChunk(c.getString(0), body, tokenize(body), vec))
            }
        }
        if (docs.isEmpty()) return emptyList()

        val n = docs.size.toDouble()
        val avgDl = docs.sumOf { it.tokens.size }.toDouble() / n.coerceAtLeast(1.0)
        val k1 = 1.5
        val b = 0.75

        val df = HashMap<String, Int>()
        for (term in qTerms) {
            var count = 0
            for (d in docs) {
                if (d.tokens.contains(term)) count++
            }
            df[term] = count
        }

        val scored = mutableListOf<AsmRagHit>()
        for (d in docs) {
            val dl = d.tokens.size.toDouble().coerceAtLeast(1.0)
            var bm25 = 0.0
            for (term in qTerms) {
                val tf = d.tokens.count { it == term }.toDouble()
                if (tf <= 0.0) continue
                val docFreq = (df[term] ?: 0).toDouble()
                val idf = ln(((n - docFreq + 0.5) / (docFreq + 0.5)) + 1.0)
                val denom = tf + k1 * (1.0 - b + b * (dl / avgDl.coerceAtLeast(1.0)))
                bm25 += idf * ((tf * (k1 + 1.0)) / denom)
            }
            val cos = if (queryEmbedding != null && d.vec != null && d.vec.size == queryEmbedding.size) {
                EmbeddingGemmaEngineImpl.cosineSimilarity(queryEmbedding, d.vec)
            } else {
                Double.NaN
            }
            val usedVec = !cos.isNaN()
            val finalScore = if (usedVec) {
                (cos * 3.0) + (bm25 * 0.25)
            } else {
                bm25
            }
            if ((usedVec && cos > 0.22) || finalScore > 0.05) {
                scored.add(AsmRagHit(d.docTitle, d.body, finalScore, usedVec))
            }
        }
        return scored.sortedByDescending { it.score }.take(topK)
    }

    private fun encodeFloatArray(arr: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(arr.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in arr) buf.putFloat(v)
        return buf.array()
    }

    private fun decodeFloatArray(bytes: ByteArray): FloatArray {
        val count = bytes.size / 4
        val out = FloatArray(count)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) out[i] = buf.float
        return out
    }

    private fun tokenize(text: String): List<String> {
        return text.lowercase(Locale.US)
            .split("[^a-z0-9]+".toRegex())
            .filter { it.length >= 2 }
    }

    private fun splitIntoChunks(text: String, chunkChars: Int, overlapChars: Int): List<String> {
        if (text.isBlank()) return emptyList()
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val end = (start + chunkChars).coerceAtMost(text.length)
            val slice = text.substring(start, end).trim()
            if (slice.isNotEmpty()) chunks.add(slice)
            if (end >= text.length) break
            start = (end - overlapChars).coerceAtLeast(start + 1)
        }
        return chunks
    }

    companion object {
        private const val DB_NAME = "ferrite_asm_chat_rag.db"
        private const val DB_VERSION = 3
        const val MAX_RAG_DOCUMENTS = 200
    }
}
