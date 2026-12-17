package com.example.floatingvolume

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringWriter
import java.io.Writer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Automated JVM unit tests for Ferrite v6.3 DataExportHubController:
 * - Default privacy behavior (Clipboard Vault & Volume History excluded unless opted in)
 * - manifest.json written strictly LAST with exact written entry counts, bytes, and SHA-256 checksums
 * - Collision-free Markdown transcript ZIP paths + clean Markdown formatting
 * - Hard secret redaction across settings_backup.json, models_manifest.json, and diagnostics_report.txt
 * - Low-RAM streaming ExportJsonSink verification without Robolectric
 */
class DataExportHubTest {

    /**
     * Minimal pure-Kotlin JSON writer implementing DataExportHubController.ExportJsonSink
     * so JVM tests execute writeBundleToZip end-to-end without Android framework stubs.
     */
    private class JvmStreamingJsonSink(private val writer: Writer) : DataExportHubController.ExportJsonSink {
        private sealed class Frame {
            data class Obj(var needComma: Boolean = false, var pendingName: Boolean = false) : Frame()
            data class Arr(var needComma: Boolean = false) : Frame()
        }

        private val stack = ArrayDeque<Frame>()

        private fun beforeValue() {
            val top = stack.lastOrNull() ?: return
            when (top) {
                is Frame.Obj -> {
                    check(top.pendingName) { "Expected property name before value" }
                    top.pendingName = false
                }
                is Frame.Arr -> {
                    if (top.needComma) writer.write(",")
                    top.needComma = true
                }
            }
        }

        private fun writeEscapedString(s: String) {
            writer.write('"'.code)
            for (ch in s) {
                when (ch) {
                    '"' -> writer.write("\\\"")
                    '\\' -> writer.write("\\\\")
                    '\b' -> writer.write("\\b")
                    '\u000C' -> writer.write("\\f")
                    '\n' -> writer.write("\\n")
                    '\r' -> writer.write("\\r")
                    '\t' -> writer.write("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            writer.write(String.format("\\u%04x", ch.code))
                        } else {
                            writer.write(ch.code)
                        }
                    }
                }
            }
            writer.write('"'.code)
        }

        override fun beginObject(): DataExportHubController.ExportJsonSink {
            beforeValue()
            writer.write("{")
            stack.addLast(Frame.Obj())
            return this
        }

        override fun endObject(): DataExportHubController.ExportJsonSink {
            val top = stack.removeLast()
            check(top is Frame.Obj && !top.pendingName)
            writer.write("}")
            return this
        }

        override fun beginArray(): DataExportHubController.ExportJsonSink {
            beforeValue()
            writer.write("[")
            stack.addLast(Frame.Arr())
            return this
        }

        override fun endArray(): DataExportHubController.ExportJsonSink {
            val top = stack.removeLast()
            check(top is Frame.Arr)
            writer.write("]")
            return this
        }

        override fun name(name: String): DataExportHubController.ExportJsonSink {
            val top = stack.last()
            check(top is Frame.Obj && !top.pendingName)
            if (top.needComma) writer.write(",")
            top.needComma = true
            top.pendingName = true
            writeEscapedString(name)
            writer.write(":")
            return this
        }

        override fun value(value: String?): DataExportHubController.ExportJsonSink {
            beforeValue()
            if (value == null) writer.write("null") else writeEscapedString(value)
            return this
        }

        override fun value(value: Long): DataExportHubController.ExportJsonSink {
            beforeValue()
            writer.write(value.toString())
            return this
        }

        override fun value(value: Double): DataExportHubController.ExportJsonSink {
            beforeValue()
            if (value.isNaN() || value.isInfinite()) writer.write("0.0") else writer.write(value.toString())
            return this
        }

        override fun value(value: Boolean): DataExportHubController.ExportJsonSink {
            beforeValue()
            writer.write(if (value) "true" else "false")
            return this
        }

        override fun nullValue(): DataExportHubController.ExportJsonSink {
            beforeValue()
            writer.write("null")
            return this
        }

