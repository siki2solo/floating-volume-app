package com.example.floatingvolume

import kotlin.math.abs
import kotlin.math.max

/**
 * Pure-Kotlin AI agent grounding core (v7.7 Pass 2).
 * 100% free of android.*, org.json.*, and AI SDK imports for pure-JVM testing.
 *
 * Includes:
 * - Set-of-Mark (1..48) with DFS cap 512 & cleanLabel() (strips OTP/email/URL/secrets, 96-char cap)
 * - UiTreeDeltaBuilder (DELTA: diff when churn <= 65%, full fallback > 65%, 7,200-char cap)
 * - StaleTreeVerifier (fingerprint + 85 ms settle + 12 dp target-bounds drift tolerance)
 * - DispatchStateGuard (strict no-retry lock once an action reaches DISPATCHED)
 */
object AgentGroundingCore {
    const val MAX_DFS_NODES = 512
    const val MAX_MARKS = 48
    const val MAX_LABEL_CHARS = 96
    const val MAX_DELTA_CHURN_RATIO = 0.65
    const val MAX_OUTPUT_CHARS = 7_200
    const val SETTLE_DELAY_MS = 85L
    const val MAX_BOUNDS_DRIFT_DP = 12f

    private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val URL_REGEX = Regex("""(?i)\b(?:https?://|www\.)\S+""")
    private val OTP_CONTEXT_REGEX = Regex(
        """(?i)((?:otp|code|pin|passcode|verification)[\s:=#-]{0,6})\d{4,8}\b"""
    )
    private val STANDALONE_OTP_REGEX = Regex("""(?<!\d)\d{6,8}(?!\d)""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    data class UiMarkNode(
        val index: Int,
        val role: String,
        val label: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val isClickable: Boolean,
        val isEditable: Boolean,
        val isScrollable: Boolean,
        val isPassword: Boolean,
        val viewIdResName: String,
        val packageName: String
    ) {
        fun stableKey(): String {
            val idPart = viewIdResName.ifBlank { role }
            return "$packageName|$idPart|$left,$top,$right,$bottom"
        }

        fun toRect(): PrivacyFrameGuard.SensitiveRect =
            PrivacyFrameGuard.SensitiveRect(left, top, right, bottom)
    }

    /**
     * Strips OTPs, emails, URLs, and LogScrubber secrets; always redacts passwords; caps at 96 chars.
     */
    fun cleanLabel(raw: String?, isPassword: Boolean = false): String {
        if (isPassword) return "[REDACTED_PASSWORD]"
        val base = raw?.trim().orEmpty()
        if (base.isEmpty()) return ""
        var out = base
        out = URL_REGEX.replace(out, "[URL]")
        out = EMAIL_REGEX.replace(out, "[EMAIL]")
        out = OTP_CONTEXT_REGEX.replace(out) { m -> "${m.groupValues[1]}[OTP]" }
        out = STANDALONE_OTP_REGEX.replace(out, "[OTP]")
        out = LogScrubber.scrub(out)
        out = WHITESPACE_REGEX.replace(out, " ").trim()
        return if (out.length > MAX_LABEL_CHARS) out.substring(0, MAX_LABEL_CHARS) else out
    }

    private fun formatNodeLine(n: UiMarkNode): String {
        val tags = buildString {
            if (n.isClickable) append("tap")
            if (n.isEditable) {
                if (isNotEmpty()) append('/')
                append("edit")
            }
            if (n.isScrollable) {
                if (isNotEmpty()) append('/')
                append("scroll")
            }
        }
        return "[${n.index}] ${n.role} '${n.label}' ($tags)"
    }

    object SetOfMarkFormatter {
        fun buildMarks(rawNodes: List<UiMarkNode>, maxMarks: Int = MAX_MARKS): List<UiMarkNode> {
            val cap = maxMarks.coerceIn(1, MAX_MARKS)
            val result = ArrayList<UiMarkNode>(minOf(rawNodes.size, cap))
            for (n in rawNodes) {
                if (result.size >= cap) break
                result.add(
                    n.copy(
                        index = result.size + 1,
                        label = cleanLabel(n.label, isPassword = n.isPassword).ifBlank { n.role }
                    )
                )
            }
            return result
        }

        fun formatSnapshot(marks: List<UiMarkNode>, maxChars: Int = MAX_OUTPUT_CHARS): String {
            val limit = maxChars.coerceAtLeast(128)
            val sb = StringBuilder()
            sb.append("SNAPSHOT (").append(marks.size).append(" marks):\n")
            for (m in marks) {
                val line = formatNodeLine(m) + "\n"
                if (sb.length + line.length > limit) {
                    val suffix = "...[truncated]"
                    if (sb.length + suffix.length <= limit) {
                        sb.append(suffix)
                    } else if (limit > suffix.length) {
                        sb.setLength(limit - suffix.length)
                        sb.append(suffix)
                    }
                    break
                }
                sb.append(line)
            }
            return sb.toString().trimEnd().take(limit)
        }
    }

    /**
     * Emits compact DELTA: (+added -removed ~changed) when churn <= 65%,
     * automatically falling back to a full snapshot when churn > 65%.
     */
    object UiTreeDeltaBuilder {
        fun buildDeltaOrFull(
            previous: List<UiMarkNode>,
            current: List<UiMarkNode>,
            maxChars: Int = MAX_OUTPUT_CHARS
        ): String {
            val limit = maxChars.coerceAtLeast(128)
            if (previous.isEmpty()) {
                return SetOfMarkFormatter.formatSnapshot(current, limit)
            }

            val prevByKey = LinkedHashMap<String, UiMarkNode>(previous.size)
            for (p in previous) prevByKey[p.stableKey()] = p

            val curByKey = LinkedHashMap<String, UiMarkNode>(current.size)
            for (c in current) curByKey[c.stableKey()] = c

            val added = ArrayList<UiMarkNode>()
            val changed = ArrayList<UiMarkNode>()
            val removed = ArrayList<UiMarkNode>()

            for ((k, curNode) in curByKey) {
                val oldNode = prevByKey[k]
                when {
                    oldNode == null -> added.add(curNode)
                    oldNode.label != curNode.label || oldNode.index != curNode.index ||
                        oldNode.isClickable != curNode.isClickable || oldNode.isEditable != curNode.isEditable ->
                        changed.add(curNode)
                }
            }
            for ((k, oldNode) in prevByKey) {
                if (!curByKey.containsKey(k)) {
                    removed.add(oldNode)
                }
            }

            val denom = max(previous.size, current.size).coerceAtLeast(1)
            val churn = (added.size + removed.size + changed.size).toDouble() / denom.toDouble()
            if (churn > MAX_DELTA_CHURN_RATIO) {
                return SetOfMarkFormatter.formatSnapshot(current, limit)
            }

            val sb = StringBuilder()
            sb.append("DELTA: +").append(added.size)
                .append(" -").append(removed.size)
                .append(" ~").append(changed.size)
                .append(" (marks=").append(current.size).append(")\n")

            if (added.isEmpty() && removed.isEmpty() && changed.isEmpty()) {
                sb.append("UNCHANGED")
                return sb.toString().take(limit)
            }

            fun appendCapped(line: String): Boolean {
                val full = line + "\n"
                if (sb.length + full.length > limit) {
                    val suffix = "...[truncated]"
                    if (sb.length + suffix.length <= limit) sb.append(suffix)
                    return false
                }
                sb.append(full)
                return true
            }

            for (n in added) {
                if (!appendCapped("+ " + formatNodeLine(n))) return sb.toString().trimEnd().take(limit)
            }
            for (n in changed) {
                if (!appendCapped("~ " + formatNodeLine(n))) return sb.toString().trimEnd().take(limit)
            }
            for (n in removed) {
                if (!appendCapped("- " + formatNodeLine(n))) return sb.toString().trimEnd().take(limit)
            }
            return sb.toString().trimEnd().take(limit)
        }
    }

    data class TreeFingerprint(
        val packageName: String,
        val windowId: Int,
        val displayId: Int,
        val rotation: Int,
        val sequenceToken: Long,
        val nodeCount: Int,
        val targetNodeHash: Int,
        val treeStructuralHash: Int
    )

    enum class VerifyResult {
        OK,
        STALE_PACKAGE,
        STALE_WINDOW,
        STALE_DISPLAY,
        STALE_ROTATION,
        STALE_SEQUENCE,
        STALE_STRUCTURE,
        STALE_TARGET_DRIFT
    }

    object StaleTreeVerifier {
        fun computeTargetHash(node: UiMarkNode?): Int {
            if (node == null) return 0
            var h = 17
            h = 31 * h + node.packageName.hashCode()
            h = 31 * h + node.viewIdResName.hashCode()
            h = 31 * h + node.role.hashCode()
            h = 31 * h + node.label.hashCode()
            return h
        }

        fun computeStructuralHash(nodes: List<UiMarkNode>): Int {
            var h = 17
            for (n in nodes) {
                h = 31 * h + n.viewIdResName.hashCode()
                h = 31 * h + n.role.hashCode()
                h = 31 * h + n.left
                h = 31 * h + n.top
                h = 31 * h + n.right
                h = 31 * h + n.bottom
            }
            return h
        }

        fun verifyPreDispatch(
            expected: TreeFingerprint,
            current: TreeFingerprint,
            expectedBounds: PrivacyFrameGuard.SensitiveRect? = null,
            currentBounds: PrivacyFrameGuard.SensitiveRect? = null,
            density: Float = 1f
        ): VerifyResult {
            if (expected.packageName != current.packageName) return VerifyResult.STALE_PACKAGE
            if (expected.windowId != current.windowId) return VerifyResult.STALE_WINDOW
            if (expected.displayId != current.displayId) return VerifyResult.STALE_DISPLAY
            if (expected.rotation != current.rotation) return VerifyResult.STALE_ROTATION
            if (expected.sequenceToken != current.sequenceToken) return VerifyResult.STALE_SEQUENCE
            if (expected.treeStructuralHash != current.treeStructuralHash) return VerifyResult.STALE_STRUCTURE

            if (expectedBounds != null && currentBounds != null) {
                val maxDriftPx = MAX_BOUNDS_DRIFT_DP * density.coerceAtLeast(1f)
                val dl = abs(expectedBounds.left - currentBounds.left)
                val dt = abs(expectedBounds.top - currentBounds.top)
                val dr = abs(expectedBounds.right - currentBounds.right)
                val db = abs(expectedBounds.bottom - currentBounds.bottom)
                if (dl > maxDriftPx || dt > maxDriftPx || dr > maxDriftPx || db > maxDriftPx) {
                    return VerifyResult.STALE_TARGET_DRIFT
                }
            }
            return VerifyResult.OK
        }
    }

    enum class ActionState {
        PENDING,
        DISPATCHED,
        CONFIRMED,
        FAILED
    }

    /**
     * Thread-safe per-action state guard enforcing strict no-retry once DISPATCHED.
     */
    class DispatchStateGuard {
        private val lock = Any()
        private val states = LinkedHashMap<String, ActionState>()

        fun getState(actionId: String): ActionState = synchronized(lock) {
            states[actionId] ?: ActionState.PENDING
        }

        fun canDispatchOrRetry(actionId: String): Boolean = synchronized(lock) {
            val st = states[actionId] ?: ActionState.PENDING
            st == ActionState.PENDING
        }

        /**
         * Transitions PENDING -> DISPATCHED atomically. Returns false if the action was
         * already dispatched/confirmed/failed (forbids automatic retry).
         */
        fun markDispatched(actionId: String): Boolean = synchronized(lock) {
            val st = states[actionId] ?: ActionState.PENDING
            if (st != ActionState.PENDING) return false
            states[actionId] = ActionState.DISPATCHED
            true
        }

        fun markConfirmed(actionId: String) {
            synchronized(lock) {
                states[actionId] = ActionState.CONFIRMED
            }
        }

        fun markFailed(actionId: String) {
            synchronized(lock) {
                if (states[actionId] != ActionState.CONFIRMED) {
                    states[actionId] = ActionState.FAILED
                }
            }
        }

        fun clear() {
            synchronized(lock) {
                states.clear()
            }
        }
    }
}
