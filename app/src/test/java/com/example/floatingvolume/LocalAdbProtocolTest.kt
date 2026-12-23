package com.example.floatingvolume

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Base64

/**
 * Pure JVM unit tests (ZERO Robolectric) for Ferrite v6.5 Wave 1 Wireless ADB Core:
 * - AOSP 524-byte mincrypt RSA-2048 encoding + X.509 public-key consistency
 * - Pure-Kotlin SPAKE2 over Ed25519 handshake, wrong-PIN mismatch, and small-order rejection
 * - HKDF-SHA256 AES-128-GCM derivation + 12-byte little-endian sequence nonces
 * - PairingPacketHeader (6B BE), PeerInfo (8192B), AdbMessage (24B LE), and shell,v2 framing
 * - Package-ID allowlist, POSIX single-quoting, self-brick blocklist, Android/data|obb confinement
 */
class LocalAdbProtocolTest {

    @Test
    fun adbKeyStore_generatesValid524ByteMinCryptAndMatchingX509Cert() {
        val id = AdbKeyStore.generateNewIdentity(SecureRandom())
        assertEquals(524, id.mincryptKeyBytes.size)

        val bb = ByteBuffer.wrap(id.mincryptKeyBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, bb.int) // 2048 / 32 words
        val n0inv = bb.int.toLong() and 0xFFFFFFFFL
        assertTrue(n0inv != 0L)

        // Verify n0 * (-n0inv) == 1 (mod 2^32)
        val n0 = id.publicKey.modulus.mod(BigInteger.ONE.shiftLeft(32)).toLong() and 0xFFFFFFFFL
        val prod = (n0 * ((1L shl 32) - n0inv)) and 0xFFFFFFFFL
        assertEquals(1L, prod)

        // Verify exponent at offset 520
        val exp = ByteBuffer.wrap(id.mincryptKeyBytes, 520, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(65537, exp)

        // Verify X.509 certificate wraps the exact same RSA-2048 public key
        assertArrayEquals(id.publicKey.encoded, id.certificate.publicKey.encoded)
        assertEquals(id.base64PublicKey, Base64.getEncoder().encodeToString(id.mincryptKeyBytes))

        // Hard exclusion path checks
        assertTrue(AdbKeyStore.isExcludedPath("/data/user/0/dev.ferrite/no_backup/adb_identity/adb_rsa_priv.der"))
        assertTrue(AdbKeyStore.isExcludedPath("C:\\app\\adb_identity\\adb_rsa_cert.der"))
        assertFalse(AdbKeyStore.isExcludedPath("/data/user/0/dev.ferrite/files/models/qwen.gguf"))
    }

    @Test
    fun spake2Ed25519_generatorsValidAndClientServerDeriveSameKey() {
        val expectedM = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"
        val expectedN = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"
        assertEquals(expectedM, Spake2Ed25519.M_COMPRESSED.joinToString("") { "%02x".format(it) })
        assertEquals(expectedN, Spake2Ed25519.N_COMPRESSED.joinToString("") { "%02x".format(it) })

        // AOSP pairing_auth.cpp passes sizeof(kClientName) / sizeof(kServerName) (16 B incl. trailing NUL)
        assertEquals(16, Spake2Ed25519.CLIENT_NAME.size)
        assertEquals(16, Spake2Ed25519.SERVER_NAME.size)
        assertEquals(0.toByte(), Spake2Ed25519.CLIENT_NAME.last())
        assertEquals(0.toByte(), Spake2Ed25519.SERVER_NAME.last())
        // AOSP aes_128_gcm.cpp passes sizeof(info) - 1 (32 B, NO trailing NUL)
        assertEquals(32, Spake2Ed25519.HKDF_INFO.size)
        assertEquals('y'.code.toByte(), Spake2Ed25519.HKDF_INFO.last())

        assertTrue(Spake2Ed25519.isValidNonSmallOrderPoint(Spake2Ed25519.M_COMPRESSED))
        assertTrue(Spake2Ed25519.isValidNonSmallOrderPoint(Spake2Ed25519.N_COMPRESSED))
        val mPt = Spake2Ed25519.decodePoint(Spake2Ed25519.M_COMPRESSED)!!
        val nPt = Spake2Ed25519.decodePoint(Spake2Ed25519.N_COMPRESSED)!!
        assertTrue(Spake2Ed25519.isOnCurve(mPt))
        assertTrue(Spake2Ed25519.isOnCurve(nPt))

        // BoringSSL M and N have order 8*L (NOT L); verify scalarMul preserves the 8-torsion component
        val eightL = Spake2Ed25519.L.shiftLeft(3)
        assertFalse(Spake2Ed25519.isIdentity(Spake2Ed25519.scalarMul(mPt, Spake2Ed25519.L)))
        assertFalse(Spake2Ed25519.isIdentity(Spake2Ed25519.scalarMul(nPt, Spake2Ed25519.L)))
        assertTrue(Spake2Ed25519.isIdentity(Spake2Ed25519.scalarMul(mPt, eightL)))
        assertTrue(Spake2Ed25519.isIdentity(Spake2Ed25519.scalarMul(nPt, eightL)))

        val pw = ("462482".toByteArray(Charsets.UTF_8)) + ByteArray(64) { (it * 3).toByte() }
        val client = Spake2Ed25519(Spake2Ed25519.Role.CLIENT, pw, secureRandom = SecureRandom(byteArrayOf(1, 2, 3)))
        val server = Spake2Ed25519(Spake2Ed25519.Role.SERVER, pw, secureRandom = SecureRandom(byteArrayOf(4, 5, 6)))

        val cMsg = client.generateMessage()
        val sMsg = server.generateMessage()
        assertEquals(32, cMsg.size)
        assertEquals(32, sMsg.size)

        val cKey = client.processMessageAndDeriveKey(sMsg)
        val sKey = server.processMessageAndDeriveKey(cMsg)
        assertEquals(16, cKey.size)
        assertArrayEquals(cKey, sKey)

        // Wrong pairing code must NOT derive matching AES-128-GCM key
        val wrongPw = ("654321".toByteArray(Charsets.UTF_8)) + ByteArray(64) { (it * 3).toByte() }
        val c2 = Spake2Ed25519(Spake2Ed25519.Role.CLIENT, pw)
        val sWrong = Spake2Ed25519(Spake2Ed25519.Role.SERVER, wrongPw)
        val c2Msg = c2.generateMessage()
        val sWrongMsg = sWrong.generateMessage()
        val c2Key = c2.processMessageAndDeriveKey(sWrongMsg)
        val sWrongKey = sWrong.processMessageAndDeriveKey(c2Msg)
        assertFalse(c2Key.contentEquals(sWrongKey))
    }

    @Test
    fun spake2Ed25519_rejectsSmallOrderIdentityPoint() {
        val identityBytes = Spake2Ed25519.encodePoint(Spake2Ed25519.IDENTITY)
        assertFalse(Spake2Ed25519.isValidNonSmallOrderPoint(identityBytes))
        val client = Spake2Ed25519(Spake2Ed25519.Role.CLIENT, "111222".toByteArray())
        client.generateMessage()
        try {
            client.processMessage(identityBytes)
            fail("Expected SecurityException for identity/small-order point")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun pairingCipher_encryptsDecryptsWithMonotonicLittleEndianNonces() {
        val nonce0 = Spake2Ed25519.sequenceToNonce12LE(0L)
        val nonce258 = Spake2Ed25519.sequenceToNonce12LE(258L)
        assertEquals(12, nonce0.size)
        assertArrayEquals(ByteArray(12), nonce0)
        assertEquals(2.toByte(), nonce258[0])
        assertEquals(1.toByte(), nonce258[1])

        val key = Spake2Ed25519.derivePairingAes128Key(ByteArray(64) { 0x42 })
        val tx = Spake2Ed25519.PairingCipher(key)
        val rx = Spake2Ed25519.PairingCipher(key)
        val sample = "ferrite-peer-info-test".toByteArray(Charsets.UTF_8)

        val ct1 = tx.encrypt(sample)
        val ct2 = tx.encrypt(sample)
        assertFalse(ct1.contentEquals(ct2)) // unique sequence nonces
        assertEquals(2L, tx.currentEncryptSeq())
        assertArrayEquals(sample, rx.decrypt(ct1))
        assertArrayEquals(sample, rx.decrypt(ct2))
        assertEquals(2L, rx.currentDecryptSeq())
    }

    @Test
    fun wireFraming_pairingHeaderPeerInfoAdbMessageAndShellV2() {
        // PairingPacketHeader (6B big-endian)
        val hdr = LocalAdbEngine.PairingPacketHeader(1, LocalAdbEngine.PAIRING_TYPE_PEER_INFO, 8192)
        val encodedHdr = hdr.encode()
        assertEquals(6, encodedHdr.size)
        val decodedHdr = LocalAdbEngine.PairingPacketHeader.decode(encodedHdr)
        assertEquals(hdr, decodedHdr)

        // PeerInfo (8192B zero-padded)
        val peerInfo = LocalAdbEngine.buildPeerInfoPacket("QUJDRA==")
        assertEquals(8192, peerInfo.size)
        assertEquals(0.toByte(), peerInfo[0])
        val textEnd = peerInfo.indexOf(0.toByte(), 1)
        assertTrue(textEnd > 1)
        assertEquals("QUJDRA== ferrite@android", String(peerInfo, 1, textEnd - 1, Charsets.UTF_8))

        // AdbMessage (24B little-endian)
        val payload = "shell,v2:id\u0000".toByteArray(Charsets.UTF_8)
        val msg = LocalAdbEngine.AdbMessage(LocalAdbEngine.A_OPEN, 7, 0, payload)
        val parsed = LocalAdbEngine.AdbMessage.readFrom(DataInputStream(ByteArrayInputStream(msg.encode())))
        assertEquals(LocalAdbEngine.A_OPEN, parsed.command)
        assertEquals(7, parsed.arg0)
        assertArrayEquals(payload, parsed.payload)

        // shell,v2 vs shell,v2,raw binary-safe pipe service target
        assertEquals("shell,v2:id\u0000", LocalAdbEngine.buildShellV2ServiceTarget("id", rawMode = false))
        assertEquals(
            "shell,v2,raw:pm install-write -S 100 7 'base.apk' -\u0000",
            LocalAdbEngine.buildShellV2ServiceTarget("pm install-write -S 100 7 'base.apk' -", rawMode = true)
        )

        // shell,v2 split-chunk framing with carry buffer
        val p1 = LocalAdbEngine.ShellV2Packet(LocalAdbEngine.SHELL_V2_STDOUT, "uid=2000(shell)".toByteArray()).encode()
        val p2 = LocalAdbEngine.ShellV2Packet(LocalAdbEngine.SHELL_V2_EXIT, byteArrayOf(0)).encode()
        val combined = p1 + p2
        val half1 = combined.copyOfRange(0, p1.size + 3)
        val half2 = combined.copyOfRange(p1.size + 3, combined.size)
        val carry = ByteArrayOutputStream()
        val firstBatch = LocalAdbEngine.ShellV2Packet.parseAll(half1, carry)
        assertEquals(1, firstBatch.size)
        assertEquals("uid=2000(shell)", String(firstBatch[0].payload, Charsets.UTF_8))
        val secondBatch = LocalAdbEngine.ShellV2Packet.parseAll(carry.toByteArray() + half2)
        assertEquals(1, secondBatch.size)
        assertEquals(LocalAdbEngine.SHELL_V2_EXIT, secondBatch[0].id)
        assertEquals(0, secondBatch[0].payload[0].toInt())
    }

    @Test
    fun securityGuards_packageRegexShellQuoteBlocklistAndDataObbConfinement() {
        assertTrue(LocalAdbEngine.validatePackageName("com.example.app"))
        assertTrue(LocalAdbEngine.validatePackageName("dev.ferrite.runtime_v65"))
        assertFalse(LocalAdbEngine.validatePackageName("com.bad;rm -rf /"))
        assertFalse(LocalAdbEngine.validatePackageName("invalid"))
        assertFalse(LocalAdbEngine.validatePackageName("123.bad"))

        assertEquals("'hello '\\''world'\\'''", LocalAdbEngine.shellSingleQuote("hello 'world'"))
        try {
            LocalAdbEngine.shellSingleQuote("bad\u0000arg")
            fail("Expected IllegalArgumentException for NUL byte")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        assertTrue(LocalAdbEngine.isProtectedSystemPackage("android", "dev.ferrite"))
        assertTrue(LocalAdbEngine.isProtectedSystemPackage("com.android.systemui", "dev.ferrite"))
        assertTrue(LocalAdbEngine.isProtectedSystemPackage("dev.ferrite", "dev.ferrite"))
        assertFalse(LocalAdbEngine.isProtectedSystemPackage("com.example.notes", "dev.ferrite"))

        assertEquals(
            "/storage/emulated/0/Android/data/com.example.app/files",
            LocalAdbEngine.confineAndroidDataOrObbPath("/storage/emulated/0/Android/data/com.example.app/files")
        )
        assertEquals(
            "/storage/emulated/0/Android/obb/com.example.game",
            LocalAdbEngine.confineAndroidDataOrObbPath("/storage/emulated/0/Android/obb/com.example.game")
        )
        assertNull(LocalAdbEngine.confineAndroidDataOrObbPath("/storage/emulated/0/Android/data/../media"))
        assertNull(LocalAdbEngine.confineAndroidDataOrObbPath("/storage/emulated/0/Download/secret.zip"))
        assertNull(LocalAdbEngine.confineAndroidDataOrObbPath("/storage/emulated/0/Android/data/ok\u0000bad"))
        assertNotNull(LocalAdbEngine.confineAndroidDataOrObbPath("/storage/emulated/0/Android/data"))
    }

    @Test
    fun toyboxStatParser_handlesSpacesSymlinksEmptyAndEscapes() {
        val parent = "/storage/emulated/0/Android/data/com.example.app"
        assertTrue(LocalAdbEngine.parseToyboxStatListing("", parent).isEmpty())
        assertTrue(LocalAdbEngine.parseToyboxStatListing("   \n\r\n", parent).isEmpty())

        val cmd = LocalAdbEngine.buildToyboxListCommand(parent)
        assertTrue(cmd.contains("-mindepth 1 -maxdepth 1"))
        assertTrue(cmd.contains("stat -c '%F\\t%s\\t%Y\\t%n'"))
        try {
            LocalAdbEngine.buildToyboxListCommand("/storage/emulated/0/Download")
            fail("Expected SecurityException for path outside Android/data or Android/obb")
        } catch (_: SecurityException) {
            // expected
        }

        val sampleOutput = listOf(
            "directory\t4096\t1700000000\t$parent/My Save Files",
            "regular file\t2048\t1700000100\t$parent/game config v2.bin",
            "symbolic link\t32\t1700000200\t$parent/link_to_secret",
            "regular file\t99\t1700000300\t/storage/emulated/0/Download/escaped.txt",
            "regular file\t55\t1700000400\t$parent/../com.other.app/file.dat",
            "malformed line without tabs"
        ).joinToString("\n")

        val parsed = LocalAdbEngine.parseToyboxStatListing(sampleOutput, parent)
        assertEquals(3, parsed.size)

        val dirEntry = parsed[0]
        assertEquals("My Save Files", dirEntry.name)
        assertTrue(dirEntry.isDirectory)
        assertFalse(dirEntry.isSymlink)
        assertEquals(0L, dirEntry.sizeBytes)
        assertEquals(1_700_000_000_000L, dirEntry.lastModifiedMs)

        val fileEntry = parsed[1]
        assertEquals("game config v2.bin", fileEntry.name)
        assertFalse(fileEntry.isDirectory)
        assertFalse(fileEntry.isSymlink)
        assertEquals(2048L, fileEntry.sizeBytes)

        val linkEntry = parsed[2]
        assertEquals("link_to_secret", linkEntry.name)
        assertFalse(linkEntry.isDirectory)
        assertTrue(linkEntry.isSymlink)
    }

    @Test
    fun rootDeleteProtection_blocksDataAndObbRootsOnly() {
        assertTrue(LocalAdbEngine.isAndroidDataOrObbRoot("/storage/emulated/0/Android/data"))
        assertTrue(LocalAdbEngine.isAndroidDataOrObbRoot("/storage/emulated/0/Android/data/"))
        assertTrue(LocalAdbEngine.isAndroidDataOrObbRoot("/storage/emulated/0/Android/obb"))
        assertFalse(LocalAdbEngine.isAndroidDataOrObbRoot("/storage/emulated/0/Android/data/com.example.app"))

        assertFalse(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Android/data"))
        assertFalse(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Android/data/"))
        assertFalse(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Android/obb"))
        assertFalse(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Android/obb/"))
        assertFalse(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Android/data/../obb/com.x"))
        assertFalse(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Download/file.zip"))

        assertTrue(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Android/data/com.example.app"))
        assertTrue(LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath("/storage/emulated/0/Android/obb/com.example.game/main.1.com.example.game.obb"))
    }

    @Test
    fun xapkObbPathValidation_acceptsValidAndRejectsUnsafeEntries() {
        val valid = LocalAdbEngine.validateXapkObbEntryPath("Android/obb/com.example.game/main.100.com.example.game.obb")
        assertNotNull(valid)
        assertEquals("com.example.game", valid!!.packageName)
        assertEquals("main.100.com.example.game.obb", valid.fileName)
        assertEquals(
            "/storage/emulated/0/Android/obb/com.example.game/main.100.com.example.game.obb",
            valid.remotePath
        )

        // Leading ./ allowed if still strictly 4 segments
        assertNotNull(LocalAdbEngine.validateXapkObbEntryPath("./Android/obb/com.example.game/patch.100.obb"))

        // Rejected unsafe paths
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("Android/obb/../data/com.example.game/main.obb"))
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("Android/obb/bad;pkg/main.obb"))
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("Android/obb/invalidpkg/main.obb"))
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("Android/obb/com.example.game/sub/main.obb"))
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("Android/obb/com.example.game/main.apk"))
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("/Android/obb/com.example.game/main.obb"))
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("Android/obb/com.example.game/bad\u0000.obb"))
        assertNull(LocalAdbEngine.validateXapkObbEntryPath("Android/data/com.example.game/main.obb"))
    }

    @Test
    fun v66_symlinkNormalizationTierClassificationAndProtectedRoots() {
        // /sdcard and /storage/self/primary MUST normalize before tier/handoff/delete checks
        assertEquals(
            "/storage/emulated/0/Android/data/com.example.app/files",
            LocalAdbEngine.normalizeStoragePath("/sdcard/Android/data/com.example.app/files")
        )
        assertEquals(
            "/storage/emulated/0/Android/obb/com.example.game",
            LocalAdbEngine.normalizeStoragePath("/storage/self/primary/Android/obb/com.example.game/")
        )
        assertEquals(
            "/storage/emulated/0/Download",
            LocalAdbEngine.normalizeStoragePath("/sdcard/Download")
        )
        assertEquals("/", LocalAdbEngine.normalizeStoragePath("/"))
        assertEquals("/", LocalAdbEngine.normalizeStoragePath("///"))

        // Traversal and NUL rejection
        assertNull(LocalAdbEngine.normalizeStoragePath("/sdcard/../data"))
        assertNull(LocalAdbEngine.normalizeStoragePath("/storage/emulated/0/Android/data/ok\u0000bad"))
        assertNull(LocalAdbEngine.normalizeStoragePath("relative/path"))

        // 3-tier classification after symlink normalization
        assertEquals(LocalAdbEngine.PathTier.DIRECT_WRITABLE, LocalAdbEngine.classifyPathTier("/sdcard/Download/a.zip"))
        assertEquals(LocalAdbEngine.PathTier.ADB_WRITABLE, LocalAdbEngine.classifyPathTier("/sdcard/Android/data/com.a"))
        assertEquals(LocalAdbEngine.PathTier.ADB_WRITABLE, LocalAdbEngine.classifyPathTier("/storage/self/primary/Android/obb/com.b"))
        assertEquals(LocalAdbEngine.PathTier.ADB_WRITABLE, LocalAdbEngine.classifyPathTier("/data/local/tmp/ferrite.bin"))
        assertEquals(LocalAdbEngine.PathTier.ROOT_READ_ONLY, LocalAdbEngine.classifyPathTier("/system/build.prop"))
        assertEquals(LocalAdbEngine.PathTier.ROOT_READ_ONLY, LocalAdbEngine.classifyPathTier("/"))
        assertEquals(LocalAdbEngine.PathTier.BLOCKED, LocalAdbEngine.classifyPathTier("/sdcard/../system"))

        // Seamless FUSE -> UID 2000 ADB handoff
        assertTrue(LocalAdbEngine.shouldHandoffToAdb("/sdcard/Android/data"))
        assertTrue(LocalAdbEngine.shouldHandoffToAdb("/storage/self/primary/Android/obb/com.game"))
        assertFalse(LocalAdbEngine.shouldHandoffToAdb("/sdcard/Download"))

        // All 9 critical protected roots locked against delete/rename
        val nineRoots = listOf(
            "/",
            "/system",
            "/vendor",
            "/product",
            "/data",
            "/storage/emulated/0",
            "/sdcard",
            "/storage/self/primary",
            "/storage/emulated/0/Android/data",
            "/sdcard/Android/data/",
            "/storage/emulated/0/Android/obb",
            "/storage/self/primary/Android/obb/",
            "/storage/emulated/0/Android/media",
            "/sdcard/Android/media/"
        )
        nineRoots.forEach { root ->
            assertTrue("Expected protected root: $root", LocalAdbEngine.isProtectedCriticalRoot(root))
            assertFalse("Expected delete/rename blocked: $root", LocalAdbEngine.canDeleteOrRenameTieredPath(root))
        }
        assertFalse(LocalAdbEngine.canDeleteOrRenameTieredPath("/system/build.prop"))
        assertTrue(LocalAdbEngine.canDeleteOrRenameTieredPath("/sdcard/Download/report.log"))
        assertTrue(LocalAdbEngine.canDeleteOrRenameTieredPath("/sdcard/Android/data/com.example.app/cache"))

        // ANDROID_MEDIA_ROOT tier switching based on hasAllFilesAccess
        assertEquals(
            LocalAdbEngine.PathTier.DIRECT_WRITABLE,
            LocalAdbEngine.classifyPathTier("/storage/emulated/0/Android/media/com.whatsapp", hasAllFilesAccess = true)
        )
        assertEquals(
            LocalAdbEngine.PathTier.ADB_WRITABLE,
            LocalAdbEngine.classifyPathTier("/storage/emulated/0/Android/media/com.whatsapp", hasAllFilesAccess = false)
        )
        assertTrue(LocalAdbEngine.shouldHandoffToAdb("/storage/emulated/0/Android/media/com.whatsapp", hasAllFilesAccess = false))
        assertFalse(LocalAdbEngine.shouldHandoffToAdb("/storage/emulated/0/Android/media/com.whatsapp", hasAllFilesAccess = true))

        // SELinux denial classification
        assertTrue(LocalAdbEngine.isSelinuxPermissionDenied("find: /data/user: Permission denied", "", 1))
        assertTrue(LocalAdbEngine.isSelinuxPermissionDenied("", "EACCES", 0))
        assertTrue(LocalAdbEngine.isSelinuxPermissionDenied("", "", 13))
        assertFalse(LocalAdbEngine.isSelinuxPermissionDenied("", "ok", 0))

        // Tiered Toybox parser on '/' must produce single-slash paths (no '//')
        val rootListing = listOf(
            "directory\t4096\t1700000000\t/system",
            "directory\t4096\t1700000000\t/data",
            "symbolic link\t11\t1700000000\t/sdcard"
        ).joinToString("\n")
        val rootParsed = LocalAdbEngine.parseToyboxStatListingTiered(rootListing, "/")
        assertEquals(3, rootParsed.size)
        assertEquals("/system", rootParsed[0].fullPath)
        assertEquals("system", rootParsed[0].name)
        assertTrue(rootParsed[0].isDirectory)
        assertTrue(rootParsed[2].isSymlink)
    }

    @Test
    fun toyboxTieredPipeParser_handlesPipeAndTabsAndDoubleSlash() {
        val cmd = LocalAdbEngine.buildToyboxListCommandTiered("/storage/emulated/0/Download")
        assertTrue(cmd.contains("stat -c '%F|%s|%Y|%n'"))

        val dlListing = listOf(
            "regular file|1024|1700000001|/storage/emulated/0/Download/a | b\tfile.txt",
            "directory|4096|1700000002|/storage/emulated/0/Download/My Folder",
            "regular file\\t2048\\t1700000003\\t/storage/emulated/0/Download/literal_tab.log"
        ).joinToString("\n")
        val dlParsed = LocalAdbEngine.parseToyboxStatListingTiered(dlListing, "/storage/emulated/0/Download")
        assertEquals(3, dlParsed.size)
        assertEquals("a | b\tfile.txt", dlParsed[0].name)
        assertEquals(1024L, dlParsed[0].sizeBytes)
        assertTrue(dlParsed[1].isDirectory)
        assertEquals("My Folder", dlParsed[1].name)
        assertEquals("literal_tab.log", dlParsed[2].name)

        // Root '//' cleanup guard
        val slashSlashListing = "directory|4096|1700000000|//system\nsymbolic link|11|1700000000|//etc"
        val slashParsed = LocalAdbEngine.parseToyboxStatListingTiered(slashSlashListing, "/")
        assertEquals(2, slashParsed.size)
        assertEquals("/system", slashParsed[0].fullPath)
        assertEquals("system", slashParsed[0].name)
        assertEquals("/etc", slashParsed[1].fullPath)
        assertTrue(slashParsed[1].isSymlink)
    }

    @Test
    fun lsFallbackParser_trailingSlashAndDevColumnsAndHeaderFiltering() {
        assertEquals("ls -la '/storage/emulated/0/'", LocalAdbEngine.buildLsFallbackCommand("/sdcard"))
        assertEquals("ls -la '/'", LocalAdbEngine.buildLsFallbackCommand("/"))

        val lsOutput = listOf(
            "total 64",
            "drwxr-xr-x 22 root root 4096 2026-12-20 14:30 .",
            "drwxr-xr-x 22 root root 4096 2026-12-20 14:30 ..",
            "crw-rw-rw-  1 root root 10, 57 2026-12-20 14:30 ashmem",
            "crw-------  1 root root 1,3 2026-12-20 14:30 null",
            "lrw-r--r--  1 root root 11 Dec 20 2026 sdcard -> /storage/self/primary",
            "-rw-r--r--  1 shell shell 2048 2026-12-20 14:30 my notes file.txt"
        ).joinToString("\n")
        val parsed = LocalAdbEngine.parseLsLaListing(lsOutput, "/")
        assertEquals(4, parsed.size)
        assertEquals("ashmem", parsed[0].name)
        assertEquals(0L, parsed[0].sizeBytes)
        assertEquals("null", parsed[1].name)
        assertEquals("sdcard", parsed[2].name)
        assertTrue(parsed[2].isSymlink)
        assertEquals("my notes file.txt", parsed[3].name)
        assertEquals(2048L, parsed[3].sizeBytes)
    }

    @Test
    fun traversal0711Probe_synthesizesEmulatedZeroAndDataLocal() {
        assertEquals("[ -d /storage/emulated/0 ] && echo 0", LocalAdbEngine.buildTraversalProbeCommand("/storage/emulated"))
        assertEquals("[ -d /data/local/tmp ] && echo local", LocalAdbEngine.buildTraversalProbeCommand("/data"))
        assertNull(LocalAdbEngine.buildTraversalProbeCommand("/sdcard/Download"))

        val emu = LocalAdbEngine.synthesizeTraversableChildren("/storage/emulated", "0\n")
        assertEquals(1, emu.size)
        assertEquals("0", emu[0].name)
        assertEquals(LocalAdbEngine.INTERNAL_STORAGE_ROOT, emu[0].fullPath)
        assertTrue(emu[0].isDirectory)

        val data = LocalAdbEngine.synthesizeTraversableChildren("/data", "local\n")
        assertEquals(1, data.size)
        assertEquals("local", data[0].name)
        assertEquals("/data/local", data[0].fullPath)
        assertTrue(data[0].isDirectory)

        assertTrue(LocalAdbEngine.synthesizeTraversableChildren("/storage/emulated", "").isEmpty())
        assertTrue(LocalAdbEngine.synthesizeTraversableChildren("/sdcard/Download", "0").isEmpty())
    }

    @Test
    fun shellV2StdinPacer_enforcesStrictOneInFlightWriteAndCloseOrder() {
        // Multi-chunk payload: must emit strictly one SendChunk per A_OKAY, then CloseStdin, then Done.
        val payload = ByteArray(10) { it.toByte() }
        val stream = java.io.ByteArrayInputStream(payload)
        val pacer = LocalAdbEngine.ShellV2StdinPacer(maxChunkBytes = 4, closeWhenDone = true, hasStdin = true)

        // Chunk 1 (bytes 0..3)
        val a1 = pacer.nextAction(stream)
        assertTrue(a1 is LocalAdbEngine.ShellV2StdinAction.SendChunk)
        assertEquals(4, (a1 as LocalAdbEngine.ShellV2StdinAction.SendChunk).data.size)
        assertTrue(pacer.isAwaitingAck())
        // Without A_OKAY, must WAIT (never send back-to-back A_WRTE)
        assertTrue(pacer.nextAction(stream) is LocalAdbEngine.ShellV2StdinAction.Wait)

        // ACK -> Chunk 2 (bytes 4..7)
        pacer.onAckReceived()
        val a2 = pacer.nextAction(stream)
        assertTrue(a2 is LocalAdbEngine.ShellV2StdinAction.SendChunk)
        assertEquals(4, (a2 as LocalAdbEngine.ShellV2StdinAction.SendChunk).data.size)
        assertTrue(pacer.nextAction(stream) is LocalAdbEngine.ShellV2StdinAction.Wait)

        // ACK -> Chunk 3 (bytes 8..9)
        pacer.onAckReceived()
        val a3 = pacer.nextAction(stream)
        assertTrue(a3 is LocalAdbEngine.ShellV2StdinAction.SendChunk)
        assertEquals(2, (a3 as LocalAdbEngine.ShellV2StdinAction.SendChunk).data.size)
        assertTrue(pacer.nextAction(stream) is LocalAdbEngine.ShellV2StdinAction.Wait)

        // ACK -> EOF -> CloseStdin (still strictly 1 in-flight A_WRTE)
        pacer.onAckReceived()
        val a4 = pacer.nextAction(stream)
        assertTrue(a4 is LocalAdbEngine.ShellV2StdinAction.CloseStdin)
        assertTrue(pacer.nextAction(stream) is LocalAdbEngine.ShellV2StdinAction.Wait)

        // ACK -> Done
        pacer.onAckReceived()
        assertTrue(pacer.nextAction(stream) is LocalAdbEngine.ShellV2StdinAction.Done)

        // No stdin + closeWhenDone=true emits CloseStdin once after initial A_OKAY
        val noStdinPacer = LocalAdbEngine.ShellV2StdinPacer(maxChunkBytes = 4096, closeWhenDone = true, hasStdin = false)
        assertTrue(noStdinPacer.nextAction(null) is LocalAdbEngine.ShellV2StdinAction.CloseStdin)
        noStdinPacer.onAckReceived()
        assertTrue(noStdinPacer.nextAction(null) is LocalAdbEngine.ShellV2StdinAction.Done)
    }

    @Test
    fun connectErrorFormatter_preservesUnderlyingStlsAndMdnsDetails() {
        val detailed = LocalAdbEngine.formatConnectErrorMessage(
            candidatePort = 41235,
            firstError = "Connection refused",
            discoveredPort = 39811,
            retryError = "Expected CNXN after TLS upgrade",
            mdnsError = null
        )
        assertTrue(detailed.contains("41235"))
        assertTrue(detailed.contains("Connection refused"))
        assertTrue(detailed.contains("39811"))
        assertTrue(detailed.contains("Expected CNXN after TLS upgrade"))

        val mdnsOnly = LocalAdbEngine.formatConnectErrorMessage(0, null, 0, null, "mDNS discovery failed to start (code 3).")
        assertTrue(mdnsOnly.contains("code 3"))

        val fallback = LocalAdbEngine.formatConnectErrorMessage(0, null, 0, null, null)
        assertTrue(fallback.contains("Wireless Debugging is ON"))
    }

    @Test
    fun adbPairingService_foregroundGateMatchesApi33NotificationRule() {
        assertTrue(AdbPairingService.shouldUseForegroundService(31, hasPostNotifications = false))
        assertTrue(AdbPairingService.shouldUseForegroundService(32, hasPostNotifications = false))
        assertFalse(AdbPairingService.shouldUseForegroundService(33, hasPostNotifications = false))
        assertFalse(AdbPairingService.shouldUseForegroundService(34, hasPostNotifications = false))
        assertFalse(AdbPairingService.shouldUseForegroundService(35, hasPostNotifications = false))
        assertTrue(AdbPairingService.shouldUseForegroundService(34, hasPostNotifications = true))
        assertTrue(AdbPairingService.shouldUseForegroundService(35, hasPostNotifications = true))
    }

    private fun ByteArray.indexOf(value: Byte, startIndex: Int): Int {
        for (i in startIndex until size) if (this[i] == value) return i
        return -1
    }
}
