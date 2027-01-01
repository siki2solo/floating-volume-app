package com.example.floatingvolume

import android.content.SharedPreferences

/**
 * Progressive-disclosure Experience Tier manager (pure-Kotlin, zero android.* UI deps).
 * Controls visible navigation tabs and header shortcuts without deleting any feature code.
 */
object ExperienceTierManager {
    const val KEY_EXPERIENCE_TIER = "experience_tier"
    const val KEY_TIER_MOD_AI_CHAT = "tier_mod_ai_chat"
    const val KEY_TIER_MOD_FILES = "tier_mod_files"
    const val KEY_TIER_MOD_MODELS = "tier_mod_models"
    const val KEY_TIER_MOD_ADB = "tier_mod_adb"
    const val KEY_TIER_MOD_SKETCH = "tier_mod_sketch"
    const val KEY_TIER_MOD_GAMES = "tier_mod_games"
    const val KEY_TIER_MOD_APPLOCK = "tier_mod_applock"
    const val KEY_TIER_MOD_SCREENSHOT = "tier_mod_screenshot"
    const val KEY_TIER_MOD_SLIME = "tier_mod_slime"
    const val KEY_TIER_MOD_MCP = "tier_mod_mcp"

    enum class Tier(val id: String, val label: String) {
        ESSENTIAL("essential", "Essential"),
        CREATOR("creator", "Creator"),
        POWER("power", "Power User");

        companion object {
            fun fromId(raw: String?): Tier =
                values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: POWER
        }
    }

    /**
     * Resolves active tier. Existing v7.x users upgrading with no explicit key default to POWER
     * so nothing disappears on upgrade; fresh installs calling [initDefaultForFreshInstall] start on ESSENTIAL.
     */
    fun getTier(prefs: SharedPreferences): Tier {
        val raw = prefs.getString(KEY_EXPERIENCE_TIER, null)
        if (!raw.isNullOrBlank()) return Tier.fromId(raw)
        val hasPowerSignals = prefs.getBoolean(KEY_TIER_MOD_APPLOCK, false) ||
            prefs.getBoolean(KEY_TIER_MOD_AI_CHAT, false) ||
            prefs.getBoolean(KEY_TIER_MOD_ADB, false) ||
            !prefs.getString("asm_selected_model_id", null).isNullOrBlank()
        return if (hasPowerSignals) Tier.POWER else Tier.ESSENTIAL
    }

    /** Initializes new installs on ESSENTIAL without overriding an existing user or upgrade tier. */
    fun initDefaultForFreshInstall(prefs: SharedPreferences): Tier {
        val existing = prefs.getString(KEY_EXPERIENCE_TIER, null)
        if (!existing.isNullOrBlank()) return Tier.fromId(existing)
        setTier(prefs, Tier.ESSENTIAL)
        return Tier.ESSENTIAL
    }

    fun setTier(prefs: SharedPreferences, tier: Tier) {
        val editor = prefs.edit().putString(KEY_EXPERIENCE_TIER, tier.id)
        when (tier) {
            Tier.ESSENTIAL -> editor
                .putBoolean(KEY_TIER_MOD_AI_CHAT, false)
                .putBoolean(KEY_TIER_MOD_FILES, false)
                .putBoolean(KEY_TIER_MOD_MODELS, false)
                .putBoolean(KEY_TIER_MOD_ADB, false)
                .putBoolean(KEY_TIER_MOD_SKETCH, false)
                .putBoolean(KEY_TIER_MOD_GAMES, false)
                .putBoolean(KEY_TIER_MOD_APPLOCK, false)
                .putBoolean(KEY_TIER_MOD_SCREENSHOT, false)
                .putBoolean(KEY_TIER_MOD_SLIME, false)
                .putBoolean(KEY_TIER_MOD_MCP, false)
            Tier.CREATOR -> editor
                .putBoolean(KEY_TIER_MOD_AI_CHAT, false)
                .putBoolean(KEY_TIER_MOD_FILES, true)
                .putBoolean(KEY_TIER_MOD_MODELS, false)
                .putBoolean(KEY_TIER_MOD_ADB, false)
                .putBoolean(KEY_TIER_MOD_SKETCH, true)
                .putBoolean(KEY_TIER_MOD_GAMES, false)
                .putBoolean(KEY_TIER_MOD_APPLOCK, false)
                .putBoolean(KEY_TIER_MOD_SCREENSHOT, true)
                .putBoolean(KEY_TIER_MOD_SLIME, false)
                .putBoolean(KEY_TIER_MOD_MCP, false)
            Tier.POWER -> editor
                .putBoolean(KEY_TIER_MOD_AI_CHAT, true)
                .putBoolean(KEY_TIER_MOD_FILES, true)
                .putBoolean(KEY_TIER_MOD_MODELS, true)
                .putBoolean(KEY_TIER_MOD_ADB, true)
                .putBoolean(KEY_TIER_MOD_SKETCH, true)
                .putBoolean(KEY_TIER_MOD_GAMES, true)
                .putBoolean(KEY_TIER_MOD_APPLOCK, true)
                .putBoolean(KEY_TIER_MOD_SCREENSHOT, true)
                .putBoolean(KEY_TIER_MOD_SLIME, true)
                .putBoolean(KEY_TIER_MOD_MCP, true)
        }
        editor.apply()
    }

    fun isModuleEnabled(prefs: SharedPreferences, moduleKey: String): Boolean {
        val defaultOn = when (getTier(prefs)) {
            Tier.ESSENTIAL -> false
            Tier.CREATOR -> moduleKey in setOf(KEY_TIER_MOD_FILES, KEY_TIER_MOD_SKETCH, KEY_TIER_MOD_SCREENSHOT)
            Tier.POWER -> true
        }
        return prefs.getBoolean(moduleKey, defaultOn)
    }

    /** Matches consolidated 5-tab bar: 0=Home, 1=Chat, 2=Storage, 3=Customize, 4=More. */
    fun isTabEnabled(prefs: SharedPreferences, tabIndex: Int): Boolean = when (tabIndex) {
        0, 3, 4 -> true
        1 -> isModuleEnabled(prefs, KEY_TIER_MOD_AI_CHAT)
        2 -> isModuleEnabled(prefs, KEY_TIER_MOD_FILES) || isModuleEnabled(prefs, KEY_TIER_MOD_MODELS) || isModuleEnabled(prefs, KEY_TIER_MOD_ADB)
        else -> true
    }

    fun shouldPrewarmTab(prefs: SharedPreferences, tabIndex: Int): Boolean =
        tabIndex in setOf(3, 4) && isTabEnabled(prefs, tabIndex) && getTier(prefs) == Tier.POWER
}
