package com.example.floatingvolume

import java.net.URI
import java.util.Locale

object ModelUrlPolicy {

    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val MODEL_EXTENSIONS = listOf(".gguf", ".litertlm", ".task", ".bin")

    sealed class UrlCheckResult {
        data class Allowed(val normalizedUrl: String, val isLoopbackHttp: Boolean) : UrlCheckResult()
        data class Rejected(val reason: String) : UrlCheckResult()
    }

    fun evaluateModelUrl(rawUrl: String?): UrlCheckResult {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return UrlCheckResult.Rejected("URL is empty")
        }
        if (trimmed.contains("\n") || trimmed.contains("\r") || trimmed.contains(" ")) {
            return UrlCheckResult.Rejected("URL must not contain whitespace or control characters")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return UrlCheckResult.Rejected("Malformed URL syntax")

        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        val host = uri.host?.lowercase(Locale.US).orEmpty()

        return when (scheme) {
            "https" -> {
                if (host.isEmpty()) {
                    UrlCheckResult.Rejected("HTTPS URL is missing a valid host")
                } else {
                    UrlCheckResult.Allowed(trimmed, isLoopbackHttp = false)
                }
            }
            "http" -> {
                if (isLoopbackHost(host)) {
                    UrlCheckResult.Allowed(trimmed, isLoopbackHttp = true)
                } else {
                    UrlCheckResult.Rejected("Plain HTTP is blocked for remote hosts; use https:// (or localhost / 127.0.0.1 for local Termux servers)")
                }
            }
            "file", "content", "javascript", "data" -> {
                UrlCheckResult.Rejected("Scheme '$scheme://' is not allowed for remote model downloads")
            }
            else -> UrlCheckResult.Rejected("Unsupported URL scheme '$scheme'")
        }
    }

    fun isAllowedModelUrl(rawUrl: String?): Boolean {
        return evaluateModelUrl(rawUrl) is UrlCheckResult.Allowed
    }

    fun isLoopbackHost(rawHost: String?): Boolean {
        val host = rawHost?.trim()?.lowercase(Locale.US)?.removePrefix("[")?.removeSuffix("]").orEmpty()
        return host == "localhost" || host == "127.0.0.1" || host == "::1"
    }

    fun isAllowedHfPageUrl(rawUrl: String?): Boolean {
        val check = evaluateModelUrl(rawUrl)
        if (check !is UrlCheckResult.Allowed || check.isLoopbackHttp) return false
        val host = runCatching { URI(check.normalizedUrl).host?.lowercase(Locale.US).orEmpty() }.getOrDefault("")
        return host == "huggingface.co" || host.endsWith(".huggingface.co") || host == "hf-mirror.com"
    }

    fun hasSupportedModelExtension(fileNameOrUrl: String?): Boolean {
        val clean = fileNameOrUrl?.substringBefore('?')?.substringBefore('#')?.lowercase(Locale.US).orEmpty()
        return MODEL_EXTENSIONS.any { clean.endsWith(it) }
    }

    fun normalizeOptionalSha256(rawSha: String?): String? {
        val trimmed = rawSha?.trim()?.lowercase(Locale.US).orEmpty()
        if (trimmed.isEmpty()) return null
        return if (SHA256_REGEX.matches(trimmed)) trimmed else null
    }

    fun isValidOptionalSha256(rawSha: String?): Boolean {
        val trimmed = rawSha?.trim().orEmpty()
        return trimmed.isEmpty() || SHA256_REGEX.matches(trimmed)
    }

    fun sanitizeLocalFileName(rawName: String, fallback: String = "byom-model.gguf"): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\').substringBefore('?')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
        if (cleaned.isEmpty()) return fallback
        return if (cleaned.length > 120) cleaned.take(120) else cleaned
    }
}
