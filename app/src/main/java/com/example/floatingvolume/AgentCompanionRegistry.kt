package com.example.floatingvolume

import android.content.SharedPreferences

/**
 * Unified v6.0 companion registry separating Orbs (Classic, Cyber Ring, Plasma)
 * from Personality companions (Bouncy Slime, extensible for future characters).
 *
 * Guard #4:
 * - Orbs long-press ALWAYS jumps straight to the full Agent Chat card.
 * - Personality long-press respects user preference (Agent Chat | Slime Poke).
 */
object AgentCompanionRegistry {

    enum class CompanionCategory(val id: String, val label: String) {
        ORBS("orbs", "Orbs"),
        PERSONALITY("personality", "Personality")
    }

    data class CompanionSpec(
        val skinId: String,
        val displayName: String,
        val category: CompanionCategory,
        val dockTitle: String,
        val supportsPetting: Boolean,
        val supportsEvolution: Boolean
    )

    const val KEY_AI_LONG_PRESS_MODE = "ai_agent_long_press_mode"
    const val KEY_PERSONALITY_LONG_PRESS = KEY_AI_LONG_PRESS_MODE
    const val LONG_PRESS_CHAT_CARD = "chat_card"
    const val LONG_PRESS_SLIME_POKE = "slime_poke"
    const val DEFAULT_LONG_PRESS_MODE = LONG_PRESS_CHAT_CARD

    val allSpecs: List<CompanionSpec> = listOf(
        CompanionSpec(
            skinId = LocalAiAgentController.SKIN_CLASSIC,
            displayName = "Classic",
            category = CompanionCategory.ORBS,
            dockTitle = "✦ Agent Tools",
            supportsPetting = false,
            supportsEvolution = false
        ),
        CompanionSpec(
            skinId = LocalAiAgentController.SKIN_CYBER_RING,
            displayName = "Cyber Ring",
            category = CompanionCategory.ORBS,
            dockTitle = "✦ Agent Tools",
            supportsPetting = false,
            supportsEvolution = false
        ),
        CompanionSpec(
            skinId = LocalAiAgentController.SKIN_PLASMA,
            displayName = "Plasma",
            category = CompanionCategory.ORBS,
            dockTitle = "✦ Agent Tools",
            supportsPetting = false,
            supportsEvolution = false
        ),
        CompanionSpec(
            skinId = LocalAiAgentController.SKIN_SLIME,
            displayName = "Bouncy Slime",
            category = CompanionCategory.PERSONALITY,
            dockTitle = "✦ Slime Tools",
            supportsPetting = true,
            supportsEvolution = true
        )
    )

    private val bySkinId: Map<String, CompanionSpec> = allSpecs.associateBy { it.skinId }

    fun resolve(skinId: String?): CompanionSpec {
        return bySkinId[skinId?.trim()?.lowercase()] ?: bySkinId.getValue(LocalAiAgentController.SKIN_SLIME)
    }

    fun isPersonality(skinId: String?): Boolean =
        resolve(skinId).category == CompanionCategory.PERSONALITY

    fun isOrb(skinId: String?): Boolean =
        resolve(skinId).category == CompanionCategory.ORBS

    fun skinsFor(category: CompanionCategory): List<CompanionSpec> =
        allSpecs.filter { it.category == category }

    fun defaultSkinFor(category: CompanionCategory): String =
        when (category) {
            CompanionCategory.ORBS -> LocalAiAgentController.SKIN_CYBER_RING
            CompanionCategory.PERSONALITY -> LocalAiAgentController.SKIN_SLIME
        }

    fun resolveLongPressAction(skinId: String?, prefs: SharedPreferences): String {
        if (isOrb(skinId)) {
            return LONG_PRESS_CHAT_CARD
        }
        val stored = prefs.getString(KEY_AI_LONG_PRESS_MODE, DEFAULT_LONG_PRESS_MODE) ?: DEFAULT_LONG_PRESS_MODE
        return if (stored == LONG_PRESS_SLIME_POKE) LONG_PRESS_SLIME_POKE else LONG_PRESS_CHAT_CARD
    }
}
