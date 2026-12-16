package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlimeEvolutionManagerTest {

    @Test
    fun slimeEvolution_unlocksFormsByActiveTimeAndXpWithoutContext() {
        val prefs = InMemorySharedPreferences()
        val manager = SlimeEvolutionManager(null, prefs)

        assertTrue(manager.isUnlocked(SlimeEvolutionManager.SlimeForm.PLAYFUL_L1, 0L))
        assertFalse(manager.isUnlocked(SlimeEvolutionManager.SlimeForm.UTILITY_L2, 0L))
        assertFalse(manager.isUnlocked(SlimeEvolutionManager.SlimeForm.ANIME_L3, 0L))
        assertEquals(SlimeEvolutionManager.SlimeForm.PLAYFUL_L1, manager.getActiveForm())
        assertFalse(manager.setActiveForm(SlimeEvolutionManager.SlimeForm.ANIME_L3))

        // Rate-limited poke ignores repeat within 60s
        val xp1 = manager.recordInteractionXp(points = 10, rateLimitPoke = true, nowElapsedMs = 10_000L)
        assertNull(xp1)
        val ignored = manager.recordInteractionXp(points = 10, rateLimitPoke = true, nowElapsedMs = 20_000L)
        assertNull(ignored)
        assertEquals(10, manager.getXpPoints())

        // Cross 15 XP -> unlocks UTILITY_L2
        val unlockedL2 = manager.recordInteractionXp(points = 5, rateLimitPoke = false, nowElapsedMs = 25_000L)
        assertEquals(SlimeEvolutionManager.SlimeForm.UTILITY_L2, unlockedL2)
        assertTrue(manager.setActiveForm(SlimeEvolutionManager.SlimeForm.UTILITY_L2))
        assertEquals(SlimeEvolutionManager.SlimeForm.UTILITY_L2, manager.getActiveForm())

        // Active session elapsedRealtime diff contributes to active seconds
        manager.onSessionActiveStart(nowElapsedMs = 100_000L)
        manager.onSessionActiveEnd(nowElapsedMs = 400_000L) // +300s
        assertEquals(300L, manager.getActiveSeconds(nowElapsedMs = 400_000L))

        // Unlock-all allows immediate Lv.3 selection
        manager.setUnlockAllEnabled(true)
        assertTrue(manager.setActiveForm(SlimeEvolutionManager.SlimeForm.ANIME_L3))
        assertEquals(100, manager.getProgressPercent())
        // Persona prompt is suppressed during tool routing pass or FunctionGemma
        assertEquals("", manager.getChatPersonaPrompt(isToolRoutingPass = true, modelNameOrId = "gemma4"))
        assertEquals("", manager.getChatPersonaPrompt(isToolRoutingPass = false, modelNameOrId = "functiongemma-270m"))
        assertTrue(manager.getChatPersonaPrompt(isToolRoutingPass = false, modelNameOrId = "Qwen3.5-0.8B").isNotBlank())
    }
}
