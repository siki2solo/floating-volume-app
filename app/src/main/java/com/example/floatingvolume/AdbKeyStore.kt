package com.example.floatingvolume

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * App-private RSA-2048 identity manager for Ferrite's standalone Wireless ADB client.
 *
 * Security invariants:
 * - Private key, public key, and self-signed X.509 cert live strictly under
 *   [Context.noBackupFilesDir]/adb_identity/ with owner-only POSIX file permissions.
 * - Hard-excluded from Android Auto Backup, SettingsBackupManager, DataExportHubController,
 *   and AppStorageManagerController cleanup routines.
 * - The X.509 certificate presented during Wireless Debugging pairing and STLS transport
 *   wraps the exact same RSA-2048 public key encoded into AOSP's 524-byte mincrypt struct.
 */
object AdbKeyStore {
    const val IDENTITY_DIR_NAME = "adb_identity"
    private const val PRIVATE_KEY_FILE = "adb_rsa_priv.der"
    private const val PUBLIC_KEY_FILE = "adb_rsa_pub.der"
    private const val CERT_FILE = "adb_rsa_cert.der"

    private const val RSA_KEY_SIZE_BITS = 2048
    private const val RSA_MODULUS_WORDS = 64 // 2048 / 32
    private const val RSA_MODULUS_BYTES = 256 // 64 * 4
    const val MINCRYPT_PUBLIC_KEY_BYTES = 524 // 4 + 4 + 256 + 256 + 4
    private const val CERT_ALIAS = "ferrite_adb_client"
    private const val KEY_LABEL = "ferrite@android"

    data class AdbIdentity(
        val privateKey: PrivateKey,
        val publicKey: RSAPublicKey,
        val certificate: X509Certificate,
        val mincryptKeyBytes: ByteArray,
        val base64PublicKey: String,
        val fingerprintHex: String
    ) {
        fun formattedPeerPublicKey(): String = "$base64PublicKey $KEY_LABEL"
    }

    @Volatile
    private var cachedIdentity: AdbIdentity? = null
    private val lock = Any()

