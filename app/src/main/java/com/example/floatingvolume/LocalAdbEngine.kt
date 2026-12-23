package com.example.floatingvolume

import android.content.Context
import android.content.SharedPreferences
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.ssl.SSLSockets
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket

/**
 * Pure-Kotlin standalone Wireless ADB Engine (UID 2000 shell) for Ferrite v6.5.
 *
 * Security & platform guarantees:
 * - Zero new Gradle dependencies, zero .so native libraries, zero new manifest permissions.
 * - Uses public API 31+ android.net.ssl.SSLSockets.exportKeyingMaterial("adb-label\u0000", null, 64).
 * - Uses NsdManager.registerServiceInfoCallback on API 34+ and serialized resolveService() on API 31–33.
 * - Remembers last paired host/port locally (excluded from SettingsBackupManager) and falls back
 *   to live _adb-tls-connect._tcp mDNS discovery when Android randomizes the connect port on toggle.
 * - Full shell,v2 sub-packet framing (stdin/stdout/stderr/exit/close_stdin) with cooperative cancel.
 */
class LocalAdbEngine(
    context: Context,
    private val prefs: SharedPreferences
) {
    private val appContext = context.applicationContext
    private val ioExecutor = FerriteExecutors.adbPool
    private val nsdManager: NsdManager? =
        runCatching { appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()

    private val stateLock = Any()
    private val streamIoLock = Any()
    private val streamIdGen = AtomicInteger(1)

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeOutput: OutputStream? = null

    @Volatile
    private var activeMaxData: Int = DEFAULT_MAX_DATA_BYTES

    @Volatile
    var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set

    @Volatile
    var connectedEndpoint: String? = null
        private set

    @Volatile
    var lastMdnsError: String = ""
        private set

    private val discoveryLogs = java.util.concurrent.CopyOnWriteArrayList<String>()

    fun getDiscoveryLogs(): List<String> = discoveryLogs.toList()

    private fun appendDiscoveryLog(msg: String) {
        if (msg.isBlank()) return
        discoveryLogs.add(msg)
        while (discoveryLogs.size > 40) {
            runCatching { discoveryLogs.removeAt(0) }
        }
    }

    // mDNS listeners (API 34+ service info callbacks vs API 31–33 serialized resolve)
    private var pairingDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var connectDiscoveryListener: NsdManager.DiscoveryListener? = null
    private val api34Callbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
    private val resolveQueue = ArrayDeque<Pair<NsdServiceInfo, (DiscoveredService) -> Unit>>()
    private val resolvingNow = AtomicBoolean(false)

    enum class ConnectionState {
        DISCONNECTED,
        PAIRING,
        CONNECTING,
        CONNECTED,
        UNSUPPORTED_API
    }

    enum class PathTier {
        DIRECT_WRITABLE,
        ADB_WRITABLE,
        ROOT_READ_ONLY,
        BLOCKED
    }

    data class DiscoveredService(
        val serviceName: String,
        val serviceType: String,
        val host: String,
        val port: Int
    )

    sealed class PairingResult {
        data class Success(val endpoint: String, val keyFingerprint: String) : PairingResult()
        data class Error(val message: String) : PairingResult()
    }

    sealed class ConnectResult {
        data class Connected(val endpoint: String, val banner: String, val maxData: Int) : ConnectResult()
        data class Error(val message: String) : ConnectResult()
    }

    data class ShellResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val truncated: Boolean,
        val cancelled: Boolean,
        val timedOut: Boolean,
        val errorMessage: String? = null
    )

    data class RawStreamResult(
        val exitCode: Int,
        val stdoutBytes: Long,
        val stderrBytes: Long,
        val cancelled: Boolean,
        val timedOut: Boolean,
        val errorMessage: String? = null
    )

    data class RemoteStatEntry(
        val name: String,
        val fullPath: String,
        val isDirectory: Boolean,
        val isSymlink: Boolean,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    data class ValidatedObbTarget(
        val packageName: String,
        val fileName: String,
        val remotePath: String
    )

    /** 6-byte AOSP PairingPacketHeader: version (1B), type (1B), payloadLength (4B big-endian). */
    data class PairingPacketHeader(
        val version: Int,
        val type: Int,
        val payloadLength: Int
    ) {
        fun encode(): ByteArray = ByteBuffer.allocate(PAIRING_HEADER_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(version.toByte())
            .put(type.toByte())
            .putInt(payloadLength)
            .array()

        companion object {
            fun decode(bytes: ByteArray): PairingPacketHeader {
                require(bytes.size == PAIRING_HEADER_BYTES) { "Invalid pairing header size: ${bytes.size}" }
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
                val version = bb.get().toInt() and 0xFF
                val type = bb.get().toInt() and 0xFF
                val length = bb.int
                require(length in 0..MAX_PAIRING_PAYLOAD_BYTES) {
                    "Rejected out-of-bounds pairing payload length: $length"
                }
                return PairingPacketHeader(version, type, length)
            }
        }
    }

    /** 24-byte little-endian ADB transport message header + bounded payload. */
    data class AdbMessage(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray = ByteArray(0)
    ) {
        fun encode(): ByteArray {
            val bb = ByteBuffer.allocate(ADB_HEADER_BYTES + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(command)
            bb.putInt(arg0)
            bb.putInt(arg1)
            bb.putInt(payload.size)
            bb.putInt(computeLegacyChecksum(payload))
            bb.putInt(command xor -1)
            if (payload.isNotEmpty()) bb.put(payload)
            return bb.array()
        }

        companion object {
            fun readFrom(input: DataInputStream, maxPayloadBytes: Int = DEFAULT_MAX_DATA_BYTES): AdbMessage {
                val hdr = ByteArray(ADB_HEADER_BYTES)
                input.readFully(hdr)
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val command = bb.int
                val arg0 = bb.int
                val arg1 = bb.int
                val dataLength = bb.int
                bb.int // legacy checksum
                val magic = bb.int
                if (magic != (command xor -1)) {
                    throw SecurityException("Invalid ADB message magic header")
                }
                if (dataLength < 0 || dataLength > maxPayloadBytes) {
                    throw SecurityException("Rejected oversized ADB payload: $dataLength bytes")
                }
                val payload = ByteArray(dataLength)
                if (dataLength > 0) input.readFully(payload)
                return AdbMessage(command, arg0, arg1, payload)
            }

            fun computeLegacyChecksum(data: ByteArray): Int {
                var sum = 0
                for (b in data) sum += (b.toInt() and 0xFF)
                return sum
            }
        }
    }

    /** AOSP shell,v2 sub-packet: id (1B) + length (4B LE) + payload. */
    data class ShellV2Packet(val id: Int, val payload: ByteArray) {
        fun encode(): ByteArray {
            val out = ByteArray(SHELL_V2_HEADER_BYTES + payload.size)
            out[0] = id.toByte()
            val len = payload.size
            out[1] = (len and 0xFF).toByte()
            out[2] = ((len ushr 8) and 0xFF).toByte()
            out[3] = ((len ushr 16) and 0xFF).toByte()
            out[4] = ((len ushr 24) and 0xFF).toByte()
            if (payload.isNotEmpty()) System.arraycopy(payload, 0, out, SHELL_V2_HEADER_BYTES, payload.size)
            return out
        }

        companion object {
            fun parseAll(bytes: ByteArray, leftoverCarry: ByteArrayOutputStream? = null): List<ShellV2Packet> {
                val packets = mutableListOf<ShellV2Packet>()
                var offset = 0
                while (offset + SHELL_V2_HEADER_BYTES <= bytes.size) {
                    val id = bytes[offset].toInt() and 0xFF
                    val len = (bytes[offset + 1].toInt() and 0xFF) or
                        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                        ((bytes[offset + 3].toInt() and 0xFF) shl 16) or
                        ((bytes[offset + 4].toInt() and 0xFF) shl 24)
                    if (len < 0 || len > MAX_SHELL_V2_PACKET_BYTES) {
                        throw SecurityException("Rejected invalid shell,v2 packet length: $len")
                    }
                    if (offset + SHELL_V2_HEADER_BYTES + len > bytes.size) break
                    val data = bytes.copyOfRange(offset + SHELL_V2_HEADER_BYTES, offset + SHELL_V2_HEADER_BYTES + len)
                    packets.add(ShellV2Packet(id, data))
                    offset += SHELL_V2_HEADER_BYTES + len
                }
                if (leftoverCarry != null && offset < bytes.size) {
                    leftoverCarry.write(bytes, offset, bytes.size - offset)
                }
                return packets
            }
        }
    }

    /** Returns true if this Android device supports public TLS 1.3 EKM export (API 31+). */
    fun isPlatformSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    fun isConnected(): Boolean = connectionState == ConnectionState.CONNECTED && activeSocket != null && activeOutput != null

    fun hasPairedIdentity(): Boolean = runCatching { AdbKeyStore.hasIdentity(appContext) }.getOrDefault(false)

    fun getRememberedHost(): String = prefs.getString(PREF_LAST_HOST, LOOPBACK_HOST).orEmpty().ifBlank { LOOPBACK_HOST }
    fun getRememberedPort(): Int = prefs.getInt(PREF_LAST_PORT, 0)

    private fun saveRememberedEndpoint(host: String, port: Int) {
        prefs.edit()
            .putString(PREF_LAST_HOST, host)
            .putInt(PREF_LAST_PORT, port)
            .apply()
    }

    /** Starts mDNS discovery for Wireless Debugging pairing service (_adb-tls-pairing._tcp). */
    fun startPairingDiscovery(onFound: (DiscoveredService) -> Unit, onError: ((String) -> Unit)? = null) {
        stopPairingDiscovery()
        pairingDiscoveryListener = startMdnsDiscovery(SERVICE_TYPE_PAIRING, onFound, onError = onError)
    }

    /** Starts mDNS discovery for Wireless Debugging connect service (_adb-tls-connect._tcp). */
    fun startConnectDiscovery(onFound: (DiscoveredService) -> Unit, onError: ((String) -> Unit)? = null) {
        stopConnectDiscovery()
        connectDiscoveryListener = startMdnsDiscovery(SERVICE_TYPE_CONNECT, onFound, onError = onError)
    }

    fun stopPairingDiscovery() {
        pairingDiscoveryListener?.let { runCatching { nsdManager?.stopServiceDiscovery(it) } }
        pairingDiscoveryListener = null
    }

    fun stopConnectDiscovery() {
        connectDiscoveryListener?.let { runCatching { nsdManager?.stopServiceDiscovery(it) } }
        connectDiscoveryListener = null
    }

    fun stopAllDiscovery() {
        stopPairingDiscovery()
        stopConnectDiscovery()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            synchronized(api34Callbacks) {
                api34Callbacks.forEach { cb ->
                    runCatching { nsdManager?.unregisterServiceInfoCallback(cb) }
                }
                api34Callbacks.clear()
            }
        }
        synchronized(resolveQueue) { resolveQueue.clear() }
        resolvingNow.set(false)
    }

    /**
     * Performs manual Wireless Debugging pairing against [host]:[port] with the 6-digit [pairingCode].
     * Never blocks the UI thread; runs on Ferrite's background IO executor.
     */
    fun pairManual(
        host: String,
        port: Int,
        pairingCode: String,
        onResult: (PairingResult) -> Unit
    ) {
        ioExecutor.execute {
            val res = pairManualBlocking(host.trim().ifBlank { LOOPBACK_HOST }, port, pairingCode.trim())
            onResult(res)
        }
    }

    fun pairManualBlocking(host: String, port: Int, pairingCode: String): PairingResult {
        if (!isPlatformSupported()) {
            connectionState = ConnectionState.UNSUPPORTED_API
            return PairingResult.Error("Wireless Debugging pairing requires Android 12 (API 31) or newer.")
        }
        if (port !in 1..65535) {
            return PairingResult.Error("Invalid pairing port: $port")
        }
        val cleanCode = pairingCode.trim()
        if (!PAIRING_CODE_REGEX.matches(cleanCode)) {
            return PairingResult.Error("Pairing code must be exactly 6 digits.")
        }

        connectionState = ConnectionState.PAIRING
        var rawSocket: Socket? = null
        var tlsSocket: SSLSocket? = null
        return try {
            val identity = AdbKeyStore.getOrCreateIdentity(appContext)
            val sslCtx = AdbKeyStore.createScopedAdbSslContext(identity)

            rawSocket = Socket()
            rawSocket.tcpNoDelay = true
            rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            rawSocket.soTimeout = PAIRING_SO_TIMEOUT_MS

            tlsSocket = sslCtx.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            tlsSocket.enabledProtocols = arrayOf("TLSv1.3")
            tlsSocket.startHandshake()

            // Public API 31+ TLS 1.3 Exported Keying Material (64 bytes)
            val ekm64 = exportAdbKeyingMaterial(tlsSocket)
                ?: return PairingResult.Error("Failed to export TLS 1.3 keying material on this device.")

            val pwBytes = cleanCode.toByteArray(Charsets.UTF_8)
            val combinedPassword = ByteArray(pwBytes.size + ekm64.size)
            System.arraycopy(pwBytes, 0, combinedPassword, 0, pwBytes.size)
            System.arraycopy(ekm64, 0, combinedPassword, pwBytes.size, ekm64.size)

            val spake = Spake2Ed25519(Spake2Ed25519.Role.CLIENT, combinedPassword)
            val myShare = spake.generateMessage()

            val out = tlsSocket.outputStream
            val input = DataInputStream(tlsSocket.inputStream)

            // 1. Exchange SPAKE2_MSG
            writePairingPacket(out, PAIRING_TYPE_SPAKE2_MSG, myShare)
            val (peerHeader, peerShare) = readPairingPacket(input)
            if (peerHeader.version != PAIRING_PROTOCOL_VERSION || peerHeader.type != PAIRING_TYPE_SPAKE2_MSG) {
                return PairingResult.Error("Unexpected pairing handshake packet (v${peerHeader.version}/t${peerHeader.type}).")
            }

            // 2. Derive AES-128-GCM key & exchange encrypted 8192-byte PeerInfo
            val aesKey = spake.processMessageAndDeriveKey(peerShare)
            val cipher = Spake2Ed25519.PairingCipher(aesKey)

            val myPeerInfo = buildPeerInfoPacket(identity.base64PublicKey)
            writePairingPacket(out, PAIRING_TYPE_PEER_INFO, cipher.encrypt(myPeerInfo))

            val (peerInfoHdr, encPeerInfo) = readPairingPacket(input)
            if (peerInfoHdr.type != PAIRING_TYPE_PEER_INFO) {
                return PairingResult.Error("Pairing rejected by device (expected PEER_INFO).")
            }
            val decPeerInfo = cipher.decrypt(encPeerInfo)
            if (decPeerInfo.size < 1) {
                return PairingResult.Error("Empty decrypted peer info payload.")
            }

            connectionState = ConnectionState.DISCONNECTED
            PairingResult.Success(endpoint = "$host:$port", keyFingerprint = identity.fingerprintHex)
        } catch (_: javax.crypto.AEADBadTagException) {
            connectionState = ConnectionState.DISCONNECTED
            PairingResult.Error("Pairing key mismatch (wrong 6-digit code or expired dialog). Open 'Pair device with pairing code' again and retry.")
        } catch (se: SecurityException) {
            connectionState = ConnectionState.DISCONNECTED
            PairingResult.Error("Pairing authentication failed: ${se.message ?: "wrong code or invalid share"}")
        } catch (e: Throwable) {
            connectionState = ConnectionState.DISCONNECTED
            PairingResult.Error("Pairing failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { tlsSocket?.close() }
            runCatching { rawSocket?.close() }
        }
    }

    /**
     * Connects to the paired Wireless Debugging daemon.
     * Strategy: tries remembered host/port first, then automatically falls back to live
     * _adb-tls-connect._tcp mDNS discovery (loopback / device IPv4) if the port changed.
     */
    fun connect(
        preferredHost: String? = null,
        preferredPort: Int? = null,
        onResult: (ConnectResult) -> Unit
    ) {
        ioExecutor.execute {
            val res = connectBlocking(preferredHost, preferredPort)
            onResult(res)
        }
    }

    fun connectManual(host: String, port: Int, onResult: (ConnectResult) -> Unit) =
        connect(host, port, onResult)

    fun connectBlocking(preferredHost: String? = null, preferredPort: Int? = null): ConnectResult {
        if (!isPlatformSupported()) {
            connectionState = ConnectionState.UNSUPPORTED_API
            return ConnectResult.Error("Wireless Debugging requires Android 12 (API 31) or newer.")
        }
        connectionState = ConnectionState.CONNECTING

        val candidateHost = preferredHost?.trim()?.takeIf { it.isNotEmpty() } ?: getRememberedHost()
        val candidatePort = preferredPort?.takeIf { it in 1..65535 } ?: getRememberedPort()

        var firstErr: String? = null
        if (candidatePort in 1..65535) {
            val firstTry = openStlsSession(candidateHost, candidatePort)
            if (firstTry is ConnectResult.Connected) {
                saveRememberedEndpoint(candidateHost, candidatePort)
                return firstTry
            } else if (firstTry is ConnectResult.Error) {
                firstErr = firstTry.message
            }
        }

        // Smart reconnect fallback: discover active _adb-tls-connect._tcp port on loopback/LAN
        val discovered = discoverFirstServiceBlocking(SERVICE_TYPE_CONNECT, MDNS_FALLBACK_TIMEOUT_MS)
        var retryErr: String? = null
        if (discovered != null) {
            val fallbackHosts = listOf(LOOPBACK_HOST, discovered.host).distinct()
            for (h in fallbackHosts) {
                val retry = openStlsSession(h, discovered.port)
                if (retry is ConnectResult.Connected) {
                    saveRememberedEndpoint(h, discovered.port)
                    return retry
                } else if (retry is ConnectResult.Error) {
                    retryErr = retry.message
                }
            }
        }

        connectionState = ConnectionState.DISCONNECTED
        return ConnectResult.Error(
            formatConnectErrorMessage(
                candidatePort = candidatePort,
                firstError = firstErr,
                discoveredPort = discovered?.port ?: 0,
                retryError = retryErr,
                mdnsError = lastMdnsError.takeIf { it.isNotBlank() }
            )
        )
    }

    private fun openStlsSession(host: String, port: Int): ConnectResult {
        var rawSocket: Socket? = null
        var tlsSocket: SSLSocket? = null
        return try {
            val identity = AdbKeyStore.getOrCreateIdentity(appContext)
            val sslCtx = AdbKeyStore.createScopedAdbSslContext(identity)

            rawSocket = Socket()
            rawSocket.tcpNoDelay = true
            rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            rawSocket.soTimeout = HANDSHAKE_SO_TIMEOUT_MS

            val rawOut = rawSocket.outputStream
            val rawIn = DataInputStream(rawSocket.inputStream)

            // 1. Send CNXN
            val bannerPayload = "host::features=shell_v2,cmd,stat_v2,ls_v2\u0000".toByteArray(Charsets.UTF_8)
            rawOut.write(AdbMessage(A_CNXN, A_VERSION, DEFAULT_MAX_DATA_BYTES, bannerPayload).encode())
            rawOut.flush()

            // 2. Receive STLS and reply STLS to upgrade socket to TLS 1.3
            val challenge = AdbMessage.readFrom(rawIn, DEFAULT_MAX_DATA_BYTES)
            if (challenge.command != A_STLS) {
                return ConnectResult.Error("Daemon did not request STLS TLS upgrade.")
            }
            rawOut.write(AdbMessage(A_STLS, A_STLS_VERSION, 0).encode())
            rawOut.flush()

            // 3. TLS 1.3 handshake with our RSA-2048 client certificate
            tlsSocket = sslCtx.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            tlsSocket.enabledProtocols = arrayOf("TLSv1.3")
            tlsSocket.startHandshake()

            val tlsIn = DataInputStream(tlsSocket.inputStream)
            val tlsOut = tlsSocket.outputStream

            // 4. Receive post-TLS CNXN with device banner & maxData
            val deviceCnxn = AdbMessage.readFrom(tlsIn, DEFAULT_MAX_DATA_BYTES)
            if (deviceCnxn.command != A_CNXN) {
                return ConnectResult.Error("Expected CNXN after TLS upgrade (key may not be paired).")
            }
            val negotiatedMax = deviceCnxn.arg1.coerceIn(4096, DEFAULT_MAX_DATA_BYTES)
            val deviceBanner = String(deviceCnxn.payload, Charsets.UTF_8).trimEnd('\u0000')
            tlsSocket.soTimeout = 0

            synchronized(stateLock) {
                disconnectLocked()
                activeSocket = tlsSocket
                activeOutput = tlsOut
                activeMaxData = negotiatedMax
                connectedEndpoint = "$host:$port"
                connectionState = ConnectionState.CONNECTED
            }
            ConnectResult.Connected("$host:$port", deviceBanner, negotiatedMax)
        } catch (e: Throwable) {
            runCatching { tlsSocket?.close() }
            runCatching { rawSocket?.close() }
            ConnectResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Executes a UID 2000 shell command over ADB shell,v2 with streaming stdin support,
     * cooperative cancellation, timeout protection, and 256 KB stdout/stderr tail caps.
     */
    fun executeShellV2(
        command: String,
        stdinStream: InputStream? = null,
        closeStdinWhenDone: Boolean = true,
        timeoutMs: Long = DEFAULT_SHELL_TIMEOUT_MS,
        cancelledFlag: AtomicBoolean = AtomicBoolean(false),
        maxOutputBytes: Int = MAX_SHELL_CAPTURE_BYTES
    ): ShellResult {
        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()
        val truncatedFlag = AtomicBoolean(false)
        val rawRes = executeShellV2Internal(
            command = command,
            rawMode = false,
            stdinStream = stdinStream,
            closeStdinWhenDone = closeStdinWhenDone,
            onStdout = { chunk ->
                if (appendBounded(stdoutBuf, chunk, maxOutputBytes)) truncatedFlag.set(true)
            },
            onStderr = { chunk ->
                if (appendBounded(stderrBuf, chunk, maxOutputBytes)) truncatedFlag.set(true)
            },
            onProgressBytes = null,
            timeoutMs = timeoutMs,
            cancelledFlag = cancelledFlag
        )
        return ShellResult(
            exitCode = rawRes.exitCode,
            stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
            stderr = stderrBuf.toString(Charsets.UTF_8.name()),
            truncated = truncatedFlag.get(),
            cancelled = rawRes.cancelled,
            timedOut = rawRes.timedOut,
            errorMessage = rawRes.errorMessage
        )
    }

    /**
     * Binary-safe streaming executor using ADB `shell,v2,raw:<cmd>\u0000`.
     * Raw mode forces adbd to allocate a pipe instead of a PTY so binary bytes (split APKs,
     * Android/data archives, tar streams) are NEVER corrupted by LF->CRLF translation.
     */
    fun executeShellV2Raw(
        command: String,
        stdinStream: InputStream? = null,
        closeStdinWhenDone: Boolean = true,
        onStdout: ((ByteArray) -> Unit)? = null,
        onStderr: ((ByteArray) -> Unit)? = null,
        onStdinProgressBytes: ((Long) -> Unit)? = null,
        timeoutMs: Long = DEFAULT_RAW_STREAM_TIMEOUT_MS,
        cancelledFlag: AtomicBoolean = AtomicBoolean(false)
    ): RawStreamResult = executeShellV2Internal(
        command = command,
        rawMode = true,
        stdinStream = stdinStream,
        closeStdinWhenDone = closeStdinWhenDone,
        onStdout = onStdout,
        onStderr = onStderr,
        onProgressBytes = onStdinProgressBytes,
        timeoutMs = timeoutMs,
        cancelledFlag = cancelledFlag
    )

    private fun executeShellV2Internal(
        command: String,
        rawMode: Boolean,
        stdinStream: InputStream?,
        closeStdinWhenDone: Boolean,
        onStdout: ((ByteArray) -> Unit)?,
        onStderr: ((ByteArray) -> Unit)?,
        onProgressBytes: ((Long) -> Unit)?,
        timeoutMs: Long,
        cancelledFlag: AtomicBoolean
    ): RawStreamResult {
        synchronized(streamIoLock) {
            val socketSnapshot: Socket
            val outSnapshot: OutputStream
            val maxDataSnapshot: Int
            synchronized(stateLock) {
                socketSnapshot = activeSocket ?: return RawStreamResult(-1, 0L, 0L, false, false, "Not connected to Wireless Debugging.")
                outSnapshot = activeOutput ?: return RawStreamResult(-1, 0L, 0L, false, false, "ADB stream unavailable.")
                maxDataSnapshot = activeMaxData
            }

            val localId = streamIdGen.getAndIncrement()
            val carryBuf = ByteArrayOutputStream()
            var exitCode = -1
            var stdoutBytes = 0L
            var stderrBytes = 0L
            var timedOut = false
            var eofDropped = false
            var remoteId = -1
            val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1000L)
            val maxChunk = (maxDataSnapshot - SHELL_V2_HEADER_BYTES).coerceIn(1024, 32 * 1024)
            val stdinPacer = ShellV2StdinPacer(
                maxChunkBytes = maxChunk,
                closeWhenDone = closeStdinWhenDone,
                hasStdin = stdinStream != null
            )
            var stdinBytesSent = 0L

            return try {
                val prevTimeout = socketSnapshot.soTimeout
                socketSnapshot.soTimeout = 1000
                try {
                    val input = DataInputStream(socketSnapshot.inputStream)
                    val dest = buildShellV2ServiceTarget(command, rawMode).toByteArray(Charsets.UTF_8)
                    writeAdbMessage(outSnapshot, AdbMessage(A_OPEN, localId, 0, dest))

                    while (!cancelledFlag.get()) {
                        if (System.currentTimeMillis() > deadlineMs) {
                            timedOut = true
                            break
                        }
                        val msg = try {
                            AdbMessage.readFrom(input, maxDataSnapshot)
                        } catch (_: java.net.SocketTimeoutException) {
                            continue
                        } catch (_: EOFException) {
                            eofDropped = true
                            disconnectIfSameSocket(socketSnapshot)
                            break
                        }

                        when (msg.command) {
                            A_OKAY -> {
                                if (msg.arg1 == localId) {
                                    remoteId = msg.arg0
                                    stdinPacer.onAckReceived()
                                    if (!cancelledFlag.get()) {
                                        when (val action = stdinPacer.nextAction(stdinStream)) {
                                            is ShellV2StdinAction.SendChunk -> {
                                                sendShellV2SubPacket(outSnapshot, localId, remoteId, SHELL_V2_STDIN, action.data)
                                                stdinBytesSent += action.data.size
                                                onProgressBytes?.invoke(stdinBytesSent)
                                            }
                                            ShellV2StdinAction.CloseStdin -> {
                                                sendShellV2SubPacket(outSnapshot, localId, remoteId, SHELL_V2_CLOSE_STDIN, ByteArray(0))
                                            }
                                            ShellV2StdinAction.Wait, ShellV2StdinAction.Done -> Unit
                                        }
                                    }
                                }
                            }
                            A_WRTE -> {
                                if (msg.arg1 == localId) {
                                    remoteId = msg.arg0
                                    val combined = if (carryBuf.size() > 0) {
                                        val prev = carryBuf.toByteArray()
                                        carryBuf.reset()
                                        ByteArray(prev.size + msg.payload.size).also {
                                            System.arraycopy(prev, 0, it, 0, prev.size)
                                            System.arraycopy(msg.payload, 0, it, prev.size, msg.payload.size)
                                        }
                                    } else {
                                        msg.payload
                                    }
                                    val subPackets = ShellV2Packet.parseAll(combined, carryBuf)
                                    for (sub in subPackets) {
                                        when (sub.id) {
                                            SHELL_V2_STDOUT -> {
                                                stdoutBytes += sub.payload.size
                                                onStdout?.invoke(sub.payload)
                                            }
                                            SHELL_V2_STDERR -> {
                                                stderrBytes += sub.payload.size
                                                onStderr?.invoke(sub.payload)
                                            }
                                            SHELL_V2_EXIT -> {
                                                if (sub.payload.isNotEmpty()) {
                                                    exitCode = sub.payload[0].toInt() and 0xFF
                                                }
                                            }
                                        }
                                    }
                                    writeAdbMessage(outSnapshot, AdbMessage(A_OKAY, localId, remoteId))
                                }
                            }
                            A_CLSE -> {
                                if (msg.arg1 == localId) {
                                    writeAdbMessage(outSnapshot, AdbMessage(A_CLSE, localId, msg.arg0))
                                    break
                                }
                            }
                        }
                    }
                    if ((cancelledFlag.get() || timedOut) && remoteId > 0) {
                        runCatching { writeAdbMessage(outSnapshot, AdbMessage(A_CLSE, localId, remoteId)) }
                    }
                } finally {
                    runCatching { socketSnapshot.soTimeout = prevTimeout }
                }

                RawStreamResult(
                    exitCode = exitCode,
                    stdoutBytes = stdoutBytes,
                    stderrBytes = stderrBytes,
                    cancelled = cancelledFlag.get(),
                    timedOut = timedOut,
                    errorMessage = if (eofDropped && exitCode == -1) "ADB connection closed by remote daemon (EOF)." else null
                )
            } catch (e: Throwable) {
                disconnectIfSameSocket(socketSnapshot)
                RawStreamResult(
                    exitCode = -1,
                    stdoutBytes = stdoutBytes,
                    stderrBytes = stderrBytes,
                    cancelled = cancelledFlag.get(),
                    timedOut = timedOut,
                    errorMessage = e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    fun disconnect() {
        synchronized(stateLock) {
            disconnectLocked()
        }
    }

    fun shutdown() {
        stopAllDiscovery()
        disconnect()
        // Shared FerriteExecutors.adbPool is process-scoped; do not shut it down here.
    }

    private fun disconnectIfSameSocket(socket: Socket) {
        synchronized(stateLock) {
            if (activeSocket === socket) {
                disconnectLocked()
            }
        }
    }

    private fun disconnectLocked() {
        runCatching { activeSocket?.close() }
        activeSocket = null
        activeOutput = null
        connectedEndpoint = null
        connectionState = ConnectionState.DISCONNECTED
    }

    private fun sendShellV2SubPacket(out: OutputStream, localId: Int, remoteId: Int, subId: Int, payload: ByteArray) {
        val sub = ShellV2Packet(subId, payload).encode()
        writeAdbMessage(out, AdbMessage(A_WRTE, localId, remoteId, sub))
    }

    private fun writeAdbMessage(out: OutputStream, message: AdbMessage) {
        synchronized(stateLock) {
            out.write(message.encode())
            out.flush()
        }
    }

    private fun writePairingPacket(out: OutputStream, type: Int, payload: ByteArray) {
        val hdr = PairingPacketHeader(PAIRING_PROTOCOL_VERSION, type, payload.size).encode()
        out.write(hdr)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private fun readPairingPacket(input: DataInputStream): Pair<PairingPacketHeader, ByteArray> {
        val hdrBytes = ByteArray(PAIRING_HEADER_BYTES)
        input.readFully(hdrBytes)
        val hdr = PairingPacketHeader.decode(hdrBytes)
        val body = ByteArray(hdr.payloadLength)
        if (hdr.payloadLength > 0) input.readFully(body)
        return hdr to body
    }

    private fun exportAdbKeyingMaterial(sslSocket: SSLSocket): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            SSLSockets.exportKeyingMaterial(sslSocket, ADB_EKM_LABEL, null, ADB_EKM_LENGTH)
        }.getOrNull()
    }

    private fun startMdnsDiscovery(
        serviceType: String,
        onFound: (DiscoveredService) -> Unit,
        scopedCallbacks: MutableList<NsdManager.ServiceInfoCallback>? = null,
        onError: ((String) -> Unit)? = null
    ): NsdManager.DiscoveryListener? {
        val mgr = nsdManager ?: run {
            val err = "NSD service unavailable on this device."
            lastMdnsError = err
            appendDiscoveryLog(err)
            onError?.invoke(err)
            return null
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) = Unit
            override fun onServiceFound(service: NsdServiceInfo?) {
                if (service == null) return
                resolveServiceCompat(mgr, service, onFound, scopedCallbacks, onError)
            }
            override fun onServiceLost(service: NsdServiceInfo?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                val err = "mDNS discovery failed to start (code $errorCode) for ${serviceType.orEmpty()}."
                lastMdnsError = err
                appendDiscoveryLog(err)
                onError?.invoke(err)
            }
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
        }
        return runCatching {
            mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            listener
        }.onFailure { t ->
            val err = "mDNS discoverServices error: ${t.message ?: t.javaClass.simpleName}"
            lastMdnsError = err
            appendDiscoveryLog(err)
            onError?.invoke(err)
        }.getOrNull()
    }

    private fun resolveServiceCompat(
        mgr: NsdManager,
        service: NsdServiceInfo,
        onFound: (DiscoveredService) -> Unit,
        scopedCallbacks: MutableList<NsdManager.ServiceInfoCallback>? = null,
        onError: ((String) -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val exec = Executor { r -> ioExecutor.execute(r) }
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    synchronized(api34Callbacks) { api34Callbacks.remove(this) }
                    scopedCallbacks?.let { list -> synchronized(list) { list.remove(this) } }
                    val err = "mDNS service callback registration failed (code $errorCode)."
                    lastMdnsError = err
                    appendDiscoveryLog(err)
                    onError?.invoke(err)
                }
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val host = info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                        ?: info.hostAddresses.firstOrNull()?.hostAddress
                        ?: return
                    if (info.port in 1..65535) {
                        onFound(DiscoveredService(info.serviceName.orEmpty(), info.serviceType.orEmpty(), host, info.port))
                    }
                }
                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            synchronized(api34Callbacks) { api34Callbacks.add(callback) }
            scopedCallbacks?.let { list -> synchronized(list) { list.add(callback) } }
            try {
                mgr.registerServiceInfoCallback(service, exec, callback)
            } catch (se: SecurityException) {
                synchronized(api34Callbacks) { api34Callbacks.remove(callback) }
                scopedCallbacks?.let { list -> synchronized(list) { list.remove(callback) } }
                lastMdnsError = "Local network permission required on Android 16/17 for wireless ADB mDNS discovery (${se.message ?: "SecurityException"}). Enter host:port manually or grant Local Network access."
                appendDiscoveryLog(lastMdnsError)
                onError?.invoke(lastMdnsError)
            } catch (t: Throwable) {
                synchronized(api34Callbacks) { api34Callbacks.remove(callback) }
                scopedCallbacks?.let { list -> synchronized(list) { list.remove(callback) } }
                lastMdnsError = "mDNS service callback failed: ${t.message ?: t.javaClass.simpleName}"
                appendDiscoveryLog(lastMdnsError)
                onError?.invoke(lastMdnsError)
            }
        } else {
            // API 31–33: serialize resolveService() to prevent FAILURE_ALREADY_ACTIVE
            synchronized(resolveQueue) { resolveQueue.addLast(service to onFound) }
            drainResolveQueueApi31(mgr)
        }
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueueApi31(mgr: NsdManager) {
        if (!resolvingNow.compareAndSet(false, true)) return
        val next = synchronized(resolveQueue) { resolveQueue.pollFirst() }
        if (next == null) {
            resolvingNow.set(false)
            return
        }
        val (service, cb) = next
        runCatching {
            mgr.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    resolvingNow.set(false)
                    drainResolveQueueApi31(mgr)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo?) {
                    val host = serviceInfo?.host?.hostAddress
                    val port = serviceInfo?.port ?: 0
                    if (!host.isNullOrBlank() && port in 1..65535) {
                        cb(DiscoveredService(serviceInfo.serviceName.orEmpty(), serviceInfo.serviceType.orEmpty(), host, port))
                    }
                    resolvingNow.set(false)
                    drainResolveQueueApi31(mgr)
                }
            })
        }.onFailure {
            resolvingNow.set(false)
            drainResolveQueueApi31(mgr)
        }
    }

    private fun discoverFirstServiceBlocking(serviceType: String, timeoutMs: Long): DiscoveredService? {
        val latch = CountDownLatch(1)
        val foundRef = AtomicReference<DiscoveredService?>(null)
        val scopedCallbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
        val listener = startMdnsDiscovery(
            serviceType = serviceType,
            onFound = { svc ->
                if (foundRef.compareAndSet(null, svc)) latch.countDown()
            },
            scopedCallbacks = scopedCallbacks
        ) ?: return null
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            foundRef.get()
        } finally {
            runCatching { nsdManager?.stopServiceDiscovery(listener) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val snapshot = synchronized(scopedCallbacks) {
                    scopedCallbacks.toList().also { scopedCallbacks.clear() }
                }
                snapshot.forEach { cb ->
                    runCatching { nsdManager?.unregisterServiceInfoCallback(cb) }
                }
                synchronized(api34Callbacks) { api34Callbacks.removeAll(snapshot.toSet()) }
            }
        }
    }

    /** Pure-JVM action emitted by [ShellV2StdinPacer] enforcing 1 in-flight A_WRTE per stream. */
    sealed class ShellV2StdinAction {
        data class SendChunk(val data: ByteArray) : ShellV2StdinAction()
        object CloseStdin : ShellV2StdinAction()
        object Wait : ShellV2StdinAction()
        object Done : ShellV2StdinAction()
    }

    /**
     * Strict AOSP ADB transport flow-control pacer: emits at most ONE A_WRTE (stdin chunk
     * or CLOSE_STDIN) until an intervening A_OKAY acknowledges the previous A_WRTE.
     */
    class ShellV2StdinPacer(
        private val maxChunkBytes: Int,
        private val closeWhenDone: Boolean,
        hasStdin: Boolean
    ) {
        private var awaitingAck = false
        private var stdinExhausted = !hasStdin
        private var closeSent = false

        fun isAwaitingAck(): Boolean = awaitingAck

        fun onAckReceived() {
            awaitingAck = false
        }

        fun nextAction(stream: InputStream?): ShellV2StdinAction {
            if (awaitingAck) return ShellV2StdinAction.Wait
            if (!stdinExhausted && stream != null) {
                val buf = ByteArray(maxChunkBytes.coerceAtLeast(1))
                val read = stream.read(buf)
                if (read > 0) {
                    awaitingAck = true
                    return ShellV2StdinAction.SendChunk(buf.copyOf(read))
                }
                stdinExhausted = true
            }
            if (stdinExhausted && closeWhenDone && !closeSent) {
                closeSent = true
                awaitingAck = true
                return ShellV2StdinAction.CloseStdin
            }
            return ShellV2StdinAction.Done
        }
    }

    companion object {
        const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp."
        const val LOOPBACK_HOST = "127.0.0.1"

        // Device-local SharedPreferences keys (excluded from SettingsBackupManager)
        const val PREF_LAST_HOST = "local_adb_last_host"
        const val PREF_LAST_PORT = "local_adb_last_port"

        // Pairing wire protocol constants (AOSP pairing_connection.cpp)
        const val PAIRING_PROTOCOL_VERSION = 1
        const val PAIRING_TYPE_SPAKE2_MSG = 0
        const val PAIRING_TYPE_PEER_INFO = 1
        const val PAIRING_HEADER_BYTES = 6
        const val PEER_INFO_BYTES = 8192
        const val PEER_INFO_TYPE_ADB_RSA_PUB_KEY = 0x00
        const val MAX_PAIRING_PAYLOAD_BYTES = 16 * 1024
        const val ADB_EKM_LABEL = "adb-label\u0000"
        const val ADB_EKM_LENGTH = 64

        // ADB transport protocol constants
        const val ADB_HEADER_BYTES = 24
        const val A_VERSION = 0x01000001
        const val A_STLS_VERSION = 0x01000000
        const val A_CNXN = 0x4E584E43
        const val A_STLS = 0x534C5453
        const val A_OPEN = 0x4E45504F
        const val A_OKAY = 0x59414B4F
        const val A_CLSE = 0x45534C43
        const val A_WRTE = 0x45545257
        const val DEFAULT_MAX_DATA_BYTES = 256 * 1024

        // shell,v2 sub-packet IDs
        const val SHELL_V2_HEADER_BYTES = 5
        const val SHELL_V2_STDIN = 0
        const val SHELL_V2_STDOUT = 1
        const val SHELL_V2_STDERR = 2
        const val SHELL_V2_EXIT = 3
        const val SHELL_V2_CLOSE_STDIN = 4
        const val MAX_SHELL_V2_PACKET_BYTES = 1024 * 1024
        const val MAX_SHELL_CAPTURE_BYTES = 256 * 1024

        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val PAIRING_SO_TIMEOUT_MS = 15_000
        private const val HANDSHAKE_SO_TIMEOUT_MS = 10_000
        private const val MDNS_FALLBACK_TIMEOUT_MS = 4_000L
        const val DEFAULT_SHELL_TIMEOUT_MS = 30_000L
        const val DEFAULT_RAW_STREAM_TIMEOUT_MS = 180_000L

        /** Builds the AOSP ADB service string for shell,v2 (PTY) or shell,v2,raw (binary-safe pipe). */
        fun buildShellV2ServiceTarget(command: String, rawMode: Boolean): String =
            if (rawMode) "shell,v2,raw:$command\u0000" else "shell,v2:$command\u0000"

        /** Preserves underlying STLS/TLS/mDNS failure reasons instead of returning a generic message. */
        fun formatConnectErrorMessage(
            candidatePort: Int,
            firstError: String?,
            discoveredPort: Int,
            retryError: String?,
            mdnsError: String?
        ): String {
            val parts = mutableListOf<String>()
            if (candidatePort in 1..65535 && !firstError.isNullOrBlank()) {
                parts.add("port $candidatePort: $firstError")
            }
            if (discoveredPort in 1..65535 && !retryError.isNullOrBlank()) {
                parts.add("mDNS :$discoveredPort: $retryError")
            } else if (discoveredPort !in 1..65535 && !mdnsError.isNullOrBlank()) {
                parts.add(mdnsError)
            }
            return if (parts.isNotEmpty()) {
                "Wireless Debugging connection failed (${parts.joinToString(" | ")})."
            } else {
                "Could not reach Wireless Debugging. Confirm Wireless Debugging is ON and enter the current port."
            }
        }

        private val PAIRING_CODE_REGEX = Regex("^\\d{6}$")
        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

        private val PROTECTED_SYSTEM_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.providers.settings"
        )

        const val INTERNAL_STORAGE_ROOT = "/storage/emulated/0"
        const val DOWNLOADS_ROOT = "/storage/emulated/0/Download"
        const val ANDROID_DATA_ROOT = "/storage/emulated/0/Android/data"
        const val ANDROID_OBB_ROOT = "/storage/emulated/0/Android/obb"
        const val ANDROID_MEDIA_ROOT = "/storage/emulated/0/Android/media"
        const val DATA_LOCAL_TMP_ROOT = "/data/local/tmp"
        const val DEVICE_ROOT = "/"
        const val SELINUX_DENIED_MESSAGE = "Blocked by Android SELinux (requires root)"

        val PROTECTED_CRITICAL_ROOTS: Set<String> = setOf(
            "/",
            "/system",
            "/vendor",
            "/product",
            "/data",
            INTERNAL_STORAGE_ROOT,
            ANDROID_DATA_ROOT,
            ANDROID_OBB_ROOT,
            ANDROID_MEDIA_ROOT
        )

        private val OBB_FILENAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

        /**
         * Builds the fixed 8192-byte AOSP PeerInfo struct:
         *   byte[0] = 0x00 (ADB_RSA_PUB_KEY)
         *   bytes[1..] = Base64(524-byte mincrypt key) + " ferrite@android\u0000"
         *   remaining bytes zero-padded to 8192.
         */
        fun buildPeerInfoPacket(base64MinCryptKey: String, label: String = "ferrite@android"): ByteArray {
            val out = ByteArray(PEER_INFO_BYTES)
            out[0] = PEER_INFO_TYPE_ADB_RSA_PUB_KEY.toByte()
            val textBytes = "$base64MinCryptKey $label\u0000".toByteArray(Charsets.UTF_8)
            require(1 + textBytes.size <= PEER_INFO_BYTES) {
                "PeerInfo payload exceeds $PEER_INFO_BYTES bytes"
            }
            System.arraycopy(textBytes, 0, out, 1, textBytes.size)
            return out
        }

        /** Strict Android package-ID allowlist validator (prevents shell command injection). */
        fun validatePackageName(packageName: String): Boolean {
            if (packageName.length !in 3..255) return false
            return PACKAGE_NAME_REGEX.matches(packageName)
        }

        /** POSIX single-quote escaping: rejects NUL bytes and escapes embedded single quotes. */
        fun shellSingleQuote(argument: String): String {
            require(!argument.contains('\u0000')) { "Shell argument cannot contain NUL byte" }
            return "'" + argument.replace("'", "'\\''") + "'"
        }

        /** Protects core OS packages and Ferrite itself from accidental freeze/uninstall commands. */
        fun isProtectedSystemPackage(packageName: String, ownPackageName: String): Boolean {
            val clean = packageName.trim()
            if (clean.isEmpty()) return true
            return clean == ownPackageName || PROTECTED_SYSTEM_PACKAGES.contains(clean)
        }

        /**
         * Canonicalizes absolute paths and normalizes /sdcard and /storage/self/primary symlink
         * aliases to /storage/emulated/0 BEFORE any tier, handoff, or root-delete check.
         * Rejects blank strings, NUL bytes, relative paths, and any '..' traversal segments.
         */
        fun normalizeStoragePath(rawPath: String): String? {
            if (rawPath.isBlank() || rawPath.contains('\u0000')) return null
            val slashNormalized = rawPath.replace('\\', '/').trim()
            if (!slashNormalized.startsWith("/")) return null
            val rawParts = slashNormalized.split('/')
            val resolved = ArrayDeque<String>()
            for (part in rawParts) {
                when {
                    part.isEmpty() || part == "." -> continue
                    part == ".." -> return null // Reject traversal outright
                    else -> resolved.addLast(part)
                }
            }
            val canonical = if (resolved.isEmpty()) "/" else "/" + resolved.joinToString("/")
            return when {
                canonical == "/sdcard" -> INTERNAL_STORAGE_ROOT
                canonical.startsWith("/sdcard/") -> INTERNAL_STORAGE_ROOT + canonical.removePrefix("/sdcard")
                canonical == "/storage/self/primary" -> INTERNAL_STORAGE_ROOT
                canonical.startsWith("/storage/self/primary/") ->
                    INTERNAL_STORAGE_ROOT + canonical.removePrefix("/storage/self/primary")
                else -> canonical
            }
        }

        /**
         * Classifies any device path using the v6.6 3-tier safety policy after symlink normalization.
         * When hasAllFilesAccess is false, Android/media transparently routes via ADB_WRITABLE.
         */
        fun classifyPathTier(rawPath: String): PathTier = classifyPathTier(rawPath, hasAllFilesAccess = true)

        fun classifyPathTier(rawPath: String, hasAllFilesAccess: Boolean): PathTier {
            val canonical = normalizeStoragePath(rawPath) ?: return PathTier.BLOCKED
            return when {
                canonical == ANDROID_DATA_ROOT || canonical.startsWith("$ANDROID_DATA_ROOT/") -> PathTier.ADB_WRITABLE
                canonical == ANDROID_OBB_ROOT || canonical.startsWith("$ANDROID_OBB_ROOT/") -> PathTier.ADB_WRITABLE
                canonical == ANDROID_MEDIA_ROOT || canonical.startsWith("$ANDROID_MEDIA_ROOT/") ->
                    if (hasAllFilesAccess) PathTier.DIRECT_WRITABLE else PathTier.ADB_WRITABLE
                canonical == DATA_LOCAL_TMP_ROOT || canonical.startsWith("$DATA_LOCAL_TMP_ROOT/") -> PathTier.ADB_WRITABLE
                canonical == INTERNAL_STORAGE_ROOT || canonical.startsWith("$INTERNAL_STORAGE_ROOT/") -> PathTier.DIRECT_WRITABLE
                else -> PathTier.ROOT_READ_ONLY
            }
        }

        /** Returns true when normalized path must transparently hand off from FUSE File API to UID 2000 ADB. */
        fun shouldHandoffToAdb(rawPath: String): Boolean {
            return classifyPathTier(rawPath, hasAllFilesAccess = true) == PathTier.ADB_WRITABLE
        }

        fun shouldHandoffToAdb(rawPath: String, hasAllFilesAccess: Boolean): Boolean {
            return classifyPathTier(rawPath, hasAllFilesAccess = hasAllFilesAccess) == PathTier.ADB_WRITABLE
        }

        /** Returns true when normalized path matches one of the 9 critical protected roots. */
        fun isProtectedCriticalRoot(rawPath: String): Boolean {
            val canonical = normalizeStoragePath(rawPath) ?: return false
            return PROTECTED_CRITICAL_ROOTS.contains(canonical)
        }

        /**
         * Allows delete/rename ONLY on strict non-root children inside DIRECT_WRITABLE or ADB_WRITABLE.
         * Hard-blocks all 9 critical roots, ROOT_READ_ONLY paths, and BLOCKED/traversal paths.
         */
        fun canDeleteOrRenameTieredPath(rawPath: String): Boolean {
            val canonical = normalizeStoragePath(rawPath) ?: return false
            if (PROTECTED_CRITICAL_ROOTS.contains(canonical)) return false
            val tier = classifyPathTier(canonical, hasAllFilesAccess = true)
            return tier == PathTier.DIRECT_WRITABLE || tier == PathTier.ADB_WRITABLE
        }

        /** Classifies kernel/SELinux permission denials from Toybox/shell output. */
        fun isSelinuxPermissionDenied(stderr: String, stdout: String = "", exitCode: Int = 0): Boolean {
            val combined = "$stderr\n$stdout".lowercase(Locale.ROOT)
            if (combined.contains("permission denied") ||
                combined.contains("eacces") ||
                combined.contains("operation not permitted") ||
                combined.contains("selinux")
            ) {
                return true
            }
            return exitCode == 13
        }

        /**
         * Pure-JVM canonical path confinement restricting privileged file access strictly to
         * /storage/emulated/0/Android/data/ and /storage/emulated/0/Android/obb/ (normalizing /sdcard first).
         */
        fun confineAndroidDataOrObbPath(rawPath: String): String? {
            val canonical = normalizeStoragePath(rawPath) ?: return null
            val allowed = canonical == ANDROID_DATA_ROOT ||
                canonical.startsWith("$ANDROID_DATA_ROOT/") ||
                canonical == ANDROID_OBB_ROOT ||
                canonical.startsWith("$ANDROID_OBB_ROOT/")
            return if (allowed) canonical else null
        }

        /** Returns true when rawPath resolves strictly to the protected Android/data or Android/obb root folder itself. */
        fun isAndroidDataOrObbRoot(rawPath: String): Boolean {
            val canonical = confineAndroidDataOrObbPath(rawPath) ?: return false
            return canonical == ANDROID_DATA_ROOT || canonical == ANDROID_OBB_ROOT
        }

        /**
         * Allows delete/rename ONLY on strict children inside /storage/emulated/0/Android/data/
         * or /storage/emulated/0/Android/obb/ — hard-blocking the root directories themselves.
         */
        fun canDeleteOrRenameAndroidDataOrObbPath(rawPath: String): Boolean {
            val canonical = confineAndroidDataOrObbPath(rawPath) ?: return false
            return canonical.startsWith("$ANDROID_DATA_ROOT/") || canonical.startsWith("$ANDROID_OBB_ROOT/")
        }

        /**
         * Builds a Toybox-safe directory listing command strictly for Android/data or Android/obb.
         */
        fun buildToyboxListCommand(rawDir: String): String {
            val safeDir = confineAndroidDataOrObbPath(rawDir)
                ?: throw SecurityException("Directory outside Android/data or Android/obb: $rawDir")
            val quoted = shellSingleQuote(safeDir)
            return "find $quoted -mindepth 1 -maxdepth 1 -exec stat -c '%F\\t%s\\t%Y\\t%n' {} +"
        }

        /**
         * Builds a Toybox-safe directory listing command for any valid normalized path (including '/').
         * Uses '|' delimiter so tabs, spaces, and '|' inside filenames parse cleanly via split('|', limit = 4).
         */
        fun buildToyboxListCommandTiered(rawDir: String): String {
            val safeDir = normalizeStoragePath(rawDir)
                ?: throw SecurityException("Invalid or unsafe directory path: $rawDir")
            val quoted = shellSingleQuote(safeDir)
            return "find $quoted -mindepth 1 -maxdepth 1 -exec stat -c '%F|%s|%Y|%n' {} +"
        }

        /**
         * Builds a trailing-slash ls -la fallback command so directory symlinks (like /sdcard, /etc)
         * list their target contents instead of printing the symlink line itself.
         */
        fun buildLsFallbackCommand(rawDir: String): String {
            val safeDir = normalizeStoragePath(rawDir)
                ?: throw SecurityException("Invalid or unsafe directory path: $rawDir")
            val target = if (safeDir == "/") "/" else "$safeDir/"
            return "ls -la ${shellSingleQuote(target)}"
        }

        /**
         * Returns a lightweight 0711 directory traversal probe command for /storage/emulated or /data.
         */
        fun buildTraversalProbeCommand(rawDir: String): String? {
            return when (normalizeStoragePath(rawDir)) {
                "/storage/emulated" -> "[ -d /storage/emulated/0 ] && echo 0"
                "/data" -> "[ -d /data/local/tmp ] && echo local"
                else -> null
            }
        }

        /**
         * Synthesizes traversable directory entries for Android 0711 parent directories
         * (/storage/emulated -> 0, /data -> local) when direct listing returns empty/denied.
         */
        fun synthesizeTraversableChildren(parentDir: String, probeStdout: String): List<RemoteStatEntry> {
            val normParent = normalizeStoragePath(parentDir) ?: return emptyList()
            val tokens = probeStdout.split('\n', '\r', ' ', '\t')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            return when {
                normParent == "/storage/emulated" && tokens.contains("0") -> listOf(
                    RemoteStatEntry(
                        name = "0",
                        fullPath = INTERNAL_STORAGE_ROOT,
                        isDirectory = true,
                        isSymlink = false,
                        sizeBytes = 0L,
                        lastModifiedMs = 0L
                    )
                )
                normParent == "/data" && tokens.contains("local") -> listOf(
                    RemoteStatEntry(
                        name = "local",
                        fullPath = "/data/local",
                        isDirectory = true,
                        isSymlink = false,
                        sizeBytes = 0L,
                        lastModifiedMs = 0L
                    )
                )
                else -> emptyList()
            }
        }

        /**
         * Parses Toybox stat output ('%F\t%s\t%Y\t%n') strictly confined under Android/data or Android/obb.
         */
        fun parseToyboxStatListing(stdout: String, parentDir: String): List<RemoteStatEntry> {
            val safeParent = confineAndroidDataOrObbPath(parentDir) ?: return emptyList()
            return parseToyboxStatListingInternal(stdout, safeParent, strictDataObbOnly = true)
        }

        /**
         * Parses Toybox stat output ('%F|%s|%Y|%n', ASCII '\t', or literal '\\t') for whole-device tiered browsing.
         */
        fun parseToyboxStatListingTiered(stdout: String, parentDir: String): List<RemoteStatEntry> {
            val safeParent = normalizeStoragePath(parentDir) ?: return emptyList()
            return parseToyboxStatListingInternal(stdout, safeParent, strictDataObbOnly = false)
        }

        private val PIPE_STAT_LINE_REGEX = Regex("^[A-Za-z][A-Za-z ]*\\|\\d+\\|\\d+\\|")

        private fun collapsePathNoAlias(rawPath: String): String? {
            if (rawPath.isBlank() || rawPath.contains('\u0000')) return null
            var slashNormalized = rawPath.replace('\\', '/').trim()
            if (!slashNormalized.startsWith("/")) return null
            while (slashNormalized.startsWith("//")) {
                slashNormalized = slashNormalized.substring(1)
            }
            val resolved = ArrayDeque<String>()
            for (part in slashNormalized.split('/')) {
                when {
                    part.isEmpty() || part == "." -> continue
                    part == ".." -> return null
                    else -> resolved.addLast(part)
                }
            }
            return if (resolved.isEmpty()) "/" else "/" + resolved.joinToString("/")
        }

        private fun parseToyboxStatListingInternal(
            stdout: String,
            safeParent: String,
            strictDataObbOnly: Boolean
        ): List<RemoteStatEntry> {
            if (stdout.isBlank()) return emptyList()
            val results = mutableListOf<RemoteStatEntry>()
            val prefix = if (safeParent == "/") "/" else "$safeParent/"
            val lines = stdout.split('\n')
            for (rawLine in lines) {
                val line = rawLine.trimEnd('\r')
                if (line.isBlank()) continue
                val parts = when {
                    PIPE_STAT_LINE_REGEX.containsMatchIn(line) -> line.split('|', limit = 4)
                    line.contains('\t') -> line.split('\t', limit = 4)
                    line.contains("\\t") -> line.split("\\t", limit = 4)
                    else -> continue
                }
                if (parts.size < 4) continue
                val typeRaw = parts[0].trim().lowercase(Locale.ROOT)
                val sizeBytes = parts[1].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val epochSec = parts[2].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                var fullPathRaw = parts[3]
                if (safeParent == "/") {
                    while (fullPathRaw.startsWith("//")) fullPathRaw = fullPathRaw.substring(1)
                }
                val confined = if (strictDataObbOnly) {
                    confineAndroidDataOrObbPath(fullPathRaw)
                } else {
                    collapsePathNoAlias(fullPathRaw)
                } ?: continue
                if (!confined.startsWith(prefix) || confined == safeParent) continue
                val name = confined.removePrefix(prefix)
                if (name.isEmpty() || name == "." || name == ".." || name.contains('/')) continue
                val isSymlink = typeRaw.contains("symbolic link") || typeRaw == "symlink" || typeRaw == "link"
                val isDir = !isSymlink && typeRaw == "directory"
                results.add(
                    RemoteStatEntry(
                        name = name,
                        fullPath = confined,
                        isDirectory = isDir,
                        isSymlink = isSymlink,
                        sizeBytes = if (isDir) 0L else sizeBytes,
                        lastModifiedMs = if (epochSec > 0L) epochSec * 1000L else 0L
                    )
                )
            }
            return results
        }

        private val LS_DATE_ISO_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        private val LS_MONTH_REGEX = Regex("^(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)$")

        /**
         * Fallback ls -la parser handling Toybox/GNU formats, /dev major/minor comma columns,
         * and 'name -> target' symlinks while skipping 'total ...', '.', and '..' lines.
         */
        fun parseLsLaListing(stdout: String, parentDir: String): List<RemoteStatEntry> {
            val safeParent = normalizeStoragePath(parentDir) ?: return emptyList()
            if (stdout.isBlank()) return emptyList()
            val prefix = if (safeParent == "/") "/" else "$safeParent/"
            val results = mutableListOf<RemoteStatEntry>()
            val wsRegex = Regex("\\s+")
            for (rawLine in stdout.split('\n')) {
                val line = rawLine.trimEnd('\r')
                if (line.isBlank()) continue
                val trimmed = line.trimStart()
                if (trimmed.startsWith("total ")) continue
                val firstChar = trimmed[0]
                if (firstChar != '-' && firstChar != 'd' && firstChar != 'l' &&
                    firstChar != 'c' && firstChar != 'b' && firstChar != 'p' && firstChar != 's'
                ) {
                    continue
                }
                val tokens = wsRegex.split(trimmed)
                if (tokens.size < 6) continue

                var idx = 0
                val permToken = tokens[idx++]
                if (permToken.length < 10) continue
                // links (optional numeric token)
                if (idx < tokens.size && tokens[idx].all { it.isDigit() }) idx++
                // owner & group
                if (idx + 2 > tokens.size) continue
                idx += 2

                // Handle /dev major, minor (e.g. "10, 57" or "10,57") vs byte size
                var sizeBytes = 0L
                if (idx < tokens.size) {
                    val tok = tokens[idx]
                    if (tok.endsWith(",")) {
                        idx++
                        if (idx < tokens.size) idx++
                    } else if (tok.contains(',') && tok.replace(",", "").all { it.isDigit() }) {
                        idx++
                    } else {
                        sizeBytes = tok.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        idx++
                    }
                }
                if (idx >= tokens.size) continue

                // Skip date + time columns and find exact start offset of filename inside 'trimmed'
                var nameStartTokenIdx = -1
                if (LS_DATE_ISO_REGEX.matches(tokens[idx]) && idx + 2 < tokens.size) {
                    nameStartTokenIdx = idx + 2
                } else if (LS_MONTH_REGEX.matches(tokens[idx]) && idx + 3 < tokens.size) {
                    nameStartTokenIdx = idx + 3
                } else {
                    continue
                }

                // Locate the N-th whitespace-delimited token start in trimmed so internal spaces survive verbatim
                var cursor = 0
                var seen = 0
                while (cursor < trimmed.length && seen < nameStartTokenIdx) {
                    while (cursor < trimmed.length && !trimmed[cursor].isWhitespace()) cursor++
                    while (cursor < trimmed.length && trimmed[cursor].isWhitespace()) cursor++
                    seen++
                }
                if (cursor >= trimmed.length) continue
                var rawName = trimmed.substring(cursor)
                val isSymlink = firstChar == 'l'
                if (isSymlink) {
                    val arrowIdx = rawName.indexOf(" -> ")
                    if (arrowIdx >= 0) {
                        rawName = rawName.substring(0, arrowIdx)
                    }
                }
                rawName = rawName.trimEnd()
                if (rawName.isEmpty() || rawName == "." || rawName == ".." || rawName.contains('/')) continue

                val fullPath = collapsePathNoAlias(prefix + rawName) ?: continue
                if (fullPath == safeParent || !fullPath.startsWith(prefix)) continue
                val isDir = !isSymlink && firstChar == 'd'
                results.add(
                    RemoteStatEntry(
                        name = rawName,
                        fullPath = fullPath,
                        isDirectory = isDir,
                        isSymlink = isSymlink,
                        sizeBytes = if (isDir) 0L else sizeBytes,
                        lastModifiedMs = 0L
                    )
                )
            }
            return results
        }

        /**
         * Validates an .xapk bundle's .obb entry path strictly against Android/obb/<pkg>/<file>.obb.
         * Rejects traversal, invalid package IDs, extra subdirectories, NUL bytes, and unsafe filenames.
         */
        fun validateXapkObbEntryPath(rawEntryPath: String): ValidatedObbTarget? {
            if (rawEntryPath.isBlank() || rawEntryPath.contains('\u0000')) return null
            var normalized = rawEntryPath.replace('\\', '/').trim()
            if (normalized.startsWith("/")) return null
            if (normalized.length >= 2 && normalized[0].isLetter() && normalized[1] == ':') return null
            while (normalized.startsWith("./")) normalized = normalized.removePrefix("./")
            if (normalized.endsWith("/")) return null
            val parts = normalized.split('/')
            if (parts.size != 4) return null
            if (!parts[0].equals("Android", ignoreCase = true) || !parts[1].equals("obb", ignoreCase = true)) {
                return null
            }
            val pkgName = parts[2]
            val fileName = parts[3]
            if (!validatePackageName(pkgName)) return null
            if (fileName.isEmpty() || fileName == "." || fileName == "..") return null
            if (!fileName.lowercase(Locale.ROOT).endsWith(".obb")) return null
            if (!OBB_FILENAME_REGEX.matches(fileName)) return null
            val targetPath = "$ANDROID_OBB_ROOT/$pkgName/$fileName"
            val confined = confineAndroidDataOrObbPath(targetPath) ?: return null
            return ValidatedObbTarget(
                packageName = pkgName,
                fileName = fileName,
                remotePath = confined
            )
        }

        private fun appendBounded(dst: ByteArrayOutputStream, data: ByteArray, maxBytes: Int): Boolean {
            val remaining = maxBytes - dst.size()
            if (remaining <= 0) return data.isNotEmpty()
            return if (data.size <= remaining) {
                dst.write(data)
                false
            } else {
                dst.write(data, 0, remaining)
                true
            }
        }
    }
}