        override fun flush() {
            writer.flush()
        }
    }

    private fun buildFakeDataSource(): DataExportHubController.BundleDataSource {
        val now = 1_735_000_000_000L
        val session1 = AsmChatSession(
            id = "sess_alpha_1",
            title = "Daily Notes",
            createdAtMs = now - 60_000L,
            updatedAtMs = now,
            messageCount = 2,
            lastMessagePreview = "Remembered."
        )
        val session2 = AsmChatSession(
            id = "sess_beta_2",
            title = "Daily Notes",
            createdAtMs = now - 30_000L,
            updatedAtMs = now,
            messageCount = 1,
            lastMessagePreview = "Done."
        )
        val msg1 = AsmChatMessageRecord(
            id = "m1",
            sessionId = "sess_alpha_1",
            role = "user",
            content = "Summarize my battery report",
            attachmentLabel = "battery.png",
            createdAtMs = now - 50_000L
        )
        val msg2 = AsmChatMessageRecord(
            id = "m2",
            sessionId = "sess_alpha_1",
            role = "assistant",
            content = "Standby drain looks healthy.",
            thinking = "Checking idle wakeups",
            ragSources = listOf("Android Power Doc"),
            modelLabel = "Qwen3.5-0.8B",
            tokensPerSec = 18.4f,
            createdAtMs = now - 40_000L
        )
        val msg3 = AsmChatMessageRecord(
            id = "m3",
            sessionId = "sess_beta_2",
            role = "user",
            content = "Hello Ferrite",
            createdAtMs = now - 20_000L
        )
        val ragDoc = AsmRagDocument(
            id = "doc_1",
            title = "Power Guide",
            chunkCount = 1,
            charCount = 42,
            createdAtMs = now - 100_000L,
            enabled = true,
            docType = "text"
        )
        val ragChunk = AsmChatRagStore.RagChunkExportRecord(
            chunkIndex = 0,
            body = "Use Doze allowlist only when needed.",
            hasEmbedding = true
        )
        val fact = CoreFactRecord(
            id = "fact_1",
            category = "preference",
            factText = "Prefers AMOLED dark mode",
            pinned = true,
            createdAtMs = now - 90_000L,
            updatedAtMs = now - 10_000L
        )
        val clip = ClipboardVaultEntry(
            id = "clip_1",
            sourceLabel = "Browser",
            rawText = "SECRET_CLIPBOARD_NOTE https://ferrite.local/test",
            links = listOf("https://ferrite.local/test"),
            numbers = emptyList(),
            emails = emptyList(),
            createdAtMs = now - 5_000L
        )
        val volEvent = VolumeHistoryStore.VolumeHistoryEntry(
            timestampMs = now - 2_000L,
            streamLabel = "Media",
            oldPct = 70,
            newPct = 45,
            source = "Headphone Guard",
            detail = "Clamped to safe ceiling"
        )

        return object : DataExportHubController.BundleDataSource {
            override val appVersion: String = "6.3"
            override val versionCode: Int = 31
            override val packageName: String = "dev.ferrite.runtime"

            override fun getSettingsBackupJson(): JSONObject = JSONObject().apply {
                put("schemaVersion", 16)
                put("mcp_bearer_token", "TOP_SECRET_MCP_TOKEN_999")
                put("asm_hf_bearer_token", "hf_SUPER_SECRET_TOKEN_XYZ")
                put("settings", JSONObject().apply {
                    put("darkTheme", true)
                    put("v60_mcp_bearer_token", "NESTED_MCP_SECRET")
                    put("api_key", "AIza_SHOULD_BE_STRIPPED")
                })
            }

            override fun listChatSessions(): List<AsmChatSession> = listOf(session1, session2)

            override fun getSessionMessages(sessionId: String): List<AsmChatMessageRecord> = when (sessionId) {
                "sess_alpha_1" -> listOf(msg1, msg2)
                "sess_beta_2" -> listOf(msg3)
                else -> emptyList()
            }

            override fun listRagDocumentsForExport(): List<DataExportHubController.RagExportDocItem> =
                listOf(DataExportHubController.RagExportDocItem(ragDoc, "abc123sha", listOf(ragChunk)))

            override fun listCoreFacts(): List<CoreFactRecord> = listOf(fact)

            override fun buildSkillPacksAndSlimeJson(): JSONObject = JSONObject().apply {
                put("skillPackCount", 1)
                put("skillPacks", JSONArray().put(JSONObject().put("id", "focus")))
                put("slimeEvolution", JSONObject().put("xpPoints", 120))
            }

            override fun buildModelsManifestJson(): JSONObject = JSONObject().apply {
                put("hfTokenConfigured", true)
                put("asm_hf_bearer_token", "hf_LEAKED_IF_NOT_REDACTED")
                put("models", JSONArray().put(JSONObject().apply {
                    put("id", "qwen3_5_0_8b")
                    put("installed", true)
                    put("pairedMmprojFileName", "mmproj-Qwen3.5-0.8B-F16.gguf")
                    put("pairedMmprojBytes", 210_000_000L)
                    put("mirrorUrls", JSONArray().put("https://huggingface.co/model.gguf?token=hf_abc123"))
                }))
            }

            override fun buildDiagnosticsReportText(): String =
                "Ferrite v6.3\nAuthorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret\nmcp_bearer_token=LEAK_ME\nasm_hf_bearer_token: hf_LEAK_ME\nStatus: OK"

            override fun buildStorageSummaryJson(): JSONObject = JSONObject().apply {
                put("deviceAvailableBytes", 1_048_576L)
                put("completedModelsAndMmprojBytes", 560_000_000L)
            }

            override fun listClipboardVaultEntries(): List<ClipboardVaultEntry> = listOf(clip)
            override fun listVolumeHistoryEntries(): List<VolumeHistoryStore.VolumeHistoryEntry> = listOf(volEvent)
        }
    }

    private fun readZipEntriesInOrder(zipBytes: ByteArray): List<Pair<String, ByteArray>> {
        val ordered = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val content = zis.readBytes()
                ordered.add(entry.name to content)
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return ordered
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun defaultExport_excludesPrivateLogs_redactsSecrets_andWritesManifestLastWithChecksums() {
        val defaultOptions = DataExportHubController.ExportOptions()
        assertFalse(defaultOptions.includeClipboardVault)
        assertFalse(defaultOptions.includeVolumeHistory)
        assertTrue(defaultOptions.anyCategorySelected())
        assertFalse(DataExportHubController.ExportOptions(false, false, false, false, false, false, false, false).anyCategorySelected())

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            DataExportHubController.writeBundleToZip(
                zos = zos,
                options = defaultOptions,
                dataSource = buildFakeDataSource(),
                jsonSinkFactory = { w -> JvmStreamingJsonSink(w) }
            )
        }
        val entries = readZipEntriesInOrder(baos.toByteArray())
        val paths = entries.map { it.first }
        val byPath = entries.toMap().mapValues { it.value.toString(Charsets.UTF_8) }

        // Guard #3: manifest.json must be the LAST entry in the ZIP
        assertEquals("manifest.json", paths.last())

        // Standard categories present
        assertTrue(paths.contains("settings/settings_backup.json"))
        assertTrue(paths.contains("chats/chats.json"))
        assertTrue(paths.contains("memory/rag_documents.json"))
        assertTrue(paths.contains("memory/core_facts.json"))
        assertTrue(paths.contains("memory/skill_packs_and_slime.json"))
        assertTrue(paths.contains("models/models_manifest.json"))
        assertTrue(paths.contains("reports/diagnostics_report.txt"))
        assertTrue(paths.contains("reports/storage_summary.json"))

        // Collision-free Markdown transcripts for two sessions with identical title "Daily Notes"
        val md1 = DataExportHubController.buildMarkdownZipPath(1, "sess_alpha_1", "Daily Notes")
        val md2 = DataExportHubController.buildMarkdownZipPath(2, "sess_beta_2", "Daily Notes")
        assertNotEquals(md1, md2)
        assertTrue(paths.contains(md1))
        assertTrue(paths.contains(md2))

        // Default export excludes opt-in model weights binaries
        assertFalse(defaultOptions.includeModelWeights)
        assertFalse(paths.any { it.startsWith("models/weights/") })

        // Guard #4: Private logs strictly excluded & no private payload leaked
        assertFalse(paths.any { it.startsWith("private/") })
        assertFalse(byPath.values.any { it.contains("SECRET_CLIPBOARD_NOTE") })
        assertFalse(byPath.values.any { it.contains("Clamped to safe ceiling") })

        // Guard #4: Hard secret redaction across settings, models manifest, diagnostics
        val settingsText = byPath.getValue("settings/settings_backup.json")
        assertFalse(settingsText.contains("TOP_SECRET_MCP_TOKEN_999"))
        assertFalse(settingsText.contains("NESTED_MCP_SECRET"))
        assertFalse(settingsText.contains("hf_SUPER_SECRET_TOKEN_XYZ"))
        assertFalse(settingsText.contains("AIza_SHOULD_BE_STRIPPED"))

        val modelsText = byPath.getValue("models/models_manifest.json")
        assertFalse(modelsText.contains("hf_LEAKED_IF_NOT_REDACTED"))
        assertTrue(JSONObject(modelsText).getBoolean("hfTokenConfigured"))

        val diagText = byPath.getValue("reports/diagnostics_report.txt")
        assertFalse(diagText.contains("eyJhbGciOiJIUzI1NiJ9.secret"))
        assertFalse(diagText.contains("LEAK_ME"))
        assertTrue(diagText.contains("Bearer [REDACTED]"))

        // Guard #3: Parse streamed chats/chats.json and memory/rag_documents.json
        val chatsJson = JSONObject(byPath.getValue("chats/chats.json"))
        assertEquals(2, chatsJson.getInt("sessionCount"))
        assertEquals(3, chatsJson.getInt("messageCount"))

        val ragJson = JSONObject(byPath.getValue("memory/rag_documents.json"))
        assertEquals(1, ragJson.getInt("documentCount"))
        assertEquals("abc123sha", ragJson.getJSONArray("documents").getJSONObject(0).getString("contentSha256"))

        // Verify manifest.json exact byte counts, SHA-256 digests, and {"included": false} for unchecked opt-ins
        val manifest = JSONObject(byPath.getValue("manifest.json"))
        assertTrue(manifest.getBoolean("redactionApplied"))
        val cats = manifest.getJSONObject("categories")
        assertFalse(cats.getJSONObject("clipboardVault").getBoolean("included"))
        assertFalse(cats.getJSONObject("clipboardVault").has("clipCount"))
        assertFalse(cats.getJSONObject("volumeHistory").getBoolean("included"))
        assertFalse(cats.getJSONObject("volumeHistory").has("eventCount"))
        assertFalse(cats.getJSONObject("modelWeights").getBoolean("included"))
        assertFalse(cats.getJSONObject("modelWeights").has("weightFileCount"))

        val manifestEntries = manifest.getJSONArray("entries")
        assertEquals(entries.size - 1, manifestEntries.length())
        for (i in 0 until manifestEntries.length()) {
            val item = manifestEntries.getJSONObject(i)
            val entryPath = item.getString("path")
            val rawBytes = entries.first { it.first == entryPath }.second
            assertEquals(rawBytes.size.toLong(), item.getLong("bytes"))
            assertEquals(sha256Hex(rawBytes), item.getString("sha256"))
        }
    }

    @Test
    fun collisionFreeMarkdownPaths_andUrlSanitization_andOptInPrivateLogs() {
        val p1 = DataExportHubController.buildMarkdownZipPath(1, "id/with:bad*chars", "Same/Title?")
        val p2 = DataExportHubController.buildMarkdownZipPath(2, "id/with:bad*chars", "Same/Title?")
        assertNotEquals(p1, p2)
        assertTrue(p1.startsWith("chats/markdown/001_"))
        assertTrue(p2.startsWith("chats/markdown/002_"))
        assertFalse(p1.contains("*"))
        assertFalse(p1.contains("?"))

        val cleanUrl = DataExportHubController.sanitizeUrlForExport("https://user:pass@example.com/file.gguf?token=secret123&dl=1")
        assertFalse(cleanUrl.contains("user:pass"))
        assertFalse(cleanUrl.contains("secret123"))
        assertTrue(cleanUrl.contains("token=REDACTED"))

        val optInOptions = DataExportHubController.ExportOptions(
            includeSettings = false,
            includeChats = false,
            includeMemory = false,
            includeSkillPacksAndSlime = false,
            includeModelsManifest = false,
            includeReports = false,
            includeClipboardVault = true,
            includeVolumeHistory = true
        )
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            DataExportHubController.writeBundleToZip(
                zos = zos,
                options = optInOptions,
                dataSource = buildFakeDataSource(),
                jsonSinkFactory = { w -> JvmStreamingJsonSink(w) }
            )
        }
        val entries = readZipEntriesInOrder(baos.toByteArray()).toMap().mapValues { it.value.toString(Charsets.UTF_8) }
        assertTrue(entries.containsKey("private/clipboard_vault.json"))
        assertTrue(entries.containsKey("private/volume_history.json"))
        assertTrue(entries.getValue("private/clipboard_vault.json").contains("SECRET_CLIPBOARD_NOTE"))
        assertTrue(entries.getValue("private/volume_history.json").contains("Headphone Guard"))

        val manifest = JSONObject(entries.getValue("manifest.json"))
        val cats = manifest.getJSONObject("categories")
        assertTrue(cats.getJSONObject("clipboardVault").getBoolean("included"))
        assertEquals(1, cats.getJSONObject("clipboardVault").getInt("clipCount"))
        assertTrue(cats.getJSONObject("volumeHistory").getBoolean("included"))
        assertEquals(1, cats.getJSONObject("volumeHistory").getInt("eventCount"))
    }

    @Test
    fun singleChatExport_markdownAndJsonSinkAndFilenameSanitizationAndPairedMmproj() {
        val ds = buildFakeDataSource()
        val sessions = ds.listChatSessions()
        val primarySession = sessions.first()
        val msgs = ds.getSessionMessages(primarySession.id)

        // 1. Filename sanitization for Markdown and JSON
        val mdName = DataExportHubController.buildSingleChatFileName(
            title = "  Vision / Debug: Qwen*3.5?  ",
            format = DataExportHubController.SingleChatFormat.MARKDOWN,
            nowMs = 1_735_000_000_000L
        )
        val jsonName = DataExportHubController.buildSingleChatFileName(
            title = "///",
            format = DataExportHubController.SingleChatFormat.JSON,
            nowMs = 1_735_000_000_000L
        )
        assertTrue(mdName.startsWith("ferrite-chat-Vision-Debug-Qwen-3.5-"))
        assertTrue(mdName.endsWith(".md"))
        assertFalse(mdName.contains("*"))
        assertFalse(mdName.contains("?"))
        assertTrue(jsonName.startsWith("ferrite-chat-chat-"))
        assertTrue(jsonName.endsWith(".json"))

        // 2. Single-chat Markdown formatting (headers, thinking details, attachment, tok/s, empty session)
        val mdText = DataExportHubController.formatSessionMarkdown(primarySession, msgs)
        assertTrue(mdText.contains("# Daily Notes"))
        assertTrue(mdText.contains("> Attachment: battery.png"))
        assertTrue(mdText.contains("<summary>Reasoning Trace</summary>"))
        assertTrue(mdText.contains("Checking idle wakeups"))
        assertTrue(mdText.contains("18.4 tok/s"))
        assertTrue(mdText.contains("_Sources: Android Power Doc_"))

        val emptyMd = DataExportHubController.formatSessionMarkdown(
            primarySession.copy(title = "", messageCount = 0),
            emptyList()
        )
        assertTrue(emptyMd.contains("# Offline Chat"))
        assertTrue(emptyMd.contains("_No messages recorded in this session._"))

        // 3. Single-chat JsonWriter streaming via ExportJsonSink
        val sw = StringWriter()
        val sink = JvmStreamingJsonSink(sw)
        DataExportHubController.writeSingleChatJson(
            jw = sink,
            session = primarySession,
            messages = msgs,
            exportedAtMs = 1_735_000_123_000L
        )
        val parsed = JSONObject(sw.toString())
        assertEquals(DataExportHubController.BUNDLE_SCHEMA_VERSION, parsed.getInt("schemaVersion"))
        assertEquals(1_735_000_123_000L, parsed.getLong("exportedAtMs"))
        val sessionObj = parsed.getJSONObject("session")
        assertEquals("sess_alpha_1", sessionObj.getString("id"))
        assertEquals(2, sessionObj.getInt("messageCount"))
        val msgArr = sessionObj.getJSONArray("messages")
        assertEquals(2, msgArr.length())
        assertEquals("Checking idle wakeups", msgArr.getJSONObject(1).getString("thinking"))
        assertEquals("Android Power Doc", msgArr.getJSONObject(1).getJSONArray("ragSources").getString(0))

        // 4. Paired mmproj metadata & redaction preserved cleanly
        val manifestClean = DataExportHubController.redactSecretsFromJsonObject(ds.buildModelsManifestJson())
        assertFalse(manifestClean.has("asm_hf_bearer_token"))
        val modelEntry = manifestClean.getJSONArray("models").getJSONObject(0)
        assertEquals("mmproj-Qwen3.5-0.8B-F16.gguf", modelEntry.getString("pairedMmprojFileName"))
        assertEquals(210_000_000L, modelEntry.getLong("pairedMmprojBytes"))
    }

    @Test
    fun chunkedBinaryCopy_throttlesProgressAndHonorsCancellation() {
        val payload = ByteArray(48 * 1024) { idx -> ((idx * 31) and 0xFF).toByte() }
        val output = ByteArrayOutputStream()
        val notifyCount = AtomicInteger(0)
        val fakeClockMs = longArrayOf(1000L)
        val lastPct = intArrayOf(-1)

        val copied = DataExportHubController.copyStreamChunkedWithProgress(
            input = ByteArrayInputStream(payload),
            output = output,
            totalBytes = payload.size.toLong(),
            chunkSizeBytes = 4096,
            minNotifyIntervalMs = 120L,
            clockMs = {
                fakeClockMs[0] += 40L
                fakeClockMs[0]
            }
        ) { _, _, pct, _ ->
            notifyCount.incrementAndGet()
            lastPct[0] = pct
        }

        assertEquals(payload.size.toLong(), copied)
        assertTrue(payload.contentEquals(output.toByteArray()))
        assertEquals(100, lastPct[0])
        // 12 chunks * 40ms = 480ms; at 120ms throttle + final completion, updates stay strictly bounded (<= 5)
        assertTrue(notifyCount.get() in 2..6)

        // Cooperative cancel mid-stream must throw CancellationException
        val cancelAtChunk = AtomicInteger(0)
        var threwCancel = false
        try {
            DataExportHubController.copyStreamChunkedWithProgress(
                input = ByteArrayInputStream(payload),
                output = ByteArrayOutputStream(),
                totalBytes = payload.size.toLong(),
                chunkSizeBytes = 4096,
                cancelCheck = { cancelAtChunk.incrementAndGet() > 3 }
            )
        } catch (_: CancellationException) {
            threwCancel = true
        }
        assertTrue(threwCancel)
    }

    @Test
    fun optInModelWeights_streamsAllModelsAndMmprojAsStoredEntriesWithChecksums() {
        val tempDir = Files.createTempDirectory("ferrite_weights_export_test").toFile()
        try {
            val ggufBytes = ByteArray(18_432) { idx -> (idx * 17 and 0xFF).toByte() }
            val litertBytes = ByteArray(12_288) { idx -> (idx * 29 and 0xFF).toByte() }
            val mmprojBytes = ByteArray(6_144) { idx -> (idx * 13 and 0xFF).toByte() }
            val activeBytes = ByteArray(4_096) { 0x5A.toByte() }

            val ggufFile = File(tempDir, "Qwen3.5-0.8B-Q4_K_M.gguf").apply { writeBytes(ggufBytes) }
            val litertFile = File(tempDir, "gemma-4-E2B-it.litertlm").apply { writeBytes(litertBytes) }
            val mmprojFile = File(tempDir, "mmproj-Qwen3.5-0.8B-F16.gguf").apply { writeBytes(mmprojBytes) }
            val activeFile = File(tempDir, "downloading-model.gguf").apply { writeBytes(activeBytes) }
            val partFile = File(tempDir, "incomplete.gguf.part").apply { writeBytes(activeBytes) }

            val baseSource = buildFakeDataSource()
            val weightsSource = object : DataExportHubController.BundleDataSource by baseSource {
                override fun listModelWeightFilesForExport(): List<DataExportHubController.ModelWeightExportItem> = listOf(
                    DataExportHubController.ModelWeightExportItem(file = ggufFile, isMmproj = false),
                    DataExportHubController.ModelWeightExportItem(file = litertFile, isMmproj = false),
                    DataExportHubController.ModelWeightExportItem(file = mmprojFile, isMmproj = true),
                    // Duplicate shared mmproj entry must be deduplicated cleanly without ZipException
                    DataExportHubController.ModelWeightExportItem(file = mmprojFile, isMmproj = true),
                    // Active transfer and .part must be skipped
                    DataExportHubController.ModelWeightExportItem(file = activeFile, isMmproj = false, skippedBecauseActiveTransfer = true),
                    DataExportHubController.ModelWeightExportItem(file = partFile, isMmproj = false)
                )
            }

            val opts = DataExportHubController.ExportOptions(
                includeSettings = false,
                includeChats = false,
                includeMemory = false,
                includeSkillPacksAndSlime = false,
                includeModelsManifest = true,
                includeReports = false,
                includeClipboardVault = false,
                includeVolumeHistory = false,
                includeModelWeights = true
            )
            assertTrue(opts.anyCategorySelected())

            val baos = ByteArrayOutputStream()
            val summary = ZipOutputStream(baos).use { zos ->
                DataExportHubController.writeBundleToZip(
                    zos = zos,
                    options = opts,
                    dataSource = weightsSource,
                    jsonSinkFactory = { w -> JvmStreamingJsonSink(w) }
                )
            }

            assertEquals(2, summary.modelWeightFileCount)
            assertEquals(1, summary.modelMmprojFileCount)
            assertEquals(listOf("downloading-model.gguf"), summary.skippedActiveWeightFiles)

            val methodsByPath = mutableMapOf<String, Int>()
            val crcsByPath = mutableMapOf<String, Long>()
            val contentsByPath = mutableMapOf<String, ByteArray>()
            val orderedPaths = mutableListOf<String>()

            ZipInputStream(ByteArrayInputStream(baos.toByteArray())).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    orderedPaths.add(entry.name)
                    methodsByPath[entry.name] = entry.method
                    crcsByPath[entry.name] = entry.crc
                    contentsByPath[entry.name] = zis.readBytes()
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            assertEquals("manifest.json", orderedPaths.last())
            assertFalse(contentsByPath.containsKey("models/weights/downloading-model.gguf"))
            assertFalse(contentsByPath.containsKey("models/weights/incomplete.gguf.part"))

            val expectedFiles = mapOf(
                "models/weights/Qwen3.5-0.8B-Q4_K_M.gguf" to ggufBytes,
                "models/weights/gemma-4-E2B-it.litertlm" to litertBytes,
                "models/weights/mmproj-Qwen3.5-0.8B-F16.gguf" to mmprojBytes
            )
            for ((path, expectedBytes) in expectedFiles) {
                assertEquals(ZipEntry.STORED, methodsByPath[path])
                assertTrue(expectedBytes.contentEquals(contentsByPath.getValue(path)))
                val expectedCrc = CRC32().apply { update(expectedBytes) }.value
                assertEquals(expectedCrc, crcsByPath[path])
            }

            val manifest = JSONObject(contentsByPath.getValue("manifest.json").toString(Charsets.UTF_8))
            val weightsCat = manifest.getJSONObject("categories").getJSONObject("modelWeights")
            assertTrue(weightsCat.getBoolean("included"))
            assertEquals("STORED", weightsCat.getString("packagingMode"))
            assertEquals(2, weightsCat.getInt("weightFileCount"))
            assertEquals(1, weightsCat.getInt("pairedMmprojCount"))
            assertEquals("downloading-model.gguf", weightsCat.getJSONArray("skippedActiveTransfers").getString(0))
            assertTrue(manifest.getJSONObject("categories").getJSONObject("modelsManifest").getBoolean("weightsBinariesIncluded"))

            val manifestEntries = manifest.getJSONArray("entries")
            for (i in 0 until manifestEntries.length()) {
                val rec = manifestEntries.getJSONObject(i)
                val p = rec.getString("path")
                val raw = contentsByPath.getValue(p)
                assertEquals(raw.size.toLong(), rec.getLong("bytes"))
                assertEquals(sha256Hex(raw), rec.getString("sha256"))
            }

            // Cooperative cancellation during Pass 1 CRC-32 calculation
            val checks = AtomicInteger(0)
            var crcCanceled = false
            try {
                DataExportHubController.computeFileCrc32AndSize(
                    file = ggufFile,
                    chunkSizeBytes = 4096,
                    cancelCheck = { checks.incrementAndGet() > 2 }
                )
            } catch (_: CancellationException) {
                crcCanceled = true
            }
            assertTrue(crcCanceled)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
