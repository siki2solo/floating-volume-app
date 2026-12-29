package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests (zero Robolectric) for Ferrite v6.6 Wave 3:
 * - UID + signing-cert SHA-256 pinning (auto-revoke on UID or cert change)
 * - 100-entry bounded Audit Log ring buffer + truncation + Bearer token redaction
 * - Loopback HTTP parser, DNS-rebinding Host validation, constant-time Bearer auth, ferrite-adb script
 * - Hard path exclusions for broker_registry/, termux_bridge_token, and adb_identity/
 * - AgentTurboBackend ASCII %s vs ACTION_SET_TEXT classifier, coords, dumpsys parser, PNG header
 */
class BrokerAndTurboTest {

    @Test
    fun uidAndCertPinning_allowsExactMatchAndAutoRevokesOnMismatch() {
        val certA = "aa".repeat(32)
        val certB = "bb".repeat(32)

        // Unknown caller -> ASK
        val (d0, m0) = BrokerAuthRegistry.evaluateCallerPin(null, 10300, certA)
        assertEquals(BrokerAuthRegistry.ClientDecision.ASK, d0)
        assertFalse(m0)

        val approved = BrokerAuthRegistry.ClientRecord(
            packageName = "com.example.client",
            uid = 10300,
            signingCertSha256 = certA,
            decision = BrokerAuthRegistry.ClientDecision.ALLOW,
            updatedAtMs = 1_000L
        )

        // Exact UID + cert (case-insensitive) -> ALLOW
        val (d1, m1) = BrokerAuthRegistry.evaluateCallerPin(approved, 10300, certA.uppercase())
        assertEquals(BrokerAuthRegistry.ClientDecision.ALLOW, d1)
        assertFalse(m1)

        // Changed UID -> auto-revoke (ASK + certMismatch = true)
        val (d2, m2) = BrokerAuthRegistry.evaluateCallerPin(approved, 10301, certA)
        assertEquals(BrokerAuthRegistry.ClientDecision.ASK, d2)
        assertTrue(m2)

        // Changed signing cert -> auto-revoke (ASK + certMismatch = true)
        val (d3, m3) = BrokerAuthRegistry.evaluateCallerPin(approved, 10300, certB)
        assertEquals(BrokerAuthRegistry.ClientDecision.ASK, d3)
        assertTrue(m3)

        // Blank cert -> auto-revoke
        val (d4, m4) = BrokerAuthRegistry.evaluateCallerPin(approved, 10300, "")
        assertEquals(BrokerAuthRegistry.ClientDecision.ASK, d4)
        assertTrue(m4)
    }

    @Test
    fun auditRingBuffer_capsAt100EntriesTruncatesAndRedactsBearerTokens() {
        val secret = "0123456789abcdef".repeat(4)
        val ring = ArrayDeque<BrokerAuthRegistry.AuditEntry>()
        for (i in 1..125) {
            BrokerAuthRegistry.appendAuditToList(
                ring = ring,
                caller = "com.example.tool",
                rawCommand = "curl -H 'Authorization: Bearer $secret' echo cmd_$i " + "x".repeat(220),
                exitCode = 0,
                status = "OK",
                extraSecret = secret,
                timestampMs = i.toLong()
            )
        }
        assertEquals(BrokerAuthRegistry.MAX_AUDIT_ENTRIES, ring.size)
        assertEquals(26L, ring.first().timestampMs)
        assertEquals(125L, ring.last().timestampMs)
        assertFalse(ring.last().commandSnippet.contains(secret))
        assertTrue(ring.last().commandSnippet.contains("[REDACTED]"))
        assertTrue(ring.last().commandSnippet.length <= BrokerAuthRegistry.MAX_AUDIT_CMD_CHARS + 1)
    }

