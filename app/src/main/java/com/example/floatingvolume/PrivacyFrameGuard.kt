package com.example.floatingvolume

import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin screen/frame privacy guard (v7.7 Pass 1).
 * 100% free of android.*, org.json.*, and AI SDK imports for pure-JVM testing.
 *
 * Components:
 * a) Frame policy decision engine (backward-compatible isSelfCaptureBlockedByFlagSecure).
 * b) FrameRedactorMath: merges pre+post sensitive rects with +4 dp padding (#E4E9EF mask).
 * c) FlagSecureDetector: two-signal check (error code + 32x32 strided luma/variance).
 * d) OutboundFrameStampCache: 64-entry SHA-256 outbound frame stamp LRU.
 */
object PrivacyFrameGuard {
    const val REDACT_COLOR_ARGB: Int = 0xFFE4E9EF.toInt()
    const val DEFAULT_REDACT_PAD_DP: Float = 4f
    const val LUMA_SAMPLE_GRID: Int = 32
    const val MAX_LUMA_THRESHOLD: Int = 4
    const val MAX_VARIANCE_THRESHOLD: Double = 2.0
    const val MAX_OUTBOUND_STAMPS: Int = 64

    enum class FrameDecision {
        ALLOW,
        BLOCK_FLAG_SECURE,
        BLOCK_SENSITIVE_FIELD,
        BLOCK_OFFLINE_POLICY
    }

    data class FramePolicyInput(
        val flagSecureActive: Boolean,
        val targetIsOwnApp: Boolean,
        val passwordFieldVisible: Boolean = false,
        val allowOutboundUpload: Boolean = true,
        val isOutboundRequest: Boolean = false,
        val jpegByteSize: Int = 0
    )

