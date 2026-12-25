package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryStoreTest {

    @Test
    fun supportsAllFiveCategoriesDedupeRagSyncAndFiltering() {
        var json = ""
        var duress = false
        val existing = mutableSetOf("/tmp/doc.md", "/tmp/shot.png", "/tmp/vid.gif", "/tmp/tts.wav", "/tmp/ab.md")
        val store = LibraryStore(
            loadJson = { json },
            saveJson = { json = it },
            isDuressActive = { duress },
            fileExistsCheck = { existing.contains(it) }
        )

        store.registerOrUpdate(LibraryEntry("1", "/tmp/doc.md", "Notes", LibraryCategory.DOCS, "chat", "text/markdown", 200L, 100L, listOf("rag")))
        store.registerOrUpdate(LibraryEntry("2", "/tmp/shot.png", "Screen", LibraryCategory.IMAGES, "screenshot", "image/png", 5000L, 200L, listOf("ui")))
        store.registerOrUpdate(LibraryEntry("3", "/tmp/vid.gif", "Timelapse", LibraryCategory.VIDEO, "sketch", "image/gif", 9000L, 300L, durationMs = 4000L))
        store.registerOrUpdate(LibraryEntry("4", "/tmp/tts.wav", "Clip", LibraryCategory.AUDIO, "tts", "audio/wav", 4000L, 400L))
        store.registerOrUpdate(LibraryEntry("5", "/tmp/ab.md", "Compare", LibraryCategory.AI_GEN, "ai_compare", "text/markdown", 300L, 500L))

        store.registerOrUpdate(LibraryEntry("1b", "/tmp/doc.md", "Notes", LibraryCategory.DOCS, "chat", "text/markdown", 220L, 150L, listOf("pinned")))
        assertEquals(1, store.query(category = LibraryCategory.DOCS).size)
        assertTrue(store.query(category = LibraryCategory.DOCS).first().tags.containsAll(listOf("rag", "pinned")))

        assertTrue(store.syncRagStatus("/tmp/doc.md", indexed = true, chunkCount = 12))
        assertEquals(12, store.query(category = LibraryCategory.DOCS).first().ragChunkCount)

        assertTrue(store.setPrivate("/tmp/ab.md", true))
        assertEquals(4, store.query(includePrivate = false).size)
        assertEquals(1, store.query(privateOnly = true).size)

        existing.remove("/tmp/tts.wav")
        assertEquals(1, store.pruneMissingFiles())

        duress = true
        assertTrue(store.query(includePrivate = true).isEmpty())
        assertTrue(store.query(privateOnly = true).isEmpty())
        assertFalse(store.registerOrUpdate(LibraryEntry("9", "/tmp/secret.md", "Leak", LibraryCategory.DOCS, "chat", "text/plain", 1L, 1L)))
    }
}