    @Test
    fun termuxLoopbackHttp_enforcesHostBearerBodyLimitsAndGeneratesCurlScript() {
        val token = "deadbeef".repeat(8)
        val wrongToken = "ceadbeef".repeat(8)

        // Header parsing
        val parsed = TermuxHttpBridge.parseHttpRequestHeader(
            "POST /exec HTTP/1.1\r\nHost: 127.0.0.1:18422\r\nAuthorization: Bearer $token\r\nContent-Length: 2\r\n\r\n"
        )
        assertNotNull(parsed)
        assertEquals("POST", parsed!!.method)
        assertEquals("/exec", parsed.path)
        assertEquals("127.0.0.1:18422", parsed.headers["host"])

        // DNS-rebinding Host validation (requires explicit host:port when expectedPort > 0)
        assertFalse(TermuxHttpBridge.isValidLoopbackHostHeader("127.0.0.1", 18422))
        assertFalse(TermuxHttpBridge.isValidLoopbackHostHeader("127.0.0.1:9999", 18422))
        assertTrue(TermuxHttpBridge.isValidLoopbackHostHeader("127.0.0.1:18422", 18422))
        assertTrue(TermuxHttpBridge.isValidLoopbackHostHeader("localhost:18422", 18422))
        assertFalse(TermuxHttpBridge.isValidLoopbackHostHeader("evil.example.com:18422", 18422))
        assertFalse(TermuxHttpBridge.isValidLoopbackHostHeader("127.0.0.1.attacker.io", 18422))
        assertFalse(TermuxHttpBridge.isValidLoopbackHostHeader(null, 18422))

        // Origin CSRF rejection + Transfer-Encoding / duplicate Content-Length rejection + 1 MB / 16 KB split
        assertTrue(TermuxHttpBridge.hasDisallowedOriginHeader(mapOf("origin" to "https://evil.example")))
        assertFalse(TermuxHttpBridge.hasDisallowedOriginHeader(mapOf("host" to "127.0.0.1:18422")))
        val (teHdr, teErr) = TermuxHttpBridge.parseHttpRequestHeaderWithReason(
            "POST /exec HTTP/1.1\r\nHost: 127.0.0.1:18422\r\nTransfer-Encoding: chunked\r\n\r\n"
        )
        assertNull(teHdr)
        assertEquals("Transfer-Encoding not permitted", teErr)
        val (dupClHdr, dupClErr) = TermuxHttpBridge.parseHttpRequestHeaderWithReason(
            "POST /exec HTTP/1.1\r\nHost: 127.0.0.1:18422\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\n"
        )
        assertNull(dupClHdr)
        assertEquals("Duplicate Content-Length", dupClErr)
        assertEquals(1_048_576, TermuxHttpBridge.MAX_BODY_BYTES)
        assertEquals(16 * 1024, TermuxHttpBridge.MAX_COMMAND_BYTES)

        // Constant-time Bearer token check
        assertTrue(TermuxHttpBridge.verifyBearerHeader(token, "Bearer $token"))
        assertFalse(TermuxHttpBridge.verifyBearerHeader(token, "Bearer $wrongToken"))
        assertFalse(TermuxHttpBridge.verifyBearerHeader(token, null))
        assertFalse(TermuxHttpBridge.verifyBearerHeader(null, "Bearer $token"))
        assertFalse(TermuxHttpBridge.verifyBearerHeader(token, "Basic $token"))

        // ferrite-adb script uses loopback curl with explicit Host header, never content call
        val script = TermuxHttpBridge.buildTermuxHelperScript(18422, token)
        assertTrue(script.contains("http://127.0.0.1:\$PORT/exec"))
        assertTrue(script.contains("Host: 127.0.0.1:\$PORT"))
        assertTrue(script.contains("curl "))
        assertTrue(script.contains("Authorization: Bearer \$TOKEN"))
        assertFalse(script.contains("content call"))
    }

    @Test
    fun exclusionPaths_hardExcludeBrokerRegistryTokenAndAdbIdentity() {
        assertTrue(BrokerAuthRegistry.isExcludedPath("/data/user/0/com.example.floatingvolume/no_backup/broker_registry/authorized_apps.json"))
        assertTrue(BrokerAuthRegistry.isExcludedPath("/data/user/0/com.example.floatingvolume/no_backup/broker_registry/termux_bridge_token"))
        assertTrue(BrokerAuthRegistry.isExcludedPath("/data/user/0/com.example.floatingvolume/no_backup/adb_identity/adb_rsa_priv.der"))
        assertTrue(BrokerAuthRegistry.isExcludedPath("/data/user/0/com.example.floatingvolume/no_backup/adb_identity/daemon_session.json"))
        assertFalse(BrokerAuthRegistry.isExcludedPath("/data/user/0/com.example.floatingvolume/files/zarchive_workspace/notes.txt"))
    }

