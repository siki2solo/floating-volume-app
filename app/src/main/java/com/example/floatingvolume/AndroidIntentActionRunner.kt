package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import java.util.Locale

/**
 * FloatingVolume v6.0 Wave 2 Safe Android Intent & Shortcut Action Runner (Guard #4).
 * Every activity launch uses Intent.FLAG_ACTIVITY_NEW_TASK wrapped in runCatching so
 * background service contexts never crash even when a target app is missing.
 */
object AndroidIntentActionRunner {

    fun setAlarm(context: Context, hour: Int, minute: Int, message: String): Pair<Boolean, String> {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, h)
                putExtra(AlarmClock.EXTRA_MINUTES, m)
                putExtra(AlarmClock.EXTRA_MESSAGE, message.take(64))
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true to "Opened Clock alarm for %02d:%02d (%s)".format(Locale.US, h, m, message.take(32))
        }.getOrElse {
            false to "No Clock app handled SET_ALARM (${it.javaClass.simpleName})."
        }
    }

    fun setTimer(context: Context, seconds: Int, message: String): Pair<Boolean, String> {
        val secs = seconds.coerceIn(5, 86400)
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, secs)
                putExtra(AlarmClock.EXTRA_MESSAGE, message.take(64))
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true to "Opened Clock timer for ${secs}s (${message.take(32)})"
        }.getOrElse {
            false to "No Clock app handled SET_TIMER (${it.javaClass.simpleName})."
        }
    }

    fun addCalendarEvent(
        context: Context,
        title: String,
        startOffsetMinutes: Int = 60,
        durationMinutes: Int = 30
    ): Pair<Boolean, String> {
        val beginMs = System.currentTimeMillis() + startOffsetMinutes.coerceAtLeast(0) * 60_000L
        val endMs = beginMs + durationMinutes.coerceIn(10, 480) * 60_000L
        return runCatching {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title.take(80))
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true to "Opened Calendar event draft: ${title.take(40)}"
        }.getOrElse {
            false to "No Calendar app handled event insert (${it.javaClass.simpleName})."
        }
    }

    fun launchAppByName(context: Context, queryRaw: String): Pair<Boolean, String> {
        val query = queryRaw.trim().lowercase(Locale.US)
        if (query.isBlank()) return false to "App name was empty."
        return runCatching {
            val pm = context.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = FerritePlatformCompat.queryIntentActivitiesCompat(pm, mainIntent, 0L)
            val match = apps.firstOrNull { ri ->
                val label = ri.loadLabel(pm)?.toString()?.lowercase(Locale.US).orEmpty()
                val pkg = ri.activityInfo?.packageName?.lowercase(Locale.US).orEmpty()
                label == query || pkg == query
            } ?: apps.firstOrNull { ri ->
                val label = ri.loadLabel(pm)?.toString()?.lowercase(Locale.US).orEmpty()
                val pkg = ri.activityInfo?.packageName?.lowercase(Locale.US).orEmpty()
                label.contains(query) || pkg.contains(query)
            } ?: return false to "Could not find installed app matching '$queryRaw'."

            val targetPkg = match.activityInfo.packageName
            val launchIntent = pm.getLaunchIntentForPackage(targetPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } ?: return false to "No launch intent for $targetPkg."
            context.startActivity(launchIntent)
            val label = match.loadLabel(pm)?.toString().orEmpty().ifBlank { targetPkg }
            true to "Launched $label."
        }.getOrElse {
            false to "Failed to launch '$queryRaw' (${it.javaClass.simpleName})."
        }
    }
}
