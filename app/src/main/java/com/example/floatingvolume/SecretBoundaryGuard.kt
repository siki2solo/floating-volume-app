package com.example.floatingvolume

import android.os.Build
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * Single source of truth for FERRITE's secret storage boundary across all 3 private
 * directories (adb_identity/, broker_registry/, app_lock/) and all 5 exclusion surfaces
 * (backup_rules.xml, data_extraction_rules.xml, SettingsBackupManager,
 * DataExportHubController, AppStorageManagerController).
 *
 * Pure-JVM testable: accepts an injectable chmodFn so unit tests verify exact
 * pre-write 0600 call ordering and .tmp cleanup without Robolectric or Os.chmod.
 */
object SecretBoundaryGuard {
    const val DIR_ADB_IDENTITY = "adb_identity"
    const val DIR_BROKER_REGISTRY = "broker_registry"
    const val DIR_APP_LOCK = "app_lock"

    val EXCLUDED_DIRS: Set<String> = linkedSetOf(
        DIR_ADB_IDENTITY,
        DIR_BROKER_REGISTRY,
        DIR_APP_LOCK
    )

    private val SENSITIVE_KEY_MARKERS: List<String> = listOf(
        "adb_identity",
        "broker_registry",
        "app_lock",
        "termux_bridge_token",
        "daemon_session",
        "master_secret",
        "duress_secret",
        "secrets.json",
        "adbkey",
        "private_key",
        "auth_token",
        "api_token",
        "hf_token",
        "bearer"
    )

    /**
     * Returns true when a path points to or resides inside any protected secret directory.
     * Normalizes slashes and handles trailing separators and relative/absolute paths.
     */
    fun isExcludedPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val norm = path.replace('\\', '/').trim().lowercase(Locale.US)
        if (norm.contains("..")) {
            // Check raw segments conservatively when path traversal tokens appear.
            val rawSegments = norm.split('/')
            if (rawSegments.any { it in EXCLUDED_DIRS }) return true
        }
        val segments = norm.split('/')
        return segments.any { it in EXCLUDED_DIRS }
    }

    /**
     * Returns true when a preference or JSON key name relates to protected secret material
     * and must never be exported in backups, diagnostics, or UI dumps.
     */
    fun isSensitiveKey(key: String?): Boolean {
        if (key.isNullOrBlank()) return false
        val lower = key.trim().lowercase(Locale.US)
        return SENSITIVE_KEY_MARKERS.any { lower.contains(it) }
    }

    /**
     * Redacts bearer tokens, Hugging Face tokens, API keys, and sensitive key=value pairs from logs.
     */
    fun redactText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return raw
            .replace(Regex("""(?i)(bearer\s+)[A-Za-z0-9._~+/=-]+"""), "$1[REDACTED]")
            .replace(Regex("""\bhf_[A-Za-z0-9]{12,}\b"""), "hf_[REDACTED]")
            .replace(Regex("""\bsk-[A-Za-z0-9_-]{12,}\b"""), "sk-[REDACTED]")
            .replace(
                Regex("""(?i)((?:token|secret|password|apikey|api_key|authorization|bearer)[\s"']*[:=][\s"']*)[^\s"',;\}]+"""),
                "$1[REDACTED]"
            )
    }

    /**
     * Ensures a private directory exists and applies owner-only 0700 permissions on Android.
     */
    fun ensurePrivateDir0700(
        dir: File,
        chmodDirFn: (File, Int) -> Unit = ::defaultChmod
    ) {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        runCatching { chmodDirFn(dir, 448) } // 0700 octal
    }

    /**
     * Default POSIX chmod wrapper using android.system.Os on API 21+ with java.io.File fallback.
     */
    fun defaultChmod(file: File, modeOctal: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                Os.chmod(file.absolutePath, modeOctal)
                return
            } catch (_: Throwable) {
                // Fall through to java.io.File owner-only fallback below.
            }
        }
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable((modeOctal and 256) != 0, true)
            file.setWritable((modeOctal and 128) != 0, true)
            if (file.isDirectory) {
                file.setExecutable((modeOctal and 64) != 0, true)
            }
        }
    }

    /**
     * Writes secret bytes atomically with strict 0600 pre-write ordering:
     *   1. Ensure parent dir exists (0700 best-effort)
     *   2. Create sibling temp file (.tmp)
     *   3. chmodFn(tmp, 0600) BEFORE writing any secret byte
     *   4. Write payload + flush + fd.sync()
     *   5. Atomic renameTo(target) (fallback safe replace only if rename fails)
     *   6. chmodFn(target, 0600)
     *   7. Guarantee .tmp cleanup in finally on any failure
     *
     * Returns true on success, false if write or move failed.
     */
    fun writePrivate0600Atomic(
        target: File,
        bytes: ByteArray,
        chmodFn: (File, Int) -> Unit = ::defaultChmod,
        chmodDirFn: (File, Int) -> Unit = ::defaultChmod
    ): Boolean {
        val parent = target.parentFile ?: return false
        ensurePrivateDir0700(parent, chmodDirFn)
        val tmp = File(parent, "." + target.name + ".ferrite.tmp")
        var succeeded = false
        try {
            if (tmp.exists() && !tmp.delete()) {
                return false
            }
            if (!tmp.createNewFile()) {
                return false
            }
            // Enforce owner-only 0600 BEFORE writing any secret byte to disk.
            chmodFn(tmp, 384) // 0600 octal
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            val renamed = tmp.renameTo(target)
            if (!renamed) {
                // On Windows/some filesystems renameTo fails when destination exists.
                if (target.exists() && !target.delete()) {
                    return false
                }
                if (!tmp.renameTo(target)) {
                    return false
                }
            }
            chmodFn(target, 384) // 0600 octal
            succeeded = true
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            if (!succeeded || tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    /** Convenience overload writing UTF-8 text via [writePrivate0600Atomic]. */
    fun writePrivate0600Atomic(
        target: File,
        text: String,
        chmodFn: (File, Int) -> Unit = ::defaultChmod,
        chmodDirFn: (File, Int) -> Unit = ::defaultChmod
    ): Boolean = writePrivate0600Atomic(
        target = target,
        bytes = text.toByteArray(Charsets.UTF_8),
        chmodFn = chmodFn,
        chmodDirFn = chmodDirFn
    )
}
