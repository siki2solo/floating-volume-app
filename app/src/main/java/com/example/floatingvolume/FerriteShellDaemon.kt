package com.example.floatingvolume

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process as AndroidProcess
import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Detached UID 2000 daemon launched through /system/bin/app_process.
 *
 * Security invariants:
 * - Zero hidden ActivityThread / IActivityManager reflection — public LocalServerSocket only.
 * - Zero token in CLI args, env vars, or /data/local/tmp — 256-bit (64-hex) token is piped ONCE
 *   over stdin via shell,v2,raw and immediately closed.
 * - No "</dev/null" on the --launch shell command line so stdin survives into the starter.
 * - Every client must pass BOTH SO_PEERCRED (peerCredentials.uid == ownerUid) AND constant-time
 *   MessageDigest.isEqual token check within a 2000ms handshake timeout.
 */
object FerriteShellDaemon {
    const val SOCKET_PREFIX = "ferrite_uid2000_"
    const val TOKEN_HEX_LENGTH = 64
    const val HANDSHAKE_TIMEOUT_MS = 2000
    const val MAX_FRAME_PAYLOAD_BYTES = 16 * 1024 * 1024 // 16 MiB cap
    const val STREAM_CHUNK_BYTES = 32 * 1024
    const val READY_POLL_TIMEOUT_MS = 2000L
    const val MAX_WORKER_CONCURRENCY = 4
    const val SESSION_READ_TIMEOUT_MS = 5 * 60 * 1000

    // Length-prefixed binary framing: [1B type][4B big-endian length][payload]
    const val FRAME_AUTH_TOKEN: Byte = 0x01
    const val FRAME_AUTH_OK: Byte = 0x02
    const val FRAME_AUTH_FAIL: Byte = 0x03

    const val FRAME_CMD_HEARTBEAT: Byte = 0x10
    const val FRAME_CMD_SHUTDOWN: Byte = 0x11
    const val FRAME_CMD_EXEC_RAW: Byte = 0x12

    const val FRAME_STDIN_CHUNK: Byte = 0x20
    const val FRAME_STDIN_EOF: Byte = 0x21
    const val FRAME_EXEC_CANCEL: Byte = 0x22

    const val FRAME_STDOUT_CHUNK: Byte = 0x30
    const val FRAME_STDERR_CHUNK: Byte = 0x31
    const val FRAME_EXEC_EXIT: Byte = 0x32
    const val FRAME_HEARTBEAT_REPLY: Byte = 0x33

    private val EMPTY_BYTES = ByteArray(0)
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
    private val SOCKET_NAME_REGEX = Regex("^[A-Za-z0-9._-]{8,92}$")

    data class BinaryFrame(val type: Byte, val payload: ByteArray)

    data class HeartbeatInfo(
        val versionCode: Int,
        val daemonPid: Int,
        val uid: Int,
        val startedAtElapsedMs: Long
    )

    fun socketNameForPackage(packageName: String): String = "$SOCKET_PREFIX$packageName"

    fun isValidTokenHex(token: String?): Boolean {
        if (token == null || token.length != TOKEN_HEX_LENGTH) return false
        return HEX_64_REGEX.matches(token)
    }

    fun isValidSocketName(name: String?): Boolean = name != null && SOCKET_NAME_REGEX.matches(name)

    fun constantTimeTokenEquals(expectedHex: String, providedHex: String): Boolean {
        if (!isValidTokenHex(expectedHex) || !isValidTokenHex(providedHex)) return false
        val a = expectedHex.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8)
        val b = providedHex.lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    /** Verifies BOTH SO_PEERCRED UID match AND constant-time 256-bit token equality. */
    fun verifyPeerAuth(
        peerUid: Int,
        expectedOwnerUid: Int,
        expectedTokenHex: String,
        providedTokenHex: String
    ): Boolean {
        if (expectedOwnerUid < 0 || peerUid != expectedOwnerUid) return false
        return constantTimeTokenEquals(expectedTokenHex, providedTokenHex)
    }

    fun shellSingleQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

    /**
     * Builds the shell,v2,raw starter command line.
     * - Dynamic single-quoted sourceDir (never hardcoded APK path).
     * - NEVER contains the 256-bit token, env exports, /data/local/tmp, or "</dev/null".
     */
    fun buildStarterCommand(
        sourceDir: String,
        packageName: String,
        ownerUid: Int
    ): String {
        val sockName = socketNameForPackage(packageName)
        val quotedApk = shellSingleQuote(sourceDir)
        val className = "$packageName.FerriteShellDaemon"
        return "CLASSPATH=$quotedApk /system/bin/app_process /system/bin $className --launch --socket=$sockName --owner-uid=$ownerUid"
    }

