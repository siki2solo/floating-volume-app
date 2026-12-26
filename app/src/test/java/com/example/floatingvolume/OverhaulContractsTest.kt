package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Ferrite Overhaul contracts (Wave 0 & Wave 1).
 */
class OverhaulContractsTest {

    @Test
    fun experienceTier_gatesModulesAndPrewarmCorrectly() {
        val prefs = InMemorySharedPreferences()
        ExperienceTierManager.setTier(prefs, ExperienceTierManager.Tier.ESSENTIAL)
        assertFalse(ExperienceTierManager.isTabEnabled(prefs, 1))
        assertFalse(ExperienceTierManager.isTabEnabled(prefs, 2))
        assertTrue(ExperienceTierManager.isTabEnabled(prefs, 0))
        assertFalse(ExperienceTierManager.shouldPrewarmTab(prefs, 2))

        ExperienceTierManager.setTier(prefs, ExperienceTierManager.Tier.CREATOR)
        assertFalse(ExperienceTierManager.isTabEnabled(prefs, 1))
        assertTrue(ExperienceTierManager.isTabEnabled(prefs, 2))
        assertTrue(ExperienceTierManager.isModuleEnabled(prefs, ExperienceTierManager.KEY_TIER_MOD_SKETCH))
        assertFalse(ExperienceTierManager.isModuleEnabled(prefs, ExperienceTierManager.KEY_TIER_MOD_ADB))

        ExperienceTierManager.setTier(prefs, ExperienceTierManager.Tier.POWER)
        assertTrue(ExperienceTierManager.isTabEnabled(prefs, 1))
        assertTrue(ExperienceTierManager.isTabEnabled(prefs, 2))
        assertTrue(ExperienceTierManager.shouldPrewarmTab(prefs, 3))
    }

    @Test
    fun oemAutostartHelper_detectsMajorOemsAndIncludesFallback() {
        assertEquals(OemAutostartHelper.OemFamily.XIAOMI, OemAutostartHelper.detectFamily("Xiaomi", "Redmi"))
        assertEquals(OemAutostartHelper.OemFamily.OPPO_ONEPLUS, OemAutostartHelper.detectFamily("OnePlus", "OnePlus"))
        assertEquals(OemAutostartHelper.OemFamily.VIVO, OemAutostartHelper.detectFamily("vivo", "iQOO"))
        assertEquals(OemAutostartHelper.OemFamily.SAMSUNG, OemAutostartHelper.detectFamily("samsung", "samsung"))
        assertEquals(OemAutostartHelper.OemFamily.TRANSSION, OemAutostartHelper.detectFamily("TECNO", "TECNO"))
        assertEquals(OemAutostartHelper.OemFamily.STOCK, OemAutostartHelper.detectFamily("Google", "Pixel"))
    }

    @Test
    fun processHealthReporter_formatsKillReasonsCleanly() {
        val lowMem = ProcessHealthReporter.ExitRecord(13, "Low Memory / OS Reclaim", 1000L, 0L, 0L, "")
        assertNotNull(ProcessHealthReporter.formatRecoveryBanner(lowMem))
        val normal = ProcessHealthReporter.ExitRecord(1, "Normal Exit", 1000L, 0L, 0L, "")
        assertNull(ProcessHealthReporter.formatRecoveryBanner(normal))
        assertTrue(ProcessHealthReporter.formatExitReason(6).contains("ANR"))
    }

    @Test
    fun noBackupSecretStore_roundTripsViaFallbackPrefsInJvm() {
        val prefs = InMemorySharedPreferences()
        NoBackupSecretStore.writeMcpBearerToken(prefs, "tok_abc_123")
        assertTrue(NoBackupSecretStore.hasMcpBearerToken(prefs))
        assertEquals("tok_abc_123", NoBackupSecretStore.readMcpBearerToken(prefs))
        NoBackupSecretStore.writeMcpBearerToken(prefs, "")
        assertFalse(NoBackupSecretStore.hasMcpBearerToken(prefs))
    }
}