    @Test
    fun agentTurboBackend_validatesInputTextCoordsDumpsysAndPngMagic() {
        // Simple ASCII with spaces -> %s encoding
        val simple = AgentTurboBackend.classifyInputText("hello world 123")
        assertTrue(simple.useShellInput)
        assertEquals("input text 'hello%sworld%s123'", simple.command)

        // Unicode, newline, quotes, and shell metachars -> ACTION_SET_TEXT fallback
        assertFalse(AgentTurboBackend.classifyInputText("hello 世界").useShellInput)
        assertFalse(AgentTurboBackend.classifyInputText("line1\nline2").useShellInput)
        assertFalse(AgentTurboBackend.classifyInputText("it's me").useShellInput)
        assertFalse(AgentTurboBackend.classifyInputText("a; rm -rf /").useShellInput)
        assertFalse(AgentTurboBackend.classifyInputText("say \"hi\"").useShellInput)
        assertFalse(AgentTurboBackend.classifyInputText("").useShellInput)

        // Coordinate bounds
        assertTrue(AgentTurboBackend.isValidCoordinate(0, 0))
        assertTrue(AgentTurboBackend.isValidCoordinate(540, 1200))
        assertFalse(AgentTurboBackend.isValidCoordinate(-1, 100))
        assertNull(AgentTurboBackend.buildInputTapCommand(10, -5))
        assertEquals("input tap 120 340", AgentTurboBackend.buildInputTapCommand(120, 340))

        // dumpsys activity top parser (Android 12-16 formats)
        val topResumed = "  topResumedActivity=ActivityRecord{abc u0 com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity t42}"
        assertEquals("com.android.chrome", AgentTurboBackend.parseTopActivityPackage(topResumed))
        val mResumed = "  mResumedActivity: ActivityRecord{def u0 org.mozilla.firefox/.App t12}"
        assertEquals("org.mozilla.firefox", AgentTurboBackend.parseTopActivityPackage(mResumed))
        val actHeader = "ACTIVITY com.example.reader/.MainActivity 12345 pid=999"
        assertEquals("com.example.reader", AgentTurboBackend.parseTopActivityPackage(actHeader))
        assertEquals("", AgentTurboBackend.parseTopActivityPackage("nothing useful here"))

        // 8-byte PNG header verification
        val goodPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00)
        val badPng = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x00, 0x00, 0x00)
        assertTrue(AgentTurboBackend.hasValidPngHeader(goodPng))
        assertFalse(AgentTurboBackend.hasValidPngHeader(badPng))
        assertFalse(AgentTurboBackend.hasValidPngHeader(ByteArray(4)))
    }

    @Test
    fun duressDecoyFacade_andFlagSecureSelfCaptureBlock() {
        // TermuxHttpBridge Duress offline JSON (503, zero stack trace or token leak)
        val (statusCode, reason, statusJson) = TermuxHttpBridge.buildDuressOfflineResponse("GET", "/status", 18422)
        assertEquals(503, statusCode)
        assertEquals("Service Unavailable", reason)
        assertEquals("offline", statusJson.getString("bridge"))
        assertFalse(statusJson.getBoolean("uid2000Connected"))

        val (execCode, _, execJson) = TermuxHttpBridge.buildDuressOfflineResponse("POST", "/exec", 18422)
        assertEquals(503, execCode)
        assertEquals("UID 2000 engine is stopped", execJson.getString("error"))

        // FerriteBrokerProvider Duress decoy labels
        assertTrue(FerriteBrokerProvider.isDuressFacadeActive(overrideForTest = true))
        assertFalse(FerriteBrokerProvider.isDuressFacadeActive(overrideForTest = false))
        assertEquals("DAEMON_NOT_RUNNING", FerriteBrokerProvider.buildDuressDecoyStatusLabel())

        // FLAG_SECURE self-capture blocking on both AgentTurboBackend & SmartScreenshotController
        assertTrue(AgentTurboBackend.isSelfCaptureBlockedByFlagSecure(flagSecureActive = true, targetIsOwnApp = true))
        assertFalse(AgentTurboBackend.isSelfCaptureBlockedByFlagSecure(flagSecureActive = true, targetIsOwnApp = false))
        assertFalse(AgentTurboBackend.isSelfCaptureBlockedByFlagSecure(flagSecureActive = false, targetIsOwnApp = true))
        assertTrue(SmartScreenshotController.isSelfCaptureBlockedByFlagSecure(flagSecureActive = true, targetIsOwnApp = true))
        assertEquals(
            "Screen capture blocked by App Lock Screenshot Shield",
            SmartScreenshotController.MSG_BLOCKED_BY_SHIELD
        )
    }
}
