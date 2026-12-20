package com.example.floatingvolume

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * UID + signing-certificate SHA-256 pinned authorization registry and bounded audit ring buffer.
 * Stored strictly inside context.noBackupFilesDir/broker_registry/ with 0600 owner-only permissions.
 * Excluded from Android Auto Backup, device transfer, settings backups, diagnostics, and storage cleanup.
 */
object BrokerAuthRegistry {
    const val REGISTRY_DIR_NAME = "broker_registry"
    const val AUTHORIZED_APPS_FILE = "authorized_apps.json"
    const val TERMUX_TOKEN_FILE = "termux_bridge_token"
    const val MAX_AUDIT_ENTRIES = 100
    const val MAX_AUDIT_CMD_CHARS = 160
    const val TOKEN_HEX_LENGTH = 64

    enum class ClientDecision {
        ALLOW,
        DENY,
        ASK
    }

    data class ClientRecord(
        val packageName: String,
        val uid: Int,
        val signingCertSha256: String,
        val decision: ClientDecision,
        val updatedAtMs: Long,
        val certMismatch: Boolean = false
    )

    data class AuditEntry(
        val timestampMs: Long,
        val caller: String,
        val commandSnippet: String,
        val exitCode: Int,
        val status: String
    )

    private val lock = Any()
    private val auditRing = ArrayDeque<AuditEntry>(MAX_AUDIT_ENTRIES)
    private val BEARER_REGEX = Regex("""Bearer\s+[A-Za-z0-9._~+/=-]{6,}""", RegexOption.IGNORE_CASE)
    private val AUTH_KV_REGEX = Regex("""(termux_bridge_token|mcp_bearer_token|asm_hf_bearer_token|authorization|token)\s*[:=]\s*[^\s,;"]+""", RegexOption.IGNORE_CASE)
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Hard exclusion check for backup, export, diagnostics, and storage-cleanup managers.
     * Covers broker_registry/, termux_bridge_token, authorized_apps.json, and adb_identity/.
     */
    fun isExcludedPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val normalized = path.replace('\\', '/').lowercase(Locale.ROOT)
        return normalized.contains("/$REGISTRY_DIR_NAME/") ||
            normalized.endsWith("/$REGISTRY_DIR_NAME") ||
            normalized == REGISTRY_DIR_NAME ||
            normalized.contains(TERMUX_TOKEN_FILE) ||
            normalized.contains(AUTHORIZED_APPS_FILE) ||
            normalized.contains("/adb_identity/") ||
            normalized.endsWith("/adb_identity") ||
            normalized == "adb_identity" ||
            normalized.contains("adb_rsa_priv") ||
            normalized.contains("adb_rsa_pub") ||
            normalized.contains("adb_rsa_cert") ||
            normalized.contains("daemon_session")
    }

    /**
     * Pure-JVM pinning decision:
     * - Unknown caller -> ASK
     * - Changed UID OR changed signing-cert SHA-256 -> auto-revoke (ASK + certMismatch = true)
     * - Exact match -> existing decision
     */
    fun evaluateCallerPin(
        existing: ClientRecord?,
        callerUid: Int,
        callerCertSha256: String
    ): Pair<ClientDecision, Boolean> {
        if (existing == null) return ClientDecision.ASK to false
        val uidChanged = existing.uid != callerUid
        val certChanged = callerCertSha256.isBlank() ||
            !existing.signingCertSha256.equals(callerCertSha256, ignoreCase = true)
        return if (uidChanged || certChanged) {
            ClientDecision.ASK to true
        } else {
            existing.decision to false
        }
    }

    /** Redacts raw Bearer tokens / secret key-value pairs and truncates command text. */
    fun redactCommandForAudit(rawCommand: String, extraSecret: String? = null): String {
        var out = rawCommand.replace('\r', ' ').replace('\n', ' ').trim()
        if (!extraSecret.isNullOrBlank()) {
            out = out.replace(extraSecret, "[REDACTED]")
        }
        out = BEARER_REGEX.replace(out, "Bearer [REDACTED]")
        out = AUTH_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}=[REDACTED]" }
        return if (out.length > MAX_AUDIT_CMD_CHARS) out.substring(0, MAX_AUDIT_CMD_CHARS) + "…" else out
    }

    fun appendAuditToList(
        ring: ArrayDeque<AuditEntry>,
        caller: String,
        rawCommand: String,
        exitCode: Int,
        status: String,
        extraSecret: String? = null,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        while (ring.size >= MAX_AUDIT_ENTRIES) {
            ring.removeFirst()
        }
        ring.addLast(
            AuditEntry(
                timestampMs = timestampMs,
                caller = caller.ifBlank { "unknown" }.take(80),
                commandSnippet = redactCommandForAudit(rawCommand, extraSecret),
                exitCode = exitCode,
                status = status.take(32)
            )
        )
    }

    fun recordAudit(
        caller: String,
        rawCommand: String,
        exitCode: Int,
        status: String,
        extraSecret: String? = null
    ) {
        synchronized(lock) {
            appendAuditToList(auditRing, caller, rawCommand, exitCode, status, extraSecret)
        }
    }

    fun getAuditSnapshot(): List<AuditEntry> = synchronized(lock) {
        auditRing.toList().asReversed()
    }

    fun clearAuditLog() = synchronized(lock) {
        auditRing.clear()
    }

    fun getRegistryDir(context: Context): File {
        val dir = File(context.noBackupFilesDir, REGISTRY_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        applyOwnerOnlyPermissions(dir, isDir = true)
        return dir
    }

    fun getAuthorizedApps(context: Context): List<ClientRecord> = synchronized(lock) {
        loadRecordsLocked(context).sortedBy { it.packageName.lowercase(Locale.ROOT) }
    }

    fun evaluateAndUpsertCaller(
        context: Context,
        packageName: String,
        uid: Int,
        signingCertSha256: String
    ): Pair<ClientDecision, Boolean> = synchronized(lock) {
        val records = loadRecordsLocked(context).toMutableList()
        val idx = records.indexOfFirst { it.packageName == packageName }
        val existing = if (idx >= 0) records[idx] else null
        val (decision, mismatch) = evaluateCallerPin(existing, uid, signingCertSha256)
        val now = System.currentTimeMillis()
        if (existing == null || mismatch) {
            val updated = ClientRecord(
                packageName = packageName,
                uid = uid,
                signingCertSha256 = signingCertSha256.lowercase(Locale.ROOT),
                decision = ClientDecision.ASK,
                updatedAtMs = now,
                certMismatch = mismatch
            )
            if (idx >= 0) records[idx] = updated else records.add(updated)
            saveRecordsLocked(context, records)
        }
        decision to mismatch
    }

    fun setClientDecision(context: Context, packageName: String, decision: ClientDecision) = synchronized(lock) {
        val records = loadRecordsLocked(context).toMutableList()
        val idx = records.indexOfFirst { it.packageName == packageName }
        if (idx < 0) return@synchronized
        val prev = records[idx]
        records[idx] = prev.copy(
            decision = decision,
            updatedAtMs = System.currentTimeMillis(),
            certMismatch = if (decision == ClientDecision.ALLOW) false else prev.certMismatch
        )
        saveRecordsLocked(context, records)
    }

    fun revokeClient(context: Context, packageName: String) = synchronized(lock) {
        val records = loadRecordsLocked(context).filterNot { it.packageName == packageName }
        saveRecordsLocked(context, records)
    }

    fun revokeAll(context: Context) = synchronized(lock) {
        saveRecordsLocked(context, emptyList())
    }

    fun getOrCreateTermuxToken(context: Context): String = synchronized(lock) {
        val f = File(getRegistryDir(context), TERMUX_TOKEN_FILE)
        val existing = runCatching { f.readText(Charsets.UTF_8).trim() }.getOrDefault("")
        if (existing.length == TOKEN_HEX_LENGTH && existing.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return@synchronized existing.lowercase(Locale.ROOT)
        }
        return@synchronized generateAndWriteTokenLocked(f)
    }

    fun rotateTermuxToken(context: Context): String = synchronized(lock) {
        val f = File(getRegistryDir(context), TERMUX_TOKEN_FILE)
        return@synchronized generateAndWriteTokenLocked(f)
    }

    fun readTermuxTokenIfExists(context: Context): String? = synchronized(lock) {
        val f = File(getRegistryDir(context), TERMUX_TOKEN_FILE)
        if (!f.exists()) return@synchronized null
        val t = runCatching { f.readText(Charsets.UTF_8).trim() }.getOrDefault("")
        return@synchronized if (t.length == TOKEN_HEX_LENGTH) t.lowercase(Locale.ROOT) else null
    }

    fun constantTimeEquals(expected: String, provided: String): Boolean {
        if (expected.isEmpty() || provided.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8),
            provided.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Resolves SHA-256 hex digest of an installed app's signing certificate across API 26-36.
     */
    fun getSigningCertSha256(context: Context, packageName: String): String {
        return runCatching {
            val pm = context.packageManager
            val rawSigBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo
                val sigs = when {
                    signingInfo == null -> null
                    signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners
                    else -> signingInfo.signingCertificateHistory
                }
                sigs?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()?.toByteArray()
            }
            if (rawSigBytes == null || rawSigBytes.isEmpty()) "" else sha256Hex(rawSigBytes)
        }.getOrDefault("")
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    private fun generateAndWriteTokenLocked(file: File): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        val token = String(chars)
        file.writeText(token, Charsets.UTF_8)
        applyOwnerOnlyPermissions(file, isDir = false)
        return token
    }

    private fun loadRecordsLocked(context: Context): List<ClientRecord> {
        val f = File(getRegistryDir(context), AUTHORIZED_APPS_FILE)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = mutableListOf<ClientRecord>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pkgName = obj.optString("packageName", "").trim()
                if (!LocalAdbEngine.validatePackageName(pkgName)) continue
                val dec = runCatching { ClientDecision.valueOf(obj.optString("decision", "ASK")) }
                    .getOrDefault(ClientDecision.ASK)
                out.add(
                    ClientRecord(
                        packageName = pkgName,
                        uid = obj.optInt("uid", -1),
                        signingCertSha256 = obj.optString("signingCertSha256", ""),
                        decision = dec,
                        updatedAtMs = obj.optLong("updatedAtMs", 0L),
                        certMismatch = obj.optBoolean("certMismatch", false)
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun saveRecordsLocked(context: Context, records: List<ClientRecord>) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(JSONObject().apply {
                put("packageName", r.packageName)
                put("uid", r.uid)
                put("signingCertSha256", r.signingCertSha256)
                put("decision", r.decision.name)
                put("updatedAtMs", r.updatedAtMs)
                put("certMismatch", r.certMismatch)
            })
        }
        val dir = getRegistryDir(context)
        val tmp = File(dir, "$AUTHORIZED_APPS_FILE.tmp")
        val target = File(dir, AUTHORIZED_APPS_FILE)
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        applyOwnerOnlyPermissions(tmp, isDir = false)
        if (!tmp.renameTo(target)) {
            target.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
        applyOwnerOnlyPermissions(target, isDir = false)
    }

    private fun applyOwnerOnlyPermissions(file: File, isDir: Boolean) {
        val mode = if (isDir) 448 else 384 // 0700 / 0600
        runCatching { Os.chmod(file.absolutePath, mode) }.onFailure {
            runCatching {
                file.setReadable(false, false); file.setReadable(true, true)
                file.setWritable(false, false); file.setWritable(true, true)
                file.setExecutable(false, false); if (isDir) file.setExecutable(true, true)
            }
        }
    }
}
