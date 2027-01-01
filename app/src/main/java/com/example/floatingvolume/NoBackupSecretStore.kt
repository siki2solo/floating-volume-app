package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/**
 * Stores sensitive local bridge/API bearer tokens inside noBackupFilesDir/secrets/
 * with 0600 POSIX permissions so android:allowBackup="true" cannot cloud-backup them.
 * Pure-JVM SharedPreferences-only fallback stays safe for unit tests.
 */
object NoBackupSecretStore {
    private const val DIR_NAME = "secrets"
    private const val FILE_MCP_TOKEN = "mcp_bearer_token"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun secretFile(ctx: Context, name: String): File {
        val dir = File(ctx.noBackupFilesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, name)
    }

    private fun tightenPermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
        runCatching {
            val perms = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            Files.setPosixFilePermissions(file.toPath(), perms)
        }
    }

    fun writeSecret(name: String, value: String, fallbackPrefs: SharedPreferences? = null, legacyPrefKey: String? = null) {
        val clean = value.trim()
        val ctx = appContext
        if (ctx != null) {
            runCatching {
                val f = secretFile(ctx, name)
                if (clean.isEmpty()) {
                    if (f.exists()) f.delete()
                } else {
                    SecretBoundaryGuard.writePrivate0600Atomic(f, clean)
                    tightenPermissions(f)
                }
            }
            if (legacyPrefKey != null) {
                fallbackPrefs?.edit()?.remove(legacyPrefKey)?.apply()
            }
            return
        }
        if (legacyPrefKey != null) {
            fallbackPrefs?.edit()?.apply {
                if (clean.isEmpty()) remove(legacyPrefKey) else putString(legacyPrefKey, clean)
            }?.apply()
        }
    }

    fun readSecret(name: String, fallbackPrefs: SharedPreferences? = null, legacyPrefKey: String? = null): String {
        val ctx = appContext
        if (ctx != null) {
            val f = secretFile(ctx, name)
            val fromFile = runCatching { if (f.exists()) f.readText(Charsets.UTF_8).trim() else "" }.getOrDefault("")
            if (fromFile.isNotEmpty()) return fromFile
            // One-time transparent migration from legacy SharedPreferences
            if (legacyPrefKey != null && fallbackPrefs != null) {
                val legacy = fallbackPrefs.getString(legacyPrefKey, "").orEmpty().trim()
                if (legacy.isNotEmpty()) {
                    writeSecret(name, legacy, fallbackPrefs, legacyPrefKey)
                    return legacy
                }
            }
            return ""
        }
        return if (legacyPrefKey != null) fallbackPrefs?.getString(legacyPrefKey, "").orEmpty().trim() else ""
    }

    fun readMcpBearerToken(prefs: SharedPreferences): String =
        readSecret(FILE_MCP_TOKEN, prefs, LocalMcpBridgeClient.KEY_MCP_BEARER_TOKEN)

    fun writeMcpBearerToken(prefs: SharedPreferences, token: String) =
        writeSecret(FILE_MCP_TOKEN, token, prefs, LocalMcpBridgeClient.KEY_MCP_BEARER_TOKEN)

    fun hasMcpBearerToken(prefs: SharedPreferences): Boolean =
        readMcpBearerToken(prefs).isNotEmpty()
}
