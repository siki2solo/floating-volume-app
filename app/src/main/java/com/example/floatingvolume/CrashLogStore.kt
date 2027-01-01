package com.example.floatingvolume

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Process-wide sanitized crash ring buffer (max 3 entries) stored privately in
 * filesDir/crash_log.txt. Strips Bearer tokens, API keys, PINs, and internal
 * sandbox paths before persisting.
 */
object CrashLogStore {

    const val CRASH_LOG_FILE = "crash_log.txt"
    const val MAX_CRASH_ENTRIES = 3
    private const val ENTRY_SEPARATOR = "\n---FERRITE-CRASH-ENTRY---\n"

    private val BEARER_REGEX = Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{6,}")
    private val TOKEN_KV_REGEX = Regex("(?i)(token|pin|passphrase|password|secret|authorization|hf_token|mcp_bearer_token)\\s*[:=]\\s*\\S+")
    private val HEX_SECRET_REGEX = Regex("\\b[0-9a-fA-F]{32,}\\b")
    private val USER_PATH_REGEX = Regex("/data/user/\\d+/[^/\\s]+")

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val appCtx = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    val file = File(appCtx.filesDir, CRASH_LOG_FILE)
                    recordThrowableToFile(file, thread.name, throwable)
                }
                previous?.uncaughtException(thread, throwable)
            }
            installed = true
        }
    }

    fun scrubCrashTrace(raw: String, maxChars: Int = 3500): String {
        if (raw.isBlank()) return ""
        var out = raw
        out = BEARER_REGEX.replace(out) { m -> m.groupValues[1] + "[REDACTED]" }
        out = TOKEN_KV_REGEX.replace(out) { m -> m.groupValues[1] + "=[REDACTED]" }
        out = HEX_SECRET_REGEX.replace(out, "[HEX_REDACTED]")
        out = USER_PATH_REGEX.replace(out, "/data/user/[UID]/[APP]")
        return if (out.length > maxChars) out.take(maxChars) + "\n...[truncated]" else out
    }

    fun appendEntry(existingContent: String, sanitizedEntry: String, maxEntries: Int = MAX_CRASH_ENTRIES): String {
        val parts = existingContent
            .split(ENTRY_SEPARATOR)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        parts.add(sanitizedEntry.trim())
        val trimmed = if (parts.size > maxEntries) parts.takeLast(maxEntries) else parts
        return trimmed.joinToString(ENTRY_SEPARATOR)
    }

    @Synchronized
    fun recordThrowableToFile(file: File, threadName: String, throwable: Throwable, timestampMs: Long = System.currentTimeMillis()) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        val header = "[$stamp] thread=$threadName exception=${throwable.javaClass.simpleName}"
        val raw = "$header\n${sw}"
        val clean = scrubCrashTrace(raw)
        val prev = if (file.exists()) runCatching { file.readText() }.getOrDefault("") else ""
        val next = appendEntry(prev, clean, MAX_CRASH_ENTRIES)
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(next)
        tmp.setReadable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(false, false)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(file)) {
            file.writeText(next)
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
            runCatching { tmp.delete() }
        }
    }

    fun readLogs(context: Context): List<String> {
        val file = File(context.filesDir, CRASH_LOG_FILE)
        if (!file.exists()) return emptyList()
        val raw = runCatching { file.readText() }.getOrDefault("")
        if (raw.isBlank()) return emptyList()
        return raw.split(ENTRY_SEPARATOR)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .reversed()
    }

    fun clearLogs(context: Context): Boolean {
        val file = File(context.filesDir, CRASH_LOG_FILE)
        return if (file.exists()) runCatching { file.delete() }.getOrDefault(false) else true
    }
}
