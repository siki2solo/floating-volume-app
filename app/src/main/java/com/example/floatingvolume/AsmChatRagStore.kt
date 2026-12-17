package com.example.floatingvolume

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.floatingvolume.data.engine.EmbeddingGemmaEngineImpl
import org.json.JSONArray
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
    val messageCount: Int,
    val lastMessagePreview: String = ""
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

data class CoreFactRecord(
    val id: String,
    val category: String,
    val factText: String,
    val pinned: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

data class StructuredClipExtraction(
    val links: List<String>,
    val numbers: List<String>,
    val emails: List<String>,
    val summaryLine: String
)

data class ClipboardVaultEntry(
    val id: String,
    val sourceLabel: String,
    val rawText: String,
    val links: List<String>,
    val numbers: List<String>,
    val emails: List<String>,
    val createdAtMs: Long
) {
    val kind: String
        get() = when {
            links.isNotEmpty() -> "Link"
            emails.isNotEmpty() -> "Email"
            numbers.isNotEmpty() -> "Number"
            else -> "Text"
        }

    val summary: String
        get() {
            val parts = mutableListOf<String>()
            if (links.isNotEmpty()) parts.add("${links.size}L")
            if (numbers.isNotEmpty()) parts.add("${numbers.size}N")
            if (emails.isNotEmpty()) parts.add("${emails.size}E")
            return if (parts.isEmpty()) sourceLabel else "$sourceLabel (${parts.joinToString("/")})"
        }
}

/**
 * Native SQLite DB v4 store (zero Room/KSP/third-party overhead):
 * - Shared chat sessions & messages (Chat tab + Floating Agent Overlay)
 * - Hybrid RAG: probed FTS5 -> FTS4 -> Kotlin BM25 fused via Reciprocal Rank Fusion (RRF) with EmbeddingGemma vectors
 * - Guard #1: atomic transactional FTS index synchronization on insert, delete, clear, and 200-doc pruning
 * - Mem0-style core_facts working memory (cap 40) with zero-LLM auto-extraction + Pin to Brain
 * - Persistent clipboard_vault (cap 50) storing structured links, numbers, emails, and screen extracts
 */
class AsmChatRagStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {

    enum class FtsEngineMode { FTS5, FTS4, NONE }

    data class RagChunkExportRecord(
        val chunkIndex: Int,
        val body: String,
        val hasEmbedding: Boolean
    )

    @Volatile
    private var ftsMode: FtsEngineMode = FtsEngineMode.NONE

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.setForeignKeyConstraintsEnabled(true) }
        runCatching { db.enableWriteAheadLogging() }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        detectExistingFtsMode(db)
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
        createV4Tables(db)
        ensureFtsVirtualTableLocked(db, backfill = false)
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
        if (oldVersion < 4) {
            createV4Tables(db)
            ensureFtsVirtualTableLocked(db, backfill = true)
        }
    }

    private fun createV4Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS core_facts (
                id TEXT PRIMARY KEY,
                category TEXT NOT NULL DEFAULT 'fact',
                fact_text TEXT NOT NULL,
                content_hash TEXT UNIQUE,
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_core_facts_order ON core_facts(pinned DESC, updated_at DESC)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS clipboard_vault (
                id TEXT PRIMARY KEY,
                source_label TEXT NOT NULL,
                raw_text TEXT NOT NULL,
                extracted_links_json TEXT NOT NULL,
                extracted_numbers_json TEXT NOT NULL,
                extracted_emails_json TEXT NOT NULL,
                content_hash TEXT UNIQUE,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_clipboard_vault_created ON clipboard_vault(created_at DESC)")
    }

    private fun detectExistingFtsMode(db: SQLiteDatabase) {
        val sql = runCatching {
            db.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'rag_chunks_fts' LIMIT 1",
                null
            ).use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" }
        }.getOrDefault("")
        ftsMode = when {
            sql.contains("fts5", ignoreCase = true) -> FtsEngineMode.FTS5
            sql.contains("fts4", ignoreCase = true) -> FtsEngineMode.FTS4
            else -> FtsEngineMode.NONE
        }
    }

    /**
     * Guard #1: Stock Android SQLite frequently omits fts5.
     * Probe fts5 -> fall back to native fts4 -> fall back cleanly to Kotlin BM25.
     */
    private fun ensureFtsVirtualTableLocked(db: SQLiteDatabase, backfill: Boolean) {
        detectExistingFtsMode(db)
        if (ftsMode == FtsEngineMode.NONE) {
            val fts5Ok = runCatching {
                db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS rag_chunks_fts USING fts5(doc_title, body)")
                true
            }.getOrDefault(false)
            if (fts5Ok) {
                ftsMode = FtsEngineMode.FTS5
            } else {
                val fts4Ok = runCatching {
                    db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS rag_chunks_fts USING fts4(doc_title, body)")
                    true
                }.getOrDefault(false)
                ftsMode = if (fts4Ok) FtsEngineMode.FTS4 else FtsEngineMode.NONE
            }
        }
        if (backfill && ftsMode != FtsEngineMode.NONE) {
            rebuildFtsIndexLocked(db)
        }
    }

    private fun rebuildFtsIndexLocked(db: SQLiteDatabase) {
        if (ftsMode == FtsEngineMode.NONE) return
        runCatching {
            db.execSQL("DELETE FROM rag_chunks_fts")
            db.execSQL("INSERT INTO rag_chunks_fts(rowid, doc_title, body) SELECT id, doc_title, body FROM rag_chunks")
        }
    }

    private fun syncInsertFtsChunkLocked(db: SQLiteDatabase, rowId: Long, docTitle: String, body: String) {
        if (ftsMode == FtsEngineMode.NONE || rowId <= 0L) return
        runCatching {
            db.execSQL(
                "INSERT INTO rag_chunks_fts(rowid, doc_title, body) VALUES (?, ?, ?)",
                arrayOf<Any>(rowId, docTitle, body)
            )
        }
    }

    private fun syncDeleteFtsForDocLocked(db: SQLiteDatabase, docId: String) {
        if (ftsMode == FtsEngineMode.NONE) return
        runCatching {
            db.execSQL(
                "DELETE FROM rag_chunks_fts WHERE rowid IN (SELECT id FROM rag_chunks WHERE doc_id = ?)",
                arrayOf<Any>(docId)
            )
        }
    }

    private fun syncClearFtsLocked(db: SQLiteDatabase) {
        if (ftsMode == FtsEngineMode.NONE) return
        runCatching { db.execSQL("DELETE FROM rag_chunks_fts") }
    }

    fun getFtsModeLabel(): String {
        runCatching { readableDatabase }
        return when (ftsMode) {
            FtsEngineMode.FTS5 -> "FTS5+RRF"
            FtsEngineMode.FTS4 -> "FTS4+RRF"
            FtsEngineMode.NONE -> "BM25+RRF"
        }
    }

    fun getFtsEngineLabel(): String = getFtsModeLabel()

    fun ensureDefaultSession(): AsmChatSession {
        val existing = listSessions()
        val preferred = existing.firstOrNull { it.id != FLOATING_AGENT_SESSION_ID } ?: existing.firstOrNull()
        if (preferred != null) return preferred
        return createSession("New Offline Chat")
    }

    fun ensureFloatingAgentSession(): AsmChatSession {
        getSessionById(FLOATING_AGENT_SESSION_ID)?.let { return it }
        val now = System.currentTimeMillis()
        writableDatabase.insertWithOnConflict(
            "chat_sessions",
            null,
            ContentValues().apply {
                put("id", FLOATING_AGENT_SESSION_ID)
                put("title", FLOATING_AGENT_SESSION_TITLE)
                put("created_at", now)
                put("updated_at", now)
            },
            SQLiteDatabase.CONFLICT_IGNORE
        )
        return getSessionById(FLOATING_AGENT_SESSION_ID)
            ?: AsmChatSession(FLOATING_AGENT_SESSION_ID, FLOATING_AGENT_SESSION_TITLE, now, now, 0)
    }

    fun clearSessionMessages(sessionId: String) {
        val db = writableDatabase
        db.delete("chat_messages", "session_id = ?", arrayOf(sessionId))
        db.update(
            "chat_sessions",
            ContentValues().apply { put("updated_at", System.currentTimeMillis()) },
            "id = ?",
            arrayOf(sessionId)
        )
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
                   (SELECT COUNT(*) FROM chat_messages m WHERE m.session_id = s.id) AS msg_cnt,
                   COALESCE((SELECT m2.content FROM chat_messages m2 WHERE m2.session_id = s.id ORDER BY m2.created_at DESC LIMIT 1), '') AS last_preview
            FROM chat_sessions s
            ORDER BY s.updated_at DESC
        """.trimIndent()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val rawPrev = c.getString(5).orEmpty().replace("\\s+".toRegex(), " ").trim()
                val cleanPrev = rawPrev
                    .replace(Regex("<(?:tool|tool_call)>[\\s\\S]*?</(?:tool|tool_call)>"), "")
                    .replace(Regex("<\\|tool_call>[\\s\\S]*?<\\|tool_call>"), "")
                    .trim()
                    .take(88)
                out.add(
                    AsmChatSession(
                        id = c.getString(0),
                        title = c.getString(1),
                        createdAtMs = c.getLong(2),
                        updatedAtMs = c.getLong(3),
                        messageCount = c.getInt(4),
                        lastMessagePreview = cleanPrev
                    )
                )
            }
        }
        return out
    }

    fun renameSession(sessionId: String, newTitle: String): Boolean {
        val clean = newTitle.trim().replace("\\s+".toRegex(), " ").take(64)
        if (clean.isEmpty()) return false
        val rows = writableDatabase.update(
            "chat_sessions",
            ContentValues().apply {
                put("title", clean)
                put("updated_at", System.currentTimeMillis())
            },
            "id = ?",
            arrayOf(sessionId)
        )
        return rows > 0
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

    /**
     * Paginated fast loader (latest N messages in chronological order) for Floating Agent Card overlay.
     */
    fun getLatestMessages(sessionId: String, limit: Int = 40): List<AsmChatMessageRecord> {
        val safeLimit = limit.coerceIn(1, 200)
        val out = mutableListOf<AsmChatMessageRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, session_id, role, content, thinking, attachment_label, rag_sources, model_label, tps, created_at
            FROM chat_messages
            WHERE session_id = ?
            ORDER BY created_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(sessionId, safeLimit.toString())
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
        out.reverse()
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
                val chunkRowId = db.insert(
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
                syncInsertFtsChunkLocked(db, chunkRowId, cleanTitle, chunk)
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
            val chunkRowId = db.insert(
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
            syncInsertFtsChunkLocked(db, chunkRowId, cleanTitle, body)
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
     * Guard #1: Enforces MAX_RAG_DOCUMENTS (200) inside the active write transaction,
     * atomically deleting stale FTS rows BEFORE deleting rag_chunks and rag_documents.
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
            syncDeleteFtsForDocLocked(db, staleId)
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

    fun listChunksForDocumentExport(docId: String): List<RagChunkExportRecord> {
        val out = mutableListOf<RagChunkExportRecord>()
        readableDatabase.rawQuery(
            "SELECT chunk_index, body, embedding FROM rag_chunks WHERE doc_id = ? ORDER BY chunk_index ASC",
            arrayOf(docId)
        ).use { c ->
            while (c.moveToNext()) {
                val blob = if (c.isNull(2)) null else c.getBlob(2)
                out.add(
                    RagChunkExportRecord(
                        chunkIndex = c.getInt(0),
                        body = c.getString(1) ?: "",
                        hasEmbedding = (blob?.size ?: 0) >= 4
                    )
                )
            }
        }
        return out
    }

    fun getDocumentSha256(docId: String): String? {
        readableDatabase.rawQuery(
            "SELECT content_sha256 FROM rag_documents WHERE id = ? LIMIT 1",
            arrayOf(docId)
        ).use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }

    fun getRagChunkCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM rag_chunks", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun deleteRagDocument(docId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            syncDeleteFtsForDocLocked(db, docId)
            db.delete("rag_chunks", "doc_id = ?", arrayOf(docId))
            db.delete("rag_documents", "id = ?", arrayOf(docId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getDocumentCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM rag_documents", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun clearAllRagDocuments() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            syncClearFtsLocked(db)
            db.delete("rag_chunks", null, null)
            db.delete("rag_documents", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // =========================================================================
    // Mem0-Style Core Facts Working Memory (DB v4, cap 40)
    // =========================================================================

    fun upsertCoreFact(
        factText: String,
        category: String = "fact",
        pinned: Boolean = false
    ): Pair<CoreFactRecord, Boolean> {
        val clean = factText.trim().replace("\\s+".toRegex(), " ").take(240)
        val safeCat = when (category.lowercase(Locale.US)) {
            "preference", "profile", "routine", "fact" -> category.lowercase(Locale.US)
            else -> "fact"
        }
        val hash = computeSha256Text("fact:" + clean.lowercase(Locale.US))
        val now = System.currentTimeMillis()
        val db = writableDatabase

        val existing = db.rawQuery(
            "SELECT id, category, fact_text, pinned, created_at, updated_at FROM core_facts WHERE content_hash = ? LIMIT 1",
            arrayOf(hash)
        ).use { c ->
            if (!c.moveToFirst()) null else CoreFactRecord(
                id = c.getString(0),
                category = c.getString(1),
                factText = c.getString(2),
                pinned = c.getInt(3) != 0,
                createdAtMs = c.getLong(4),
                updatedAtMs = c.getLong(5)
            )
        }

        if (existing != null) {
            val nextPinned = existing.pinned || pinned
            db.update(
                "core_facts",
                ContentValues().apply {
                    put("pinned", if (nextPinned) 1 else 0)
                    put("updated_at", now)
                },
                "id = ?",
                arrayOf(existing.id)
            )
            return existing.copy(pinned = nextPinned, updatedAtMs = now) to true
        }

        val id = UUID.randomUUID().toString()
        db.beginTransaction()
        try {
            db.insert(
                "core_facts",
                null,
                ContentValues().apply {
                    put("id", id)
                    put("category", safeCat)
                    put("fact_text", clean)
                    put("content_hash", hash)
                    put("pinned", if (pinned) 1 else 0)
                    put("created_at", now)
                    put("updated_at", now)
                }
            )
            val staleIds = mutableListOf<String>()
            db.rawQuery(
                "SELECT id FROM core_facts ORDER BY pinned DESC, updated_at DESC LIMIT -1 OFFSET ?",
                arrayOf(MAX_CORE_FACTS.toString())
            ).use { c ->
                while (c.moveToNext()) staleIds.add(c.getString(0))
            }
            for (sid in staleIds) {
                db.delete("core_facts", "id = ?", arrayOf(sid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return CoreFactRecord(id, safeCat, clean, pinned, now, now) to false
    }

    /**
     * Zero-LLM atomic fact extractor for explicit user memory intents
     * ("remember that ...", "my locker code is ...", "i prefer ...", "always ...").
     */
    fun tryAutoExtractCoreFact(userPrompt: String): CoreFactRecord? {
        val raw = userPrompt.trim()
        if (raw.length !in 10..220 || raw.endsWith("?")) return null
        val lower = raw.lowercase(Locale.US)
        val (cat, body) = when {
            lower.startsWith("remember that ") -> "fact" to raw.substring(14).trim()
            lower.startsWith("remember: ") -> "fact" to raw.substring(10).trim()
            lower.startsWith("remember ") -> "fact" to raw.substring(9).trim()
            lower.startsWith("note that ") -> "fact" to raw.substring(10).trim()
            lower.startsWith("i prefer ") -> "preference" to raw
            lower.startsWith("always reply ") || lower.startsWith("always answer ") -> "preference" to raw
            lower.startsWith("call me ") -> "profile" to raw
            lower.startsWith("my ") && (lower.contains(" is ") || lower.contains(" are ")) && raw.length <= 120 -> "fact" to raw
            else -> return null
        }
        if (body.length < 5) return null
        return runCatching { upsertCoreFact(body, cat, pinned = cat == "profile").first }.getOrNull()
    }

    fun listCoreFacts(limit: Int = MAX_CORE_FACTS): List<CoreFactRecord> {
        val out = mutableListOf<CoreFactRecord>()
        readableDatabase.rawQuery(
            "SELECT id, category, fact_text, pinned, created_at, updated_at FROM core_facts ORDER BY pinned DESC, updated_at DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, MAX_CORE_FACTS).toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    CoreFactRecord(
                        id = c.getString(0),
                        category = c.getString(1),
                        factText = c.getString(2),
                        pinned = c.getInt(3) != 0,
                        createdAtMs = c.getLong(4),
                        updatedAtMs = c.getLong(5)
                    )
                )
            }
        }
        return out
    }

    fun setCoreFactPinned(factId: String, pinned: Boolean) {
        writableDatabase.update(
            "core_facts",
            ContentValues().apply {
                put("pinned", if (pinned) 1 else 0)
                put("updated_at", System.currentTimeMillis())
            },
            "id = ?",
            arrayOf(factId)
        )
    }

    fun deleteCoreFact(factId: String) {
        writableDatabase.delete("core_facts", "id = ?", arrayOf(factId))
    }

    fun getCoreFactCount(): Int {
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM core_facts", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun buildWorkingMemoryBlock(query: String, maxFacts: Int = 6): String {
        val allFacts = listCoreFacts(MAX_CORE_FACTS)
        if (allFacts.isEmpty()) return ""
        val qTerms = tokenize(query).toSet()
        val pinned = allFacts.filter { it.pinned }
        val scoredOthers = allFacts.filter { !it.pinned }
            .map { fact ->
                val fTerms = tokenize(fact.factText)
                val overlap = if (qTerms.isEmpty()) 0 else fTerms.count { it in qTerms }
                fact to overlap
            }
            .sortedWith(compareByDescending<Pair<CoreFactRecord, Int>> { it.second }.thenByDescending { it.first.updatedAtMs })
            .map { it.first }

        val selected = (pinned + scoredOthers).distinctBy { it.id }.take(maxFacts)
        if (selected.isEmpty()) return ""
        return buildString {
            appendLine("[User Core Memory]")
            for (f in selected) {
                appendLine("- [${f.category}] ${f.factText}")
            }
        }.trim()
    }

    // =========================================================================
    // Persistent Structured Clipboard Vault (DB v4, cap 50)
    // =========================================================================

    fun saveClipboardVaultEntry(sourceLabel: String, rawText: String): Pair<ClipboardVaultEntry, Boolean> {
        val cleanText = rawText.trim().take(2400)
        val cleanLabel = sourceLabel.trim().ifBlank { "Screen Clip" }.take(48)
        val extracted = extractStructuredClip(cleanText)
        val hash = computeSha256Text("clip:" + cleanText.replace("\\s+".toRegex(), " "))
        val now = System.currentTimeMillis()
        val db = writableDatabase

        val existing = db.rawQuery(
            "SELECT id, source_label, raw_text, extracted_links_json, extracted_numbers_json, extracted_emails_json, created_at FROM clipboard_vault WHERE content_hash = ? LIMIT 1",
            arrayOf(hash)
        ).use { c ->
            if (!c.moveToFirst()) null else ClipboardVaultEntry(
                id = c.getString(0),
                sourceLabel = c.getString(1),
                rawText = c.getString(2),
                links = decodeStringArray(c.getString(3)),
                numbers = decodeStringArray(c.getString(4)),
                emails = decodeStringArray(c.getString(5)),
                createdAtMs = c.getLong(6)
            )
        }
        if (existing != null) {
            db.update(
                "clipboard_vault",
                ContentValues().apply { put("created_at", now) },
                "id = ?",
                arrayOf(existing.id)
            )
            return existing.copy(createdAtMs = now) to true
        }

        val id = UUID.randomUUID().toString()
        db.beginTransaction()
        try {
            db.insert(
                "clipboard_vault",
                null,
                ContentValues().apply {
                    put("id", id)
                    put("source_label", cleanLabel)
                    put("raw_text", cleanText)
                    put("extracted_links_json", encodeStringArray(extracted.links))
                    put("extracted_numbers_json", encodeStringArray(extracted.numbers))
                    put("extracted_emails_json", encodeStringArray(extracted.emails))
                    put("content_hash", hash)
                    put("created_at", now)
                }
            )
            val staleIds = mutableListOf<String>()
            db.rawQuery(
                "SELECT id FROM clipboard_vault ORDER BY created_at DESC LIMIT -1 OFFSET ?",
                arrayOf(MAX_CLIPBOARD_VAULT.toString())
            ).use { c ->
                while (c.moveToNext()) staleIds.add(c.getString(0))
            }
            for (sid in staleIds) {
                db.delete("clipboard_vault", "id = ?", arrayOf(sid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ClipboardVaultEntry(
            id = id,
            sourceLabel = cleanLabel,
            rawText = cleanText,
            links = extracted.links,
            numbers = extracted.numbers,
            emails = extracted.emails,
            createdAtMs = now
        ) to false
    }

    fun listClipboardVault(limit: Int = 30): List<ClipboardVaultEntry> {
        val out = mutableListOf<ClipboardVaultEntry>()
        readableDatabase.rawQuery(
            "SELECT id, source_label, raw_text, extracted_links_json, extracted_numbers_json, extracted_emails_json, created_at FROM clipboard_vault ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, MAX_CLIPBOARD_VAULT).toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ClipboardVaultEntry(
                        id = c.getString(0),
                        sourceLabel = c.getString(1),
                        rawText = c.getString(2),
                        links = decodeStringArray(c.getString(3)),
                        numbers = decodeStringArray(c.getString(4)),
                        emails = decodeStringArray(c.getString(5)),
                        createdAtMs = c.getLong(6)
                    )
                )
            }
        }
        return out
    }

    fun listClipboardVaultEntries(limit: Int = 20): List<ClipboardVaultEntry> = listClipboardVault(limit)

    fun deleteClipboardVaultEntry(entryId: String) {
        writableDatabase.delete("clipboard_vault", "id = ?", arrayOf(entryId))
    }

    fun clearUnpinnedClipboardVault(pinnedIds: Set<String>) {
        if (pinnedIds.isEmpty()) {
            clearClipboardVault()
            return
        }
        val db = writableDatabase
        val toDelete = mutableListOf<String>()
        db.rawQuery("SELECT id FROM clipboard_vault", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                if (id !in pinnedIds) toDelete.add(id)
            }
        }
        db.beginTransaction()
        try {
            for (id in toDelete) {
                db.delete("clipboard_vault", "id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearClipboardVault() {
        writableDatabase.delete("clipboard_vault", null, null)
    }

    fun getClipboardVaultCount(): Int {
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM clipboard_vault", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    // =========================================================================
    // Hybrid FTS5 -> FTS4 -> BM25 + Cosine Vector Reciprocal Rank Fusion (RRF)
    // =========================================================================

    fun searchTopChunks(
        query: String,
        topK: Int = 3,
        queryEmbedding: FloatArray? = null
    ): List<AsmRagHit> {
        val qTerms = tokenize(query).distinct()
        if (qTerms.isEmpty() && queryEmbedding == null) return emptyList()

        val db = readableDatabase

        // 1. Fast native SQLite FTS5/FTS4 rank map (if available)
        val ftsRankByRowId = LinkedHashMap<Long, Int>()
        if (ftsMode != FtsEngineMode.NONE && qTerms.isNotEmpty()) {
            val ftsMatchExpr = qTerms.take(8).joinToString(" OR ") { term ->
                val safe = term.replace("[^a-z0-9]".toRegex(), "")
                if (ftsMode == FtsEngineMode.FTS5) "$safe*" else "$safe*"
            }
            if (ftsMatchExpr.isNotBlank()) {
                val ftsSql = if (ftsMode == FtsEngineMode.FTS5) {
                    """
                    SELECT f.rowid
                    FROM rag_chunks_fts f
                    INNER JOIN rag_chunks c ON c.id = f.rowid
                    INNER JOIN rag_documents d ON d.id = c.doc_id
                    WHERE d.enabled = 1 AND rag_chunks_fts MATCH ?
                    ORDER BY bm25(rag_chunks_fts)
                    LIMIT 28
                    """.trimIndent()
                } else {
                    """
                    SELECT f.docid
                    FROM rag_chunks_fts f
                    INNER JOIN rag_chunks c ON c.id = f.docid
                    INNER JOIN rag_documents d ON d.id = c.doc_id
                    WHERE d.enabled = 1 AND rag_chunks_fts MATCH ?
                    LIMIT 28
                    """.trimIndent()
                }
                runCatching {
                    db.rawQuery(ftsSql, arrayOf(ftsMatchExpr)).use { c ->
                        var r = 1
                        while (c.moveToNext()) {
                            ftsRankByRowId[c.getLong(0)] = r++
                        }
                    }
                }
            }
        }

        data class RawChunk(
            val rowId: Long,
            val docTitle: String,
            val body: String,
            val tokens: List<String>,
            val vec: FloatArray?
        )

        val docs = mutableListOf<RawChunk>()
        val sql = """
            SELECT c.id, c.doc_title, c.body, c.embedding_blob
            FROM rag_chunks c
            INNER JOIN rag_documents d ON d.id = c.doc_id
            WHERE d.enabled = 1
        """.trimIndent()

        db.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                val body = c.getString(2)
                val blob = c.getBlob(3)
                val vec = if (blob != null && blob.size >= 4) decodeFloatArray(blob) else null
                docs.add(RawChunk(c.getLong(0), c.getString(1), body, tokenize(body), vec))
            }
        }
        if (docs.isEmpty()) return emptyList()

        // 2. Kotlin BM25 lexical fallback + vector cosine scores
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

        val bm25Scores = HashMap<Long, Double>(docs.size)
        val vecScores = HashMap<Long, Double>(docs.size)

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
            if (bm25 > 0.0) bm25Scores[d.rowId] = bm25

            if (queryEmbedding != null && d.vec != null && d.vec.size == queryEmbedding.size) {
                val cos = EmbeddingGemmaEngineImpl.cosineSimilarity(queryEmbedding, d.vec)
                if (!cos.isNaN() && cos > 0.18) {
                    vecScores[d.rowId] = cos
                }
            }
        }

        // Build lexical rank map (prefer FTS5 rank when present, else Kotlin BM25 rank)
        val bm25RankByRowId = bm25Scores.entries
            .sortedByDescending { it.value }
            .mapIndexed { idx, entry -> entry.key to (idx + 1) }
            .toMap()

        val vecRankByRowId = vecScores.entries
            .sortedByDescending { it.value }
            .mapIndexed { idx, entry -> entry.key to (idx + 1) }
            .toMap()

        // 3. Reciprocal Rank Fusion (RRF, k = 60)
        val rrfK = 60.0
        val scored = mutableListOf<AsmRagHit>()
        for (d in docs) {
            val ftsRank = ftsRankByRowId[d.rowId]
            val bm25Rank = bm25RankByRowId[d.rowId]
            val lexRank = when {
                ftsMode == FtsEngineMode.FTS5 && ftsRank != null -> ftsRank
                ftsRank != null && bm25Rank != null -> minOf(ftsRank, bm25Rank)
                ftsRank != null -> ftsRank
                else -> bm25Rank
            }
            val vecRank = vecRankByRowId[d.rowId]
            if (lexRank == null && vecRank == null) continue

            var rrfScore = 0.0
            if (lexRank != null) rrfScore += 1.0 / (rrfK + lexRank.toDouble())
            if (vecRank != null) rrfScore += 1.25 / (rrfK + vecRank.toDouble())
            if (ftsRank != null && bm25Scores[d.rowId] != null) {
                // Slight tie-breaker boost for exact multi-term FTS + BM25 agreement
                rrfScore += (bm25Scores[d.rowId] ?: 0.0).coerceAtMost(8.0) * 0.0005
            }
            scored.add(
                AsmRagHit(
                    docTitle = d.docTitle,
                    chunkText = d.body,
                    score = rrfScore,
                    usedVector = vecRank != null
                )
            )
        }
        return scored.sortedByDescending { it.score }.take(topK)
    }

    private fun encodeStringArray(items: List<String>): String {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun decodeStringArray(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { i -> arr.optString(i) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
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
        private const val DB_VERSION = 4
        const val FLOATING_AGENT_SESSION_ID = "ferrite_floating_agent_session"
        const val FLOATING_AGENT_SESSION_TITLE = "Floating Agent"
        const val MAX_RAG_DOCUMENTS = 200
        const val MAX_CORE_FACTS = 40
        const val MAX_CLIPBOARD_VAULT = 50

        private val URL_REGEX = Regex("""(?:https?://|www\.)[^\s<>"{}|\\\x60\[\]]+""", RegexOption.IGNORE_CASE)
        private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
        private val NUMBER_REGEX = Regex("""(?:\+?\d[\d\s().-]{6,16}\d|(?:\$|€|£|¥)\s?\d[\d,]*(?:\.\d{1,2})?|#[A-Za-z0-9-]{4,18}|\b\d{4,16}\b)""")

        fun extractStructuredClip(rawText: String): StructuredClipExtraction {
            val links = URL_REGEX.findAll(rawText)
                .map { it.value.trimEnd('.', ',', ';', ')', ']') }
                .distinct()
                .take(8)
                .toList()
            val emails = EMAIL_REGEX.findAll(rawText)
                .map { it.value }
                .distinct()
                .take(6)
                .toList()
            val numbers = NUMBER_REGEX.findAll(rawText)
                .map { it.value.trim() }
                .filter { num -> links.none { it.contains(num) } }
                .distinct()
                .take(10)
                .toList()
            val parts = mutableListOf<String>()
            if (links.isNotEmpty()) parts.add("${links.size} link${if (links.size == 1) "" else "s"}")
            if (numbers.isNotEmpty()) parts.add("${numbers.size} number${if (numbers.size == 1) "" else "s"}")
            if (emails.isNotEmpty()) parts.add("${emails.size} email${if (emails.size == 1) "" else "s"}")
            val summary = if (parts.isEmpty()) "Text clip" else parts.joinToString(" · ")
            return StructuredClipExtraction(links, numbers, emails, summary)
        }
    }
}
