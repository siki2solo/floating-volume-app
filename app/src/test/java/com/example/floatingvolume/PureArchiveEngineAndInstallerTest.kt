package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure JVM unit tests (zero Robolectric) for Ferrite v6.4 Wave 2:
 * PureArchiveEngine security/round-trip + split-APK scanning + 256 KB shell output cap.
 */
class PureArchiveEngineAndInstallerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun detectFormat_magicBytesCoverAllSupportedAndExternalFormats() {
        assertEquals(PureArchiveEngine.ArchiveFormat.ZIP, PureArchiveEngine.detectFormat(byteArrayOf(0x50, 0x4B, 0x03, 0x04), "x.bin"))
        assertEquals(PureArchiveEngine.ArchiveFormat.GZIP, PureArchiveEngine.detectFormat(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00), "log.gz"))
        assertEquals(PureArchiveEngine.ArchiveFormat.TAR_GZ, PureArchiveEngine.detectFormat(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00), "bundle.tar.gz"))
        assertEquals(PureArchiveEngine.ArchiveFormat.TAR_GZ, PureArchiveEngine.detectFormat(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00), "bundle.tgz"))
        assertEquals(PureArchiveEngine.ArchiveFormat.SEVEN_Z, PureArchiveEngine.detectFormat(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C), "fake.zip"))
        assertEquals(PureArchiveEngine.ArchiveFormat.RAR4, PureArchiveEngine.detectFormat(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00), "fake.zip"))
        assertEquals(PureArchiveEngine.ArchiveFormat.RAR5, PureArchiveEngine.detectFormat(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00), "fake.zip"))
        assertEquals(PureArchiveEngine.ArchiveFormat.BZ2, PureArchiveEngine.detectFormat(byteArrayOf(0x42, 0x5A, 0x68, 0x39), "fake.tar"))
        assertEquals(PureArchiveEngine.ArchiveFormat.XZ, PureArchiveEngine.detectFormat(byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00), "fake.gz"))

        val tarBytes = buildSingleEntryTarBytes("hello.txt", "hi".toByteArray())
        assertEquals(PureArchiveEngine.ArchiveFormat.TAR, PureArchiveEngine.detectFormat(tarBytes, "archive.bin"))
        val tgzBytes = gzipBytes(tarBytes)
        assertEquals(PureArchiveEngine.ArchiveFormat.TAR_GZ, PureArchiveEngine.detectFormatFromProvider({ ByteArrayInputStream(tgzBytes) }, "mystery.bin"))
    }

    @Test
    fun roundTrip_zip_tar_tarGz_andGzip_withNestedAndLongPaths() {
        val longFolder = "nested/" + "a".repeat(60) + "/" + "b".repeat(55)
        val payloadA = "ferrite-payload-alpha-12345".toByteArray(Charsets.UTF_8)
        val payloadB = "nested-long-path-content-xyz".toByteArray(Charsets.UTF_8)
        val sources = listOf(
            PureArchiveEngine.ArchiveSourceItem("docs", isDirectory = true, sizeBytes = 0L),
            PureArchiveEngine.ArchiveSourceItem("docs/readme.txt", isDirectory = false, sizeBytes = payloadA.size.toLong()) { ByteArrayInputStream(payloadA) },
            PureArchiveEngine.ArchiveSourceItem("$longFolder/deep.txt", isDirectory = false, sizeBytes = payloadB.size.toLong()) { ByteArrayInputStream(payloadB) }
        )

        // ZIP round-trip
        val zipOut = ByteArrayOutputStream()
        assertTrue(PureArchiveEngine.createZip(sources, zipOut).success)
        val zipBytes = zipOut.toByteArray()
        assertEquals(3, PureArchiveEngine.listEntries({ ByteArrayInputStream(zipBytes) }, "test.zip").entries.size)
        assertTrue(PureArchiveEngine.testIntegrity({ ByteArrayInputStream(zipBytes) }, "test.zip").success)
        val zipDest = tempFolder.newFolder("zip_out")
        assertTrue(PureArchiveEngine.extractToDirectory({ ByteArrayInputStream(zipBytes) }, "test.zip", zipDest).success)
        assertEquals("ferrite-payload-alpha-12345", File(zipDest, "docs/readme.txt").readText())
        assertEquals("nested-long-path-content-xyz", File(zipDest, "$longFolder/deep.txt").readText())

        // TAR round-trip (verifies GNU LongLink for >100-byte paths)
        val tarOut = ByteArrayOutputStream()
        assertTrue(PureArchiveEngine.createTar(sources, tarOut).success)
        val tarBytes = tarOut.toByteArray()
        assertTrue(PureArchiveEngine.testIntegrity({ ByteArrayInputStream(tarBytes) }, "test.tar").success)
        val tarDest = tempFolder.newFolder("tar_out")
        assertTrue(PureArchiveEngine.extractToDirectory({ ByteArrayInputStream(tarBytes) }, "test.tar", tarDest).success)
        assertEquals("nested-long-path-content-xyz", File(tarDest, "$longFolder/deep.txt").readText())

        // TAR.GZ round-trip
        val tgzOut = ByteArrayOutputStream()
        assertTrue(PureArchiveEngine.createTarGz(sources, tgzOut).success)
        val tgzBytes = tgzOut.toByteArray()
        assertTrue(PureArchiveEngine.testIntegrity({ ByteArrayInputStream(tgzBytes) }, "test.tar.gz").success)
        val tgzDest = tempFolder.newFolder("tgz_out")
        assertTrue(PureArchiveEngine.extractToDirectory({ ByteArrayInputStream(tgzBytes) }, "test.tar.gz", tgzDest).success)
        assertEquals("ferrite-payload-alpha-12345", File(tgzDest, "docs/readme.txt").readText())

        // GZIP single-file round-trip
        val gzOut = ByteArrayOutputStream()
        assertTrue(PureArchiveEngine.createGzip(sources[1], gzOut).success)
        val gzBytes = gzOut.toByteArray()
        assertTrue(PureArchiveEngine.testIntegrity({ ByteArrayInputStream(gzBytes) }, "readme.txt.gz").success)
        val gzDest = tempFolder.newFolder("gz_out")
        assertTrue(PureArchiveEngine.extractToDirectory({ ByteArrayInputStream(gzBytes) }, "readme.txt.gz", gzDest).success)
        assertEquals("ferrite-payload-alpha-12345", File(gzDest, "readme.txt").readText())
    }

    @Test
    fun zipSlip_rejectsTraversalAbsoluteAndBackslashPaths() {
        val dest = tempFolder.newFolder("safe_dest")
        val badPaths = listOf("../evil.txt", "/etc/passwd", "a/../../escape.txt", "..\\win.txt", "C:/Windows/System32/cmd.exe")
        for (bad in badPaths) {
            var threw = false
            try {
                PureArchiveEngine.resolveSafeDestinationFile(dest, bad)
            } catch (_: PureArchiveEngine.ArchiveSecurityException) {
                threw = true
            }
            assertTrue("Expected ArchiveSecurityException for $bad", threw)
        }

        // End-to-end malicious ZIP extraction rejected
        val evilZip = ByteArrayOutputStream()
        ZipOutputStream(evilZip).use { zos ->
            zos.putNextEntry(ZipEntry("../escaped.txt"))
            zos.write("boom".toByteArray())
            zos.closeEntry()
        }
        val res = PureArchiveEngine.extractToDirectory({ ByteArrayInputStream(evilZip.toByteArray()) }, "evil.zip", dest)
        assertFalse(res.success)
        assertEquals(PureArchiveEngine.ErrorCode.ZIP_SLIP, res.errorCode)
        assertFalse(File(dest.parentFile, "escaped.txt").exists())
    }

    @Test
    fun tarUnsignedChecksum_andSymlinkHardlinkSkippedSafely() {
        val out = ByteArrayOutputStream()
        // Regular file with non-ASCII UTF-8 bytes (0xC3, 0xA9, etc. > 0x7F) verifies unsigned byte checksum math
        val utf8Name = "caf\u00E9_\u00FF.txt"
        out.write(buildTarHeader(utf8Name, 4L, '0'.code.toByte(), ""))
        out.write("data".toByteArray(Charsets.UTF_8))
        out.write(ByteArray(512 - 4))
        // Symlink ('2') pointing outside
        out.write(buildTarHeader("evil_sym", 0L, '2'.code.toByte(), "/etc/passwd"))
        // Hardlink ('1') pointing outside
        out.write(buildTarHeader("evil_hard", 0L, '1'.code.toByte(), "../secret"))
        // EOF two zero blocks
        out.write(ByteArray(1024))
        val tarBytes = out.toByteArray()

        val dest = tempFolder.newFolder("tar_links")
        val res = PureArchiveEngine.extractToDirectory({ ByteArrayInputStream(tarBytes) }, "links.tar", dest)
        assertTrue(res.success)
        assertEquals(2, res.skippedLinkCount)
        assertTrue(File(dest, utf8Name).exists())
        assertFalse(File(dest, "evil_sym").exists())
        assertFalse(File(dest, "evil_hard").exists())
    }

    @Test
    fun zipBomb_enforcesCumulativeByteCap() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("big.txt"))
            zos.write(ByteArray(40_000) { 'A'.code.toByte() })
            zos.closeEntry()
        }
        val dest = tempFolder.newFolder("bomb_out")
        val res = PureArchiveEngine.extractToDirectory(
            streamProvider = { ByteArrayInputStream(baos.toByteArray()) },
            fileName = "bomb.zip",
            destDir = dest,
            maxTotalBytes = 10_000L
        )
        assertFalse(res.success)
        assertEquals(PureArchiveEngine.ErrorCode.LIMIT_EXCEEDED, res.errorCode)
    }

    @Test
    fun encryptedZip_gpbBit0DetectedCleanly() {
        // Minimal valid local file header PK\x03\x04 with GPB flags = 0x0001 (encrypted)
        val fakeEncryptedHeader = ByteArray(34)
        fakeEncryptedHeader[0] = 0x50
        fakeEncryptedHeader[1] = 0x4B
        fakeEncryptedHeader[2] = 0x03
        fakeEncryptedHeader[3] = 0x04
        fakeEncryptedHeader[6] = 0x01 // bit 0 set
        fakeEncryptedHeader[7] = 0x00
        assertTrue(PureArchiveEngine.isZipLocalHeaderEncrypted(fakeEncryptedHeader))
        assertTrue(PureArchiveEngine.detectEncryptedZip({ ByteArrayInputStream(fakeEncryptedHeader) }))

        val inspect = PureArchiveEngine.listEntries({ ByteArrayInputStream(fakeEncryptedHeader) }, "locked.zip")
        assertTrue(inspect.isEncrypted)
        assertEquals(PureArchiveEngine.ENCRYPTED_ZIP_MESSAGE, inspect.unsupportedReason)

        val dest = tempFolder.newFolder("enc_out")
        val extractRes = PureArchiveEngine.extractToDirectory({ ByteArrayInputStream(fakeEncryptedHeader) }, "locked.zip", dest)
        assertFalse(extractRes.success)
        assertEquals(PureArchiveEngine.ErrorCode.ENCRYPTED_ZIP, extractRes.errorCode)
    }

    @Test
    fun splitApkArchiveDetection_countsApksAndObbWarnings() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("base.apk")); zos.write("a".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("split_arm64.apk")); zos.write("b".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("Android/obb/pkg/main.obb")); zos.write("c".toByteArray()); zos.closeEntry()
        }
        val scan = PureArchiveEngine.inspectSplitApkArchive(ByteArrayInputStream(baos.toByteArray()))
        assertEquals(2, scan.apkCount)
        assertEquals(1, scan.obbCount)
        assertTrue(PureArchiveEngine.isSplitBundleArchive("game.xapk"))
        assertTrue(PureArchiveEngine.isInstallablePackageName("app.apks"))
        assertFalse(PureArchiveEngine.isInstallablePackageName("notes.txt"))
    }

    @Test
    fun diagnosticsShell_tailBufferCapsAt256Kb() {
        assertEquals(256 * 1024, SystemToolsController.MAX_SHELL_OUTPUT_BYTES)
        val tail = SystemToolsController.TailByteBuffer(SystemToolsController.MAX_SHELL_OUTPUT_BYTES)
        val chunkA = ByteArray(200 * 1024) { 'A'.code.toByte() }
        val chunkB = ByteArray(100 * 1024) { 'B'.code.toByte() }
        tail.append(chunkA, 0, chunkA.size)
        tail.append(chunkB, 0, chunkB.size)
        assertTrue(tail.wasTruncated)
        assertEquals(300L * 1024L, tail.totalBytesSeen)
        val snap = tail.snapshotUtf8()
        assertEquals(256 * 1024, snap.length)
        assertTrue(snap.endsWith("BBBBBBBB"))
        assertTrue(snap.startsWith("AAAAAAAA"))
    }

    private fun buildSingleEntryTarBytes(name: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(buildTarHeader(name, payload.size.toLong(), '0'.code.toByte(), ""))
        out.write(payload)
        val rem = payload.size % 512
        if (rem != 0) out.write(ByteArray(512 - rem))
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun buildTarHeader(name: String, sizeBytes: Long, typeFlag: Byte, linkTarget: String): ByteArray {
        val h = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, h, 0, minOf(nameBytes.size, 100))
        "0000644".toByteArray().copyInto(h, 100)
        "0000000".toByteArray().copyInto(h, 108)
        "0000000".toByteArray().copyInto(h, 116)
        String.format(Locale.US, "%011o\u0000", sizeBytes).toByteArray().copyInto(h, 124)
        String.format(Locale.US, "%011o\u0000", 1_700_000_000L).toByteArray().copyInto(h, 136)
        for (i in 148 until 156) h[i] = 32
        h[156] = typeFlag
        if (linkTarget.isNotEmpty()) {
            val lBytes = linkTarget.toByteArray(Charsets.UTF_8)
            System.arraycopy(lBytes, 0, h, 157, minOf(lBytes.size, 100))
        }
        "ustar".toByteArray().copyInto(h, 257)
        h[263] = '0'.code.toByte(); h[264] = '0'.code.toByte()
        val sum = PureArchiveEngine.computeTarHeaderChecksum(h)
        String.format(Locale.US, "%06o\u0000 ", sum).toByteArray().copyInto(h, 148)
        return h
    }

    private fun gzipBytes(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }
}
