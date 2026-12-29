package com.example.floatingvolume

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Optional UID 2000 Turbo backend helpers for the Local AI Agent (OFF by default).
 * 100% free of LiteRT, MediaPipe, ML Kit, or any full-flavor AI SDK imports so coreRelease
 * compiles cleanly with zero flavor leaks.
 */
object AgentTurboBackend {
    const val KEY_AGENT_TURBO_ENABLED = "ai_agent_uid2000_turbo_enabled"
    const val MAX_SCREENCAP_BYTES = 16 * 1024 * 1024 // 16 MiB safety cap
    const val MAX_COORD = 16_384

    // Exact 8-byte PNG magic signature: 89 50 4E 47 0D 0A 1A 0A
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    private val TOP_RESUMED_REGEX = Regex("""(?:topResumedActivity|mResumedActivity|ResumedActivity)[^\n]*\s([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+)/""")
    private val ACTIVITY_HEADER_REGEX = Regex("""ACTIVITY\s+([a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+)/""")
    private val SHELL_TRICKY_CHARS = setOf('\'', '"', '\\', '`', '$', ';', '|', '&', '<', '>', '(', ')', '{', '}', '[', ']', '*', '?', '~', '!')

    data class InputTextPlan(
        val useShellInput: Boolean,
        val command: String?
    )

    /**
     * Parses foreground package from "dumpsys activity top" output across Android 12-16.
     */
    fun parseTopActivityPackage(dumpsysOutput: String): String {
        if (dumpsysOutput.isBlank()) return ""
        val m1 = TOP_RESUMED_REGEX.find(dumpsysOutput)?.groupValues?.getOrNull(1)
        if (!m1.isNullOrBlank() && LocalAdbEngine.validatePackageName(m1)) return m1
        val m2 = ACTIVITY_HEADER_REGEX.find(dumpsysOutput)?.groupValues?.getOrNull(1)
        if (!m2.isNullOrBlank() && LocalAdbEngine.validatePackageName(m2)) return m2
        return ""
    }

    fun isValidCoordinate(x: Int, y: Int): Boolean =
        x in 0..MAX_COORD && y in 0..MAX_COORD

    fun buildInputTapCommand(x: Int, y: Int): String? {
        if (!isValidCoordinate(x, y)) return null
        return "input tap $x $y"
    }

    fun buildInputSwipeCommand(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 280): String? {
        if (!isValidCoordinate(x1, y1) || !isValidCoordinate(x2, y2)) return null
        val dur = durationMs.coerceIn(50, 5000)
        return "input swipe $x1 $y1 $x2 $y2 $dur"
    }

    /**
     * Classifies text for "input text" vs Accessibility ACTION_SET_TEXT fallback.
     * - Simple single-line printable ASCII without shell-tricky quotes/backslashes/metachars:
     *   uses POSIX-quoted %s space encoding ("input text 'hello%sworld'")
     * - Any Unicode, newline/CR, control char, or quote/metachar string:
     *   returns useShellInput = false so caller uses Accessibility ACTION_SET_TEXT.
     */
    fun classifyInputText(rawText: String): InputTextPlan {
        if (rawText.isEmpty()) return InputTextPlan(useShellInput = false, command = null)
        for (ch in rawText) {
            if (ch == '\n' || ch == '\r' || ch == '\t') {
                return InputTextPlan(useShellInput = false, command = null)
            }
            if (ch.code < 0x20 || ch.code > 0x7E) {
                return InputTextPlan(useShellInput = false, command = null)
            }
            if (ch in SHELL_TRICKY_CHARS) {
                return InputTextPlan(useShellInput = false, command = null)
            }
        }
        val encoded = rawText.replace(" ", "%s")
        return InputTextPlan(
            useShellInput = true,
            command = "input text ${LocalAdbEngine.shellSingleQuote(encoded)}"
        )
    }

    /** Verifies exact 8-byte PNG signature before decoding screencap -p output. */
    fun hasValidPngHeader(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < PNG_MAGIC.size) return false
        for (i in PNG_MAGIC.indices) {
            if (bytes[i] != PNG_MAGIC[i]) return false
        }
        return true
    }

    fun getForegroundPackage(transport: DaemonTransportClient): String {
        if (!transport.isConnected()) return ""
        val res = transport.executeShellV2("dumpsys activity top", timeoutMs = 4_000L, maxOutputBytes = 128 * 1024)
        if (res.exitCode != 0) return ""
        return parseTopActivityPackage(res.stdout)
    }

    fun tap(transport: DaemonTransportClient, x: Int, y: Int): Boolean {
        if (!transport.isConnected()) return false
        val cmd = buildInputTapCommand(x, y) ?: return false
        return transport.executeShellV2(cmd, timeoutMs = 4_000L).exitCode == 0
    }

    fun swipe(transport: DaemonTransportClient, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 280): Boolean {
        if (!transport.isConnected()) return false
        val cmd = buildInputSwipeCommand(x1, y1, x2, y2, durationMs) ?: return false
        return transport.executeShellV2(cmd, timeoutMs = 5_000L).exitCode == 0
    }

    fun typeSimpleAscii(transport: DaemonTransportClient, text: String): Boolean {
        if (!transport.isConnected()) return false
        val plan = classifyInputText(text)
        val cmd = if (plan.useShellInput) plan.command else null
        if (cmd == null) return false
        return transport.executeShellV2(cmd, timeoutMs = 5_000L).exitCode == 0
    }

    /**
     * Pure-JVM helper: checks whether self-window FLAG_SECURE blocks screencap -p.
     */
    fun isSelfCaptureBlockedByFlagSecure(
        flagSecureActive: Boolean,
        targetIsOwnApp: Boolean
    ): Boolean = PrivacyFrameGuard.isSelfCaptureBlockedByFlagSecure(flagSecureActive, targetIsOwnApp)

    /**
     * Silent screencap -p via DaemonTransportClient.execRawStream capped at 16 MB
     * with strict 8-byte PNG magic header verification before Bitmap decoding.
     * Aborts cleanly when FLAG_SECURE protects FERRITE's own foreground window.
     */
    fun captureScreenshotPng(
        transport: DaemonTransportClient,
        flagSecureActive: Boolean = false,
        targetIsOwnApp: Boolean = false
    ): ByteArray? {
        if (isSelfCaptureBlockedByFlagSecure(flagSecureActive, targetIsOwnApp)) return null
        if (!transport.isConnected()) return null
        val out = ByteArrayOutputStream(256 * 1024)
        var exceeded = false
        val res = transport.execRawStream(
            command = "screencap -p",
            stdinStream = null,
            closeStdinWhenDone = true,
            onStdout = { chunk ->
                if (!exceeded) {
                    if (out.size() + chunk.size > MAX_SCREENCAP_BYTES) {
                        exceeded = true
                    } else {
                        out.write(chunk)
                    }
                }
            },
            onStderr = null,
            timeoutMs = 8_000L
        )
        if (exceeded || res.exitCode != 0) return null
        val bytes = out.toByteArray()
        return if (hasValidPngHeader(bytes)) bytes else null
    }

    fun captureScreenshotBitmap(
        transport: DaemonTransportClient,
        flagSecureActive: Boolean = false,
        targetIsOwnApp: Boolean = false
    ): Bitmap? {
        val png = captureScreenshotPng(transport, flagSecureActive, targetIsOwnApp) ?: return null
        return runCatching { BitmapFactory.decodeByteArray(png, 0, png.size) }.getOrNull()
    }
}
