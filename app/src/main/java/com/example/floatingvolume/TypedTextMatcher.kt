package com.example.floatingvolume

/**
 * Pure-Kotlin post-input text verification & 4-level typing cascade policy (v7.7 Pass 2).
 * 100% free of android.*, org.json.*, and AI SDK imports for pure-JVM testing.
 */
object TypedTextMatcher {
    enum class MatchResult {
        EXACT,
        NORMALIZED,
        PREFIX_CONTAINED,
        PASSWORD_MASKED_LEN_MATCH,
        MISMATCH
    }

    private fun isMaskChar(c: Char): Boolean {
        return c == '\u2022' || c == '\u25CF' || c == '*'
    }

    private fun normalize(raw: String): String {
        return raw.trim()
            .replace(Regex("""\s+"""), " ")
            .lowercase(java.util.Locale.US)
    }

    /**
     * Compares expected typed text against node read-back without logging raw values.
     */
    fun compare(expected: String, actual: String?, isPassword: Boolean = false): MatchResult {
        if (actual == null) return MatchResult.MISMATCH
        if (expected == actual) return MatchResult.EXACT

        if (isPassword) {
            if (actual.length == expected.length && actual.all(::isMaskChar)) {
                return MatchResult.PASSWORD_MASKED_LEN_MATCH
            }
            if (actual.length == expected.length && expected.length > 0 &&
                actual.dropLast(1).all(::isMaskChar) && actual.last() == expected.last()
            ) {
                return MatchResult.PASSWORD_MASKED_LEN_MATCH
            }
            return MatchResult.MISMATCH
        }

        val normExp = normalize(expected)
        val normAct = normalize(actual)
        if (normExp.isNotEmpty() && normExp == normAct) {
            return MatchResult.NORMALIZED
        }
        if (normExp.isNotEmpty() && normAct.contains(normExp)) {
            return MatchResult.PREFIX_CONTAINED
        }
        return MatchResult.MISMATCH
    }

    fun isAcceptable(result: MatchResult): Boolean {
        return result != MatchResult.MISMATCH
    }
}

/**
 * Pure-Kotlin 4-level typing cascade planner with hard password/secret clipboard ban.
 *
 * Level order:
 * 1) SET_TEXT (direct ACTION_SET_TEXT + cursor restore + refresh read-back)
 * 2) IME_COMMIT (API 33+ AccessibilityService.inputMethod inputConnection.commitText)
 * 3) CLIPBOARD_PASTE (ACTION_PASTE — HARD BANNED on password fields, password inputType, or secrets/PAN)
 * 4) SHELL_INPUT_TEXT (printable single-line ASCII only via AgentTurboBackend, never logged raw)
 */
object TypingCascadePolicy {
    enum class TypingLevel {
        SET_TEXT,
        IME_COMMIT,
        CLIPBOARD_PASTE,
        SHELL_INPUT_TEXT
    }

    // Standard Android InputType bitmasks replicated as constants for pure-JVM testing.
    const val TYPE_MASK_CLASS = 0x0000000F
    const val TYPE_MASK_VARIATION = 0x00000FF0
    const val TYPE_CLASS_TEXT = 0x00000001
    const val TYPE_CLASS_NUMBER = 0x00000002
    const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000E0
    const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

    fun isPasswordInputType(inputType: Int): Boolean {
        if (inputType == 0) return false
        val cls = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        return when (cls) {
            TYPE_CLASS_TEXT -> variation == TYPE_TEXT_VARIATION_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_WEB_PASSWORD
            TYPE_CLASS_NUMBER -> variation == TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /**
     * Hard ban on clipboard paste whenever field is password/password-inputType or
     * LogScrubber detects a token, dynamic secret, or Luhn-validated PAN in the text.
     */
    fun isClipboardBanned(
        text: String,
        isPassword: Boolean,
        inputType: Int = 0
    ): Boolean {
        if (isPassword || isPasswordInputType(inputType)) return true
        if (text.isEmpty()) return false
        return LogScrubber.scrub(text) != text
    }

    fun isSingleLinePrintableAscii(text: String): Boolean {
        if (text.isEmpty()) return false
        for (c in text) {
            if (c.code !in 0x20..0x7E) return false
        }
        return true
    }

    fun planCascade(
        text: String,
        isPassword: Boolean,
        inputType: Int = 0,
        apiLevel: Int = 33,
        shellAvailable: Boolean = false
    ): List<TypingLevel> {
        val steps = ArrayList<TypingLevel>(4)
        steps.add(TypingLevel.SET_TEXT)
        if (apiLevel >= 33) {
            steps.add(TypingLevel.IME_COMMIT)
        }
        if (!isClipboardBanned(text, isPassword, inputType)) {
            steps.add(TypingLevel.CLIPBOARD_PASTE)
        }
        if (shellAvailable && isSingleLinePrintableAscii(text)) {
            steps.add(TypingLevel.SHELL_INPUT_TEXT)
        }
        return steps
    }

    fun summarizeAttempt(text: String, isPassword: Boolean, inputType: Int = 0): String {
        val kind = when {
            isPassword || isPasswordInputType(inputType) -> "password"
            LogScrubber.scrub(text) != text -> "secret"
            else -> "text"
        }
        return LogScrubber.formatTypedSummary(text.length, kind)
    }
}
