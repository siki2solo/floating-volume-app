package com.example.floatingvolume

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin SPAKE2 over Ed25519 + HKDF-SHA256 + AES-128-GCM framing for Android Wireless
 * Debugging (AOSP adb pairing_auth protocol).
 *
 * ZERO native C++/.so dependencies, ZERO external libraries.
 *
 * Protocol constants & attribution:
 * - Identities: "adb pair client\0" (16 B) / "adb pair server\0" (16 B) (AOSP pairing_auth.cpp sizeof(), Apache 2.0)
 * - HKDF info: "adb pairing_auth aes-128-gcm key" (32 B) (AOSP aes_128_gcm.cpp sizeof(info) - 1, Apache 2.0)
 * - Curve & generators: BoringSSL spake25519.cc kM/kN (order 8*l), Apache 2.0
 */
class Spake2Ed25519(
    private val role: Role,
    private val password: ByteArray,
    private val myName: ByteArray = if (role == Role.CLIENT) CLIENT_NAME else SERVER_NAME,
    private val peerName: ByteArray = if (role == Role.CLIENT) SERVER_NAME else CLIENT_NAME,
    secureRandom: SecureRandom = SecureRandom()
) {
    enum class Role { CLIENT, SERVER }

    /**
     * Stateful AES-128-GCM pairing cipher using independent 12-byte little-endian sequence
     * nonces starting at 0 for encrypt and decrypt (matching AOSP pairing_auth.cpp).
     */
    class PairingCipher(key16: ByteArray) {
        init {
            require(key16.size == AES_KEY_BYTES) { "Expected 16-byte AES-128 key" }
        }

        private val keySpec = SecretKeySpec(key16.copyOf(), "AES")
        private var encryptSeq: Long = 0L
        private var decryptSeq: Long = 0L

        fun encrypt(plaintext: ByteArray): ByteArray {
            val nonce = sequenceToNonce12LE(encryptSeq)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_BITS, nonce))
            val out = cipher.doFinal(plaintext)
            encryptSeq = Math.addExact(encryptSeq, 1L)
            return out
        }

        fun decrypt(ciphertextWithTag: ByteArray): ByteArray {
            require(ciphertextWithTag.size >= GCM_TAG_BYTES) { "Ciphertext shorter than GCM tag" }
            val nonce = sequenceToNonce12LE(decryptSeq)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_BITS, nonce))
            val out = cipher.doFinal(ciphertextWithTag)
            decryptSeq = Math.addExact(decryptSeq, 1L)
            return out
        }

        fun currentEncryptSeq(): Long = encryptSeq
        fun currentDecryptSeq(): Long = decryptSeq
    }

    private val privateKey: BigInteger
    private val passwordHash: ByteArray
    private val passwordScalar: BigInteger
    private var localMsg: ByteArray? = null
    private var completed = false

    init {
        val raw = ByteArray(32).also { secureRandom.nextBytes(it) }
        // BoringSSL spake25519: private_key = left_shift_3(x) = 8 * x where x in [1, l - 1]
        val baseScalar = fromLittleEndian(raw).mod(L.subtract(BigInteger.ONE)).add(BigInteger.ONE)
        privateKey = baseScalar.shiftLeft(3)
        // BoringSSL spake25519 keeps raw SHA-512(password) for the transcript and reduces mod l for blinding
        passwordHash = MessageDigest.getInstance("SHA-512").digest(password)
        passwordScalar = fromLittleEndian(passwordHash).mod(L)
    }

    /** Generates this peer's 32-byte compressed Ed25519 SPAKE2 public share. */
    fun generateMessage(): ByteArray {
        localMsg?.let { return it.copyOf() }
        val blindPoint = if (role == Role.CLIENT) M_POINT else N_POINT
        val share = add(scalarMul(BASE_POINT, privateKey), scalarMul(blindPoint, passwordScalar))
        val encoded = encodePoint(share)
        localMsg = encoded
        return encoded.copyOf()
    }

    /**
     * Validates the peer's 32-byte SPAKE2 share (rejecting invalid encodings, identity, and
     * small-order points) and returns the 64-byte SHA-512 BoringSSL transcript key material.
     */
    fun processMessage(peerMsg: ByteArray): ByteArray {
        check(!completed) { "SPAKE2 exchange already completed" }
        val myMsg = checkNotNull(localMsg) { "Call generateMessage() before processMessage()" }
        require(peerMsg.size == POINT_BYTES) { "Expected 32-byte SPAKE2 share, got ${peerMsg.size}" }

        val peerPoint = decodePoint(peerMsg)
            ?: throw SecurityException("Invalid Ed25519 point in SPAKE2 peer message")
        if (isSmallOrder(peerPoint)) {
            throw SecurityException("Rejected small-order Ed25519 point in SPAKE2 peer message")
        }

        val peerBlindPoint = if (role == Role.CLIENT) N_POINT else M_POINT
        val unblinded = add(peerPoint, negate(scalarMul(peerBlindPoint, passwordScalar)))
        if (isSmallOrder(unblinded)) {
            throw SecurityException("Rejected degenerate SPAKE2 shared element")
        }

        // BoringSSL spake25519: K = (8 * x) * (peer - w * peerBlind); clears any 8-torsion component
        val sharedPoint = scalarMul(unblinded, privateKey)
        if (isIdentity(sharedPoint)) {
            throw SecurityException("SPAKE2 shared secret collapsed to identity")
        }
        val kBytes = encodePoint(sharedPoint)

        // BoringSSL SPAKE2 transcript ordering: (clientName, serverName, clientMsg, serverMsg, K, SHA-512(pw))
        val (cName, sName) = if (role == Role.CLIENT) myName to peerName else peerName to myName
        val (cMsg, sMsg) = if (role == Role.CLIENT) myMsg to peerMsg else peerMsg to myMsg

        val sha512 = MessageDigest.getInstance("SHA-512")
        updateWithLen64LE(sha512, cName)
        updateWithLen64LE(sha512, sName)
        updateWithLen64LE(sha512, cMsg)
        updateWithLen64LE(sha512, sMsg)
        updateWithLen64LE(sha512, kBytes)
        updateWithLen64LE(sha512, passwordHash)

        completed = true
        return sha512.digest()
    }

    /** Convenience helper deriving the 16-byte AES-128-GCM key directly from [processMessage]. */
    fun processMessageAndDeriveKey(peerMsg: ByteArray): ByteArray {
        val transcriptSecret = processMessage(peerMsg)
        return derivePairingAes128Key(transcriptSecret)
    }

    /** Extended twisted Edwards point (X, Y, Z, T) where x=X/Z, y=Y/Z, x*y=T/Z. */
    data class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    companion object {
        const val POINT_BYTES = 32
        const val AES_KEY_BYTES = 16
        const val GCM_TAG_BYTES = 16
        const val GCM_TAG_BITS = 128
        const val GCM_NONCE_BYTES = 12

        // AOSP pairing_auth.cpp passes sizeof(kClientName) / sizeof(kServerName) (16 bytes incl. trailing NUL).
        // AOSP aes_128_gcm.cpp passes sizeof(info) - 1 (32 bytes, NO trailing NUL).
        val CLIENT_NAME: ByteArray = "adb pair client\u0000".toByteArray(Charsets.UTF_8)
        val SERVER_NAME: ByteArray = "adb pair server\u0000".toByteArray(Charsets.UTF_8)
        val HKDF_INFO: ByteArray = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.UTF_8)

        // Ed25519 field prime p = 2^255 - 19
        private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        // Prime-order subgroup order l = 2^252 + 27742317777372353535851937790883648493
        val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val TWO: BigInteger = BigInteger.valueOf(2)
        // d = -121665 / 121666 mod p
        private val D: BigInteger = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val D2: BigInteger = D.multiply(TWO).mod(P)
        private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
        private val EXP_SQRT: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)

        val IDENTITY: Point = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        // RFC 8032 Base point B (y = 4/5 mod p, x > 0)
        private val BASE_POINT: Point by lazy {
            val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val enc = encodeYAndSign(y, 0)
            checkNotNull(decodePoint(enc)) { "Failed to decode Ed25519 base point" }
        }

        // BoringSSL spake25519.cc generator points M and N (order 8*l, Apache 2.0)
        // NOTE: Do NOT substitute RFC 9382 points; Android adbd uses BoringSSL's kSpakeMSmallPrecomp/kSpakeNSmallPrecomp.
        internal val M_COMPRESSED: ByteArray = hexToBytes(
            "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"
        )
        internal val N_COMPRESSED: ByteArray = hexToBytes(
            "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"
        )

        private val M_POINT: Point by lazy {
            checkNotNull(decodePoint(M_COMPRESSED)) { "Invalid M generator point" }
        }
        private val N_POINT: Point by lazy {
            checkNotNull(decodePoint(N_COMPRESSED)) { "Invalid N generator point" }
        }

        /** HKDF-SHA256 (RFC 5869) Extract + Expand. */
        fun hkdfSha256(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
            require(length in 1..(255 * 32)) { "Invalid HKDF output length: $length" }
            val actualSalt = if (salt == null || salt.isEmpty()) ByteArray(32) else salt
            val prk = hmacSha256(actualSalt, ikm)
            val okm = ByteArray(length)
            var t = ByteArray(0)
            var counter = 1
            var offset = 0
            while (offset < length) {
                val input = ByteArray(t.size + info.size + 1)
                System.arraycopy(t, 0, input, 0, t.size)
                System.arraycopy(info, 0, input, t.size, info.size)
                input[input.size - 1] = counter.toByte()
                t = hmacSha256(prk, input)
                val copyLen = minOf(t.size, length - offset)
                System.arraycopy(t, 0, okm, offset, copyLen)
                offset += copyLen
                counter++
            }
            return okm
        }

        /** Derives AOSP's 16-byte AES-128-GCM pairing key from the SPAKE2 shared key material. */
        fun derivePairingAes128Key(sharedSecret: ByteArray): ByteArray =
            hkdfSha256(ikm = sharedSecret, salt = null, info = HKDF_INFO, length = AES_KEY_BYTES)

        /** Encodes a monotonic 64-bit sequence counter into a 12-byte little-endian GCM nonce. */
        fun sequenceToNonce12LE(sequence: Long): ByteArray {
            require(sequence >= 0L) { "Negative GCM nonce sequence" }
            val nonce = ByteArray(GCM_NONCE_BYTES)
            for (i in 0 until 8) {
                nonce[i] = ((sequence ushr (i * 8)) and 0xFFL).toByte()
            }
            return nonce
        }

        /** Hashes password bytes with SHA-512 and reduces modulo subgroup order l. */
        fun hashPasswordToScalar(password: ByteArray): BigInteger {
            val digest = MessageDigest.getInstance("SHA-512").digest(password)
            return fromLittleEndian(digest).mod(L)
        }

        fun isIdentity(pt: Point): Boolean =
            pt.x.mod(P) == BigInteger.ZERO && pt.y.subtract(pt.z).mod(P) == BigInteger.ZERO

        /** Returns true if [pt] has small order dividing the cofactor 8 (including identity). */
        fun isSmallOrder(pt: Point): Boolean =
            isIdentity(double(double(double(pt))))

        /** Returns true if [encoded] decodes to a valid prime-order Ed25519 point. */
        fun isValidNonSmallOrderPoint(encoded: ByteArray): Boolean {
            val pt = decodePoint(encoded) ?: return false
            return !isSmallOrder(pt)
        }

        fun isOnCurve(pt: Point): Boolean {
            if (pt.z.mod(P) == BigInteger.ZERO) return false
            val zInv = pt.z.modInverse(P)
            val x = pt.x.multiply(zInv).mod(P)
            val y = pt.y.multiply(zInv).mod(P)
            val x2 = x.multiply(x).mod(P)
            val y2 = y.multiply(y).mod(P)
            val lhs = y2.subtract(x2).mod(P)
            val rhs = BigInteger.ONE.add(D.multiply(x2).mod(P).multiply(y2)).mod(P)
            return lhs == rhs
        }

        fun negate(pt: Point): Point =
            Point(pt.x.negate().mod(P), pt.y, pt.z, pt.t.negate().mod(P))

        fun double(pt: Point): Point = add(pt, pt)

        fun add(p1: Point, p2: Point): Point {
            val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
            val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
            val c = p1.t.multiply(D2).mod(P).multiply(p2.t).mod(P)
            val d = p1.z.multiply(TWO).mod(P).multiply(p2.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)
            return Point(
                x = e.multiply(f).mod(P),
                y = g.multiply(h).mod(P),
                z = f.multiply(g).mod(P),
                t = e.multiply(h).mod(P)
            )
        }

        /**
         * Multiplies [base] by non-negative [scalar] WITHOUT reducing modulo [L].
         * BoringSSL's SPAKE2 generator points M and N have order 8*l, and private_key = 8*x is up to 8*(l-1);
         * reducing mod l inside scalarMul would corrupt their 8-torsion components.
         */
        fun scalarMul(base: Point, scalar: BigInteger): Point {
            require(scalar.signum() >= 0) { "Expected non-negative scalar" }
            if (scalar.signum() == 0) return IDENTITY
            var result = IDENTITY
            var addend = base
            val bits = scalar.bitLength()
            for (i in 0 until bits) {
                if (scalar.testBit(i)) {
                    result = add(result, addend)
                }
                addend = double(addend)
            }
            return result
        }

        fun encodePoint(pt: Point): ByteArray {
            val zInv = pt.z.modInverse(P)
            val x = pt.x.multiply(zInv).mod(P)
            val y = pt.y.multiply(zInv).mod(P)
            val sign = if (x.testBit(0)) 1 else 0
            return encodeYAndSign(y, sign)
        }

        fun decodePoint(encoded: ByteArray): Point? {
            if (encoded.size != POINT_BYTES) return null
            val sign = (encoded[31].toInt() and 0x80) ushr 7
            val copy = encoded.copyOf()
            copy[31] = (copy[31].toInt() and 0x7F).toByte()
            val y = fromLittleEndian(copy)
            if (y >= P) return null

            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
            if (v == BigInteger.ZERO) return null
            val x2 = u.multiply(v.modInverse(P)).mod(P)

            var x = x2.modPow(EXP_SQRT, P)
            val check = x.multiply(x).mod(P)
            if (check != x2) {
                x = x.multiply(SQRT_M1).mod(P)
                if (x.multiply(x).mod(P) != x2) return null
            }
            if (x == BigInteger.ZERO && sign == 1) return null
            val xBit = if (x.testBit(0)) 1 else 0
            if (xBit != sign) x = P.subtract(x)
            return Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun updateWithLen64LE(md: MessageDigest, bytes: ByteArray) {
            val lenBuf = ByteArray(8)
            val len = bytes.size.toLong()
            for (i in 0 until 8) {
                lenBuf[i] = ((len ushr (i * 8)) and 0xFFL).toByte()
            }
            md.update(lenBuf)
            md.update(bytes)
        }

        private fun encodeYAndSign(y: BigInteger, sign: Int): ByteArray {
            val out = ByteArray(POINT_BYTES)
            var t = y.mod(P)
            for (i in 0 until POINT_BYTES) {
                out[i] = t.and(BigInteger.valueOf(0xFF)).toByte()
                t = t.shiftRight(8)
            }
            if (sign != 0) out[31] = (out[31].toInt() or 0x80).toByte()
            return out
        }

        private fun fromLittleEndian(bytes: ByteArray): BigInteger {
            val be = ByteArray(bytes.size + 1)
            for (i in bytes.indices) {
                be[be.size - 1 - i] = bytes[i]
            }
            return BigInteger(1, be)
        }

        private fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim()
            require(clean.length % 2 == 0)
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
