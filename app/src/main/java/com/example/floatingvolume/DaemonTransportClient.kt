package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.system.Os
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified privileged transport layer for Ferrite v6.6.
 *
 * - Persists active detached daemon session strictly in noBackupFilesDir/adb_identity/daemon_session.json (0600).
 * - Hard-excluded from Auto Backup, SettingsBackupManager, DataExportHubController, and AppStorageManagerController.
 * - Probes heartbeat on startup: re-attaches directly if VERSION_CODE matches, or sends CMD_SHUTDOWN and
 *   auto-restarts on VERSION_CODE mismatch when Wireless ADB is connected.
 * - Transparently prefers Detached Daemon (UID 2000) and falls back to LocalAdbEngine.
 * - NEVER kills an intentionally detached daemon on Activity destroy; only explicit stopDaemon() kills it.
 */
class DaemonTransportClient(
    context: Context,
    private val prefs: SharedPreferences,
    private val localAdbEngineProvider: () -> LocalAdbEngine?
) {
    private val appContext = context.applicationContext
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteDaemonTransport").apply { isDaemon = true }
    }
    private val timeoutExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "FerriteDaemonTimeout").apply { isDaemon = true }
    }
    private val sessionLock = Any()
    private val startLock = Any()

    @Volatile
    private var activeSession: DaemonSession? = null

    @Volatile
    private var daemonAlive: Boolean = false

    @Volatile
    private var rebootDetectedFlag: Boolean = false

    @Volatile
    private var pendingVersionRestart: Boolean = false

    enum class TransportMode {
        STOPPED,
        WIRELESS_ADB,
        DETACHED_DAEMON
    }

    data class DaemonSession(
        val token: String,
        val socketName: String,
        val daemonPid: Int,
        val startedAtElapsedMs: Long,
        val versionCode: Int
    )

    data class TransportStatus(
        val mode: TransportMode,
        val daemonPid: Int,
        val uid: Int,
        val startedAtElapsedMs: Long,
        val activePort: Int,
        val versionCode: Int,
        val rebootDetected: Boolean,
        val versionMismatchRestartPending: Boolean,
        val detail: String
    )

    fun isDetachedModeEnabled(): Boolean = prefs.getBoolean(PREF_DETACHED_ENABLED, true)

    fun setDetachedModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_DETACHED_ENABLED, enabled).apply()
    }

    fun isRebootDetected(): Boolean = rebootDetectedFlag

    fun isDaemonAlive(): Boolean = daemonAlive && activeSession != null

    fun isConnected(): Boolean = isDaemonAlive() || (localAdbEngineProvider()?.isConnected() == true)

    fun getLocalAdbEngine(): LocalAdbEngine? = localAdbEngineProvider()

    fun getCurrentStatus(): TransportStatus {
        val adb = localAdbEngineProvider()
        val adbConnected = adb?.isConnected() == true
        val activePort = adb?.getRememberedPort() ?: 0
        val sess = activeSession
        return when {
            daemonAlive && sess != null -> TransportStatus(
                mode = TransportMode.DETACHED_DAEMON,
                daemonPid = sess.daemonPid,
                uid = 2000,
                startedAtElapsedMs = sess.startedAtElapsedMs,
                activePort = activePort,
                versionCode = sess.versionCode,
                rebootDetected = false,
                versionMismatchRestartPending = false,
                detail = "PID ${sess.daemonPid} · Persists after closing Wireless Debugging"
            )
            adbConnected -> TransportStatus(
                mode = TransportMode.WIRELESS_ADB,
                daemonPid = -1,
                uid = 2000,
                startedAtElapsedMs = 0L,
                activePort = activePort,
                versionCode = BuildConfig.VERSION_CODE,
                rebootDetected = false,
                versionMismatchRestartPending = pendingVersionRestart,
                detail = "Wireless ADB session active (${adb?.connectedEndpoint.orEmpty().ifBlank { "127.0.0.1" }})"
            )
            else -> TransportStatus(
                mode = TransportMode.STOPPED,
                daemonPid = -1,
                uid = -1,
                startedAtElapsedMs = 0L,
                activePort = activePort,
                versionCode = BuildConfig.VERSION_CODE,
                rebootDetected = rebootDetectedFlag,
                versionMismatchRestartPending = pendingVersionRestart,
                detail = if (rebootDetectedFlag) {
                    "Device reboot detected — complete 2-tap re-wake to restart UID 2000 daemon."
                } else {
                    "Stopped"
                }
            )
        }
    }

    /**
     * Probes persisted daemon_session.json on startup/resume:
     * - Detects device reboot via SystemClock.elapsedRealtime().
     * - Re-attaches silently if alive & VERSION_CODE matches.
     * - Shuts down & flags auto-restart if VERSION_CODE mismatches.
     */
    fun probeSessionOnStartup(onComplete: (TransportStatus) -> Unit) {
        ioExecutor.execute {
            val status = probeSessionBlocking()
            onComplete(status)
        }
    }

    fun probeSessionBlocking(): TransportStatus {
        val nowElapsed = SystemClock.elapsedRealtime()
        val lastRecordedElapsed = prefs.getLong(PREF_LAST_ELAPSED_MS, 0L)
        val saved = readSessionFile()

        // Reboot detection works even if session file was already cleared
        if (FerriteShellDaemon.isRebootDetected(nowElapsed, lastRecordedElapsed) ||
            (saved != null && FerriteShellDaemon.isRebootDetected(nowElapsed, saved.startedAtElapsedMs))
        ) {
            clearSessionFile()
            synchronized(sessionLock) {
                activeSession = null
                daemonAlive = false
                rebootDetectedFlag = true
                pendingVersionRestart = false
            }
            prefs.edit().remove(PREF_LAST_ELAPSED_MS).apply()
            return getCurrentStatus()
        }

        if (saved == null) {
            synchronized(sessionLock) {
                activeSession = null
                daemonAlive = false
                if (localAdbEngineProvider()?.isConnected() == true) {
                    rebootDetectedFlag = false
                }
            }
            return getCurrentStatus()
        }

        val hb = sendHeartbeat(saved.socketName, saved.token, timeoutMs = 1500)
        if (hb == null) {
            clearSessionFile()
            synchronized(sessionLock) {
                activeSession = null
                daemonAlive = false
            }
            return getCurrentStatus()
        }

        if (FerriteShellDaemon.needsVersionRestart(hb.versionCode, BuildConfig.VERSION_CODE)) {
            sendShutdown(saved.socketName, saved.token)
            clearSessionFile()
            synchronized(sessionLock) {
                activeSession = null
                daemonAlive = false
                pendingVersionRestart = true
            }
            val adb = localAdbEngineProvider()
            if (adb != null && adb.isConnected() && isDetachedModeEnabled()) {
                val restarted = startDaemonBlocking(adb)
                if (restarted.isSuccess) return restarted.getOrThrow()
            }
            return getCurrentStatus()
        }

        synchronized(sessionLock) {
            val verified = saved.copy(
                daemonPid = hb.daemonPid,
                startedAtElapsedMs = hb.startedAtElapsedMs,
                versionCode = hb.versionCode
            )
            activeSession = verified
            daemonAlive = true
            rebootDetectedFlag = false
            pendingVersionRestart = false
            writeSessionFile(verified)
        }
        prefs.edit().putLong(PREF_LAST_ELAPSED_MS, hb.startedAtElapsedMs).apply()
        return getCurrentStatus()
    }

    /** Starts (or cleanly restarts) the detached UID 2000 daemon over the active Wireless ADB connection. */
    fun startOrRestartDaemon(
        adbEngine: LocalAdbEngine,
        onComplete: (Result<TransportStatus>) -> Unit
    ) {
        ioExecutor.execute {
            onComplete(startDaemonBlocking(adbEngine))
        }
    }

    fun startDaemonBlocking(adbEngine: LocalAdbEngine): Result<TransportStatus> {
        return synchronized(startLock) {
            if (!adbEngine.isConnected()) {
                return@synchronized Result.failure(IllegalStateException("Connect Wireless ADB first to start the detached daemon."))
            }
            // Cleanly stop any previous daemon and wait briefly for the abstract socket name to release
            // so the replacement process does not hit EADDRINUSE.
            val prev = activeSession ?: readSessionFile()
            if (prev != null) {
                sendShutdown(prev.socketName, prev.token)
                waitForSocketRelease(prev.socketName, prev.token, FerriteShellDaemon.SHUTDOWN_DRAIN_TIMEOUT_MS)
                clearSessionFile()
                synchronized(sessionLock) {
                    activeSession = null
                    daemonAlive = false
                }
            }

            val token = generateTokenHex256()
            val socketName = FerriteShellDaemon.socketNameForPackage(appContext.packageName)
            val sourceDir = appContext.applicationInfo.sourceDir
            val ownerUid = AndroidProcess.myUid()
            val launchCmd = FerriteShellDaemon.buildStarterCommand(sourceDir, appContext.packageName, ownerUid)

            val outBuf = ByteArrayOutputStream()
            val errBuf = ByteArrayOutputStream()
            val stdinBytes = (token + "\n").toByteArray(Charsets.UTF_8)
            val res = adbEngine.executeShellV2Raw(
                command = launchCmd,
                stdinStream = ByteArrayInputStream(stdinBytes),
                closeStdinWhenDone = true,
                onStdout = { chunk -> synchronized(outBuf) { outBuf.write(chunk) } },
                onStderr = { chunk -> synchronized(errBuf) { errBuf.write(chunk) } },
                timeoutMs = 12_000L
            )
            val outText = outBuf.toString(Charsets.UTF_8.name()).trim()
            val errText = errBuf.toString(Charsets.UTF_8.name()).trim()

            if (res.errorMessage != null || res.exitCode != 0 || !FerriteShellDaemon.isStarterSuccessOutput(outText)) {
                val reason = FerriteShellDaemon.formatStarterLaunchFailure(
                    exitCode = res.exitCode,
                    stdout = outText,
                    stderr = errText,
                    transportError = res.errorMessage
                )
                return@synchronized Result.failure(IOException(reason))
            }

            // Poll readiness directly from FERRITE's own process (ownerUid) so SO_PEERCRED stays strictly locked.
            val (hb, hbError) = awaitDaemonHeartbeat(socketName, token, FerriteShellDaemon.READY_POLL_TIMEOUT_MS)
            if (hb == null) {
                val detail = hbError?.let { " ($it)" }.orEmpty()
                return@synchronized Result.failure(
                    IOException("Daemon launched but heartbeat failed within ${FerriteShellDaemon.READY_POLL_TIMEOUT_MS}ms$detail.")
                )
            }

            val session = DaemonSession(
                token = token,
                socketName = socketName,
                daemonPid = hb.daemonPid,
                startedAtElapsedMs = hb.startedAtElapsedMs,
                versionCode = hb.versionCode
            )
            writeSessionFile(session)
            prefs.edit().putLong(PREF_LAST_ELAPSED_MS, hb.startedAtElapsedMs).apply()
            synchronized(sessionLock) {
                activeSession = session
                daemonAlive = true
                rebootDetectedFlag = false
                pendingVersionRestart = false
            }
            Result.success(getCurrentStatus())
        }
    }

    /** Explicitly shuts down the detached daemon and wipes daemon_session.json. */
    fun stopDaemon(disconnectAdb: Boolean = true, onComplete: ((TransportStatus) -> Unit)? = null) {
        ioExecutor.execute {
            stopDaemonBlocking(disconnectAdb)
            onComplete?.invoke(getCurrentStatus())
        }
    }

    fun stopDaemonBlocking(disconnectAdb: Boolean = true) {
        val sess = activeSession ?: readSessionFile()
        if (sess != null) {
            sendShutdown(sess.socketName, sess.token)
        }
        clearSessionFile()
        prefs.edit().remove(PREF_LAST_ELAPSED_MS).apply()
        synchronized(sessionLock) {
            activeSession = null
            daemonAlive = false
            pendingVersionRestart = false
        }
        if (disconnectAdb) {
            runCatching { localAdbEngineProvider()?.disconnect() }
        }
    }

    /** Unified shell execution preferring Detached Daemon and falling back to LocalAdbEngine. */
    fun exec(
        command: String,
        stdinStream: InputStream? = null,
        closeStdinWhenDone: Boolean = true,
        timeoutMs: Long = LocalAdbEngine.DEFAULT_SHELL_TIMEOUT_MS,
        cancelledFlag: AtomicBoolean = AtomicBoolean(false),
        maxOutputBytes: Int = LocalAdbEngine.MAX_SHELL_CAPTURE_BYTES
    ): LocalAdbEngine.ShellResult = executeShellV2(
        command, stdinStream, closeStdinWhenDone, timeoutMs, cancelledFlag, maxOutputBytes
    )

    fun executeShellV2(
        command: String,
        stdinStream: InputStream? = null,
        closeStdinWhenDone: Boolean = true,
        timeoutMs: Long = LocalAdbEngine.DEFAULT_SHELL_TIMEOUT_MS,
        cancelledFlag: AtomicBoolean = AtomicBoolean(false),
        maxOutputBytes: Int = LocalAdbEngine.MAX_SHELL_CAPTURE_BYTES
    ): LocalAdbEngine.ShellResult {
        val sess = activeSession
        if (daemonAlive && sess != null) {
            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()
            val truncated = AtomicBoolean(false)
            val rawRes = execRawViaDaemon(
                session = sess,
                command = command,
                stdinStream = stdinStream,
                closeStdinWhenDone = closeStdinWhenDone,
                onStdout = { chunk ->
                    synchronized(stdoutBuf) {
                        if (stdoutBuf.size() < maxOutputBytes) {
                            val remain = maxOutputBytes - stdoutBuf.size()
                            stdoutBuf.write(chunk, 0, minOf(remain, chunk.size))
                            if (chunk.size > remain) truncated.set(true)
                        } else {
                            truncated.set(true)
                        }
                    }
                },
                onStderr = { chunk ->
                    synchronized(stderrBuf) {
                        if (stderrBuf.size() < maxOutputBytes) {
                            val remain = maxOutputBytes - stderrBuf.size()
                            stderrBuf.write(chunk, 0, minOf(remain, chunk.size))
                            if (chunk.size > remain) truncated.set(true)
                        } else {
                            truncated.set(true)
                        }
                    }
                },
                onStdinProgressBytes = null,
                timeoutMs = timeoutMs,
                cancelledFlag = cancelledFlag
            )
            if (!rawRes.first) {
                // Daemon socket unreachable — fall back cleanly to LocalAdbEngine if connected
                val adb = localAdbEngineProvider()
                if (adb != null && adb.isConnected()) {
                    return adb.executeShellV2(command, stdinStream, closeStdinWhenDone, timeoutMs, cancelledFlag, maxOutputBytes)
                }
            }
            val rr = rawRes.second
            return LocalAdbEngine.ShellResult(
                exitCode = rr.exitCode,
                stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
                stderr = stderrBuf.toString(Charsets.UTF_8.name()),
                truncated = truncated.get(),
                cancelled = rr.cancelled,
                timedOut = rr.timedOut,
                errorMessage = rr.errorMessage
            )
        }
        val adb = localAdbEngineProvider()
            ?: return LocalAdbEngine.ShellResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                truncated = false,
                cancelled = false,
                timedOut = false,
                errorMessage = "UID 2000 transport unavailable"
            )
        return adb.executeShellV2(command, stdinStream, closeStdinWhenDone, timeoutMs, cancelledFlag, maxOutputBytes)
    }

    /** Unified binary-safe streaming executor preferring Detached Daemon and falling back to LocalAdbEngine. */
    fun execRawStream(
        command: String,
        stdinStream: InputStream? = null,
        closeStdinWhenDone: Boolean = true,
        onStdout: ((ByteArray) -> Unit)? = null,
        onStderr: ((ByteArray) -> Unit)? = null,
        onStdinProgressBytes: ((Long) -> Unit)? = null,
        timeoutMs: Long = LocalAdbEngine.DEFAULT_RAW_STREAM_TIMEOUT_MS,
        cancelledFlag: AtomicBoolean = AtomicBoolean(false)
    ): LocalAdbEngine.RawStreamResult = executeShellV2Raw(
        command, stdinStream, closeStdinWhenDone, onStdout, onStderr, onStdinProgressBytes, timeoutMs, cancelledFlag
    )

    fun executeShellV2Raw(
        command: String,
        stdinStream: InputStream? = null,
        closeStdinWhenDone: Boolean = true,
        onStdout: ((ByteArray) -> Unit)? = null,
        onStderr: ((ByteArray) -> Unit)? = null,
        onStdinProgressBytes: ((Long) -> Unit)? = null,
        timeoutMs: Long = LocalAdbEngine.DEFAULT_RAW_STREAM_TIMEOUT_MS,
        cancelledFlag: AtomicBoolean = AtomicBoolean(false)
    ): LocalAdbEngine.RawStreamResult {
        val sess = activeSession
        if (daemonAlive && sess != null) {
            val (usedDaemon, rr) = execRawViaDaemon(
                session = sess,
                command = command,
                stdinStream = stdinStream,
                closeStdinWhenDone = closeStdinWhenDone,
                onStdout = onStdout,
                onStderr = onStderr,
                onStdinProgressBytes = onStdinProgressBytes,
                timeoutMs = timeoutMs,
                cancelledFlag = cancelledFlag
            )
            if (usedDaemon) return rr
            val adb = localAdbEngineProvider()
            if (adb != null && adb.isConnected()) {
                return adb.executeShellV2Raw(
                    command, stdinStream, closeStdinWhenDone, onStdout, onStderr, onStdinProgressBytes, timeoutMs, cancelledFlag
                )
            }
            return rr
        }
        val adb = localAdbEngineProvider()
            ?: return LocalAdbEngine.RawStreamResult(
                exitCode = -1,
                stdoutBytes = 0L,
                stderrBytes = 0L,
                cancelled = false,
                timedOut = false,
                errorMessage = "UID 2000 transport unavailable"
            )
        return adb.executeShellV2Raw(
            command, stdinStream, closeStdinWhenDone, onStdout, onStderr, onStdinProgressBytes, timeoutMs, cancelledFlag
        )
    }

    /** Lifecycle teardown — intentionally does NOT kill the detached daemon! */
    fun detach() {
        runCatching { ioExecutor.shutdownNow() }
        runCatching { timeoutExecutor.shutdownNow() }
    }

    private fun execRawViaDaemon(
        session: DaemonSession,
        command: String,
        stdinStream: InputStream?,
        closeStdinWhenDone: Boolean,
        onStdout: ((ByteArray) -> Unit)?,
        onStderr: ((ByteArray) -> Unit)?,
        onStdinProgressBytes: ((Long) -> Unit)?,
        timeoutMs: Long,
        cancelledFlag: AtomicBoolean
    ): Pair<Boolean, LocalAdbEngine.RawStreamResult> {
        val sock = try {
            LocalSocket().apply {
                connect(LocalSocketAddress(session.socketName, LocalSocketAddress.Namespace.ABSTRACT))
                soTimeout = FerriteShellDaemon.HANDSHAKE_TIMEOUT_MS
            }
        } catch (_: Throwable) {
            synchronized(sessionLock) { daemonAlive = false }
            return false to LocalAdbEngine.RawStreamResult(
                exitCode = -1,
                stdoutBytes = 0L,
                stderrBytes = 0L,
                cancelled = false,
                timedOut = false,
                errorMessage = "Detached daemon disconnected"
            )
        }

        val timedOut = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val writeLock = Any()
        var timeoutFuture: ScheduledFuture<*>? = null

        return try {
            sock.use { s ->
                val out = s.outputStream
                val inp = BufferedInputStream(s.inputStream, FerriteShellDaemon.STREAM_CHUNK_BYTES)
                synchronized(writeLock) {
                    FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_AUTH_TOKEN, session.token.toByteArray(Charsets.UTF_8))
                }
                val auth = FerriteShellDaemon.readFrame(inp, maxPayload = 256)
                if (auth == null || auth.type != FerriteShellDaemon.FRAME_AUTH_OK) {
                    synchronized(sessionLock) { daemonAlive = false }
                    clearSessionFile()
                    return false to LocalAdbEngine.RawStreamResult(
                        exitCode = -1,
                        stdoutBytes = 0L,
                        stderrBytes = 0L,
                        cancelled = false,
                        timedOut = false,
                        errorMessage = "Daemon authentication rejected"
                    )
                }
                s.soTimeout = 0
                synchronized(writeLock) {
                    FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_CMD_EXEC_RAW, command.toByteArray(Charsets.UTF_8))
                }

                timeoutFuture = timeoutExecutor.schedule({
                    if (!finished.get()) {
                        timedOut.set(true)
                        synchronized(writeLock) {
                            runCatching { FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_EXEC_CANCEL) }
                        }
                        runCatching { s.close() }
                    }
                }, timeoutMs.coerceAtLeast(1000L), TimeUnit.MILLISECONDS)

                val stdinPump = Thread({
                    try {
                        if (stdinStream != null) {
                            val buf = ByteArray(FerriteShellDaemon.STREAM_CHUNK_BYTES)
                            var sent = 0L
                            while (!finished.get() && !cancelledFlag.get()) {
                                val r = stdinStream.read(buf)
                                if (r <= 0) break
                                val chunk = buf.copyOf(r)
                                synchronized(writeLock) {
                                    FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_STDIN_CHUNK, chunk)
                                }
                                sent += r
                                onStdinProgressBytes?.invoke(sent)
                            }
                        }
                        if (cancelledFlag.get()) {
                            synchronized(writeLock) {
                                runCatching { FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_EXEC_CANCEL) }
                            }
                        } else if (closeStdinWhenDone) {
                            synchronized(writeLock) {
                                runCatching { FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_STDIN_EOF) }
                            }
                        }
                    } catch (_: Throwable) {
                        // Pipe closed
                    }
                }, "FerriteDaemonStdin").apply { isDaemon = true; start() }

                var exitCode = -1
                var stdoutBytes = 0L
                var stderrBytes = 0L
                while (true) {
                    if (cancelledFlag.get()) {
                        synchronized(writeLock) {
                            runCatching { FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_EXEC_CANCEL) }
                        }
                    }
                    val frame = FerriteShellDaemon.readFrame(inp) ?: break
                    when (frame.type) {
                        FerriteShellDaemon.FRAME_STDOUT_CHUNK -> {
                            stdoutBytes += frame.payload.size
                            onStdout?.invoke(frame.payload)
                        }
                        FerriteShellDaemon.FRAME_STDERR_CHUNK -> {
                            stderrBytes += frame.payload.size
                            onStderr?.invoke(frame.payload)
                        }
                        FerriteShellDaemon.FRAME_EXEC_EXIT -> {
                            exitCode = FerriteShellDaemon.decodeExitCode(frame.payload)
                            break
                        }
                    }
                }
                finished.set(true)
                runCatching { stdinPump.join(300L) }
                true to LocalAdbEngine.RawStreamResult(
                    exitCode = exitCode,
                    stdoutBytes = stdoutBytes,
                    stderrBytes = stderrBytes,
                    cancelled = cancelledFlag.get(),
                    timedOut = timedOut.get(),
                    errorMessage = if (timedOut.get()) "Command timed out" else null
                )
            }
        } catch (t: Throwable) {
            finished.set(true)
            true to LocalAdbEngine.RawStreamResult(
                exitCode = -1,
                stdoutBytes = 0L,
                stderrBytes = 0L,
                cancelled = cancelledFlag.get(),
                timedOut = timedOut.get(),
                errorMessage = if (timedOut.get()) "Command timed out" else t.message ?: t.javaClass.simpleName
            )
        } finally {
            runCatching { timeoutFuture?.cancel(true) }
        }
    }

    private fun waitForSocketRelease(socketName: String, token: String, timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(100L)
        val pauseLatch = java.util.concurrent.CountDownLatch(1)
        while (SystemClock.elapsedRealtime() < deadline) {
            val (hb, _) = sendHeartbeatDetailed(socketName, token, timeoutMs = 200)
            if (hb == null) return
            try {
                pauseLatch.await(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun awaitDaemonHeartbeat(
        socketName: String,
        token: String,
        totalTimeoutMs: Long
    ): Pair<FerriteShellDaemon.HeartbeatInfo?, String?> {
        val deadline = SystemClock.elapsedRealtime() + totalTimeoutMs.coerceAtLeast(500L)
        var lastError: String? = null
        val pauseLatch = java.util.concurrent.CountDownLatch(1)
        while (SystemClock.elapsedRealtime() < deadline) {
            val (hb, err) = sendHeartbeatDetailed(socketName, token, timeoutMs = 450)
            if (hb != null) return hb to null
            if (!err.isNullOrBlank()) lastError = err
            try {
                pauseLatch.await(100L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return null to "Interrupted while waiting for daemon heartbeat"
            }
        }
        return null to lastError
    }

    private fun sendHeartbeat(socketName: String, token: String, timeoutMs: Int): FerriteShellDaemon.HeartbeatInfo? =
        sendHeartbeatDetailed(socketName, token, timeoutMs).first

    private fun sendHeartbeatDetailed(
        socketName: String,
        token: String,
        timeoutMs: Int
    ): Pair<FerriteShellDaemon.HeartbeatInfo?, String?> {
        return try {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = timeoutMs
                val out = sock.outputStream
                val inp = BufferedInputStream(sock.inputStream, 4096)
                FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_AUTH_TOKEN, token.toByteArray(Charsets.UTF_8))
                val auth = FerriteShellDaemon.readFrame(inp, maxPayload = 256)
                    ?: return@use null to "EOF during daemon auth"
                if (auth.type != FerriteShellDaemon.FRAME_AUTH_OK) {
                    val msg = String(auth.payload, Charsets.UTF_8).trim().ifBlank { "auth rejected" }
                    return@use null to "Daemon auth rejected: $msg"
                }
                FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_CMD_HEARTBEAT)
                val hb = FerriteShellDaemon.readFrame(inp, maxPayload = 4096)
                    ?: return@use null to "EOF reading heartbeat"
                if (hb.type != FerriteShellDaemon.FRAME_HEARTBEAT_REPLY) {
                    return@use null to "Unexpected heartbeat frame: ${hb.type}"
                }
                val parsed = FerriteShellDaemon.parseHeartbeatJson(String(hb.payload, Charsets.UTF_8))
                if (parsed == null) null to "Invalid heartbeat JSON" else parsed to null
            }
        } catch (t: Throwable) {
            null to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun sendShutdown(socketName: String, token: String) {
        runCatching {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = 1200
                val out = sock.outputStream
                val inp = BufferedInputStream(sock.inputStream, 1024)
                FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_AUTH_TOKEN, token.toByteArray(Charsets.UTF_8))
                val auth = FerriteShellDaemon.readFrame(inp, maxPayload = 256) ?: return@use
                if (auth.type == FerriteShellDaemon.FRAME_AUTH_OK) {
                    FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_CMD_SHUTDOWN)
                    runCatching { FerriteShellDaemon.readFrame(inp, maxPayload = 64) }
                }
            }
        }
    }

    private fun sessionFile(): File = File(AdbKeyStore.getIdentityDir(appContext), SESSION_FILE_NAME)

    private fun writeSessionFile(session: DaemonSession) {
        runCatching {
            val file = sessionFile()
            val json = JSONObject().apply {
                put("token", session.token)
                put("socketName", session.socketName)
                put("daemonPid", session.daemonPid)
                put("startedAtElapsedMs", session.startedAtElapsedMs)
                put("versionCode", session.versionCode)
            }.toString()
            file.writeText(json, Charsets.UTF_8)
            applyMode0600(file)
        }
    }

    private fun readSessionFile(): DaemonSession? {
        return runCatching {
            val file = sessionFile()
            if (!file.exists() || !file.isFile) return@runCatching null
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val token = obj.optString("token", "")
            val socketName = obj.optString("socketName", "")
            val daemonPid = obj.optInt("daemonPid", -1)
            val started = obj.optLong("startedAtElapsedMs", -1L)
            val ver = obj.optInt("versionCode", -1)
            if (!FerriteShellDaemon.isValidTokenHex(token) || !FerriteShellDaemon.isValidSocketName(socketName) || daemonPid <= 0 || started < 0L || ver < 0) {
                null
            } else {
                DaemonSession(token, socketName, daemonPid, started, ver)
            }
        }.getOrNull()
    }

    private fun clearSessionFile() {
        runCatching {
            val f = sessionFile()
            if (f.exists()) f.delete()
        }
    }

    private fun applyMode0600(file: File) {
        val posixOk = runCatching {
            Os.chmod(file.absolutePath, 384) // octal 0600
            true
        }.getOrDefault(false)
        if (!posixOk) {
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
                file.setExecutable(false, false)
            }
        }
    }

    private fun generateTokenHex256(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(64)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    companion object {
        const val SESSION_FILE_NAME = "daemon_session.json"
        const val PREF_DETACHED_ENABLED = "detached_daemon_enabled"
        const val PREF_LAST_ELAPSED_MS = "daemon_last_elapsed_ms"
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
