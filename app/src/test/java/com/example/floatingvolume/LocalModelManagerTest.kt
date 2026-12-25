package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-JVM unit tests (zero Robolectric) verifying LocalModelManager Range headers,
 * SHA-256 verification, idle auto-unload timing, and curated model preset lineup.
 */
class LocalModelManagerTest {

    @Test
    fun buildRangeRequestHeader_handlesEmptyAndPartialFiles() {
        assertNull(LocalModelManager.buildRangeRequestHeader(0L))
        assertNull(LocalModelManager.buildRangeRequestHeader(-42L))
        val hdr = LocalModelManager.buildRangeRequestHeader(1048576L)
        assertNotNull(hdr)
        assertEquals("Range", hdr?.first)
        assertEquals("bytes=1048576-", hdr?.second)
    }

    @Test
    fun verifyOptionalSha256_acceptsEmptyExpectedAndRejectsMismatch() {
        val validDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        assertTrue(LocalModelManager.verifyOptionalSha256(null, null))
        assertTrue(LocalModelManager.verifyOptionalSha256(validDigest, ""))
        assertTrue(LocalModelManager.verifyOptionalSha256(validDigest.uppercase(), validDigest))
        assertFalse(LocalModelManager.verifyOptionalSha256("deadbeef", validDigest))
        assertFalse(LocalModelManager.verifyOptionalSha256(validDigest.replace('e', 'a'), validDigest))
    }

    @Test
    fun computeFileSha256_matchesKnownEmptyVector() {
        val tmp = File.createTempFile("ferrite_empty_", ".bin")
        try {
            tmp.writeBytes(ByteArray(0))
            assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                LocalModelManager.computeFileSha256(tmp)
            )
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun shouldAutoUnload_respectsIdleThresholdAndDisabledMode() {
        assertFalse(LocalModelManager.shouldAutoUnload(1000L, 900_000L, 0))
        assertFalse(LocalModelManager.shouldAutoUnload(0L, 900_000L, 5))
        assertFalse(LocalModelManager.shouldAutoUnload(100_000L, 100_000L + 4 * 60_000L, 5))
        assertTrue(LocalModelManager.shouldAutoUnload(100_000L, 100_000L + 5 * 60_000L, 5))
    }

    @Test
    fun curatedPresets_areNonEmptyWithSafeFileNames() {
        assertTrue(LocalModelManager.CURATED_PRESETS.isNotEmpty())
        for (p in LocalModelManager.CURATED_PRESETS) {
            assertFalse(p.fileName.contains(".."))
            assertFalse(p.fileName.contains("/"))
            val urls = p.mirrorUrls + listOfNotNull(p.hfPageUrl.takeIf { it.isNotBlank() })
            assertTrue(urls.isNotEmpty())
            for (u in urls) {
                assertTrue(u.startsWith("https://"))
            }
        }
    }
}
