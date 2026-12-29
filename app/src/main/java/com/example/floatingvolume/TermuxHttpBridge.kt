package com.example.floatingvolume

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in loopback-only HTTP bridge for Termux CLI (strictly OFF by default).
 * Binds ONLY to InetAddress.getLoopbackAddress() (127.0.0.1), prefers port 18422 with
 * ephemeral port 0 fallback on BindException. Enforces:
 * - 5000ms socket read timeout
 * - Strict Host header check (127.0.0.1 / localhost only — blocks DNS rebinding)
 * - Exact Content-Length reading capped at 16 KB
 * - Constant-time Bearer token check (401 on missing/wrong/revoked token)
 * - Connection: close and 256 KB output cap
 */
class TermuxHttpBridge(
    private val context: Context,
    private val transportClientProvider: () -> DaemonTransportClient?
) {

    data class HttpRequestHeader(
        val method: String,
        val path: String,
        val headers: Map<String, String>
    )

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    var activePort: Int = 0
        private set

    private var acceptExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteTermuxAccept").apply { isDaemon = true }
    }
    private val workerSeq = java.util.concurrent.atomic.AtomicInteger(1)
    private var workerExecutor = Executors.newFixedThreadPool(MAX_BRIDGE_WORKERS) { r ->
        Thread(r, "FerriteTermuxWorker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
    }

    fun isRunning(): Boolean = running.get() && serverSocket?.isClosed == false

    @Synchronized
    fun start(): Int {
        if (isRunning()) return activePort
        val loopback = InetAddress.getLoopbackAddress()
        val ss = try {
            ServerSocket(DEFAULT_PORT, 16, loopback)
        } catch (_: BindException) {
            ServerSocket(0, 16, loopback)
        }
        serverSocket = ss
        activePort = ss.localPort
        running.set(true)
        // Ensure a 256-bit token exists in noBackupFilesDir/broker_registry/termux_bridge_token
        BrokerAuthRegistry.getOrCreateTermuxToken(context)

        if (acceptExecutor.isShutdown) {
            acceptExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "FerriteTermuxAccept").apply { isDaemon = true }
            }
        }
        if (workerExecutor.isShutdown) {
            workerExecutor = Executors.newFixedThreadPool(MAX_BRIDGE_WORKERS) { r ->
                Thread(r, "FerriteTermuxWorker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
            }
        }
        acceptExecutor.execute {
            while (running.get()) {
                val sock = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    workerExecutor.execute { handleClient(sock) }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    runCatching { sock.close() }
                }
            }
        }
        return activePort
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        activePort = 0
    }

    @Synchronized
    fun shutdown() {
        stop()
        runCatching { acceptExecutor.shutdownNow() }
        runCatching { workerExecutor.shutdownNow() }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            runCatching { sock.soTimeout = SOCKET_READ_TIMEOUT_MS }
            val out = sock.getOutputStream()
            try {
                val inp = BufferedInputStream(sock.getInputStream(), 8192)
                val (hdr, parseErr) = readHttpHeaderWithReason(inp)
                if (hdr == null) {
                    writeJsonResponse(out, 400, "Bad Request", JSONObject().put("error", parseErr ?: "Malformed HTTP request"))
                    return
                }
                if (hasDisallowedOriginHeader(hdr.headers)) {
                    writeJsonResponse(out, 403, "Forbidden", JSONObject().put("error", "Cross-origin requests forbidden"))
                    return
                }
                val hostHeader = hdr.headers["host"]
                if (!isValidLoopbackHostHeader(hostHeader, activePort)) {
                    writeJsonResponse(out, 403, "Forbidden", JSONObject().put("error", "Invalid Host header"))
                    return
                }

                if (AppLockManager.isDuressSessionActive()) {
                    val (code, reason, json) = buildDuressOfflineResponse(hdr.method, hdr.path, activePort)
                    writeJsonResponse(out, code, reason, json)
                    return
                }

                if (hdr.method == "GET" && hdr.path == "/status") {
                    val connected = transportClientProvider()?.isConnected() == true
                    writeJsonResponse(out, 200, "OK", JSONObject().apply {
                        put("bridge", "running")
                        put("port", activePort)
                        put("uid2000Connected", connected)
                    })
                    return
                }

                if (hdr.method != "POST" || hdr.path != "/exec") {
                    writeJsonResponse(out, 404, "Not Found", JSONObject().put("error", "Route not found"))
                    return
                }

                val expectedToken = BrokerAuthRegistry.readTermuxTokenIfExists(context)
                val authHeader = hdr.headers["authorization"]
                if (!verifyBearerHeader(expectedToken, authHeader)) {
                    BrokerAuthRegistry.recordAudit("termux-loopback", "/exec (unauthorized)", 401, "UNAUTHORIZED")
                    writeJsonResponse(out, 401, "Unauthorized", JSONObject().put("error", "Missing or invalid Bearer token"))
                    return
                }

                val contentLenRaw = hdr.headers["content-length"]?.trim()
                val contentLen = contentLenRaw?.toIntOrNull()
                if (contentLen == null || contentLen < 0) {
                    writeJsonResponse(out, 411, "Length Required", JSONObject().put("error", "Valid Content-Length required"))
                    return
                }
                if (contentLen > MAX_BODY_BYTES) {
                    writeJsonResponse(out, 413, "Payload Too Large", JSONObject().put("error", "Request body exceeds 1 MB cap"))
                    return
                }

                val bodyBytes = readExactBytes(inp, contentLen)
                val bodyText = String(bodyBytes, Charsets.UTF_8)
                val command = extractCommandFromBody(bodyText)
                if (command.isBlank() || command.contains('\u0000') || command.toByteArray(Charsets.UTF_8).size > MAX_COMMAND_BYTES) {
                    writeJsonResponse(out, 400, "Bad Request", JSONObject().put("error", "Invalid, empty, or oversized command (16 KB cap)"))
                    return
                }

                val transport = transportClientProvider()
                if (transport == null || !transport.isConnected()) {
                    BrokerAuthRegistry.recordAudit("termux-loopback", command, -1, "DAEMON_NOT_RUNNING", expectedToken)
                    writeJsonResponse(out, 503, "Service Unavailable", JSONObject().put("error", "UID 2000 engine is stopped"))
                    return
                }

                val res = transport.executeShellV2(command, timeoutMs = EXEC_TIMEOUT_MS, maxOutputBytes = MAX_OUTPUT_BYTES)
                val statusLabel = if (res.timedOut) "TIMEOUT" else if (res.exitCode == 0) "OK" else "EXIT_${res.exitCode}"
                BrokerAuthRegistry.recordAudit("termux-loopback", command, res.exitCode, statusLabel, expectedToken)

                val json = JSONObject().apply {
                    put("exitCode", res.exitCode)
                    put("stdout", capUtf8(res.stdout, MAX_OUTPUT_BYTES))
                    put("stderr", capUtf8(res.stderr.ifBlank { res.errorMessage.orEmpty() }, MAX_OUTPUT_BYTES))
                    put("truncated", res.truncated)
                    put("timedOut", res.timedOut)
                }
                writeJsonResponse(out, 200, "OK", json)
            } catch (t: Throwable) {
                runCatching {
                    writeJsonResponse(out, 500, "Internal Server Error", JSONObject().put("error", t.javaClass.simpleName))
                }
            }
        }
    }

    private fun readHttpHeaderWithReason(inp: InputStream): Pair<HttpRequestHeader?, String?> {
        val raw = ByteArrayOutputStream()
        var matched = 0
        while (raw.size() < MAX_HEADER_BYTES) {
            val b = inp.read()
            if (b < 0) return null to "Malformed HTTP request"
            raw.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                matched == 1 && b == '\n'.code -> 2
                matched == 3 && b == '\n'.code -> 4
                else -> 0
            }
            if (matched == 4) break
        }
        if (matched != 4) return null to "Header exceeds maximum size"
        return parseHttpRequestHeaderWithReason(String(raw.toByteArray(), Charsets.ISO_8859_1))
    }

    private fun readExactBytes(inp: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val r = inp.read(out, offset, length - offset)
            if (r < 0) throw IOException("Unexpected EOF reading HTTP body")
            offset += r
        }
        return out
    }

    private fun writeJsonResponse(out: java.io.OutputStream, code: Int, reason: String, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        out.write(headers)
        out.write(bytes)
        out.flush()
    }

    private fun capUtf8(raw: String, maxBytes: Int): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= maxBytes) raw else String(bytes, 0, maxBytes, Charsets.UTF_8)
    }

    companion object {
        const val DEFAULT_PORT = 18422
        const val MAX_BRIDGE_WORKERS = 4
        const val SOCKET_READ_TIMEOUT_MS = 5000
        const val MAX_HEADER_BYTES = 8192
        const val MAX_BODY_BYTES = 1_048_576
        const val MAX_COMMAND_BYTES = 16 * 1024
        const val MAX_OUTPUT_BYTES = 256 * 1024
        const val EXEC_TIMEOUT_MS = 20_000L

        /**
         * Pure-JVM testable Duress Decoy offline response (no stack traces, no token leakage).
         */
        fun buildDuressOfflineResponse(method: String, path: String, port: Int): Triple<Int, String, JSONObject> {
            return if (method == "GET" && path == "/status") {
                Triple(
                    503,
                    "Service Unavailable",
                    JSONObject().apply {
                        put("bridge", "offline")
                        put("port", port)
                        put("uid2000Connected", false)
                    }
                )
            } else {
                Triple(
                    503,
                    "Service Unavailable",
                    JSONObject().put("error", "UID 2000 engine is stopped")
                )
            }
        }

        fun parseHttpRequestHeader(raw: String): HttpRequestHeader? {
            return parseHttpRequestHeaderWithReason(raw).first
        }

        fun parseHttpRequestHeaderWithReason(raw: String): Pair<HttpRequestHeader?, String?> {
            val lines = raw.split("\r\n")
            val reqLine = lines.firstOrNull()?.trim().orEmpty()
            val parts = reqLine.split(' ')
            if (parts.size < 2) return null to "Malformed HTTP request line"
            val method = parts[0].uppercase(Locale.ROOT)
            val path = parts[1].substringBefore('?')
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.isBlank()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val value = line.substring(colon + 1).trim()
                if (key == "transfer-encoding") return null to "Transfer-Encoding not permitted"
                if (key == "content-length" && headers.containsKey("content-length")) {
                    return null to "Duplicate Content-Length"
                }
                headers[key] = value
            }
            return HttpRequestHeader(method, path, headers) to null
        }

        /** Blocks browser-originated CSRF requests carrying any Origin header. */
        fun hasDisallowedOriginHeader(headers: Map<String, String>): Boolean {
            return headers.keys.any { it.equals("origin", ignoreCase = true) }
        }

        /** Strict Host header guard requiring explicit loopback host:port when expectedPort > 0. */
        fun isValidLoopbackHostHeader(hostHeader: String?, expectedPort: Int): Boolean {
            if (hostHeader.isNullOrBlank()) return false
            val h = hostHeader.trim().lowercase(Locale.ROOT)
            val allowed = if (expectedPort > 0) {
                setOf("127.0.0.1:$expectedPort", "localhost:$expectedPort")
            } else {
                setOf("127.0.0.1", "localhost")
            }
            return h in allowed
        }

        /** Constant-time Bearer token check (returns false on missing/wrong/revoked token). */
        fun verifyBearerHeader(expectedToken: String?, authHeader: String?): Boolean {
            if (expectedToken.isNullOrBlank() || authHeader.isNullOrBlank()) return false
            val parts = authHeader.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return false
            return BrokerAuthRegistry.constantTimeEquals(expectedToken, parts[1].trim())
        }

        fun extractCommandFromBody(body: String): String {
            val trimmed = body.trim()
            if (trimmed.startsWith("{")) {
                val parsed = runCatching { JSONObject(trimmed).optString("command", "") }.getOrNull()
                if (!parsed.isNullOrBlank()) return parsed
            }
            return body
        }

        /**
         * Generates the POSIX curl wrapper script for Termux CLI (never uses "content call").
         */
        fun buildTermuxHelperScript(port: Int, token: String): String {
            val safePort = if (port in 1..65535) port else DEFAULT_PORT
            val safeToken = token.replace("'", "'\\''")
            val dollar = '$'
            return """#!/data/data/com.termux/files/usr/bin/sh
# Ferrite UID 2000 Loopback Bridge CLI (POSIX curl via loopback)
set -eu
PORT="${safePort}"
TOKEN='${safeToken}'
if [ "${dollar}#" -eq 0 ]; then
  echo "Usage: ferrite-adb <shell command...>" >&2
  exit 2
fi
CMD="${dollar}*"
exec curl -sS --max-time 25 \
  -H "Host: 127.0.0.1:${dollar}PORT" \
  -H "Authorization: Bearer ${dollar}TOKEN" \
  -H "Content-Type: text/plain; charset=utf-8" \
  --data-binary "${dollar}CMD" \
  "http://127.0.0.1:${dollar}PORT/exec"
"""
        }
    }
}
