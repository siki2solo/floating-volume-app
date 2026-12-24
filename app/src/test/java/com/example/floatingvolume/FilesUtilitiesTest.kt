package com.example.floatingvolume

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM unit tests (ZERO Robolectric) for Ferrite v6.6 Wave 1A + 1B file & archive utilities:
 * - TextLogEditorSheet 2 MB cap, binary/NUL sniffing, atomic sibling temp path, match counter
 * - StorageSpaceAnalyzer size-first duplicate detection (0 hash calls on unique-sized files)
 * - Empty-folder cleanup skipping all 9 critical protected roots
 * - SHA-256 and MD5 known test vectors
 * - WinZip AES-256 (AE-1 & AE-2, 128-bit LE CTR counter starting at 1, HMAC-SHA1 tamper rejection)
 * - Legacy ZipCrypto decryption (CRC byte + GPB bit 3 DOS time byte + wrong password rejection)
 * - In-place raw ZIP editing preserving exact raw compressed & AES-256 encrypted bytes
 * - Multi-part .zip.001 / .zip.002 discovery, virtual seekable CD read, and extraction integrity
 * - OOM-safe parallel ZIP compression round-trip and stage cleanup
 * - Honest magic-byte detection for LZ4, ZST, and CAB
 */
class FilesUtilitiesTest {

    @Test
    fun textLogEditor_enforces2MbCapAndBinarySniff() {
        assertTrue(TextLogEditorSheet.validateEditableSize(0L))
        assertTrue(TextLogEditorSheet.validateEditableSize(TextLogEditorSheet.MAX_EDITOR_BYTES.toLong()))
        assertFalse(TextLogEditorSheet.validateEditableSize(TextLogEditorSheet.MAX_EDITOR_BYTES.toLong() + 1L))

        val tooLarge = ByteArray(TextLogEditorSheet.MAX_EDITOR_BYTES + 1) { 'A'.code.toByte() }
        val tooLargeRes = TextLogEditorSheet.classifyAndDecodeBytes(tooLarge)
        assertEquals(TextLogEditorSheet.LoadStatus.TOO_LARGE, tooLargeRes.status)

        val withNul = byteArrayOf('h'.code.toByte(), 'i'.code.toByte(), 0x00, 'x'.code.toByte())
        assertTrue(TextLogEditorSheet.isLikelyBinary(withNul))
        assertEquals(
            TextLogEditorSheet.LoadStatus.BINARY_DETECTED,
            TextLogEditorSheet.classifyAndDecodeBytes(withNul).status
        )

        val validText = "Ferrite v6.6\nline two\nferrite log\n".toByteArray(Charsets.UTF_8)
        assertFalse(TextLogEditorSheet.isLikelyBinary(validText))
        val okRes = TextLogEditorSheet.classifyAndDecodeBytes(validText)
        assertEquals(TextLogEditorSheet.LoadStatus.OK, okRes.status)
        assertEquals(2, TextLogEditorSheet.countMatches(okRes.text, "ferrite"))
        assertEquals(0, TextLogEditorSheet.countMatches(okRes.text, ""))

        assertEquals(
            "/storage/emulated/0/Download/config.ini.ferrite_tmp",
            TextLogEditorSheet.buildAtomicTempPath("/storage/emulated/0/Download/config.ini")
        )
        assertNull(TextLogEditorSheet.buildAtomicTempPath("/storage/emulated/0/Download/"))
        assertNull(TextLogEditorSheet.buildAtomicTempPath("bad\u0000.txt"))
        assertNull(TextLogEditorSheet.buildAtomicTempPath("   "))
    }