    /** Builds the detached child argv using setsid when available or HUP-trapped exec fallback. */
    fun buildChildLaunchArgs(
        packageName: String,
        socketName: String,
        ownerUid: Int,
        setsidPath: String?
    ): List<String> {
        val className = "$packageName.FerriteShellDaemon"
        return if (!setsidPath.isNullOrBlank()) {
            listOf(
                setsidPath,
                "/system/bin/app_process",
                "/system/bin",
                className,
                "--daemon",
                "--socket=$socketName",
                "--owner-uid=$ownerUid"
            )
        } else {
            listOf(
                "/system/bin/sh",
                "-c",
                "trap \"\" HUP; exec /system/bin/app_process /system/bin \"$1\" --daemon --socket=\"$2\" --owner-uid=\"$3\"",
                "_",
                className,
                socketName,
                ownerUid.toString()
            )
        }
    }

    fun buildHeartbeatJson(
        versionCode: Int,
        daemonPid: Int,
        uid: Int,
        startedAtElapsedMs: Long
    ): String {
        return JSONObject().apply {
            put("versionCode", versionCode)
            put("daemonPid", daemonPid)
            put("uid", uid)
            put("startedAtElapsedMs", startedAtElapsedMs)
        }.toString()
    }

    fun parseHeartbeatJson(raw: String): HeartbeatInfo? {
        return runCatching {
            val obj = JSONObject(raw)
            val versionCode = obj.optInt("versionCode", -1)
            val daemonPid = obj.optInt("daemonPid", -1)
            val uid = obj.optInt("uid", -1)
            val started = obj.optLong("startedAtElapsedMs", -1L)
            if (versionCode < 0 || daemonPid <= 0 || uid < 0 || started < 0L) null
            else HeartbeatInfo(versionCode, daemonPid, uid, started)
        }.getOrNull()
    }

    fun isRebootDetected(currentElapsedMs: Long, lastRecordedElapsedMs: Long): Boolean {
        return lastRecordedElapsedMs > 0L && currentElapsedMs < lastRecordedElapsedMs
    }

    fun needsVersionRestart(heartbeatVersionCode: Int, appVersionCode: Int): Boolean {
        return heartbeatVersionCode != appVersionCode
    }

    fun encodeFrame(type: Byte, payload: ByteArray = EMPTY_BYTES): ByteArray {
        val len = payload.size
        require(len <= MAX_FRAME_PAYLOAD_BYTES) { "Frame payload exceeds safety cap: $len" }
        val out = ByteArray(5 + len)
        out[0] = type
        out[1] = ((len ushr 24) and 0xFF).toByte()
        out[2] = ((len ushr 16) and 0xFF).toByte()
        out[3] = ((len ushr 8) and 0xFF).toByte()
        out[4] = (len and 0xFF).toByte()
        if (len > 0) System.arraycopy(payload, 0, out, 5, len)
        return out
    }

    @Throws(IOException::class)
    fun writeFrame(out: OutputStream, type: Byte, payload: ByteArray = EMPTY_BYTES) {
        val len = payload.size
        if (len > MAX_FRAME_PAYLOAD_BYTES) {
            throw IOException("Frame payload exceeds safety cap: $len")
        }
        val hdr = ByteArray(5)
        hdr[0] = type
        hdr[1] = ((len ushr 24) and 0xFF).toByte()
        hdr[2] = ((len ushr 16) and 0xFF).toByte()
        hdr[3] = ((len ushr 8) and 0xFF).toByte()
        hdr[4] = (len and 0xFF).toByte()
        out.write(hdr)
        if (len > 0) out.write(payload)
        out.flush()
    }

    @Throws(IOException::class)
    fun readFrame(inp: InputStream, maxPayload: Int = MAX_FRAME_PAYLOAD_BYTES): BinaryFrame? {
        val hdr = ByteArray(5)
        val first = inp.read()
        if (first < 0) return null
        hdr[0] = first.toByte()
        readFully(inp, hdr, 1, 4)
        val len = ((hdr[1].toInt() and 0xFF) shl 24) or
            ((hdr[2].toInt() and 0xFF) shl 16) or
            ((hdr[3].toInt() and 0xFF) shl 8) or
            (hdr[4].toInt() and 0xFF)
        if (len < 0 || len > maxPayload) {
            throw IOException("Invalid frame payload length: $len")
        }
        val payload = if (len == 0) EMPTY_BYTES else ByteArray(len).also { readFully(inp, it, 0, len) }
        return BinaryFrame(hdr[0], payload)
    }

