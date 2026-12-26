package com.example.floatingvolume

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/**
 * Zero-permission OS kill-reason & start-reason diagnostics helper.
 * Uses API 30+ ApplicationExitInfo and API 35+ ApplicationStartInfo safely.
 */
object ProcessHealthReporter {

    data class ExitRecord(
        val reasonCode: Int,
        val reasonLabel: String,
        val timestampMs: Long,
        val pssKb: Long,
        val rssKb: Long,
        val description: String
    )

    fun formatExitReason(code: Int): String = when (code) {
        4 -> "App Crash"
        5 -> "Native Crash"
        6 -> "ANR (Unresponsive)"
        7 -> "Initialization Failed"
        8 -> "Permission Changed"
        9 -> "Excessive Resource Usage"
        10 -> "Force Stopped by User"
        11 -> "System Settings Change"
        13 -> "Low Memory / OS Reclaim"
        14 -> "OEM Battery / Freezer"
        1 -> "Normal Exit"
        2 -> "Signal Exit"
        3 -> "Low Memory Kill"
        else -> "Stopped by OS ($code)"
    }

    fun formatRecoveryBanner(latest: ExitRecord?): String? {
        if (latest == null) return null
        return when (latest.reasonCode) {
            3, 13 -> "Ferrite was reclaimed by OS (Low Memory). Tap to review battery/autostart settings."
            9, 14 -> "Ferrite was stopped by Battery Manager. Disable restrictions to keep the overlay active."
            6 -> "Last session stopped responding (ANR). Diagnostics recorded locally."
            4, 5 -> "Last session exited unexpectedly (${latest.reasonLabel}). Tap Diagnostics for details."
            else -> null
        }
    }

    fun getRecentExits(context: Context, maxResults: Int = 5): List<ExitRecord> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
            val list = am.getHistoricalProcessExitReasons(context.packageName, 0, maxResults.coerceIn(1, 10))
            list.map { info ->
                ExitRecord(
                    reasonCode = info.reason,
                    reasonLabel = formatExitReason(info.reason),
                    timestampMs = info.timestamp,
                    pssKb = info.pss,
                    rssKb = info.rss,
                    description = info.description.orEmpty().take(160)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun latestUnexpectedExitBanner(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val recent = getRecentExits(context, 1).firstOrNull() ?: return null
        // Only show if exit happened within the last 24 hours
        val ageMs = System.currentTimeMillis() - recent.timestampMs
        if (ageMs !in 0L..86_400_000L) return null
        return formatRecoveryBanner(recent)
    }

    fun getRecentStartSummary(context: Context): String {
        if (Build.VERSION.SDK_INT < 35) return "Start reasons require Android 15+ (API 35)."
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return "Unavailable"
            val starts = am.getHistoricalProcessStartReasons(5)
            if (starts.isEmpty()) "No start records yet."
            else starts.joinToString("\n") { s -> "reason=${s.reason} · launch=${s.launchMode} · state=${s.startupState}" }
        }.getOrDefault("Start diagnostics unavailable.")
    }
}