    @Test
    fun storageSpaceAnalyzer_sizeFirstDuplicateScanNeverHashesUniqueSizes() {
        val files = listOf(
            StorageSpaceAnalyzer.FileEntryMeta("/storage/emulated/0/Download/unique1.bin", "unique1.bin", 101L, 1L),
            StorageSpaceAnalyzer.FileEntryMeta("/storage/emulated/0/Download/unique2.bin", "unique2.bin", 202L, 2L),
            StorageSpaceAnalyzer.FileEntryMeta("/storage/emulated/0/Download/dup_a.bin", "dup_a.bin", 512L, 3L),
            StorageSpaceAnalyzer.FileEntryMeta("/storage/emulated/0/Download/dup_b.bin", "dup_b.bin", 512L, 4L),
            StorageSpaceAnalyzer.FileEntryMeta("/storage/emulated/0/Download/same_size_diff.bin", "same_size_diff.bin", 512L, 5L),
            StorageSpaceAnalyzer.FileEntryMeta("/storage/emulated/0/Download/empty.bin", "empty.bin", 0L, 6L)
        )

        val hashedNames = mutableListOf<String>()
        val (groups, hashedCount) = StorageSpaceAnalyzer.findSizeFirstDuplicates(files, AtomicBoolean(false)) { entry ->
            hashedNames.add(entry.name)
            when (entry.name) {
                "dup_a.bin", "dup_b.bin" -> "aaaa1111"
                "same_size_diff.bin" -> "bbbb2222"
                else -> "cccc3333"
            }
        }

        // Only the 3 files sharing size 512 should be hashed; 0 hashes for unique1, unique2, empty.
        assertEquals(3, hashedCount)
        assertFalse(hashedNames.contains("unique1.bin"))
        assertFalse(hashedNames.contains("unique2.bin"))
        assertFalse(hashedNames.contains("empty.bin"))
        assertEquals(1, groups.size)
        assertEquals(512L, groups[0].sizeBytes)
        assertEquals("aaaa1111", groups[0].sha256Hex)
        assertEquals(2, groups[0].paths.size)
    }

    @Test
    fun storageSpaceAnalyzer_emptyFolderCleanupSkipsProtectedRoots() {
        val allDirs = setOf(
            "/",
            "/system",
            "/storage/emulated/0",
            "/sdcard/Android/data",
            "/storage/self/primary/Android/obb",
            "/storage/emulated/0/Download/empty_sub",
            "/storage/emulated/0/Download/non_empty"
        )
        val nonEmpty = setOf("/storage/emulated/0/Download/non_empty")
        val deletable = StorageSpaceAnalyzer.findEmptyFolders(allDirs, nonEmpty)
        assertEquals(listOf("/storage/emulated/0/Download/empty_sub"), deletable)
    }