    /** Returns true if a file path belongs to the protected ADB identity directory. */
    fun isExcludedPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val normalized = path.replace('\\', '/')
        return normalized.contains("/$IDENTITY_DIR_NAME/") ||
            normalized.endsWith("/$IDENTITY_DIR_NAME") ||
            normalized == IDENTITY_DIR_NAME ||
            normalized.contains("adb_rsa_priv") ||
            normalized.contains("adb_rsa_pub") ||
            normalized.contains("adb_rsa_cert") ||
            normalized.contains("daemon_session") ||
            normalized.contains("/broker_registry/") ||
            normalized.endsWith("/broker_registry") ||
            normalized == "broker_registry" ||
            normalized.contains("termux_bridge_token") ||
            normalized.contains("authorized_apps.json")
    }

    fun getIdentityDir(context: Context): File {
        val dir = File(context.noBackupFilesDir, IDENTITY_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
            applyOwnerOnlyPermissions(dir, isDirectory = true)
        }
        return dir
    }

    fun hasIdentity(context: Context): Boolean {
        val dir = File(context.noBackupFilesDir, IDENTITY_DIR_NAME)
        return File(dir, PRIVATE_KEY_FILE).isFile &&
            File(dir, PUBLIC_KEY_FILE).isFile &&
            File(dir, CERT_FILE).isFile
    }

    fun getOrCreateIdentity(context: Context): AdbIdentity {
        cachedIdentity?.let { return it }
        synchronized(lock) {
            cachedIdentity?.let { return it }
            val dir = getIdentityDir(context.applicationContext)
            val privFile = File(dir, PRIVATE_KEY_FILE)
            val pubFile = File(dir, PUBLIC_KEY_FILE)
            val certFile = File(dir, CERT_FILE)

            val loaded = if (privFile.isFile && pubFile.isFile && certFile.isFile) {
                runCatching { loadIdentityFromFiles(privFile, pubFile, certFile) }.getOrNull()
            } else {
                null
            }
            if (loaded != null) {
                cachedIdentity = loaded
                return loaded
            }

            val fresh = generateNewIdentity()
            writeSecureFile(privFile, fresh.privateKey.encoded)
            writeSecureFile(pubFile, fresh.publicKey.encoded)
            writeSecureFile(certFile, fresh.certificate.encoded)
            cachedIdentity = fresh
            return fresh
        }
    }

    /** Deletes the stored RSA-2048 identity (user-initiated reset / unpair). */
    fun clearIdentity(context: Context): Boolean {
        synchronized(lock) {
            cachedIdentity = null
            val dir = File(context.noBackupFilesDir, IDENTITY_DIR_NAME)
            if (!dir.exists()) return true
            var ok = true
            dir.listFiles()?.forEach { file ->
                if (!runCatching { file.delete() }.getOrDefault(false)) ok = false
            }
            return ok
        }
    }

    /**
     * Pure-JVM helper generating a fresh RSA-2048 identity with a self-signed X.509 v3
     * certificate and AOSP 524-byte mincrypt public key encoding.
     */
    fun generateNewIdentity(secureRandom: SecureRandom = SecureRandom()): AdbIdentity {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(RSAKeyGenParameterSpec(RSA_KEY_SIZE_BITS, RSAKeyGenParameterSpec.F4), secureRandom)
        val kp: KeyPair = kpg.generateKeyPair()
        val rsaPub = kp.public as RSAPublicKey
        val cert = buildSelfSignedX509Certificate(kp.private, rsaPub, secureRandom)
        val mincrypt = encodeMinCryptRsaPublicKey(rsaPub)
        val b64 = Base64.getEncoder().encodeToString(mincrypt)
        val fp = sha256ShortFingerprint(mincrypt)
        return AdbIdentity(
            privateKey = kp.private,
            publicKey = rsaPub,
            certificate = cert,
            mincryptKeyBytes = mincrypt,
            base64PublicKey = b64,
            fingerprintHex = fp
        )
    }

    /**
     * Encodes an RSA-2048 public key into AOSP's 524-byte little-endian mincrypt RSAPublicKey:
     *   uint32_t len      = 64 (words)
     *   uint32_t n0inv    = -1 / n[0] mod 2^32
     *   uint32_t n[64]    = modulus (256 bytes, little-endian)
     *   uint32_t rr[64]   = (2^2048)^2 mod n (256 bytes, little-endian)
     *   uint32_t exponent = 65537
     *
     * Attribution: AOSP libmincrypt / adb_auth protocol format (Apache License 2.0).
     */
    fun encodeMinCryptRsaPublicKey(rsaPub: RSAPublicKey): ByteArray {
        val n = rsaPub.modulus
        require(n.bitLength() in 2041..2048) { "Expected RSA-2048 modulus, got ${n.bitLength()} bits" }
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0 = n.mod(r32)
        val n0inv = n0.modInverse(r32).negate().mod(r32)
        val r = BigInteger.ONE.shiftLeft(RSA_KEY_SIZE_BITS)
        val rr = r.multiply(r).mod(n)

        val out = ByteArray(MINCRYPT_PUBLIC_KEY_BYTES)
        writeUInt32LE(out, 0, RSA_MODULUS_WORDS.toLong())
        writeUInt32LE(out, 4, n0inv.toLong())
        writeBigIntLE(n, out, 8, RSA_MODULUS_BYTES)
        writeBigIntLE(rr, out, 264, RSA_MODULUS_BYTES)
        writeUInt32LE(out, 520, rsaPub.publicExponent.toLong())
        return out
    }

    /**
     * Builds a minimal, standards-compliant DER X.509 v3 self-signed certificate wrapping
     * the exact RSA-2048 [publicKey] signed with SHA256withRSA.
     */
    fun buildSelfSignedX509Certificate(
        privateKey: PrivateKey,
        publicKey: RSAPublicKey,
        secureRandom: SecureRandom = SecureRandom()
    ): X509Certificate {
        val version = derExplicit(0, derInteger(BigInteger.valueOf(2))) // v3
        val serialBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F or 0x01).toByte()
        val serial = derInteger(BigInteger(1, serialBytes))

        // sha256WithRSAEncryption: 1.2.840.113549.1.1.11
        val sigAlgId = derSequence(
            derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)),
            byteArrayOf(0x05, 0x00) // NULL
        )

        // CN=ferrite@android
        val cnOid = derOid(byteArrayOf(0x55, 0x04, 0x03))
        val cnValue = derUtf8String(KEY_LABEL)
        val name = derSequence(derSet(derSequence(cnOid, cnValue)))

        // Validity strictly within UTCTime range (1950–2049)
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val notBefore = Date(1704067200_000L) // 2024-01-01T00:00:00Z
        val notAfter = Date(2524521600_000L)  // 2049-12-31T00:00:00Z
        val validity = derSequence(
            derUtcTime(fmt.format(notBefore)),
            derUtcTime(fmt.format(notAfter))
        )

        // SubjectPublicKeyInfo is already DER-encoded by Java's RSA PublicKey.getEncoded()
        val spki = publicKey.encoded

        // BasicConstraints (CA:FALSE) + KeyUsage (digitalSignature | keyEncipherment)
        val basicConstraints = derSequence(
            derOid(byteArrayOf(0x55, 0x1D, 0x13)),
            derOctetString(derSequence())
        )
        val keyUsage = derSequence(
            derOid(byteArrayOf(0x55, 0x1D, 0x0F)),
            derOctetString(derBitString(byteArrayOf(0xA0.toByte()), unusedBits = 5))
        )
        val extensions = derExplicit(3, derSequence(basicConstraints, keyUsage))

        val tbsCert = derSequence(
            version,
            serial,
            sigAlgId,
            name,
            validity,
            name,
            spki,
            extensions
        )

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey, secureRandom)
        signer.update(tbsCert)
        val signatureBytes = signer.sign()

        val certDer = derSequence(
            tbsCert,
            sigAlgId,
            derBitString(signatureBytes, unusedBits = 0)
        )
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(certDer.inputStream()) as X509Certificate
    }

    /**
     * Creates a TLS 1.3 [SSLContext] strictly scoped to a single ADB loopback socket.
     * Mutual trust is established out-of-band by SPAKE2 (during pairing) and by the
     * device's trusted adb_keys store (during STLS connect). Never install this globally.
     */
    fun createScopedAdbSslContext(identity: AdbIdentity): SSLContext {
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(CERT_ALIAS)

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String = CERT_ALIAS

            override fun chooseEngineClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?
            ): String = CERT_ALIAS

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(alias: String?): Array<X509Certificate> =
                if (alias == CERT_ALIAS) arrayOf(identity.certificate) else emptyArray()

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == CERT_ALIAS) identity.privateKey else null
        }

        // Scoped trust manager for Android adbd's ephemeral self-signed local TLS cert.
        // Peer authentication is enforced cryptographically by SPAKE2+EKM (pairing) and
        // RSA public-key ownership inside adb_keys (connect).
        val scopedLocalTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) throw java.security.cert.CertificateException("Empty peer certificate chain")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        return SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf(keyManager), arrayOf(scopedLocalTrustManager), SecureRandom())
        }
    }

    private fun loadIdentityFromFiles(privFile: File, pubFile: File, certFile: File): AdbIdentity {
        val kf = KeyFactory.getInstance("RSA")
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
        val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes())) as RSAPublicKey
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(certFile.inputStream()) as X509Certificate
        // Verify certificate wraps the exact same RSA public key
        check(cert.publicKey.encoded.contentEquals(pub.encoded)) {
            "ADB X.509 certificate public key mismatch"
        }
        val mincrypt = encodeMinCryptRsaPublicKey(pub)
        val b64 = Base64.getEncoder().encodeToString(mincrypt)
        return AdbIdentity(
            privateKey = priv,
            publicKey = pub,
            certificate = cert,
            mincryptKeyBytes = mincrypt,
            base64PublicKey = b64,
            fingerprintHex = sha256ShortFingerprint(mincrypt)
        )
    }

    private fun writeSecureFile(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(bytes)
        applyOwnerOnlyPermissions(tmp, isDirectory = false)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        applyOwnerOnlyPermissions(file, isDirectory = false)
    }

    private fun applyOwnerOnlyPermissions(file: File, isDirectory: Boolean) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
            if (isDirectory) file.setExecutable(true, true)
        }
    }

    private fun sha256ShortFingerprint(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.take(8).joinToString(":") { "%02X".format(it) }
    }

    private fun writeUInt32LE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value and 0xFFL).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun writeBigIntLE(value: BigInteger, dst: ByteArray, offset: Int, length: Int) {
        val be = value.toByteArray()
        var srcEnd = be.size - 1
        var dstPos = offset
        while (srcEnd >= 0 && dstPos < offset + length) {
            dst[dstPos++] = be[srcEnd--]
        }
    }

    // ---- Minimal DER encoders ----

    private fun derEncode(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, len: Int) {
        if (len < 128) {
            out.write(len)
        } else {
            val tmp = ByteArrayOutputStream(4)
            var v = len
            while (v > 0) {
                tmp.write(v and 0xFF)
                v = v ushr 8
            }
            val lb = tmp.toByteArray().reversedArray()
            out.write(0x80 or lb.size)
            out.write(lb)
        }
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun derSequence(vararg items: ByteArray): ByteArray = derEncode(0x30, concat(*items))
    private fun derSet(vararg items: ByteArray): ByteArray = derEncode(0x31, concat(*items))
    private fun derExplicit(tagNumber: Int, inner: ByteArray): ByteArray = derEncode(0xA0 or tagNumber, inner)
    private fun derOid(encodedBody: ByteArray): ByteArray = derEncode(0x06, encodedBody)
    private fun derOctetString(content: ByteArray): ByteArray = derEncode(0x04, content)
    private fun derUtf8String(text: String): ByteArray = derEncode(0x0C, text.toByteArray(Charsets.UTF_8))
    private fun derUtcTime(utc: String): ByteArray = derEncode(0x17, utc.toByteArray(Charsets.US_ASCII))
    private fun derInteger(value: BigInteger): ByteArray = derEncode(0x02, value.toByteArray())
    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray =
        derEncode(0x03, concat(byteArrayOf(unusedBits.toByte()), bytes))
}
