package com.example.floatingvolume

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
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
    val createdAtMs: Long
)

data class AsmRagHit(
    val docTitle: String,
    val chunkText: String,
    val score: Double
)

/**
 * Native SQLite store (zero Room/KSP overhead) persisting multi-session chat history
 * and offline .txt document chunks indexed with BM25 retrieval.
 */
class AsmChatRagStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {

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
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS rag_chunks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                doc_id TEXT NOT NULL,
                doc_title TEXT NOT NULL,
                chunk_index INTEGER NOT NULL,
                body TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_rag_doc ON rag_chunks(doc_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun ensureDefaultSession(): AsmChatSession {
        val existing = listSessions()
        if (existing.isNotEmpty()) return existing.first()
        return createSession("New Offline Chat")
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
            "id = ? AND (title = ? OR title = ?)",
            arrayOf(sessionId, "New Offline Chat", "Offline Chat")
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

    fun ingestTextDocument(title: String, fullText: String): AsmRagDocument {
        val cleanTitle = title.trim().ifEmpty { "note.txt" }.take(80)
        val normalized = fullText.replace("\r\n".toRegex(), "\n").trim()
        val chunks = splitIntoChunks(normalized, chunkChars = 520, overlapChars = 80)
        val docId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val db = writableDatabase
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
                }
            )
            chunks.forEachIndexed { idx, chunk ->
                db.insert(
                    "rag_chunks",
                    null,
                    ContentValues().apply {
                        put("doc_id", docId)
                        put("doc_title", cleanTitle)
                        put("chunk_index", idx)
                        put("body", chunk)
                    }
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return AsmRagDocument(docId, cleanTitle, chunks.size, normalized.length, now)
    }

    fun listRagDocuments(): List<AsmRagDocument> {
        val out = mutableListOf<AsmRagDocument>()
        readableDatabase.rawQuery(
            "SELECT id, title, chunk_count, char_count, created_at FROM rag_documents ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AsmRagDocument(
                        id = c.getString(0),
                        title = c.getString(1),
                        chunkCount = c.getInt(2),
                        charCount = c.getInt(3),
                        createdAtMs = c.getLong(4)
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

    /**
     * Pure offline BM25 retrieval across all indexed .txt chunks.
     */
    fun searchTopChunks(query: String, topK: Int = 3): List<AsmRagHit> {
        val qTerms = tokenize(query).distinct()
        if (qTerms.isEmpty()) return emptyList()

        data class RawChunk(val docTitle: String, val body: String, val tokens: List<String>)
        val docs = mutableListOf<RawChunk>()
        readableDatabase.rawQuery("SELECT doc_title, body FROM rag_chunks", null).use { c ->
            while (c.moveToNext()) {
                val body = c.getString(1)
                docs.add(RawChunk(c.getString(0), body, tokenize(body)))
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
            var score = 0.0
            for (term in qTerms) {
                val tf = d.tokens.count { it == term }.toDouble()
                if (tf <= 0.0) continue
                val docFreq = (df[term] ?: 0).toDouble()
                val idf = ln(((n - docFreq + 0.5) / (docFreq + 0.5)) + 1.0)
                val denom = tf + k1 * (1.0 - b + b * (dl / avgDl.coerceAtLeast(1.0)))
                score += idf * ((tf * (k1 + 1.0)) / denom)
            }
            if (score > 0.05) {
                scored.add(AsmRagHit(d.docTitle, d.body, score))
            }
        }
        return scored.sortedByDescending { it.score }.take(topK)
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
        private const val DB_VERSION = 1
    }
}
