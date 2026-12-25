package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests (zero Robolectric) verifying PBKDF2+AES-256-GCM .ferritebak encryption,
 * wrong-passphrase rejection, selective backup section filtering, and import diffing.
 */
class EncryptedBackupCodecTest {

    @Test
    fun encryptAndDecrypt_roundTripsPayloadAndRejectsWrongPassphrase() {
        val payload = """{"activePreset":"Gaming","darkTheme":true,"volumeStep":5}"""
        val env = EncryptedBackupCodec.encryptJsonPayload(payload, "correct-horse-9")
        assertTrue(EncryptedBackupCodec.isEncryptedBackupEnvelope(env))
        assertFalse(EncryptedBackupCodec.isEncryptedBackupEnvelope(payload))
        assertEquals(payload, EncryptedBackupCodec.decryptJsonPayload(env, "correct-horse-9"))

        var failed = false
        try {
            EncryptedBackupCodec.decryptJsonPayload(env, "wrong-passphrase")
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun filterSectionsJson_keepsOnlySelectedCategoriesAndComputesDiff() {
        val cur = """{"activePreset":"Default","darkTheme":true,"slimeXp":10}"""
        val inc = """{"activePreset":"Gaming","darkTheme":true,"slimeXp":90}"""
        val filtered = EncryptedBackupCodec.filterSectionsJson(
            inc,
            setOf(EncryptedBackupCodec.BackupSection.PRESETS)
        )
        assertTrue(filtered.contains("Gaming"))
        assertFalse(filtered.contains("slimeXp"))

        val diff = EncryptedBackupCodec.computeImportDiff(cur, inc)
        assertEquals(2, diff.size)
        assertTrue(diff.any { it.key == "activePreset" && it.currentValue == "Default" && it.incomingValue == "Gaming" })
    }
}