    data class SensitiveRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val isValid: Boolean
            get() = right > left && bottom > top
    }

    fun isSelfCaptureBlockedByFlagSecure(
        flagSecureActive: Boolean,
        targetIsOwnApp: Boolean
    ): Boolean = flagSecureActive && targetIsOwnApp

    fun evaluateFrame(input: FramePolicyInput): FrameDecision {
        if (isSelfCaptureBlockedByFlagSecure(input.flagSecureActive, input.targetIsOwnApp)) {
            return FrameDecision.BLOCK_FLAG_SECURE
        }
        if (input.isOutboundRequest && !input.allowOutboundUpload) {
            return FrameDecision.BLOCK_OFFLINE_POLICY
        }
        if (input.passwordFieldVisible) {
            return FrameDecision.BLOCK_SENSITIVE_FIELD
        }
        return FrameDecision.ALLOW
    }

    /**
     * Pure-Kotlin geometry union & +4dp padding for sensitive screen regions.
     */
    object FrameRedactorMath {
        fun unionAndPadRects(
            preRects: List<SensitiveRect>,
            postRects: List<SensitiveRect>,
            padPx: Int,
            maxWidth: Int,
            maxHeight: Int
        ): List<SensitiveRect> {
            if (maxWidth <= 0 || maxHeight <= 0) return emptyList()
            val safePad = padPx.coerceAtLeast(0)
            val padded = ArrayList<SensitiveRect>(preRects.size + postRects.size)

            fun addClamped(r: SensitiveRect) {
                if (!r.isValid) return
                val l = (r.left - safePad).coerceIn(0, maxWidth)
                val t = (r.top - safePad).coerceIn(0, maxHeight)
                val ri = (r.right + safePad).coerceIn(0, maxWidth)
                val b = (r.bottom + safePad).coerceIn(0, maxHeight)
                if (ri > l && b > t) {
                    padded.add(SensitiveRect(l, t, ri, b))
                }
            }

            preRects.forEach(::addClamped)
            postRects.forEach(::addClamped)
            if (padded.size <= 1) return padded

            // Merge overlapping or touching padded rects so the redactor makes minimal canvas draws.
            val merged = ArrayList<SensitiveRect>(padded.size)
            for (candidate in padded) {
                var cur = candidate
                var i = merged.size - 1
                while (i >= 0) {
                    val other = merged[i]
                    val overlaps = cur.left <= other.right && cur.right >= other.left &&
                        cur.top <= other.bottom && cur.bottom >= other.top
                    if (overlaps) {
                        cur = SensitiveRect(
                            left = min(cur.left, other.left),
                            top = min(cur.top, other.top),
                            right = max(cur.right, other.right),
                            bottom = max(cur.bottom, other.bottom)
                        )
                        merged.removeAt(i)
                    }
                    i--
                }
                merged.add(cur)
            }
            return merged
        }
    }

    /**
     * Two-signal FLAG_SECURE detector:
     * Signal 1: Explicit secure-window capture error code.
     * Signal 2: Zero-alloc 32x32 strided luma & variance check (maxLuma <= 4 && variance < 2.0).
     */
    object FlagSecureDetector {
        data class LumaStats(
            val maxLuma: Int,
            val meanLuma: Double,
            val variance: Double,
            val sampleCount: Int
        )

        fun computeLumaFromArgb(argb: Int): Int {
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return (77 * r + 150 * g + 29 * b) ushr 8
        }

        fun computeStridedLumaStats(
            pixels: IntArray,
            width: Int,
            height: Int,
            grid: Int = LUMA_SAMPLE_GRID
        ): LumaStats {
            if (width <= 0 || height <= 0 || pixels.isEmpty()) {
                return LumaStats(0, 0.0, 0.0, 0)
            }
            val safeGrid = grid.coerceIn(1, 64)
            var count = 0
            var maxLuma = 0
            var sum = 0.0
            var sumSq = 0.0
            for (gy in 0 until safeGrid) {
                val y = ((gy.toLong() * (height - 1).coerceAtLeast(0)) / (safeGrid - 1).coerceAtLeast(1)).toInt()
                    .coerceIn(0, height - 1)
                val rowOffset = y * width
                for (gx in 0 until safeGrid) {
                    val x = ((gx.toLong() * (width - 1).coerceAtLeast(0)) / (safeGrid - 1).coerceAtLeast(1)).toInt()
                        .coerceIn(0, width - 1)
                    val idx = rowOffset + x
                    if (idx < 0 || idx >= pixels.size) continue
                    val luma = computeLumaFromArgb(pixels[idx])
                    if (luma > maxLuma) maxLuma = luma
                    sum += luma
                    sumSq += luma.toDouble() * luma.toDouble()
                    count++
                }
            }
            if (count == 0) return LumaStats(0, 0.0, 0.0, 0)
            val mean = sum / count
            val variance = (sumSq / count) - (mean * mean)
            return LumaStats(
                maxLuma = maxLuma,
                meanLuma = mean,
                variance = if (variance < 0.0) 0.0 else variance,
                sampleCount = count
            )
        }

        fun isLikelyBlankOrSecure(pixels: IntArray, width: Int, height: Int): Boolean {
            val stats = computeStridedLumaStats(pixels, width, height)
            return stats.sampleCount > 0 &&
                stats.maxLuma <= MAX_LUMA_THRESHOLD &&
                stats.variance < MAX_VARIANCE_THRESHOLD
        }

        fun evaluateTwoSignal(
            captureErrorCode: Int,
            isSecureError: Boolean,
            pixels: IntArray?,
            width: Int,
            height: Int
        ): Boolean {
            if (isSecureError || captureErrorCode < 0) return true
            if (pixels == null) return false
            return isLikelyBlankOrSecure(pixels, width, height)
        }
    }

    /**
     * Thread-safe 64-entry SHA-256 Outbound Frame Stamp LRU.
     * Ensures outbound upload endpoints reject unstamped raw image byte arrays.
     */
    object OutboundFrameStampCache {
        private val lock = Any()
        private val stamps = LinkedHashMap<String, Long>(64, 0.75f, true)

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = CharArray(digest.size * 2)
            val chars = "0123456789abcdef"
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = chars[v ushr 4]
                hex[i * 2 + 1] = chars[v and 0x0F]
            }
            return String(hex)
        }

        fun stampOutboundFrame(bytes: ByteArray, timestampMs: Long = System.currentTimeMillis()): String {
            if (bytes.isEmpty()) return ""
            val hash = sha256Hex(bytes)
            synchronized(lock) {
                stamps[hash] = timestampMs
                while (stamps.size > MAX_OUTBOUND_STAMPS) {
                    val it = stamps.entries.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    } else {
                        break
                    }
                }
            }
            return hash
        }

        fun verifyOutboundFrame(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return false
            val hash = sha256Hex(bytes)
            return synchronized(lock) {
                stamps.containsKey(hash)
            }
        }

        fun size(): Int = synchronized(lock) { stamps.size }

        fun clear() {
            synchronized(lock) { stamps.clear() }
        }
    }
}
