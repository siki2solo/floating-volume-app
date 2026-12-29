package com.example.floatingvolume

import java.util.Locale

/**
 * Pure-Kotlin secret & PII log scrubber (v7.7 Pass 1).
 * 100% free of android.*, org.json.*, and AI SDK imports for pure-JVM testing.
 *
 * Features:
 * - Thread-safe 512-entry LRU ring of dynamic runtime secrets (min length 3).
 * - Short secrets (3..5 chars) matched strictly on identifier word boundaries so
 *   common words containing them are not corrupted.
 * - Luhn-validated PAN masking (13..19 digits with optional spaces/dashes).
 * - Bearer, hf_, sk-, and sensitive key=value token redaction.
 * - Typed-input summary formatter: "[typed N chars: <kind>]".
 */
object LogScrubber {
    const val MAX_DYNAMIC_SECRETS = 512
    const val MIN_SECRET_LENGTH = 3
    const val WORD_BOUNDARY_MAX_LENGTH = 5

    private val lock = Any()
    private val secretRing = LinkedHashMap<String, Boolean>(64, 0.75f, true)

    private val BEARER_REGEX = Regex("""(?i)(bearer\s+)[A-Za-z0-9._~+/=-]+""")
    private val HF_TOKEN_REGEX = Regex("""\bhf_[A-Za-z0-9]{12,}\b""")
    private val SK_TOKEN_REGEX = Regex("""\bsk-[A-Za-z0-9_-]{12,}\b""")
    private val AUTH_KV_REGEX = Regex(
        """(?i)((?:token|secret|password|passwd|apikey|api_key|authorization|bearer)[\s"']*[:=][\s"']*)[^\s"',;\}]+"""
    )
    private val PAN_CANDIDATE_REGEX = Regex("""(?<!\d)(?:\d[ -]?){12,18}\d(?!\d)""")

    fun registerSecret(secret: String?) {
        val clean = secret?.trim() ?: return
        if (clean.length < MIN_SECRET_LENGTH) return
        synchronized(lock) {
            secretRing[clean] = true
            while (secretRing.size > MAX_DYNAMIC_SECRETS) {
                val eldest = secretRing.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                } else {
                    break
                }
            }
        }
    }

    fun dynamicSecretCount(): Int = synchronized(lock) { secretRing.size }

    fun clearDynamicSecrets() {
        synchronized(lock) {
            secretRing.clear()
        }
    }

    fun formatTypedSummary(charCount: Int, kind: String = "text"): String {
        val safeCount = charCount.coerceAtLeast(0)
        val safeKind = kind.trim()
            .lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9_-]"""), "")
            .ifBlank { "text" }
            .take(24)
        return "[typed $safeCount chars: $safeKind]"
    }

    fun isValidLuhn(digitsOnly: String): Boolean {
        if (digitsOnly.length !in 13..19) return false
        var sum = 0
        var doubleDigit = false
        for (i in digitsOnly.length - 1 downTo 0) {
            val c = digitsOnly[i]
            if (c !in '0'..'9') return false
            var d = c - '0'
            if (doubleDigit) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            doubleDigit = !doubleDigit
        }
        return sum % 10 == 0
    }

    private fun replaceSecret(input: String, secret: String): String {
        if (secret.length < MIN_SECRET_LENGTH || input.isEmpty()) return input
        return if (secret.length <= WORD_BOUNDARY_MAX_LENGTH) {
            val escaped = Regex.escape(secret)
            Regex("""(?<![A-Za-z0-9_])$escaped(?![A-Za-z0-9_])""").replace(input, "[REDACTED]")
        } else {
            input.replace(secret, "[REDACTED]")
        }
    }

    fun scrub(raw: String?, transientSecret: String? = null): String {
        if (raw.isNullOrEmpty()) return ""
        var out: String = raw

        val ts = transientSecret
        if (!ts.isNullOrEmpty() && ts.length >= MIN_SECRET_LENGTH) {
            out = replaceSecret(out, ts)
        }

        val snapshot: List<String> = synchronized(lock) {
            secretRing.keys.toList()
        }.sortedByDescending { it.length }

        for (secret in snapshot) {
            out = replaceSecret(out, secret)
        }

        out = BEARER_REGEX.replace(out, "$1[REDACTED]")
        out = HF_TOKEN_REGEX.replace(out, "hf_[REDACTED]")
        out = SK_TOKEN_REGEX.replace(out, "sk-[REDACTED]")
        out = AUTH_KV_REGEX.replace(out, "$1[REDACTED]")
        out = PAN_CANDIDATE_REGEX.replace(out) { match ->
            val digits = match.value.filter { it in '0'..'9' }
            if (isValidLuhn(digits)) "[REDACTED_PAN]" else match.value
        }
        return out
    }

    /**
     * Deterministic self-test verifying dynamic secret scrubbing, short-token
     * word boundaries, Luhn PAN masking, and token regexes.
     */
    fun selfTest(): Boolean {
        val transientLong = "ferrite_selftest_secret_987654"
        val scrubbedLong = scrub("hdr=$transientLong", transientSecret = transientLong)
        if (scrubbedLong.contains(transientLong) || !scrubbedLong.contains("[REDACTED]")) return false

        val shortToken = "pin9"
        val scrubbedShort = scrub("code pin9 ok spinner pin9x", transientSecret = shortToken)
        if (scrubbedShort != "code [REDACTED] ok spinner pin9x") return false

        val validPan = "4111" + "1111" + "1111" + "1111"
        val invalidPan = "4111" + "1111" + "1111" + "1112"
        val scrubbedValidPan = scrub("card=$validPan")
        val scrubbedInvalidPan = scrub("id=$invalidPan")
        if (!scrubbedValidPan.contains("[REDACTED_PAN]") || scrubbedValidPan.contains(validPan)) return false
        if (!scrubbedInvalidPan.contains(invalidPan)) return false

        val scrubbedBearer = scrub("Authorization: Bearer abcDEF123456.xyz")
        if (scrubbedBearer.contains("abcDEF123456")) return false

        val summary = formatTypedSummary(8, "password")
        if (summary != "[typed 8 chars: password]") return false

        return true
    }
}