    fun encodeExitCode(code: Int): ByteArray = byteArrayOf(
        ((code ushr 24) and 0xFF).toByte(),
        ((code ushr 16) and 0xFF).toByte(),
        ((code ushr 8) and 0xFF).toByte(),
        (code and 0xFF).toByte()
    )

    fun decodeExitCode(payload: ByteArray): Int {
        if (payload.size < 4) return -1
        return ((payload[0].toInt() and 0xFF) shl 24) or
            ((payload[1].toInt() and 0xFF) shl 16) or
            ((payload[2].toInt() and 0xFF) shl 8) or
            (payload[3].toInt() and 0xFF)
    }

    @Throws(IOException::class)
    private fun readFully(inp: InputStream, dst: ByteArray, off: Int, len: Int) {
        var total = 0
        while (total < len) {
            val r = inp.read(dst, off + total, len - total)
            if (r < 0) throw EOFException("Unexpected EOF reading binary frame")
            total += r
        }
    }

    private fun readTokenOnceFromStdin(): String {
        val buf = ByteArrayOutputStream(128)
        val tmp = ByteArray(128)
        try {
            while (buf.size() < 256) {
                val r = System.`in`.read(tmp)
                if (r <= 0) break
                val nlIdx = (0 until r).firstOrNull { tmp[it] == '\n'.code.toByte() || tmp[it] == '\r'.code.toByte() }
                if (nlIdx != null) {
                    if (nlIdx > 0) buf.write(tmp, 0, nlIdx)
                    break
                }
                buf.write(tmp, 0, r)
            }
        } finally {
            runCatching { System.`in`.close() }
        }
        return buf.toString(Charsets.UTF_8.name()).trim()
    }

    private fun findSetsidBinary(): String? {
        val candidates = listOf("/system/bin/setsid", "/system/xbin/setsid", "/sbin/setsid")
        return candidates.firstOrNull { File(it).let { f -> f.exists() && f.canExecute() } }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        var isLaunch = false
        var isDaemon = false
        var socketName = ""
        var ownerUid = -1

        for (arg in args) {
            when {
                arg == "--launch" -> isLaunch = true
                arg == "--daemon" -> isDaemon = true
                arg.startsWith("--socket=") -> socketName = arg.removePrefix("--socket=").trim()
                arg.startsWith("--owner-uid=") -> ownerUid = arg.removePrefix("--owner-uid=").toIntOrNull() ?: -1
            }
        }

        val token = readTokenOnceFromStdin()
        if (!isValidTokenHex(token) || !isValidSocketName(socketName) || ownerUid < 0) {
            if (isLaunch) {
                println("ERR invalid launch arguments or token")
                System.out.flush()
            }
            System.exit(2)
            return
        }

        when {
            isLaunch -> runStarter(socketName, ownerUid, token)
            isDaemon -> runDaemonServer(socketName, ownerUid, token)
            else -> System.exit(2)
        }
    }

