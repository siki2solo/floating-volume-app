package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderSearchIndexTest {

    private val samplePresets = listOf("gaming" to "Gaming Mode", "bedtime" to "Bedtime Calm")

    @Test
    fun searchRanking_prefersExactThenPrefixThenAcronymThenFuzzy() {
        val entries = HeaderSearchIndex.buildDefaultEntries(samplePresets)

        val exactHits = HeaderSearchIndex.filterAndRank(entries, "Extra Dim")
        assertEquals("set_extradim", exactHits.first().entry.id)

        val prefixHits = HeaderSearchIndex.filterAndRank(entries, "Sleep")
        assertEquals("set_sleep", prefixHits.first().entry.id)

        val acronymHits = HeaderSearchIndex.filterAndRank(entries, "ed")
        assertTrue(acronymHits.any { it.entry.id == "set_extradim" })

        val fuzzyHits = HeaderSearchIndex.filterAndRank(entries, "blutooth")
        assertTrue(fuzzyHits.any { it.entry.id == "set_bt" })

        val fuzzyEq = HeaderSearchIndex.filterAndRank(entries, "equalizr")
        assertTrue(fuzzyEq.any { it.entry.id == "set_eq" })
    }

    @Test
    fun damerauLevenshteinBounded_handlesTranspositionAndBounds() {
        assertEquals(0, HeaderSearchIndex.damerauLevenshteinBounded("sleep", "sleep", 2))
        assertEquals(1, HeaderSearchIndex.damerauLevenshteinBounded("slepe", "sleep", 2))
        assertEquals(1, HeaderSearchIndex.damerauLevenshteinBounded("slep", "sleep", 2))
        assertTrue(HeaderSearchIndex.damerauLevenshteinBounded("abcdef", "zyxwvu", 2) > 2)
    }

    @Test
    fun coreFlavor_excludesAiCategoryAndEntries() {
        val entries = HeaderSearchIndex.buildDefaultEntries(samplePresets)
        val cats = HeaderSearchIndex.availableCategories(isFullEdition = false, isDuress = false)
        assertFalse(cats.contains(HeaderSearchIndex.CAT_AI))

        val hits = HeaderSearchIndex.filterAndRank(entries, "model", isFullEdition = false, isDuress = false)
        assertTrue(hits.none { it.entry.category == HeaderSearchIndex.CAT_AI })
    }

    @Test
    fun duressMode_stripsSensitiveCategoriesEntriesAndHistory() {
        val entries = HeaderSearchIndex.buildDefaultEntries(samplePresets)
        val cats = HeaderSearchIndex.availableCategories(isFullEdition = true, isDuress = true)
        assertFalse(cats.contains(HeaderSearchIndex.CAT_AI))
        assertFalse(cats.contains(HeaderSearchIndex.CAT_FILES))
        assertFalse(cats.contains(HeaderSearchIndex.CAT_LIBRARY))

        val hits = HeaderSearchIndex.filterAndRank(entries, "", isFullEdition = true, isDuress = true)
        assertTrue(hits.all { it.entry.duressSafe })
        assertTrue(hits.none { it.entry.category == HeaderSearchIndex.CAT_PRESETS })
    }

    @Test
    fun historyRingBuffer_deduplicatesAndCapsAtEightItems() {
        var hist = emptyList<String>()
        for (i in 1..10) {
            hist = HeaderSearchIndex.pushHistory(hist, "query_$i")
        }
        assertEquals(8, hist.size)
        assertEquals("query_10", hist.first())
        assertEquals("query_3", hist.last())

        hist = HeaderSearchIndex.pushHistory(hist, "query_5")
        assertEquals(8, hist.size)
        assertEquals("query_5", hist.first())
        assertEquals(1, hist.count { it == "query_5" })

        val roundTrip = HeaderSearchIndex.parseHistoryJson(HeaderSearchIndex.serializeHistoryJson(hist))
        assertEquals(hist, roundTrip)
    }

    @Test
    fun defaultEntries_targetOnlyConsolidatedFiveTabs() {
        val entries = HeaderSearchIndex.buildDefaultEntries(samplePresets)
        val tabEntries = entries.filter { it.targetType == "tab" }
        assertTrue(tabEntries.isNotEmpty())
        tabEntries.forEach { e ->
            val parts = e.targetId.split(":")
            val tabIdx = parts.firstOrNull()?.toIntOrNull()
            assertTrue("Expected tab index in 0..4 for ${e.id} got ${e.targetId}", tabIdx != null && tabIdx in 0..4)
            val pill = parts.getOrNull(2)
            if (pill != null) {
                assertTrue(
                    "Unexpected Storage pill $pill for ${e.id}",
                    pill in setOf("overview", "models", "catalog", "library", "disk")
                )
            }
        }
        assertEquals("2:0:library", tabEntries.first { it.id == "lib_vault" }.targetId)
        assertEquals("2:2", tabEntries.first { it.id == "files_browser" }.targetId)
        assertEquals("2:0:disk", tabEntries.first { it.id == "files_cleaner" }.targetId)
        assertEquals("2:0:models", tabEntries.first { it.id == "ai_models" }.targetId)
    }
}
