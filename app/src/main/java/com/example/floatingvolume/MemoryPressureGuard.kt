package com.example.floatingvolume

/**
 * Pure-Kotlin memory & thermal pressure policy engine (v7.7 Pass 1).
 * 100% free of android.*, org.json.*, and AI SDK imports for pure-JVM testing.
 *
 * Uses SDK 35-safe numeric ComponentCallbacks2 thresholds matching TrimMemoryCompat
 * (zero deprecated TRIM_MEMORY_RUNNING_* constants).
 */
object MemoryPressureGuard {
    const val LEVEL_NONE = 0
    const val LEVEL_UI_HIDDEN = 20
    const val LEVEL_BACKGROUND = 40
    const val LEVEL_MODERATE = 60
    const val LEVEL_COMPLETE = 80

    const val IDLE_TRIM_AVAIL_MB = 900
    const val EMERGENCY_FREE_AVAIL_MB = 600
    const val LOW_RAM_RUNNING_LOW_EQUIV = 10
    const val CRITICAL_RUNNING_EQUIV = 15

    enum class PressureTier {
        NORMAL,
        SOFT,
        BACKGROUND,
        CRITICAL
    }

    data class MemoryPressureDecision(
        val tier: PressureTier,
        val trimThumbnails: Boolean,
        val trimIconCache: Boolean,
        val pruneStaging: Boolean,
        val unloadHeavyModels: Boolean,
        val throttleCompute: Boolean,
        val reason: String
    ) {
        val shouldEvictAllCaches: Boolean
            get() = tier == PressureTier.CRITICAL || (trimThumbnails && trimIconCache && tier == PressureTier.BACKGROUND)
    }

    /**
     * Evaluates trim level, OS available RAM, lowMemory flag, and thermal severity.
     *
     * Rules:
     * - isLowMemory OR (availableRamMb in 1 until 600) -> CRITICAL emergency free
     * - level >= 80 -> CRITICAL emergency free
     * - availableRamMb in 600 until 900 -> BACKGROUND idle trim
     * - level >= 40 -> BACKGROUND cache trim (level >= 60 also requests model unload if RAM < 900 MB)
     * - level >= 20 -> SOFT trim
     * - thermalSevere -> throttleCompute = true regardless of RAM
     */
    fun decideActions(
        level: Int,
        availableRamMb: Int,
        totalRamMb: Int,
        isLowMemory: Boolean = false,
        thermalSevere: Boolean = false
    ): MemoryPressureDecision {
        val knownAvail = availableRamMb > 0
        val emergencyRam = isLowMemory || (knownAvail && availableRamMb < EMERGENCY_FREE_AVAIL_MB)
        val idleTrimRam = knownAvail && availableRamMb < IDLE_TRIM_AVAIL_MB
        val ratioLow = totalRamMb > 0 && knownAvail &&
            (availableRamMb.toFloat() / totalRamMb.toFloat()) < 0.12f

        val baseTier = when {
            emergencyRam || level >= LEVEL_COMPLETE -> PressureTier.CRITICAL
            idleTrimRam || ratioLow || level >= LEVEL_BACKGROUND -> PressureTier.BACKGROUND
            level >= LEVEL_UI_HIDDEN -> PressureTier.SOFT
            else -> PressureTier.NORMAL
        }

        val trimThumbnails = baseTier != PressureTier.NORMAL || thermalSevere
        val trimIconCache = baseTier == PressureTier.BACKGROUND || baseTier == PressureTier.CRITICAL ||
            level >= LEVEL_UI_HIDDEN
        val pruneStaging = baseTier == PressureTier.BACKGROUND || baseTier == PressureTier.CRITICAL
        val unloadHeavyModels = baseTier == PressureTier.CRITICAL ||
            (level >= LEVEL_MODERATE && (idleTrimRam || ratioLow))
        val throttleCompute = thermalSevere || baseTier == PressureTier.CRITICAL

        val reasons = ArrayList<String>(4)
        if (isLowMemory) reasons.add("lowMemory")
        if (emergencyRam && !isLowMemory) reasons.add("avail<${EMERGENCY_FREE_AVAIL_MB}MB")
        else if (idleTrimRam) reasons.add("avail<${IDLE_TRIM_AVAIL_MB}MB")
        if (ratioLow && !emergencyRam && !idleTrimRam) reasons.add("ratio<12%")
        if (level >= LEVEL_UI_HIDDEN) reasons.add("level=$level")
        if (thermalSevere) reasons.add("thermalSevere")
        if (reasons.isEmpty()) reasons.add("ok")

        return MemoryPressureDecision(
            tier = baseTier,
            trimThumbnails = trimThumbnails,
            trimIconCache = trimIconCache,
            pruneStaging = pruneStaging,
            unloadHeavyModels = unloadHeavyModels,
            throttleCompute = throttleCompute,
            reason = reasons.joinToString(",")
        )
    }

    /**
     * Pre-load guard for heavy on-device engines. Returns true if loading is safe.
     */
    fun shouldAllowHeavyLoad(
        availableRamMb: Int,
        totalRamMb: Int,
        isLowMemory: Boolean = false,
        thermalSevere: Boolean = false
    ): Boolean {
        val decision = decideActions(
            level = LEVEL_NONE,
            availableRamMb = availableRamMb,
            totalRamMb = totalRamMb,
            isLowMemory = isLowMemory,
            thermalSevere = thermalSevere
        )
        return decision.tier != PressureTier.CRITICAL
    }

    /**
     * Pure-JVM cache byte-budget helper compatible with legacy numeric trim levels.
     */
    fun resolveIconCacheTargetBytes(level: Int, maxBytes: Int): Int = when {
        level == CRITICAL_RUNNING_EQUIV || level >= LEVEL_UI_HIDDEN -> 0
        level >= LOW_RAM_RUNNING_LOW_EQUIV -> maxBytes / 4
        else -> maxBytes
    }
}