    private fun runStarter(socketName: String, ownerUid: Int, token: String) {
        try {
            val packageName = socketName.removePrefix(SOCKET_PREFIX)
            val classPath = System.getenv("CLASSPATH").orEmpty()
            if (classPath.isBlank()) {
                println("ERR missing CLASSPATH")
                System.out.flush()
                System.exit(1)
                return
            }
            val setsidPath = findSetsidBinary()
            val argv = buildChildLaunchArgs(packageName, socketName, ownerUid, setsidPath)
            val devNull = File("/dev/null")
            val pb = ProcessBuilder(argv).apply {
                environment()["CLASSPATH"] = classPath
                redirectOutput(devNull)
                redirectError(devNull)
            }
            val child = pb.start()
            // Pipe the 256-bit token ONCE over stdin, flush, and close immediately.
            child.outputStream.use { out ->
                out.write((token + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }

            // Poll abstract LocalSocket up to 2000ms for readiness and read daemon PID.
            val deadline = SystemClock.elapsedRealtime() + READY_POLL_TIMEOUT_MS
            var readyPid = -1
            while (SystemClock.elapsedRealtime() < deadline) {
                val info = probeDaemonHeartbeat(socketName, token, timeoutMs = 400)
                if (info != null) {
                    readyPid = info.daemonPid
                    break
                }
                Thread.sleep(50L)
            }
            if (readyPid > 0) {
                println("OK $readyPid")
                System.out.flush()
                System.exit(0)
            } else {
                println("ERR daemon failed readiness check within 2000ms")
                System.out.flush()
                System.exit(1)
            }
        } catch (t: Throwable) {
            println("ERR ${t.message ?: t.javaClass.simpleName}")
            System.out.flush()
            System.exit(1)
        }
    }

    private fun probeDaemonHeartbeat(socketName: String, token: String, timeoutMs: Int): HeartbeatInfo? {
        return runCatching {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                sock.soTimeout = timeoutMs
                val out = sock.outputStream
                val inp = BufferedInputStream(sock.inputStream, 4096)
                writeFrame(out, FRAME_AUTH_TOKEN, token.toByteArray(Charsets.UTF_8))
                val auth = readFrame(inp) ?: return@use null
                if (auth.type != FRAME_AUTH_OK) return@use null
                writeFrame(out, FRAME_CMD_HEARTBEAT)
                val hb = readFrame(inp) ?: return@use null
                if (hb.type != FRAME_HEARTBEAT_REPLY) return@use null
                parseHeartbeatJson(String(hb.payload, Charsets.UTF_8))
            }
        }.getOrNull()
    }

    private fun runDaemonServer(socketName: String, ownerUid: Int, token: String) {
        val daemonPid = AndroidProcess.myPid()
        val daemonUid = AndroidProcess.myUid()
        val startedAtElapsedMs = SystemClock.elapsedRealtime()
        val versionCode = BuildConfig.VERSION_CODE
        val running = AtomicBoolean(true)
        // Dedicated single-thread control fast-path handles handshake + CMD_HEARTBEAT/CMD_SHUTDOWN
        // so 4 saturated streaming workers can never starve daemon health checks.
        val controlPool = Executors.newSingleThreadExecutor { r ->
            Thread(r, "FerriteDaemonControl").apply { isDaemon = true }
        }
        val workerSeq = java.util.concurrent.atomic.AtomicInteger(1)
        val workerPool = Executors.newFixedThreadPool(MAX_WORKER_CONCURRENCY) { r ->
            Thread(r, "FerriteDaemonWorker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
        }

        val serverSocket = try {
            LocalServerSocket(socketName)
        } catch (_: Throwable) {
            runCatching { controlPool.shutdownNow() }
            runCatching { workerPool.shutdownNow() }
            System.exit(3)
            return
        }

        try {
            while (running.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                controlPool.execute {
                    dispatchClientFastPath(
                        socket = client,
                        ownerUid = ownerUid,
                        expectedToken = token,
                        daemonPid = daemonPid,
                        daemonUid = daemonUid,
                        versionCode = versionCode,
                        startedAtElapsedMs = startedAtElapsedMs,
                        running = running,
                        serverSocket = serverSocket,
                        workerPool = workerPool
                    )
                }
            }
        } finally {
            runCatching { serverSocket.close() }
            runCatching { controlPool.shutdownNow() }
            runCatching { workerPool.shutdownNow() }
        }
        System.exit(0)
    }

    /**
     * Pure-JVM helper: returns true for lightweight daemon control frames that must execute
     * on the dedicated fast-path slot without queuing behind heavy exec/file workers.
     */
    internal fun isControlFastPathFrame(frameType: Byte): Boolean =
        frameType == FRAME_CMD_HEARTBEAT || frameType == FRAME_CMD_SHUTDOWN

    private fun dispatchClientFastPath(
        socket: LocalSocket,
        ownerUid: Int,
        expectedToken: String,
        daemonPid: Int,
        daemonUid: Int,
        versionCode: Int,
        startedAtElapsedMs: Long,
        running: AtomicBoolean,
        serverSocket: LocalServerSocket,
        workerPool: java.util.concurrent.ExecutorService
    ) {
        var handedOffToWorker = false
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val peerUid = runCatching { socket.peerCredentials.uid }.getOrDefault(-1)
            val inp = BufferedInputStream(socket.inputStream, STREAM_CHUNK_BYTES)
            val out = socket.outputStream
            val writeLock = Any()

            val authFrame = readFrame(inp, maxPayload = 256)
            val provided = if (authFrame != null && authFrame.type == FRAME_AUTH_TOKEN) {
                String(authFrame.payload, Charsets.UTF_8).trim()
            } else ""

            if (!verifyPeerAuth(peerUid, ownerUid, expectedToken, provided)) {
                synchronized(writeLock) {
                    runCatching { writeFrame(out, FRAME_AUTH_FAIL, "Unauthorized".toByteArray(Charsets.UTF_8)) }
                }
                return
            }

            synchronized(writeLock) {
                writeFrame(out, FRAME_AUTH_OK)
            }

            val cmdFrame = readFrame(inp) ?: return
            if (isControlFastPathFrame(cmdFrame.type)) {
                when (cmdFrame.type) {
                    FRAME_CMD_HEARTBEAT -> {
                        val json = buildHeartbeatJson(versionCode, daemonPid, daemonUid, startedAtElapsedMs)
                        synchronized(writeLock) {
                            writeFrame(out, FRAME_HEARTBEAT_REPLY, json.toByteArray(Charsets.UTF_8))
                        }
                    }
                    FRAME_CMD_SHUTDOWN -> {
                        synchronized(writeLock) {
                            runCatching { writeFrame(out, FRAME_EXEC_EXIT, encodeExitCode(0)) }
                        }
                        running.set(false)
                        runCatching { serverSocket.close() }
                    }
                }
                return
            }

            if (cmdFrame.type == FRAME_CMD_EXEC_RAW) {
                val command = String(cmdFrame.payload, Charsets.UTF_8)
                handedOffToWorker = true
                try {
                    workerPool.execute {
                        try {
                            socket.use { sock ->
                                sock.soTimeout = SESSION_READ_TIMEOUT_MS
                                executeRawCommand(command, inp, out, writeLock)
                            }
                        } catch (_: Throwable) {
                            // Worker stream disconnected or timed out — keep daemon alive
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    handedOffToWorker = false
                    synchronized(writeLock) {
                        runCatching {
                            writeFrame(out, FRAME_STDERR_CHUNK, "Daemon busy (max worker limit)".toByteArray(Charsets.UTF_8))
                            writeFrame(out, FRAME_EXEC_EXIT, encodeExitCode(75))
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Client disconnected or handshake timed out — keep daemon alive
        } finally {
            if (!handedOffToWorker) {
                runCatching { socket.close() }
            }
        }
    }

    private fun executeRawCommand(
        command: String,
        inp: InputStream,
        out: OutputStream,
        writeLock: Any
    ) {
        val proc = try {
            ProcessBuilder("/system/bin/sh", "-c", command).start()
        } catch (t: Throwable) {
            val err = (t.message ?: t.javaClass.simpleName).toByteArray(Charsets.UTF_8)
            synchronized(writeLock) {
                runCatching { writeFrame(out, FRAME_STDERR_CHUNK, err) }
                runCatching { writeFrame(out, FRAME_EXEC_EXIT, encodeExitCode(127)) }
            }
            return
        }

        val done = AtomicBoolean(false)

        val stdoutThread = Thread({
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            try {
                proc.inputStream.use { s ->
                    while (true) {
                        val r = s.read(buf)
                        if (r <= 0) break
                        val chunk = buf.copyOf(r)
                        synchronized(writeLock) {
                            writeFrame(out, FRAME_STDOUT_CHUNK, chunk)
                        }
                    }
                }
            } catch (_: Throwable) {
                runCatching { proc.destroyForcibly() }
            }
        }, "FerriteDaemonOut").apply { isDaemon = true; start() }

        val stderrThread = Thread({
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            try {
                proc.errorStream.use { s ->
                    while (true) {
                        val r = s.read(buf)
                        if (r <= 0) break
                        val chunk = buf.copyOf(r)
                        synchronized(writeLock) {
                            writeFrame(out, FRAME_STDERR_CHUNK, chunk)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Ignore stream close
            }
        }, "FerriteDaemonErr").apply { isDaemon = true; start() }

        val stdinThread = Thread({
            try {
                val pIn = proc.outputStream
                while (!done.get()) {
                    val frame = readFrame(inp) ?: break
                    when (frame.type) {
                        FRAME_STDIN_CHUNK -> {
                            pIn.write(frame.payload)
                            pIn.flush()
                        }
                        FRAME_STDIN_EOF -> {
                            runCatching { pIn.flush() }
                            runCatching { pIn.close() }
                            break
                        }
                        FRAME_EXEC_CANCEL -> {
                            runCatching { proc.destroyForcibly() }
                            break
                        }
                    }
                }
            } catch (_: Throwable) {
                runCatching { proc.outputStream.close() }
            }
        }, "FerriteDaemonIn").apply { isDaemon = true; start() }

        val exitCode = try {
            proc.waitFor()
        } catch (_: InterruptedException) {
            runCatching { proc.destroyForcibly() }
            130
        } finally {
            done.set(true)
        }

        runCatching { stdoutThread.join(1500L) }
        runCatching { stderrThread.join(1000L) }
        runCatching { proc.outputStream.close() }
        runCatching { stdinThread.interrupt() }
        runCatching { proc.waitFor(200L, TimeUnit.MILLISECONDS) }

        synchronized(writeLock) {
            runCatching { writeFrame(out, FRAME_EXEC_EXIT, encodeExitCode(exitCode)) }
        }
    }
}
