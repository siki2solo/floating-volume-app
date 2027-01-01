package com.example.floatingvolume

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale

/**
 * SSRF-proof, cleartext-safe outbound client for the optional Termux Voice ASR worker
 * listening strictly on literal 127.0.0.1:18423.
 *
 * Uses a raw java.net.Socket bound directly to InetAddress.getByAddress(127, 0, 0, 1)
 * so it bypasses Android cleartext HTTP policy checks without touching AndroidManifest.xml,
 * never follows redirects, and eliminates DNS rebinding / SSRF risk.
 */
class LoopbackVoiceAsrClient(
    context: Context,
    private val endpointUrl: String = VoiceLabCore.LOOPBACK_TRANSCRIBE_URL
) : VoiceAsrBackend {

    private val appContext: Context = context.applicationContext

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var cachedToken: String? = null

    override val id: String = "loopback_18423"
    override val displayName: String = "Loopback 127.0.0.1:18423"
    override val kind: AsrBackendKind = AsrBackendKind.LOOPBACK_WORKER

    fun cancelInFlight() {
        val s = activeSocket
        activeSocket = null
        runCatching { s?.close() }
    }

    /**
     * Loads or generates a 32-byte CSPRNG Bearer token at
     * `noBackupFilesDir/broker_registry/voice_asr_token` with 0600 permissions and
     * registers it with LogScrubber immediately so it never appears in logs/exports.
     */
    fun loadOrCreateToken(): String? {
        if (AppLockManager.isDuressSessionActive()) return null
        cachedToken?.let {
            LogScrubber.registerSecret(it)
            return it
        }
        val tokenFile = File(appContext.noBackupFilesDir, VoiceLabCore.VOICE_ASR_TOKEN_REL_PATH)
        val existing = runCatching {
            if (tokenFile.isFile) tokenFile.readText(Charsets.UTF_8).trim() else ""
        }.getOrDefault("")
        if (existing.length >= 32) {
            cachedToken = existing
            LogScrubber.registerSecret(existing)
            return existing
        }
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val generated = bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
        val ok = SecretBoundaryGuard.writePrivate0600Atomic(tokenFile, generated)
        if (!ok) return null
        cachedToken = generated
        LogScrubber.registerSecret(generated)
        return generated
    }

    override fun isAvailable(): Boolean {
        if (AppLockManager.isDuressSessionActive()) return false
        if (!VoiceLabCore.validateLoopbackEndpoint(VoiceLabCore.LOOPBACK_BASE_URL + "/health")) return false
        return probeHealth(timeoutMs = 500)
    }

    fun probeHealth(timeoutMs: Int = 500): Boolean {
        if (AppLockManager.isDuressSessionActive()) return false
        var socket: Socket? = null
        return try {
            val loopback = InetAddress.getByAddress(LOOPBACK_IPV4)
            socket = Socket()
            socket.connect(InetSocketAddress(loopback, VoiceLabCore.LOOPBACK_PORT), timeoutMs)
            socket.soTimeout = timeoutMs
            val req = "GET /health HTTP/1.1\r\nHost: 127.0.0.1:18423\r\nConnection: close\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()
            val firstLine = readHeaderChunk(socket, maxBytes = 1024).lineSequence().firstOrNull().orEmpty()
            Regex("^HTTP/1\\.[01]\\s+200(\\s|$)").containsMatchIn(firstLine.trim())
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { socket?.close() }
        }
    }

    override fun transcribe(request: AsrTranscribeRequest): AsrTranscribeResult {
        val startedNs = System.nanoTime()
        if (AppLockManager.isDuressSessionActive()) {
            return errorResult("Loopback disabled in protected session", startedNs, 0L)
        }
        if (!VoiceLabCore.validateLoopbackEndpoint(endpointUrl)) {
            return errorResult("Rejected non-loopback endpoint", startedNs, 0L)
        }
        if (request.wavBytes.size <= VoiceLabCore.WAV_HEADER_BYTES || request.wavBytes.size > MAX_UPLOAD_BYTES) {
            return errorResult("WAV payload exceeds 1 MB cap or is empty", startedNs, 0L)
        }
        val audioDurationMs = runCatching {
            VoiceLabCore.validateWav16kMono(request.wavBytes).durationMs
        }.getOrElse {
            return errorResult(it.message ?: "Invalid 16 kHz mono WAV", startedNs, 0L)
        }
        val token = loadOrCreateToken()
            ?: return errorResult("Could not initialize loopback Bearer token", startedNs, audioDurationMs)

        val preset = VoiceLabCore.findPreset(request.modelPresetId)
        val safeModelId = sanitizeHeaderValue(request.modelPresetId, "whisper-tiny-q5_1")
        val safeModelFile = sanitizeHeaderValue(preset?.localEntryName ?: "ggml-tiny-q5_1.bin", "ggml-tiny-q5_1.bin")
        val safeLang = sanitizeHeaderValue(request.languageCode.ifBlank { "auto" }, "auto")

        var socket: Socket? = null
        return try {
            val loopback = InetAddress.getByAddress(LOOPBACK_IPV4)
            socket = Socket()
            activeSocket = socket
            socket.connect(InetSocketAddress(loopback, VoiceLabCore.LOOPBACK_PORT), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS.coerceAtMost(request.timeoutMs.coerceAtLeast(3_000))

            val header = buildString {
                append("POST /transcribe HTTP/1.1\r\n")
                append("Host: 127.0.0.1:18423\r\n")
                append("Authorization: Bearer ").append(token).append("\r\n")
                append("Content-Type: audio/wav\r\n")
                append("Content-Length: ").append(request.wavBytes.size).append("\r\n")
                append("X-Ferrite-Model-Id: ").append(safeModelId).append("\r\n")
                append("X-Ferrite-Model-File: ").append(safeModelFile).append("\r\n")
                append("X-Ferrite-Lang: ").append(safeLang).append("\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            val out = socket.getOutputStream()
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.write(request.wavBytes)
            out.flush()

            val rawResponse = readBoundedResponse(socket, MAX_RESPONSE_BYTES)
            val wallMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            parseHttpResponse(rawResponse, wallMs, audioDurationMs)
        } catch (t: Throwable) {
            val wallMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            errorResult(LogScrubber.scrub(t.message ?: "Loopback worker unreachable"), startedNs, audioDurationMs, wallMs)
        } finally {
            if (activeSocket === socket) activeSocket = null
            runCatching { socket?.close() }
        }
    }

    private fun parseHttpResponse(raw: String, wallMs: Long, audioDurationMs: Long): AsrTranscribeResult {
        val splitIdx = raw.indexOf("\r\n\r\n")
        if (splitIdx < 0) {
            return errorResult("Malformed HTTP response from loopback worker", 0L, audioDurationMs, wallMs)
        }
        val headersBlock = raw.substring(0, splitIdx)
        var body = raw.substring(splitIdx + 4)
        val statusCode = headersBlock.lineSequence().firstOrNull()
            ?.split(' ')
            ?.getOrNull(1)
            ?.toIntOrNull() ?: 0
        if (headersBlock.contains("transfer-encoding: chunked", ignoreCase = true)) {
            body = decodeChunkedBody(body)
        }
        val json = runCatching { JSONObject(body.trim()) }.getOrNull()
        if (statusCode !in 200..299) {
            val msg = LogScrubber.scrub(json?.optString("error").orEmpty().ifBlank { "HTTP $statusCode" })
            return AsrTranscribeResult(
                transcript = "",
                latencyMs = wallMs,
                rtf = VoiceLabCore.computeRtf(wallMs, audioDurationMs),
                backend = displayName,
                error = msg
            )
        }
        val transcript = LogScrubber.scrub(json?.optString("transcript").orEmpty().trim())
        val serverLatency = json?.optLong("latencyMs", wallMs)?.takeIf { it > 0L } ?: wallMs
        val rawRtf = json?.optDouble("rtf", 0.0) ?: 0.0
        val rtf = if (rawRtf > 0.0 && rawRtf.isFinite()) rawRtf else VoiceLabCore.computeRtf(serverLatency, audioDurationMs)
        val backendName = LogScrubber.scrub(json?.optString("backend").orEmpty().ifBlank { displayName })
        val err = json?.optString("error").orEmpty().trim().takeIf { it.isNotEmpty() && it != "null" }?.let {
            LogScrubber.scrub(it)
        }
        val hallucinations = VoiceLabCore.detectHallucinations(transcript, audioDurationMs, isMostlySilence = false)
        return AsrTranscribeResult(
            transcript = transcript,
            latencyMs = serverLatency,
            rtf = rtf,
            backend = backendName,
            error = err,
            isHallucination = hallucinations.isNotEmpty(),
            hallucinationReasons = hallucinations
        )
    }

    private fun readHeaderChunk(socket: Socket, maxBytes: Int): String {
        val inp = socket.getInputStream()
        val buf = ByteArray(maxBytes)
        val read = inp.read(buf)
        return if (read > 0) String(buf, 0, read, Charsets.US_ASCII) else ""
    }

    private fun readBoundedResponse(socket: Socket, maxBytes: Int): String {
        val inp = socket.getInputStream()
        val baos = ByteArrayOutputStream(2048)
        val chunk = ByteArray(4096)
        var total = 0
        while (total < maxBytes) {
            val read = inp.read(chunk)
            if (read <= 0) break
            val keep = read.coerceAtMost(maxBytes - total)
            baos.write(chunk, 0, keep)
            total += keep
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private fun decodeChunkedBody(raw: String): String {
        val out = StringBuilder()
        var idx = 0
        while (idx < raw.length) {
            val lineEnd = raw.indexOf("\r\n", idx)
            if (lineEnd < 0) break
            val sizeHex = raw.substring(idx, lineEnd).substringBefore(';').trim()
            val len = sizeHex.toIntOrNull(16) ?: break
            if (len <= 0) break
            val start = lineEnd + 2
            val end = (start + len).coerceAtMost(raw.length)
            out.append(raw, start, end)
            idx = end + 2
        }
        return out.toString()
    }

    private fun sanitizeHeaderValue(raw: String, fallback: String): String {
        val clean = raw.replace(Regex("[\r\n\u0000]"), "").trim().take(128)
        return clean.ifEmpty { fallback }
    }

    private fun errorResult(
        message: String,
        startedNs: Long,
        audioDurationMs: Long,
        explicitMs: Long? = null
    ): AsrTranscribeResult {
        val ms = explicitMs ?: if (startedNs > 0L) ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L) else 0L
        return AsrTranscribeResult(
            transcript = "",
            latencyMs = ms,
            rtf = VoiceLabCore.computeRtf(ms, audioDurationMs),
            backend = displayName,
            error = LogScrubber.scrub(message)
        )
    }

    companion object {
        private val LOOPBACK_IPV4 = byteArrayOf(127, 0, 0, 1)
        const val CONNECT_TIMEOUT_MS = 2_000
        const val READ_TIMEOUT_MS = 25_000
        const val MAX_UPLOAD_BYTES = 1_048_576
        const val MAX_RESPONSE_BYTES = 131_072
    }
}
