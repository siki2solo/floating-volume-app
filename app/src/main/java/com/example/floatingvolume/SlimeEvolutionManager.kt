package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages the 3-form Slime Evolution & Personality system:
 * - Lv.1 Playful Slime (Starter, 0 min / 0 XP)
 * - Lv.2 Crisp Utility (15 min active time OR 15 XP)
 * - Lv.3 Anime Slime (45 min active time OR 45 XP)
 *
 * Battery rules:
 * - Tracks active time using SystemClock.elapsedRealtime() diffs (zero 1s background timers).
 * - Queries sticky ACTION_BATTERY_CHANGED lazily on wake/open (zero continuous receiver).
 * - Injects compact <35-token persona ONLY for human-facing replies (stripped for tool passes).
 */
class SlimeEvolutionManager(
    private val context: Context?,
    private val prefs: SharedPreferences = FloatingVolumeService.openCanonicalPrefs(requireNotNull(context))
) {

    enum class SlimeForm(
        val id: String,
        val level: Int,
        val shortLabel: String,
        val fullTitle: String,
        val requiredMinutes: Int,
        val requiredXp: Int,
        val chatPersonaPrompt: String
    ) {
        PLAYFUL_L1(
            id = "playful_l1",
            level = 1,
            shortLabel = "Lv.1 Playful",
            fullTitle = "Playful Slime",
            requiredMinutes = 0,
            requiredXp = 0,
            chatPersonaPrompt = "Persona: Playful bouncy slime buddy. Friendly, concise, helpful with light jelly warmth; keep facts and code exact."
        ),
        UTILITY_L2(
            id = "utility_l2",
            level = 2,
            shortLabel = "Lv.2 Utility",
            fullTitle = "Crisp Utility",
            requiredMinutes = 15,
            requiredXp = 15,
            chatPersonaPrompt = "Persona: Crisp tactical utility assistant. Ultra-concise, direct, structured, zero filler."
        ),
        ANIME_L3(
            id = "anime_l3",
            level = 3,
            shortLabel = "Lv.3 Anime",
            fullTitle = "Anime Slime",
            requiredMinutes = 45,
            requiredXp = 45,
            chatPersonaPrompt = "Persona: Spirited anime slime companion. Warm, expressive, concise, upbeat; keep technical accuracy spotless."
        );

        companion object {
            fun fromId(raw: String?): SlimeForm {
                return entries.firstOrNull { it.id == raw } ?: PLAYFUL_L1
            }
        }
    }

    @Volatile
    private var activeSessionStartElapsedMs: Long = 0L

    @Volatile
    private var lastPokeXpMs: Long = 0L

    fun onSessionActiveStart(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (activeSessionStartElapsedMs == 0L) {
            activeSessionStartElapsedMs = nowElapsedMs
        }
    }

    /**
     * Commits elapsedRealtime() active diff on sleep/close and returns any newly unlocked SlimeForm.
     */
    fun onSessionActiveEnd(nowElapsedMs: Long = SystemClock.elapsedRealtime()): SlimeForm? {
        val started = activeSessionStartElapsedMs
        if (started <= 0L) return null
        activeSessionStartElapsedMs = 0L
        val diffSec = ((nowElapsedMs - started) / 1000L).coerceIn(0L, 1800L)
        if (diffSec <= 0L) return null
        val beforeMax = getHighestUnlockedLevel(nowElapsedMs)
        val total = getActiveSeconds(nowElapsedMs) + diffSec
        prefs.edit().putLong(KEY_ACTIVE_SECONDS, total).apply()
        val afterMax = getHighestUnlockedLevel(nowElapsedMs)
        return if (afterMax > beforeMax) {
            SlimeForm.entries.firstOrNull { it.level == afterMax }
        } else null
    }

    fun recordInteractionXp(
        points: Int,
        rateLimitPoke: Boolean = false,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): SlimeForm? {
        if (points <= 0) return null
        if (rateLimitPoke && lastPokeXpMs > 0L && nowElapsedMs - lastPokeXpMs < POKE_XP_COOLDOWN_MS) return null
        if (rateLimitPoke) lastPokeXpMs = nowElapsedMs
        val beforeMax = getHighestUnlockedLevel(nowElapsedMs)
        val nextXp = getXpPoints() + points
        prefs.edit().putInt(KEY_XP_POINTS, nextXp).apply()
        val afterMax = getHighestUnlockedLevel(nowElapsedMs)
        return if (afterMax > beforeMax) {
            SlimeForm.entries.firstOrNull { it.level == afterMax }
        } else null
    }

    fun getActiveSeconds(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val base = prefs.getLong(KEY_ACTIVE_SECONDS, 0L)
        val live = if (activeSessionStartElapsedMs > 0L) {
            ((nowElapsedMs - activeSessionStartElapsedMs) / 1000L).coerceIn(0L, 1800L)
        } else 0L
        return base + live
    }

    fun getActiveMinutes(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Int =
        (getActiveSeconds(nowElapsedMs) / 60L).toInt()

    fun getXpPoints(): Int = prefs.getInt(KEY_XP_POINTS, 0)

    fun isUnlockAllEnabled(): Boolean = prefs.getBoolean(KEY_UNLOCK_ALL, false)

    fun setUnlockAllEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_UNLOCK_ALL, enabled).apply()
    }

    fun isPokeQuipsEnabled(): Boolean = prefs.getBoolean(KEY_POKE_QUIPS_ENABLED, true)

    fun setPokeQuipsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_POKE_QUIPS_ENABLED, enabled).apply()
    }

    fun isUnlocked(form: SlimeForm, nowElapsedMs: Long = 0L): Boolean {
        if (isUnlockAllEnabled() || form == SlimeForm.PLAYFUL_L1) return true
        val mins = if (nowElapsedMs > 0L) getActiveMinutes(nowElapsedMs) else (prefs.getLong(KEY_ACTIVE_SECONDS, 0L) / 60L).toInt()
        return mins >= form.requiredMinutes || getXpPoints() >= form.requiredXp
    }

    fun getHighestUnlockedLevel(nowElapsedMs: Long = 0L): Int {
        return when {
            isUnlocked(SlimeForm.ANIME_L3, nowElapsedMs) -> 3
            isUnlocked(SlimeForm.UTILITY_L2, nowElapsedMs) -> 2
            else -> 1
        }
    }

    fun getActiveForm(): SlimeForm {
        val stored = SlimeForm.fromId(prefs.getString(KEY_ACTIVE_FORM, SlimeForm.PLAYFUL_L1.id))
        return if (isUnlocked(stored, 0L)) stored else SlimeForm.PLAYFUL_L1
    }

    fun setActiveForm(form: SlimeForm): Boolean {
        if (!isUnlocked(form, 0L)) return false
        prefs.edit().putString(KEY_ACTIVE_FORM, form.id).apply()
        return true
    }

    fun getProgressPercent(): Int {
        val mins = (prefs.getLong(KEY_ACTIVE_SECONDS, 0L) / 60L).toInt()
        val xp = getXpPoints()
        return when {
            isUnlocked(SlimeForm.ANIME_L3, 0L) -> 100
            isUnlocked(SlimeForm.UTILITY_L2, 0L) -> {
                val mPct = ((mins - 15).coerceAtLeast(0) * 100) / 30
                val xPct = ((xp - 15).coerceAtLeast(0) * 100) / 30
                maxOf(mPct, xPct).coerceIn(0, 99)
            }
            else -> {
                val mPct = (mins * 100) / 15
                val xPct = (xp * 100) / 15
                maxOf(mPct, xPct).coerceIn(0, 99)
            }
        }
    }

    fun getProgressSummary(): String {
        val active = getActiveForm()
        val mins = (prefs.getLong(KEY_ACTIVE_SECONDS, 0L) / 60L).toInt()
        val xp = getXpPoints()
        return when {
            isUnlockAllEnabled() -> "${active.shortLabel} · All 3 Forms Unlocked · ${mins}m · ${xp} XP"
            isUnlocked(SlimeForm.ANIME_L3, 0L) -> "${active.shortLabel} · Max Evolution Awakened (${mins}m · ${xp} XP)"
            isUnlocked(SlimeForm.UTILITY_L2, 0L) -> "${active.shortLabel} · ${mins}/45m or ${xp}/45 XP to Lv.3 Anime"
            else -> "${active.shortLabel} · ${mins}/15m or ${xp}/15 XP to Lv.2 Utility"
        }
    }

    fun getLockedHint(form: SlimeForm): String {
        return "${form.shortLabel} unlocks at ${form.requiredMinutes}m active time or ${form.requiredXp} XP (or enable Unlock All)."
    }

    /**
     * Returns compact <35-token persona string for human-facing replies only.
     * Always returns "" when isToolRoutingPass = true or for FunctionGemma models.
     */
    fun getChatPersonaPrompt(isToolRoutingPass: Boolean = false, modelNameOrId: String = ""): String {
        if (isToolRoutingPass) return ""
        val lower = modelNameOrId.lowercase(java.util.Locale.ROOT)
        if (lower.contains("functiongemma") || lower.contains("mobile-actions")) return ""
        return getActiveForm().chatPersonaPrompt
    }

    /**
     * Zero-LLM local poke quips tailored to the active Slime form.
     */
    fun nextPokeQuip(): String {
        val pool = when (getActiveForm()) {
            SlimeForm.PLAYFUL_L1 -> PLAYFUL_QUIPS
            SlimeForm.UTILITY_L2 -> UTILITY_QUIPS
            SlimeForm.ANIME_L3 -> ANIME_QUIPS
        }
        val idx = quipCounter.getAndIncrement() % pool.size
        return pool[idx]
    }

    /**
     * Lazy sticky battery query (no persistent broadcast receiver).
     */
    fun isBatteryLow(): Boolean {
        val ctx = context ?: return false
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val pct = (level * 100) / scale
            !charging && level >= 0 && pct < 15
        }.getOrDefault(false)
    }

    fun isSleepyEnvironment(): Boolean {
        val extraDim = prefs.getBoolean("extra_dim_enabled", false)
        val sleepEnd = prefs.getLong("sleep_timer_end_ms", 0L)
        val sleepActive = sleepEnd > System.currentTimeMillis()
        return extraDim || sleepActive || isBatteryLow()
    }

    companion object {
        private const val PREFS_NAME = FloatingVolumeService.PREFS_NAME
        const val KEY_ACTIVE_SECONDS = "slime_active_seconds"
        const val KEY_XP_POINTS = "slime_xp_points"
        const val KEY_ACTIVE_FORM = "slime_personality_form"
        const val KEY_UNLOCK_ALL = "slime_unlock_all"
        const val KEY_POKE_QUIPS_ENABLED = "slime_poke_quips_enabled"
        const val POKE_XP_COOLDOWN_MS = 60_000L

        private val quipCounter = AtomicInteger(0)

        private val PLAYFUL_QUIPS = listOf(
            "Boing! Ready when you are~",
            "Squish! Feed me a screenshot!",
            "100% offline jelly power!",
            "Try 'volume 40' for instant speed!",
            "Bloop! Tap me to ask anything."
        )

        private val UTILITY_QUIPS = listOf(
            "Tier-0 ready. <5 ms commands.",
            "All systems nominal.",
            "Zero idle drain verified.",
            "Tip: 'extra dim on' skips LLM.",
            "Offline local RAG standing by."
        )

        private val ANIME_QUIPS = listOf(
            "Hehe~ don't squish too hard!",
            "Lv.3 Slime power, full charge!!",
            "Feed me notes and I'll remember!",
            "Oho! Need a quick screen TL;DR?",
            "Sparkle mode ready for action~"
        )

        fun isWithinQuietHours(hour24: Int, startHour: Int = 23, endHour: Int = 7): Boolean {
            val h = ((hour24 % 24) + 24) % 24
            return if (startHour <= endHour) h in startHour until endHour else (h >= startHour || h < endHour)
        }

        fun buildContextualMoodBubble(
            isBatteryLow: Boolean,
            isAudioGearConnected: Boolean,
            hour24: Int
        ): String {
            return when {
                isBatteryLow -> "🔋 Low battery — cozy power-save mode"
                isAudioGearConnected -> "🎧 Audio gear paired — voice/EQ ready"
                isWithinQuietHours(hour24) -> "🌙 Quiet study hours — dim & soft"
                else -> "✨ Ready offline"
            }
        }
    }
}
