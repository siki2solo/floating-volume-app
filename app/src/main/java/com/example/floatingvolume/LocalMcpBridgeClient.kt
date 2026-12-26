package com.example.floatingvolume

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownServiceException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * FloatingVolume v6.0 Wave 2 Opt-In Local MCP Streamable HTTP Client (Guard #3).
 *
 * - Disabled by default; pure HttpURLConnection off the main thread with strict connect/read timeouts.
 * - Sends Accept: application/json, text/event-stream and persists/forwards Mcp-Session-Id.
 * - Cleartext HTTP permitted ONLY for localhost / 127.0.0.1 via res/xml/network_security_config.xml;
 *   surfaces a clear HTTPS/localhost hint if a LAN IP rejects cleartext.
 * - Strictly redacts mcp_bearer_token from Diagnostics and JSON Backups.
 */
class LocalMcpBridgeClient {

    data class McpResponse(
        val ok: Boolean,
        val summary: String,
        val rawJson: JSONObject? = null
    )

    data class McpAuditEntry(
        val timestampMs: Long,
        val method: String,
        val toolName: String,
        val ok: Boolean,
        val detail: String
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteMcpBridge").apply { isDaemon = true }
    }
    private val rpcId = AtomicInteger(1)
    private val auditRing = ArrayDeque<McpAuditEntry>()

    @Volatile
    var onApproveToolCall: ((toolName: String, argsJson: String) -> Boolean)? = null

    @Volatile
    private var sessionId: String? = null

    private fun recordAudit(method: String, toolName: String, ok: Boolean, detail: String) {
        val redacted = SecretBoundaryGuard.redactText(detail).take(160)
        synchronized(auditRing) {
            while (auditRing.size >= MAX_AUDIT) {
                auditRing.removeFirst()
            }
            auditRing.addLast(
                McpAuditEntry(
                    timestampMs = System.currentTimeMillis(),
                    method = method,
                    toolName = toolName.take(64),
                    ok = ok,
                    detail = redacted
                )
            )
        }
    }

    fun getAuditLog(): List<McpAuditEntry> = synchronized(auditRing) { auditRing.toList().reversed() }

    fun clearAuditLog() = synchronized(auditRing) { auditRing.clear() }

    fun testConnectionAsync(prefs: SharedPreferences, onDone: (McpResponse) -> Unit) {
        executor.execute {
            val res = initializeAndListSync(prefs)
            onDone(res)
        }
    }

    fun initializeAndListSync(prefs: SharedPreferences): McpResponse {
        if (AppLockManager.isDuressSessionActive()) {
            return McpResponse(false, "MCP Bridge is unavailable in this session.")
        }
        val initParams = JSONObject().apply {
            put("protocolVersion", "2025-03-26")
            put("capabilities", JSONObject())
            put("clientInfo", JSONObject().apply {
                put("name", "FloatingVolume")
                put("version", "7.6")
            })
        }
        val initRes = postJsonRpcSync(prefs, "initialize", initParams)
        if (!initRes.ok) {
            recordAudit("initialize", "-", false, initRes.summary)
            return initRes
        }
        val listRes = listToolsSync(prefs)
        recordAudit("initialize", "tools/list", listRes.ok, listRes.summary)
        return if (listRes.ok) {
            McpResponse(true, "Connected · ${listRes.summary}", listRes.rawJson)
        } else {
            McpResponse(true, "Initialized MCP session (tools/list: ${listRes.summary})", initRes.rawJson)
        }
    }

    fun listToolsSync(prefs: SharedPreferences): McpResponse {
        val res = postJsonRpcSync(prefs, "tools/list", JSONObject())
        if (!res.ok) return res
        val tools = res.rawJson?.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
        if (tools.length() == 0) {
            return McpResponse(true, "0 remote MCP tools advertised.", res.rawJson)
        }
        val names = buildList {
            for (i in 0 until minOf(tools.length(), 12)) {
                val t = tools.optJSONObject(i) ?: continue
                val n = t.optString("name", "").trim()
                val d = t.optString("description", "").trim().take(48)
                if (n.isNotBlank()) add(if (d.isNotBlank()) "$n ($d)" else n)
            }
        }
        return McpResponse(true, "${tools.length()} MCP tool(s): ${names.joinToString(", ")}", res.rawJson)
    }

    fun callToolSync(prefs: SharedPreferences, toolName: String, argsJson: String): McpResponse {
        if (AppLockManager.isDuressSessionActive()) {
            return McpResponse(false, "MCP Bridge is unavailable in this session.")
        }
        if (toolName.isBlank()) return McpResponse(false, "MCP tool name is empty.")
        val gate = onApproveToolCall
        if (gate != null && !gate(toolName, argsJson)) {
            val denied = McpResponse(false, "MCP tool '$toolName' declined by user approval gate.")
            recordAudit("tools/call", toolName, false, denied.summary)
            return denied
        }
        val argsObj = runCatching { JSONObject(argsJson) }.getOrElse { JSONObject() }
        val params = JSONObject().apply {
            put("name", toolName)
            put("arguments", argsObj)
        }
        val res = postJsonRpcSync(prefs, "tools/call", params)
        if (!res.ok) {
            recordAudit("tools/call", toolName, false, res.summary)
            return res
        }
        val contentArr = res.rawJson?.optJSONObject("result")?.optJSONArray("content")
        val text = if (contentArr != null && contentArr.length() > 0) {
            buildString {
                for (i in 0 until contentArr.length()) {
                    val item = contentArr.optJSONObject(i) ?: continue
                    val t = item.optString("text", "")
                    if (t.isNotBlank()) appendLine(t)
                }
            }.trim()
        } else {
            res.rawJson?.optJSONObject("result")?.toString().orEmpty()
        }
        val finalMsg = text.ifBlank { "MCP tool '$toolName' completed." }.take(1200)
        recordAudit("tools/call", toolName, true, finalMsg)
        return McpResponse(true, finalMsg, res.rawJson)
    }

    @Volatile
    private var lastEndpoint: String = ""

    private fun isBlockedMetadataHost(host: String): Boolean {
        val h = host.trim().lowercase(java.util.Locale.ROOT).removePrefix("[").removeSuffix("]")
        return h == "169.254.169.254" || h.startsWith("fe80:") || h == "metadata.google.internal"
    }

    private fun postJsonRpcSync(
        prefs: SharedPreferences,
        method: String,
        params: JSONObject
    ): McpResponse {
        if (AppLockManager.isDuressSessionActive()) {
            sessionId = null
            lastEndpoint = ""
            return McpResponse(false, "MCP Bridge is unavailable in this session.")
        }
        val endpoint = prefs.getString(KEY_MCP_ENDPOINT, DEFAULT_MCP_ENDPOINT)?.trim().orEmpty()
        if (endpoint != lastEndpoint) {
            sessionId = null
            lastEndpoint = endpoint
        }
        val urlCheck = ModelUrlPolicy.evaluateModelUrl(endpoint)
        if (urlCheck !is ModelUrlPolicy.UrlCheckResult.Allowed) {
            return McpResponse(false, "Invalid MCP endpoint URL. Use http://127.0.0.1:8787/mcp or https://...")
        }
        val parsedUrl = runCatching { URL(endpoint) }.getOrNull()
            ?: return McpResponse(false, "Malformed MCP endpoint URL.")
        if (isBlockedMetadataHost(parsedUrl.host)) {
            return McpResponse(false, "Blocked link-local or metadata host.")
        }
        val token = NoBackupSecretStore.readMcpBearerToken(prefs)
        val payload = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", rpcId.getAndIncrement())
            put("method", method)
            put("params", params)
        }.toString()

        var conn: HttpURLConnection? = null
        return try {
            conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                // Guard #3: Modern Streamable HTTP MCP Accept + Mcp-Session-Id headers
                setRequestProperty("Accept", "application/json, text/event-stream")
                sessionId?.takeIf { it.isNotBlank() }?.let { sid ->
                    setRequestProperty("Mcp-Session-Id", sid)
                }
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            conn.outputStream.use { os ->
                os.write(payload.toByteArray(Charsets.UTF_8))
            }

            conn.getHeaderField("Mcp-Session-Id")?.trim()?.takeIf { it.isNotBlank() }?.let { sid ->
                sessionId = sid
            }

            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                return McpResponse(false, "MCP redirect blocked (HTTP $code) to prevent token leakage.")
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) {
                stream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8 * 1024)
                    var total = 0
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        total += r
                        if (total > MAX_RESPONSE_BYTES) {
                            throw java.io.IOException("MCP response exceeded 512 KB cap")
                        }
                        out.write(buf, 0, r)
                    }
                    String(out.toByteArray(), Charsets.UTF_8)
                }
            } else ""

            if (code !in 200..299) {
                return McpResponse(false, "MCP HTTP $code: ${body.take(160)}")
            }

            val jsonObj = parseJsonOrSse(body)
            if (jsonObj == null) {
                return McpResponse(false, "MCP returned non-JSON body: ${body.take(120)}")
            }
            val errObj = jsonObj.optJSONObject("error")
            if (errObj != null) {
                val msg = errObj.optString("message", "Unknown MCP error")
                return McpResponse(false, "MCP error: $msg", jsonObj)
            }
            McpResponse(true, "OK", jsonObj)
        } catch (e: UnknownServiceException) {
            // Guard #3: Clear HTTPS/localhost hint when a LAN IP rejects cleartext HTTP
            McpResponse(
                false,
                "Cleartext HTTP is only allowed on localhost/127.0.0.1. Use https:// for LAN hosts or forward via 'adb reverse tcp:8787 tcp:8787' and use http://127.0.0.1:8787/mcp."
            )
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("CLEARTEXT", ignoreCase = true)) {
                McpResponse(
                    false,
                    "Cleartext HTTP blocked for non-localhost host. Switch to https:// or use http://127.0.0.1:<port>/mcp."
                )
            } else {
                McpResponse(false, "MCP request failed: ${e.javaClass.simpleName}: ${msg.take(120)}")
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseJsonOrSse(body: String): JSONObject? {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            return runCatching { JSONObject(trimmed) }.getOrNull()
        }
        // Parse text/event-stream data: {...} lines
        var lastJson: JSONObject? = null
        for (line in trimmed.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("data:")) {
                val payload = l.removePrefix("data:").trim()
                if (payload.startsWith("{")) {
                    runCatching { JSONObject(payload) }.getOrNull()?.let { lastJson = it }
                }
            }
        }
        return lastJson
    }

    companion object {
        const val KEY_MCP_ENABLED = "v60_mcp_enabled"
        const val KEY_MCP_ENDPOINT = "v60_mcp_endpoint"
        const val KEY_MCP_BEARER_TOKEN = "mcp_bearer_token"
        const val DEFAULT_MCP_ENDPOINT = "http://127.0.0.1:8787/mcp"
        const val MAX_AUDIT = 25
        private const val MAX_RESPONSE_BYTES = 512 * 1024
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 12000

        fun isEnabled(prefs: SharedPreferences): Boolean {
            return prefs.getBoolean(KEY_MCP_ENABLED, false)
        }

        /**
         * Guard #3: Redacted Diagnostics summary — NEVER exposes mcp_bearer_token.
         */
        fun redactedDiagnosticsSummary(prefs: SharedPreferences): String {
            val enabled = isEnabled(prefs)
            val endpoint = prefs.getString(KEY_MCP_ENDPOINT, DEFAULT_MCP_ENDPOINT).orEmpty().ifBlank { DEFAULT_MCP_ENDPOINT }
            val hasToken = NoBackupSecretStore.hasMcpBearerToken(prefs)
            val tokenState = if (hasToken) "configured (redacted)" else "not set"
            return "MCP Bridge: ${if (enabled) "ON" else "OFF"} · Endpoint: $endpoint · Token: $tokenState"
        }
    }
}
