package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-JVM tests (zero Robolectric) verifying CrashLogStore redaction & ring cap,
 * DuplicateFinderEngine size-first SHA-256 skipping, ArchiveInspectorSheet digests,
 * and MoreTabSearchController filtering.
 */
class StorageAndDiagnosticsTest {

    @Test
    fun crashLogStore_scrubsSecretsAndCapsEntries() {
        val scrubbed = CrashLogStore.scrubCrashTrace("Bearer sk_live_abc123 token=xyz999")
        assertFalse(scrubbed.contains("sk_live_abc123"))

        var log = ""
        for (i in 1..15) {
            log = CrashLogStore.appendEntry(log, "ENTRY_$i", maxEntries = 10)
        }
        assertFalse(log.contains("ENTRY_1\n"))
        assertTrue(log.contains("ENTRY_15"))

        val tmp = File.createTempFile("ferrite_crash_", ".log")
        try {
            tmp.writeText("")
            CrashLogStore.recordThrowableToFile(tmp, "main", IllegalStateException("boom"))
            val text = tmp.readText()
            assertTrue(text.contains("IllegalStateException"))
            assertTrue(text.contains("boom"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun duplicateFinder_neverHashesUniqueFileSizes() {
        val entries = listOf(
            DuplicateFinderEngine.FileEntry("/a.bin", "a.bin", 100L, 1000L),
            DuplicateFinderEngine.FileEntry("/b.bin", "b.bin", 100L, 1000L),
            DuplicateFinderEngine.FileEntry("/unique.bin", "unique.bin", 250L, 1000L),
            DuplicateFinderEngine.FileEntry("/old.apk", "old.apk", 5000L, 1_000L)
        )
        val report = DuplicateFinderEngine.scanEntries(
            entries = entries,
            nowMs = 60L * 86_400_000L,
            staleThresholdDays = 30
        ) { f -> if (f.name == "a.bin" || f.name == "b.bin") "same_sha" else "uniq_sha" }
        assertEquals(2, report.hashOperationsCount)
        assertEquals(1, report.duplicateGroups.size)
        assertEquals(100L, report.duplicateGroups.first().reclaimableBytes)
        assertEquals(1, report.staleApks.size)
    }

    @Test
    fun archiveInspectorAndMoreSearch_computeDigestsAndFilterKeywords() {
        val d = ArchiveInspectorSheet.computeDigestsFromBytes("abc".toByteArray(Charsets.UTF_8))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", d.sha256Hex)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", d.md5Hex)
        assertEquals(3, ArchiveInspectorSheet.computeSplitVolumeCount(250L, 100L))

        val keywords = listOf("backup encrypted export", "crash diagnostics logs", "discreet launcher alias")
        assertEquals(listOf(1), MoreTabSearchController.filterIndices(keywords, "crash log"))
        assertTrue(MoreTabSearchController.matchesQuery("discreet launcher alias", "alias"))
        assertFalse(MoreTabSearchController.matchesQuery("crash logs", "bluetooth"))
    }
}
