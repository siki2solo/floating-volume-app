package com.example.floatingvolume

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * Android API 34+/29+ polling adapter for MemoryPressureGuard (v7.7 Pass 1).
 * Zero AI, MediaPipe, or LiteRT imports — safe for both full and core flavors.
 */
object MemoryPressureAndroidHelper {
    data class MemoryThermalSample(
        val availableRamMb: Int,
        val totalRamMb: Int,
        val isLowMemory: Boolean,
        val thermalStatus: Int,
        val thermalSevere: Boolean
    )

    fun sample(context: Context): MemoryThermalSample {
        var availMb = 0
        var totalMb = 0
        var lowMem = false
        try {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                availMb = (info.availMem / (1024L * 1024L)).toInt().coerceAtLeast(0)
                totalMb = (info.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(0)
                lowMem = info.lowMemory
            }
        } catch (_: Throwable) {
        }

        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            } catch (_: Throwable) {
                0
            }
        } else {
            0
        }
        val thermalSevere = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE

        return MemoryThermalSample(
            availableRamMb = availMb,
            totalRamMb = totalMb,
            isLowMemory = lowMem,
            thermalStatus = thermalStatus,
            thermalSevere = thermalSevere
        )
    }

    fun evaluate(context: Context, level: Int = MemoryPressureGuard.LEVEL_NONE): MemoryPressureGuard.MemoryPressureDecision {
        val s = sample(context)
        return MemoryPressureGuard.decideActions(
            level = level,
            availableRamMb = s.availableRamMb,
            totalRamMb = s.totalRamMb,
            isLowMemory = s.isLowMemory,
            thermalSevere = s.thermalSevere
        )
    }
}
