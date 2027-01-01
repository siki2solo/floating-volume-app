package com.example.floatingvolume

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * Non-blocking exported ContentProvider broker for third-party Android apps calling ContentResolver.call().
 * Authority: ${applicationId}.broker (never impersonates any third-party authority).
 *
 * Security model:
 * - Resolves caller strictly via kernel Binder.getCallingUid() + PackageManager.getPackagesForUid()
 * - Pins caller by (packageName, uid, signingCertSha256) via BrokerAuthRegistry
 * - NEVER blocks the Binder thread waiting for UI approval: unapproved callers receive PENDING_APPROVAL immediately
 * - Approved callers run bounded commands (<= 16 KB, no NUL bytes, 256 KB output cap) via DaemonTransportClient
 */
class FerriteBrokerProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return errorBundle("UNAVAILABLE", "Context unavailable")
        if (isDuressFacadeActive()) {
            return buildDuressDecoyBundle(method)
        }
        val callingUid = Binder.getCallingUid()
        val packages = runCatching { ctx.packageManager.getPackagesForUid(callingUid) }.getOrNull()
        val callerPkg = packages?.firstOrNull()?.takeIf { LocalAdbEngine.validatePackageName(it) }
            ?: return errorBundle("DENIED", "Unable to verify caller package for UID $callingUid").also {
                BrokerAuthRegistry.recordAudit("uid:$callingUid", method, -1, "DENIED")
            }

        val certSha256 = BrokerAuthRegistry.getSigningCertSha256(ctx, callerPkg)
        val (decision, mismatch) = BrokerAuthRegistry.evaluateAndUpsertCaller(ctx, callerPkg, callingUid, certSha256)

        if (method == METHOD_PING) {
            return Bundle().apply {
                putString(KEY_STATUS, when (decision) {
                    BrokerAuthRegistry.ClientDecision.ALLOW -> "OK"
                    BrokerAuthRegistry.ClientDecision.DENY -> "DENIED"
                    BrokerAuthRegistry.ClientDecision.ASK -> "PENDING_APPROVAL"
                })
                if (decision == BrokerAuthRegistry.ClientDecision.ALLOW) {
                    putBoolean(KEY_CERT_MISMATCH, mismatch)
                }
                putString(KEY_CALLER, callerPkg)
            }
        }

        if (decision == BrokerAuthRegistry.ClientDecision.ASK) {
            BrokerAuthRegistry.recordAudit(callerPkg, arg ?: method, -1, if (mismatch) "CERT_MISMATCH" else "PENDING_APPROVAL")
            return Bundle().apply {
                putString(KEY_STATUS, "PENDING_APPROVAL")
                putBoolean(KEY_CERT_MISMATCH, mismatch)
                putInt(KEY_EXIT_CODE, -1)
                putString(KEY_STDERR, if (mismatch) "Caller UID or signing certificate changed — re-approval required in Ferrite." else "Approval pending in Ferrite → ADB → Authorized Apps.")
            }
        }

        if (decision == BrokerAuthRegistry.ClientDecision.DENY) {
            BrokerAuthRegistry.recordAudit(callerPkg, arg ?: method, -1, "DENIED")
            return errorBundle("DENIED", "Caller denied in Ferrite.")
        }

        if (method != METHOD_EXEC) {
            return errorBundle("UNKNOWN_METHOD", "Unsupported method: $method")
        }

        val command = (arg?.takeIf { it.isNotEmpty() } ?: extras?.getString(KEY_COMMAND)).orEmpty()
        if (command.isBlank() || command.contains('\u0000') || command.toByteArray(Charsets.UTF_8).size > MAX_COMMAND_BYTES) {
            BrokerAuthRegistry.recordAudit(callerPkg, command, -1, "INVALID_CMD")
            return errorBundle("INVALID_COMMAND", "Command must be non-empty, <= 16 KB, and free of NUL bytes.")
        }

        val prefs = FloatingVolumeService.openCanonicalPrefs(ctx)
        val client = DaemonTransportClient(ctx.applicationContext, prefs) { null }
        client.probeSessionBlocking()
        if (!client.isDaemonAlive()) {
            client.detach()
            BrokerAuthRegistry.recordAudit(callerPkg, command, -1, "DAEMON_NOT_RUNNING")
            return errorBundle("DAEMON_NOT_RUNNING", "UID 2000 detached daemon is not running.")
        }

        val res = client.executeShellV2(command, timeoutMs = EXEC_TIMEOUT_MS, maxOutputBytes = MAX_OUTPUT_BYTES)
        client.detach()
        val status = when {
            res.timedOut -> "TIMEOUT"
            res.errorMessage != null -> "ERROR"
            res.exitCode == 0 -> "OK"
            else -> "EXIT_${res.exitCode}"
        }
        BrokerAuthRegistry.recordAudit(callerPkg, command, res.exitCode, status)
        return Bundle().apply {
            putString(KEY_STATUS, status)
            putInt(KEY_EXIT_CODE, res.exitCode)
            putString(KEY_STDOUT, capUtf8(res.stdout, MAX_OUTPUT_BYTES))
            putString(KEY_STDERR, capUtf8(res.stderr.ifBlank { res.errorMessage.orEmpty() }, MAX_OUTPUT_BYTES))
            putBoolean(KEY_TRUNCATED, res.truncated)
        }
    }

    private fun errorBundle(status: String, message: String): Bundle = Bundle().apply {
        putString(KEY_STATUS, status)
        putInt(KEY_EXIT_CODE, -1)
        putString(KEY_STDERR, message)
    }

    private fun capUtf8(raw: String, maxBytes: Int): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= maxBytes) raw else String(bytes, 0, maxBytes, Charsets.UTF_8)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_PING = "ping"
        const val METHOD_EXEC = "exec"
        const val KEY_STATUS = "status"
        const val KEY_COMMAND = "command"
        const val KEY_EXIT_CODE = "exitCode"
        const val KEY_STDOUT = "stdout"
        const val KEY_STDERR = "stderr"
        const val KEY_TRUNCATED = "truncated"
        const val KEY_CERT_MISMATCH = "certMismatch"
        const val KEY_CALLER = "caller"

        const val MAX_COMMAND_BYTES = 16 * 1024
        const val MAX_OUTPUT_BYTES = 256 * 1024
        const val EXEC_TIMEOUT_MS = 20_000L

        /** Pure-JVM testable Duress Decoy status helper. */
        fun isDuressFacadeActive(overrideForTest: Boolean? = null): Boolean =
            overrideForTest ?: AppLockManager.isDuressSessionActive()

        fun buildDuressDecoyStatusLabel(): String = "DAEMON_NOT_RUNNING"
        fun buildDuressDecoyMessage(): String = "UID 2000 detached daemon is not running."
    }

    private fun buildDuressDecoyBundle(method: String): Bundle = Bundle().apply {
        putString(KEY_STATUS, buildDuressDecoyStatusLabel())
        putInt(KEY_EXIT_CODE, -1)
        putString(KEY_STDOUT, "")
        putString(KEY_STDERR, if (method == METHOD_PING) "" else buildDuressDecoyMessage())
        putBoolean(KEY_TRUNCATED, false)
    }
}