    @Test
    fun digestHelpers_matchStandardSha256AndMd5Vectors() {
        val payload = "abc".toByteArray(Charsets.UTF_8)
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            StorageSpaceAnalyzer.computeDigestHex(ByteArrayInputStream(payload), "SHA-256")
        )
        assertEquals(
            "900150983cd24fb0d6963f7d28e17f72",
            StorageSpaceAnalyzer.computeBytesDigestHex(payload, "MD5")
        )
    }

    @Test
    fun winZipAes256_usesLittleEndianCounterStartingAt1_andRejectsWrongPasswordOrTamper() {
        val key = ByteArray(32) { i -> (i + 1).toByte() }
        val input = ByteArray(40) { i -> (i * 7).toByte() }
        val ctrOut = PureArchiveEngine.winZipAesCtrTransform(key, input)

        // Verify manually against AES/ECB/NoPadding with strictly little-endian counters [1,0..0], [2,0..0], [3,0..0]
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        val expected = ByteArray(input.size)
        for (blockIdx in 0..2) {
            val counterBlock = ByteArray(16)
            counterBlock[0] = (blockIdx + 1).toByte() // LITTLE-ENDIAN byte 0 (NOT byte 15!)
            val ks = ecb.doFinal(counterBlock)
            val start = blockIdx * 16
            val len = minOf(16, input.size - start)
            for (i in 0 until len) {
                expected[start + i] = ((input[start + i].toInt() and 0xFF) xor (ks[i].toInt() and 0xFF)).toByte()
            }
        }
        assertArrayEquals(expected, ctrOut)

        // AE-2 payload round-trip + wrong password + 1-byte tampered ciphertext/HMAC
        val plain = "Ferrite Wave 1B WinZip AES-256 payload! ".repeat(8).toByteArray(Charsets.UTF_8)
        val (ae2Payload, ae2Meta) = PureArchiveEngine.encryptWinZipAes256Payload(plain, "s3cr3t!", useDeflate = true, vendorVersion = PureArchiveEngine.WINZIP_AES_AE2)
        assertArrayEquals(plain, PureArchiveEngine.decryptWinZipAesPayload(ae2Payload, ae2Meta, "s3cr3t!", 0L))

        val wrongPwFailed = runCatching {
            PureArchiveEngine.decryptWinZipAesPayload(ae2Payload, ae2Meta, "wrong-pw", 0L)
        }.isFailure
        assertTrue(wrongPwFailed)

        val tampered = ae2Payload.copyOf()
        tampered[20] = (tampered[20].toInt() xor 0x01).toByte()
        val tamperFailed = runCatching {
            PureArchiveEngine.decryptWinZipAesPayload(tampered, ae2Meta, "s3cr3t!", 0L)
        }.isFailure
        assertTrue(tamperFailed)

        // AE-1 must verify real CRC-32 and reject mismatched CRC-32
        val realCrc = CRC32().apply { update(plain) }.value and 0xFFFFFFFFL
        val (ae1Payload, ae1Meta) = PureArchiveEngine.encryptWinZipAes256Payload(plain, "ae1-pass", useDeflate = true, vendorVersion = PureArchiveEngine.WINZIP_AES_AE1)
        assertArrayEquals(plain, PureArchiveEngine.decryptWinZipAesPayload(ae1Payload, ae1Meta, "ae1-pass", realCrc))
        val badCrcFailed = runCatching {
            PureArchiveEngine.decryptWinZipAesPayload(ae1Payload, ae1Meta, "ae1-pass", realCrc xor 0xFFFFFFFFL)
        }.isFailure
        assertTrue(badCrcFailed)

        // End-to-end encrypted ZIP file extraction deletes partial output on tampered ciphertext
        val tmpDir = kotlin.io.path.createTempDirectory("ferrite_aes_test").toFile()
        try {
            val zipFile = File(tmpDir, "secret.zip")
            val sources = listOf(
                PureArchiveEngine.ArchiveSourceItem("note.txt", false, plain.size.toLong(), 1_700_000_000_000L) {
                    ByteArrayInputStream(plain)
                }
            )
            val createRes = FileOutputStream(zipFile).use { fos ->
                PureArchiveEngine.createZipEnhanced(sources, fos, password = "zip-password", useParallel = false)
            }
            assertTrue(createRes.success)

            val outGood = File(tmpDir, "out_good")
            val okRes = PureArchiveEngine.FileSeekableSource(zipFile).use { src ->
                PureArchiveEngine.extractZipSeekable(src, outGood, null, password = "zip-password")
            }
            assertTrue(okRes.success)
            assertArrayEquals(plain, File(outGood, "note.txt").readBytes())

            // Tamper one byte in encrypted payload and verify failure + no lingering extracted file
            val bytes = zipFile.readBytes()
            val entry = PureArchiveEngine.ByteArraySeekableSource(bytes).use { PureArchiveEngine.parseZipCentralDirectory(it).first() }
            val payloadOff = PureArchiveEngine.ByteArraySeekableSource(bytes).use { PureArchiveEngine.locateZipPayloadOffset(it, entry) }
            bytes[(payloadOff + 20).toInt()] = (bytes[(payloadOff + 20).toInt()].toInt() xor 0x55).toByte()
            val tamperedZip = File(tmpDir, "tampered.zip").apply { writeBytes(bytes) }
            val outBad = File(tmpDir, "out_bad")
            val badRes = PureArchiveEngine.FileSeekableSource(tamperedZip).use { src ->
                PureArchiveEngine.extractZipSeekable(src, outBad, null, password = "zip-password")
            }
            assertFalse(badRes.success)
            assertEquals(PureArchiveEngine.ErrorCode.ENCRYPTED_ZIP, badRes.errorCode)
            assertFalse(File(outBad, "note.txt").exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun legacyZipCrypto_roundTripsCrcAndDataDescriptorChecks_andRejectsWrongPassword() {
        val plain = "Legacy PKWARE ZipCrypto verification payload 1234567890".toByteArray(Charsets.UTF_8)
        val crc = CRC32().apply { update(plain) }.value and 0xFFFFFFFFL
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true).apply {
            setInput(plain); finish()
        }
        val compOut = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) compOut.write(buf, 0, n)
        }
        deflater.end()
        val compBytes = compOut.toByteArray()
        val dosTime = 0x54AB

        // Standard header check byte (CRC high byte)
        val encStd = PureArchiveEngine.encryptZipCryptoPayload(compBytes, "legacy123", crc, dosTime, useDataDescriptorCheck = false)
        val decStd = PureArchiveEngine.decryptZipCryptoPayload(encStd, "legacy123", PureArchiveEngine.ZIP_METHOD_DEFLATE, 0, dosTime, crc)
        assertArrayEquals(plain, decStd)

        // GPB bit 3 check byte (DOS modTime high byte)
        val encDd = PureArchiveEngine.encryptZipCryptoPayload(compBytes, "legacy123", crc, dosTime, useDataDescriptorCheck = true)
        val decDd = PureArchiveEngine.decryptZipCryptoPayload(
            encDd, "legacy123", PureArchiveEngine.ZIP_METHOD_DEFLATE, PureArchiveEngine.ZIP_FLAG_DATA_DESCRIPTOR, dosTime, crc
        )
        assertArrayEquals(plain, decDd)

        // Wrong password rejected
        assertTrue(runCatching {
            PureArchiveEngine.decryptZipCryptoPayload(encStd, "bad-pass", PureArchiveEngine.ZIP_METHOD_DEFLATE, 0, dosTime, crc)
        }.isFailure)
    }

    @Test
    fun inPlaceZipEdit_preservesUntouchedPlainAndAes256RawBytesAndCrcs() {
        val tmpDir = kotlin.io.path.createTempDirectory("ferrite_zipedit_test").toFile()
        try {
            val plainKeep = "Keep this plain entry untouched! ".repeat(10).toByteArray(Charsets.UTF_8)
            val plainRename = "Rename me cleanly without recompressing! ".repeat(5).toByteArray(Charsets.UTF_8)
            val plainDelete = "Delete me!".toByteArray(Charsets.UTF_8)
            val secretKeep = "Keep this AES-256 entry byte-identical!".repeat(6).toByteArray(Charsets.UTF_8)
            val addedBytes = "Newly added entry content".toByteArray(Charsets.UTF_8)

            // Build initial mixed ZIP: plain entries + one WinZip AES-256 entry
            val mixedZip = File(tmpDir, "mixed.zip")
            val encBuf = ByteArrayOutputStream()
            val encRes = PureArchiveEngine.createZipEnhanced(
                listOf(PureArchiveEngine.ArchiveSourceItem("secret.bin", false, secretKeep.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(secretKeep) }),
                encBuf,
                password = "keep-pw",
                useParallel = false
            )
            assertTrue(encRes.success)
            val encZipFile = File(tmpDir, "enc.zip").apply { writeBytes(encBuf.toByteArray()) }

            // Combine into mixed.zip using editZipFileAtomic so we have plain + AES-256 together
            val initialRes = PureArchiveEngine.editZipFileAtomic(
                encZipFile,
                PureArchiveEngine.ZipEditPlan(
                    additions = listOf(
                        PureArchiveEngine.ArchiveSourceItem("keep.txt", false, plainKeep.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(plainKeep) },
                        PureArchiveEngine.ArchiveSourceItem("old.txt", false, plainRename.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(plainRename) },
                        PureArchiveEngine.ArchiveSourceItem("drop.txt", false, plainDelete.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(plainDelete) }
                    )
                )
            )
            assertTrue(initialRes.success)
            encZipFile.copyTo(mixedZip, overwrite = true)

            // Snapshot exact raw payload bytes + CRCs before in-place edit
            fun snapshotEntry(file: File, name: String): Pair<PureArchiveEngine.RawZipCdEntry, ByteArray> {
                return PureArchiveEngine.FileSeekableSource(file).use { src ->
                    val entry = PureArchiveEngine.parseZipCentralDirectory(src).first { it.name == name }
                    val off = PureArchiveEngine.locateZipPayloadOffset(src, entry)
                    val raw = ByteArray(entry.compressedSize.toInt())
                    src.readAt(off, raw, 0, raw.size)
                    entry to raw
                }
            }
            val (keepBefore, keepRawBefore) = snapshotEntry(mixedZip, "keep.txt")
            val (secretBefore, secretRawBefore) = snapshotEntry(mixedZip, "secret.bin")

            val editRes = PureArchiveEngine.editZipFileAtomic(
                mixedZip,
                PureArchiveEngine.ZipEditPlan(
                    additions = listOf(
                        PureArchiveEngine.ArchiveSourceItem("added.txt", false, addedBytes.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(addedBytes) }
                    ),
                    deletions = setOf("drop.txt"),
                    renames = mapOf("old.txt" to "sub/renamed.txt")
                )
            )
            assertTrue(editRes.success)
            assertFalse(File(tmpDir, "mixed.zip.ferrite_tmp").exists())

            val (keepAfter, keepRawAfter) = snapshotEntry(mixedZip, "keep.txt")
            val (secretAfter, secretRawAfter) = snapshotEntry(mixedZip, "secret.bin")
            assertEquals(keepBefore.crc32, keepAfter.crc32)
            assertArrayEquals(keepRawBefore, keepRawAfter)
            assertArrayEquals(secretRawBefore, secretRawAfter)

            val outDir = File(tmpDir, "extracted")
            val extractRes = PureArchiveEngine.FileSeekableSource(mixedZip).use { src ->
                PureArchiveEngine.extractZipSeekable(src, outDir, null, password = "keep-pw")
            }
            assertTrue(extractRes.success)
            assertArrayEquals(plainKeep, File(outDir, "keep.txt").readBytes())
            assertArrayEquals(plainRename, File(outDir, "sub/renamed.txt").readBytes())
            assertArrayEquals(secretKeep, File(outDir, "secret.bin").readBytes())
            assertArrayEquals(addedBytes, File(outDir, "added.txt").readBytes())
            assertFalse(File(outDir, "drop.txt").exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun multiPartSplitZip_discoversPartsReadsCdVirtuallyAndExtractsIntact() {
        val tmpDir = kotlin.io.path.createTempDirectory("ferrite_split_test").toFile()
        try {
            val payloadA = "Part-spanning ZIP volume alpha! ".repeat(20).toByteArray(Charsets.UTF_8)
            val payloadB = "Part-spanning ZIP volume beta! ".repeat(20).toByteArray(Charsets.UTF_8)
            val fullZip = File(tmpDir, "bundle.zip")
            val createRes = FileOutputStream(fullZip).use { fos ->
                PureArchiveEngine.createZipEnhanced(
                    listOf(
                        PureArchiveEngine.ArchiveSourceItem("alpha.txt", false, payloadA.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(payloadA) },
                        PureArchiveEngine.ArchiveSourceItem("dir/beta.txt", false, payloadB.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(payloadB) }
                    ),
                    fos,
                    useParallel = true
                )
            }
            assertTrue(createRes.success)
            val allBytes = fullZip.readBytes()
            val mid = allBytes.size / 2
            val part1 = File(tmpDir, "bundle.zip.001").apply { writeBytes(allBytes.copyOfRange(0, mid)) }
            val part2 = File(tmpDir, "bundle.zip.002").apply { writeBytes(allBytes.copyOfRange(mid, allBytes.size)) }
            assertTrue(PureArchiveEngine.isSplitFirstPartName(part1.name))
            assertEquals(listOf(part1, part2), PureArchiveEngine.discoverSplitParts(part1))

            val (seekable, parts) = PureArchiveEngine.openSeekableArchive(part1)
            assertEquals(2, parts.size)
            val outDir = File(tmpDir, "split_out")
            seekable.use { src ->
                val list = PureArchiveEngine.listZipEntriesSeekable(src)
                assertEquals(2, list.entries.size)
                val ext = PureArchiveEngine.extractZipSeekable(src, outDir, null)
                assertTrue(ext.success)
            }
            assertArrayEquals(payloadA, File(outDir, "alpha.txt").readBytes())
            assertArrayEquals(payloadB, File(outDir, "dir/beta.txt").readBytes())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun parallelZipCompression_handlesMixedFilesAndCleansStageDir() {
        val tmpDir = kotlin.io.path.createTempDirectory("ferrite_parallel_test").toFile()
        val stageDir = File(tmpDir, "stage").apply { mkdirs() }
        try {
            val small1 = "Small file one ".repeat(50).toByteArray(Charsets.UTF_8)
            val small2 = "Small file two ".repeat(80).toByteArray(Charsets.UTF_8)
            val unknownSize = "Streamed entry with unknown size ".repeat(100).toByteArray(Charsets.UTF_8)
            val outZip = File(tmpDir, "parallel.zip")
            val res = FileOutputStream(outZip).use { fos ->
                PureArchiveEngine.createZipEnhanced(
                    listOf(
                        PureArchiveEngine.ArchiveSourceItem("s1.txt", false, small1.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(small1) },
                        PureArchiveEngine.ArchiveSourceItem("s2.txt", false, small2.size.toLong(), 1_700_000_000_000L) { ByteArrayInputStream(small2) },
                        PureArchiveEngine.ArchiveSourceItem("stream.txt", false, -1L, 1_700_000_000_000L) { ByteArrayInputStream(unknownSize) }
                    ),
                    fos,
                    useParallel = true,
                    stageDir = stageDir
                )
            }
            assertTrue(res.success)
            assertEquals(3, res.entryCount)
            assertTrue(stageDir.listFiles().isNullOrEmpty())

            val outDir = File(tmpDir, "par_out")
            val ext = PureArchiveEngine.FileSeekableSource(outZip).use { src ->
                PureArchiveEngine.extractZipSeekable(src, outDir, null)
            }
            assertTrue(ext.success)
            assertArrayEquals(small1, File(outDir, "s1.txt").readBytes())
            assertArrayEquals(small2, File(outDir, "s2.txt").readBytes())
            assertArrayEquals(unknownSize, File(outDir, "stream.txt").readBytes())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun archiveMagicBytes_detectsLz4ZstAndCabHonestly() {
        val lz4 = byteArrayOf(0x04, 0x22, 0x4D, 0x18, 0x00, 0x00, 0x00, 0x00)
        val zst = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x00, 0x00)
        val cab = byteArrayOf(0x4D, 0x53, 0x43, 0x46, 0x00, 0x00)
        assertEquals(PureArchiveEngine.ArchiveFormat.LZ4, PureArchiveEngine.detectFormat(lz4, "data.bin"))
        assertEquals(PureArchiveEngine.ArchiveFormat.ZST, PureArchiveEngine.detectFormat(zst, "data.bin"))
        assertEquals(PureArchiveEngine.ArchiveFormat.CAB, PureArchiveEngine.detectFormat(cab, "data.bin"))
    }

    @Test
    fun formatRootDisplayLabel_standardizesInternalStorageAndPreservesSubfolders() {
        assertEquals("Internal Storage", ZArchiverController.formatRootDisplayLabel("/storage/emulated/0"))
        assertEquals("Internal Storage", ZArchiverController.formatRootDisplayLabel("/storage/emulated/0/"))
        assertEquals("Internal Storage", ZArchiverController.formatRootDisplayLabel("0"))
        assertEquals("/", ZArchiverController.formatRootDisplayLabel("/"))
        assertEquals("/", ZArchiverController.formatRootDisplayLabel(""))
        assertEquals("Download", ZArchiverController.formatRootDisplayLabel("/storage/emulated/0/Download"))
        assertEquals("files", ZArchiverController.formatRootDisplayLabel("/storage/emulated/0/Android/data/com.example/files/"))
        assertEquals("Storage", ZArchiverController.formatParentBreadcrumb("/storage/emulated/0"))
        assertEquals("Internal Storage", ZArchiverController.formatParentBreadcrumb("/storage/emulated/0/Download"))
        assertEquals("Internal Storage/Download", ZArchiverController.formatParentBreadcrumb("/storage/emulated/0/Download/Docs"))
        assertEquals("ROOT", ZArchiverController.formatParentBreadcrumb("/"))
    }

    @Test
    fun canWriteCurrentDir_enforcesPermissionsReadOnly0711AndSafRules() {
        // Missing both All Files Access and ADB
        assertFalse(
            ZArchiverController.canWriteCurrentDir(
                path = "/storage/emulated/0/Download",
                hasAllFilesAccess = false,
                adbConnected = false,
                isRootReadOnly = false,
                isRestricted0711 = false,
                isSafWritable = false
            )
        )
        // ROOT_READ_ONLY paths always false even with full permissions + ADB
        listOf("/", "/system", "/system/app", "/vendor", "/etc", "/proc/self").forEach { roPath ->
            assertFalse(
                "Expected RO path $roPath to be non-writable",
                ZArchiverController.canWriteCurrentDir(
                    path = roPath,
                    hasAllFilesAccess = true,
                    adbConnected = true,
                    isRootReadOnly = false,
                    isRestricted0711 = false,
                    isSafWritable = false
                )
            )
        }
        // 0711 traverse-only parents always false
        listOf("/storage/emulated", "/data").forEach { p ->
            assertFalse(
                "Expected 0711 parent $p to be non-writable",
                ZArchiverController.canWriteCurrentDir(
                    path = p,
                    hasAllFilesAccess = true,
                    adbConnected = true,
                    isRootReadOnly = false,
                    isRestricted0711 = false,
                    isSafWritable = false
                )
            )
        }
        // Explicit isRootReadOnly / isRestricted0711 flags
        assertFalse(
            ZArchiverController.canWriteCurrentDir(
                path = "/storage/emulated/0/Download",
                hasAllFilesAccess = true,
                adbConnected = true,
                isRootReadOnly = true,
                isRestricted0711 = false,
                isSafWritable = false
            )
        )
        assertFalse(
            ZArchiverController.canWriteCurrentDir(
                path = "/storage/emulated/0/Download",
                hasAllFilesAccess = true,
                adbConnected = true,
                isRootReadOnly = false,
                isRestricted0711 = true,
                isSafWritable = false
            )
        )
        // SAF read-only vs writable
        assertFalse(
            ZArchiverController.canWriteCurrentDir(
                path = "content://com.android.externalstorage.documents/tree/primary%3ADownload",
                hasAllFilesAccess = true,
                adbConnected = true,
                isRootReadOnly = false,
                isRestricted0711 = false,
                isSafWritable = false
            )
        )
        assertTrue(
            ZArchiverController.canWriteCurrentDir(
                path = "content://com.android.externalstorage.documents/tree/primary%3ADownload",
                hasAllFilesAccess = false,
                adbConnected = false,
                isRootReadOnly = false,
                isRestricted0711 = false,
                isSafWritable = true
            )
        )
        // Writable Internal Storage with All Files Access
        assertTrue(
            ZArchiverController.canWriteCurrentDir(
                path = "/storage/emulated/0/Download",
                hasAllFilesAccess = true,
                adbConnected = false,
                isRootReadOnly = false,
                isRestricted0711 = false,
                isSafWritable = false
            )
        )
        // Android/data requires ADB UID 2000
        assertFalse(
            ZArchiverController.canWriteCurrentDir(
                path = "/storage/emulated/0/Android/data/com.example/files",
                hasAllFilesAccess = true,
                adbConnected = false,
                isRootReadOnly = false,
                isRestricted0711 = false,
                isSafWritable = false
            )
        )
        assertTrue(
            ZArchiverController.canWriteCurrentDir(
                path = "/storage/emulated/0/Android/data/com.example/files",
                hasAllFilesAccess = false,
                adbConnected = true,
                isRootReadOnly = false,
                isRestricted0711 = false,
                isSafWritable = false
            )
        )
    }

    @Test
    fun ferriteAppIconCache_lruEvictionHitPromotionAndTrimMemory() {
        val lru = ByteBudgetLruCache<String, Int>(maxBytes = 100) { it }
        assertNull(lru.get("missing"))
        assertEquals(1L, lru.missCount())

        lru.put("a", 40)
        lru.put("b", 40)
        assertEquals(80, lru.sizeBytes())
        assertEquals(2, lru.entryCount())

        // Promote "a" to MRU so "b" becomes LRU and is evicted first.
        assertEquals(40, lru.get("a"))
        assertEquals(1L, lru.hitCount())
        lru.put("c", 40)
        assertEquals(80, lru.sizeBytes())
        assertNull(lru.get("b"))
        assertEquals(40, lru.get("a"))
        assertEquals(40, lru.get("c"))
        assertTrue(lru.evictionCount() >= 1L)

        // Oversized entry (> maxBytes) is not cached and does not blow up existing budget.
        lru.put("huge", 250)
        assertNull(lru.get("huge"))
        assertEquals(80, lru.sizeBytes())

        // Trim budget math for ComponentCallbacks2 levels.
        assertEquals(0, FerriteAppIconCache.resolveTrimTargetBytes(level = 20, maxBytes = 4096)) // UI_HIDDEN
        assertEquals(0, FerriteAppIconCache.resolveTrimTargetBytes(level = 15, maxBytes = 4096)) // RUNNING_CRITICAL
        assertEquals(1024, FerriteAppIconCache.resolveTrimTargetBytes(level = 10, maxBytes = 4096)) // RUNNING_LOW
        assertEquals(4096, FerriteAppIconCache.resolveTrimTargetBytes(level = 5, maxBytes = 4096)) // RUNNING_MODERATE

        lru.trimToEmpty()
        assertEquals(0, lru.sizeBytes())
        assertEquals(0, lru.entryCount())
    }

    @Test
    fun pruneStagingDirs_coldStartVsTrimMemoryStalenessAndActiveTempGuard() {
        val cacheRoot = java.nio.file.Files.createTempDirectory("ferrite_stage_test").toFile()
        try {
            val adbStage = File(cacheRoot, "zarchive_adb_stage").apply { mkdirs() }
            val parStage = File(cacheRoot, "zarchive_parallel_stage").apply { mkdirs() }
            val nowMs = 1_700_000_000_000L
            val staleTs = nowMs - (ZArchiverController.STAGING_MAX_AGE_MS + 60_000L)
            val freshTs = nowMs - 60_000L

            val staleAdb = File(adbStage, "old.zip").apply { writeText("old"); setLastModified(staleTs) }
            val freshAdb = File(adbStage, "recent.zip").apply { writeText("new"); setLastModified(freshTs) }
            val activePar = File(parStage, "active.zip.ferrite_tmp").apply { writeText("busy"); setLastModified(staleTs) }
            val staleRootTmp = File(cacheRoot, "orphan.ferrite_tmp").apply { writeText("tmp"); setLastModified(staleTs) }
            val freshRootTmp = File(cacheRoot, "inflight.ferrite_tmp").apply { writeText("tmp"); setLastModified(freshTs) }
            val unrelatedFile = File(cacheRoot, "keep.dat").apply { writeText("keep"); setLastModified(staleTs) }

            val activePaths = setOf(activePar.canonicalPath)

            // onTrimMemory (forceAll = false): deletes stale non-active files, keeps <15m and active temp.
            val trimDeleted = ZArchiverController.pruneStagingDirs(
                cacheDir = cacheRoot,
                forceAll = false,
                nowMs = nowMs,
                activePaths = activePaths
            )
            assertEquals(2, trimDeleted)
            assertFalse(staleAdb.exists())
            assertFalse(staleRootTmp.exists())
            assertTrue(freshAdb.exists())
            assertTrue(freshRootTmp.exists())
            assertTrue(activePar.exists())
            assertTrue(unrelatedFile.exists())

            // Cold start (forceAll = true): wipes remaining non-active staged & .ferrite_tmp files, keeps active & unrelated.
            val coldDeleted = ZArchiverController.pruneStagingDirs(
                cacheDir = cacheRoot,
                forceAll = true,
                nowMs = nowMs,
                activePaths = activePaths
            )
            assertEquals(2, coldDeleted)
            assertFalse(freshAdb.exists())
            assertFalse(freshRootTmp.exists())
            assertTrue(activePar.exists())
            assertTrue(unrelatedFile.exists())
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun filesSettingsConfig_clampsZipLevelCharsetThreads_andRejectsTraversalPaths() {
        assertEquals(6, FilesSettingsConfig.normalizeZipLevel(4))
        assertEquals(0, FilesSettingsConfig.normalizeZipLevel(-5))
        assertEquals(9, FilesSettingsConfig.normalizeZipLevel(99))
        assertEquals("UTF-8", FilesSettingsConfig.normalizeCharset("invalid-charset"))
        assertEquals("CP437", FilesSettingsConfig.normalizeCharset("cp437"))
        assertNull(FilesSettingsConfig.sanitizeFolderPath("/storage/../etc"))
        assertNull(FilesSettingsConfig.sanitizeFolderPath("relative/path"))
        assertEquals("/storage/emulated/0/Archives", FilesSettingsConfig.sanitizeFolderPath("/storage//emulated/0/Archives/"))

        val migrated = FilesSettingsConfig.fromMap(
            map = mapOf(
                "homeFolder" to "/storage/../secret",
                "zipCompressionLevel" to "9",
                "zipCharset" to "Windows-1252",
                "parallelismThreads" to "16"
            ),
            legacyViewMode = "GRID",
            legacySortField = "SIZE",
            legacySortAsc = false,
            legacyShowHidden = true,
            availableCores = 3
        )
        assertEquals(FilesSettingsConfig.DEFAULT_HOME_FOLDER, migrated.homeFolder)
        assertEquals(FilesSettingsConfig.ListModeOption.GRID, migrated.listMode)
        assertEquals(FilesSettingsConfig.SortOption.SIZE, migrated.sortBy)
        assertFalse(migrated.sortAscending)
        assertTrue(migrated.showHiddenFiles)
        assertEquals(9, migrated.zipCompressionLevel)
        assertEquals("Windows-1252", migrated.zipCharset)
        assertEquals(3, migrated.parallelismThreads)
        assertFalse(migrated.thumbPdf) // Opt-in default Off

        val roundTrip = FilesSettingsConfig.fromMap(migrated.toMap(), availableCores = 4)
        assertEquals(migrated.zipCompressionLevel, roundTrip.zipCompressionLevel)
        assertEquals(migrated.zipCharset, roundTrip.zipCharset)
        assertEquals(migrated.listMode, roundTrip.listMode)
    }
}
