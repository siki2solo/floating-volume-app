package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlin.math.roundToInt

object HeadphoneSafetyGuard {

    const val KEY_GUARD_ENABLED = "headphone_guard_enabled"
    const val KEY_CEILING_PCT = "headphone_ceiling_pct"
    const val KEY_REMINDER_MINUTES = "headphone_reminder_minutes"
    const val KEY_DEVICE_CAP_WIRED = "headphone_cap_wired_pct"
    const val KEY_DEVICE_CAP_BT = "headphone_cap_bt_pct"
    const val KEY_DEVICE_CAP_BT_PREFIX = "headphone_cap_bt_hash_"
    const val KEY_DEVICE_CAP_SPEAKER = "headphone_cap_speaker_pct"
    const val KEY_DAILY_DOSE_DAY = "headphone_daily_dose_day"
    const val KEY_DAILY_DOSE_PCT = "headphone_daily_dose_pct"
    const val DEFAULT_CEILING_PCT = 70
    const val DEFAULT_REMINDER_MINUTES = 90

    private const val CHANNEL_ID = "ferrite_headphone_guard_channel"
    const val NOTIFICATION_ID = 1042

    // Monotonic session tracking (elapsedRealtime)
    @Volatile
    private var activeListeningMs: Long = 0L
    @Volatile
    private var lastTickElapsedMs: Long = 0L
    @Volatile
    private var disconnectedSinceElapsedMs: Long = 0L
    @Volatile
    private var snoozeUntilElapsedMs: Long = 0L
    @Volatile
    private var reminderSentForCurrentSpan: Boolean = false
    @Volatile
    private var lastClampToastMs: Long = 0L

    data class ClampResult(
        val clamped: Boolean,
        val oldVol: Int,
        val newVol: Int
    )

    fun isEnabled(prefs: SharedPreferences): Boolean {
        return prefs.getBoolean(KEY_GUARD_ENABLED, false)
    }

    fun getCeilingPct(prefs: SharedPreferences): Int {
        return prefs.getInt(KEY_CEILING_PCT, DEFAULT_CEILING_PCT).coerceIn(30, 100)
    }

    fun getReminderMinutes(prefs: SharedPreferences): Int {
        val v = prefs.getInt(KEY_REMINDER_MINUTES, DEFAULT_REMINDER_MINUTES)
        return if (v in listOf(0, 60, 90, 120)) v else DEFAULT_REMINDER_MINUTES
    }

    fun getActiveListeningMinutes(): Int {
        return (activeListeningMs / 60_000L).toInt().coerceAtLeast(0)
    }

    fun computeDailyDosePct(activeMinutes: Int, ceilingPct: Int): Int {
        if (activeMinutes <= 0) return 0
        val intensityWeight = ((ceilingPct.coerceIn(30, 100) / 70f) * (ceilingPct.coerceIn(30, 100) / 70f)).coerceIn(0.2f, 2.5f)
        val raw = (activeMinutes / 180f) * 100f * intensityWeight
        return raw.roundToInt().coerceIn(0, 150)
    }

    fun getDeviceCapPct(prefs: SharedPreferences, routeKey: String): Int {
        val k = when (routeKey) {
            "wired" -> KEY_DEVICE_CAP_WIRED
            "bt" -> KEY_DEVICE_CAP_BT
            else -> KEY_DEVICE_CAP_SPEAKER
        }
        val fallback = if (routeKey == "speaker") 100 else getCeilingPct(prefs)
        return prefs.getInt(k, fallback).coerceIn(30, 100)
    }

    fun setDeviceCapPct(prefs: SharedPreferences, routeKey: String, pct: Int) {
        val k = when (routeKey) {
            "wired" -> KEY_DEVICE_CAP_WIRED
            "bt" -> KEY_DEVICE_CAP_BT
            else -> KEY_DEVICE_CAP_SPEAKER
        }
        prefs.edit().putInt(k, pct.coerceIn(30, 100)).apply()
    }

    fun detectActiveRouteKey(audioManager: AudioManager): String {
        val devices = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return "speaker"
        for (dev in devices) {
            when (dev.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> return "bt"
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> return "wired"
                else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET) return "bt"
            }
        }
        return "speaker"
    }

    fun getBtDeviceCapPct(prefs: SharedPreferences, btDeviceHash: String): Int {
        if (btDeviceHash.isBlank()) return getDeviceCapPct(prefs, "bt")
        val fallback = getDeviceCapPct(prefs, "bt")
        return prefs.getInt(KEY_DEVICE_CAP_BT_PREFIX + btDeviceHash, fallback).coerceIn(30, 100)
    }

    fun setBtDeviceCapPct(prefs: SharedPreferences, btDeviceHash: String, pct: Int) {
        if (btDeviceHash.isBlank()) {
            setDeviceCapPct(prefs, "bt", pct)
            return
        }
        prefs.edit().putInt(KEY_DEVICE_CAP_BT_PREFIX + btDeviceHash, pct.coerceIn(30, 100)).apply()
    }

    fun detectActiveBtDeviceHash(audioManager: AudioManager): String {
        val devices = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return ""
        for (dev in devices) {
            val isBt = dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            if (isBt) {
                val raw = runCatching { dev.address }.getOrNull().orEmpty()
                    .ifBlank { dev.productName?.toString().orEmpty() }
                if (raw.isNotBlank()) {
                    return CoreVolumeStateHelper.hashBtAddress(raw)
                }
            }
        }
        return ""
    }

    fun getDailyDosePct(prefs: SharedPreferences): Int {
        val mins = getActiveListeningMinutes()
        val persisted = prefs.getInt(KEY_DAILY_DOSE_PCT, 0).coerceIn(0, 150)
        return maxOf(persisted, computeDailyDosePct(mins, getCeilingPct(prefs)))
    }

    fun resetSession() {
        activeListeningMs = 0L
        lastTickElapsedMs = 0L
        disconnectedSinceElapsedMs = 0L
        snoozeUntilElapsedMs = 0L
        reminderSentForCurrentSpan = false
    }

    fun snoozeReminder30m(context: Context) {
        snoozeUntilElapsedMs = SystemClock.elapsedRealtime() + 30 * 60_000L
        reminderSentForCurrentSpan = false
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(NOTIFICATION_ID)
    }

    fun isHeadphoneOutputActive(audioManager: AudioManager): Boolean {
        val devices = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return false
        return devices.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }

    fun computeCeilingIndex(maxVol: Int, ceilingPct: Int): Int {
        val safeMax = maxVol.coerceAtLeast(1)
        val safePct = ceilingPct.coerceIn(30, 100)
        return ((safeMax * safePct) / 100f).roundToInt().coerceIn(1, safeMax)
    }

    fun shouldTriggerReminder(
        reminderMins: Int,
        activeListeningMs: Long,
        alreadySent: Boolean,
        nowElapsedMs: Long,
        snoozeUntilElapsedMs: Long
    ): Boolean {
        if (reminderMins <= 0 || alreadySent || nowElapsedMs < snoozeUntilElapsedMs) return false
        return activeListeningMs >= reminderMins * 60_000L
    }

    fun getCeilingLevel(prefs: SharedPreferences, audioManager: AudioManager, stream: Int): Int {
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
        if (!isEnabled(prefs) || stream != AudioManager.STREAM_MUSIC || !isHeadphoneOutputActive(audioManager)) {
            return maxVol
        }
        val route = detectActiveRouteKey(audioManager)
        val effectivePct = if (route == "bt") {
            getBtDeviceCapPct(prefs, detectActiveBtDeviceHash(audioManager))
        } else {
            getDeviceCapPct(prefs, route)
        }
        return computeCeilingIndex(maxVol, effectivePct)
    }

    fun enforceCeilingIfHeadphones(
        context: Context,
        prefs: SharedPreferences,
        audioManager: AudioManager,
        stream: Int,
        showToast: Boolean = false
    ): ClampResult {
        if (!isEnabled(prefs) || stream != AudioManager.STREAM_MUSIC) {
            return ClampResult(false, 0, 0)
        }
        if (!isHeadphoneOutputActive(audioManager)) {
            return ClampResult(false, 0, 0)
        }
        val maxAllowed = getCeilingLevel(prefs, audioManager, stream)
        val cur = audioManager.getStreamVolume(stream)
        if (cur <= maxAllowed) {
            return ClampResult(false, cur, cur)
        }
        val ok = runCatching {
            audioManager.setStreamVolume(stream, maxAllowed, 0)
        }.isSuccess
        if (!ok) return ClampResult(false, cur, cur)

        if (showToast) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastClampToastMs > 4_000L) {
                lastClampToastMs = now
                Toast.makeText(
                    context,
                    "Headphone Safety Guard capped media at ${getCeilingPct(prefs)}%",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        return ClampResult(true, cur, maxAllowed)
    }

    fun tickSession(
        context: Context,
        prefs: SharedPreferences,
        audioManager: AudioManager
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!isEnabled(prefs)) {
            resetSession()
            return
        }
        val headphonesOn = isHeadphoneOutputActive(audioManager)
        if (!headphonesOn) {
            lastTickElapsedMs = 0L
            if (disconnectedSinceElapsedMs == 0L) {
                disconnectedSinceElapsedMs = now
            } else if ((now - disconnectedSinceElapsedMs) > 5 * 60_000L) {
                // Reset session after 5 minutes disconnected
                activeListeningMs = 0L
                reminderSentForCurrentSpan = false
            }
            return
        }

        disconnectedSinceElapsedMs = 0L
        val musicPlaying = runCatching { audioManager.isMusicActive }.getOrDefault(false)
        if (musicPlaying) {
            if (lastTickElapsedMs > 0L) {
                val delta = (now - lastTickElapsedMs).coerceIn(0L, 10_000L)
                activeListeningMs += delta
            }
            lastTickElapsedMs = now
        } else {
            lastTickElapsedMs = 0L
        }

        val reminderMins = getReminderMinutes(prefs)
        if (shouldTriggerReminder(reminderMins, activeListeningMs, reminderSentForCurrentSpan, now, snoozeUntilElapsedMs)) {
            reminderSentForCurrentSpan = true
            postListeningReminderNotification(context, prefs, reminderMins)
        }
    }

    private fun postListeningReminderNotification(
        context: Context,
        prefs: SharedPreferences,
        reminderMins: Int
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Headphone Listening Reminders",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Gentle reminders after continuous headphone listening sessions"
            }
            nm.createNotificationChannel(ch)
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(
            context,
            401,
            Intent(context, MainActivity::class.java).apply {
                this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            flags
        )

        val lowerIntent = Intent(context, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_HEADPHONE_LOWER_TO_CEILING
        }
        val snoozeIntent = Intent(context, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_HEADPHONE_SNOOZE_REMINDER
        }
        val lowerPi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, 402, lowerIntent, flags)
        } else {
            PendingIntent.getService(context, 402, lowerIntent, flags)
        }
        val snoozePi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, 403, snoozeIntent, flags)
        } else {
            PendingIntent.getService(context, 403, snoozeIntent, flags)
        }

        val ceiling = getCeilingPct(prefs)
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle("Headphone listening break check (${reminderMins}m)")
            .setContentText("Consider a short ear break or lowering volume to your ${ceiling}% safety ceiling.")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(0, "Lower to ${ceiling}%", lowerPi)
            .addAction(0, "Snooze 30m", snoozePi)
            .build()

        runCatching { nm.notify(NOTIFICATION_ID, notif) }
    }

    fun showSafetySheet(
        activity: Activity,
        prefs: SharedPreferences,
        isDark: Boolean,
        onSettingsApplied: () -> Unit
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d + 0.5f).toInt()

        val cardBg = Color.parseColor(if (isDark) "#0E0E12" else "#FFFFFF")
        val subBg = Color.parseColor(if (isDark) "#16161D" else "#F1F5F9")
        val strokeColor = Color.parseColor(if (isDark) "#1E1E26" else "#CBD5E1")
        val primaryText = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val secondaryText = Color.parseColor(if (isDark) "#8A8A98" else "#475569")
        val accentColor = Color.parseColor(if (isDark) "#00E5FF" else "#0284C7")
        val warnBg = Color.parseColor(if (isDark) "#13212E" else "#EFF6FF")
        val warnStroke = Color.parseColor(if (isDark) "#1E3A5F" else "#BFDBFE")
        val warnText = Color.parseColor(if (isDark) "#93C5FD" else "#1D4ED8")

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(18))
            background = GradientDrawable().apply {
                setColor(cardBg)
                setStroke(dp(1), strokeColor)
                val r = dp(20).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }

        // Header
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "Headphone Safety Guard"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
        })
        titleCol.addView(TextView(activity).apply {
            text = "Personal software ceiling (%) & session check-ins"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(secondaryText)
        })
        headerRow.addView(titleCol)
        headerRow.addView(TextView(activity).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(secondaryText)
            gravity = Gravity.CENTER
            minWidth = dp(40)
            minHeight = dp(40)
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(headerRow)

        // Honest disclaimer banner (NO decibel claims)
        root.addView(TextView(activity).apply {
            text = "Honest Note: This applies a software percentage ceiling only when headphones or Bluetooth headsets are connected. Android cannot reliably measure true decibels (dB) across different headphones."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(warnText)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            background = GradientDrawable().apply {
                setColor(warnBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), warnStroke)
            }
        })

        // Enable toggle card
        val switchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), strokeColor)
            }
        }
        switchRow.addView(TextView(activity).apply {
            text = "Enable Headphone Safety Guard"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val swGuard = Switch(activity).apply {
            isChecked = isEnabled(prefs)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accentColor, Color.parseColor(if (isDark) "#94A3B8" else "#64748B"))
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor(if (isDark) "#164E63" else "#BAE6FD"), Color.parseColor(if (isDark) "#1E1E26" else "#CBD5E1"))
            )
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_GUARD_ENABLED, checked).apply()
                onSettingsApplied()
            }
        }
        switchRow.addView(swGuard)
        root.addView(switchRow)

        // Ceiling slider card
        val ceilingCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), strokeColor)
            }
        }
        val ceilingHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ceilingHeader.addView(TextView(activity).apply {
            text = "Personal Headphone Volume Ceiling"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val tvCeilingVal = TextView(activity).apply {
            text = "${getCeilingPct(prefs)}%"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setTextColor(accentColor)
        }
        ceilingHeader.addView(tvCeilingVal)
        ceilingCard.addView(ceilingHeader)

        val seekCeiling = SeekBar(activity).apply {
            max = 70 // 30..100
            progress = (getCeilingPct(prefs) - 30).coerceIn(0, 70)
            progressTintList = ColorStateList.valueOf(accentColor)
            thumbTintList = ColorStateList.valueOf(accentColor)
            setPadding(0, dp(10), 0, dp(4))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val pct = (p + 30).coerceIn(30, 100)
                    tvCeilingVal.text = "${pct}%"
                    if (fromUser) {
                        prefs.edit().putInt(KEY_CEILING_PCT, pct).apply()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    onSettingsApplied()
                }
            })
        }
        ceilingCard.addView(seekCeiling)
        root.addView(ceilingCard)

        // Reminder interval pills
        val remCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), strokeColor)
            }
        }
        remCard.addView(TextView(activity).apply {
            text = "Long Listening Session Reminder"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
        })

        val pillRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val intervals = listOf(0 to "Off", 60 to "60m", 90 to "90m", 120 to "120m")
        val pillViews = mutableMapOf<Int, TextView>()
        fun stylePills() {
            val active = getReminderMinutes(prefs)
            for ((mins, _) in intervals) {
                val tv = pillViews[mins] ?: continue
                val sel = mins == active
                tv.setTextColor(if (sel) Color.parseColor("#041218") else primaryText)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (sel) accentColor else cardBg)
                    setStroke(dp(1), if (sel) accentColor else strokeColor)
                }
            }
        }
        intervals.forEachIndexed { idx, (mins, label) ->
            val tv = TextView(activity).apply {
                text = label
                gravity = Gravity.CENTER
                minHeight = dp(38)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < intervals.lastIndex) marginEnd = dp(6)
                }
                setOnClickListener {
                    prefs.edit().putInt(KEY_REMINDER_MINUTES, mins).apply()
                    stylePills()
                    onSettingsApplied()
                }
            }
            pillViews[mins] = tv
            pillRow.addView(tv)
        }
        stylePills()
        remCard.addView(pillRow)

        val sessionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val tvSession = TextView(activity).apply {
            val activeM = getActiveListeningMinutes()
            val dosePct = getDailyDosePct(prefs)
            text = "Session: ${activeM}m · Safe Listening Dose: ${dosePct}%"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(if (dosePct >= 85) Color.parseColor("#F59E0B") else secondaryText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        sessionRow.addView(tvSession)
        sessionRow.addView(TextView(activity).apply {
            text = "Reset Timer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentColor)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                resetSession()
                prefs.edit().putInt(KEY_DAILY_DOSE_PCT, 0).apply()
                tvSession.text = "Session: 0m · Safe Listening Dose: 0%"
                Toast.makeText(activity, "Headphone session timer cleared", Toast.LENGTH_SHORT).show()
            }
        })
        remCard.addView(sessionRow)

        val devCapsRow = TextView(activity).apply {
            text = "Per-Device Caps · Wired ${getDeviceCapPct(prefs, "wired")}% · BT ${getDeviceCapPct(prefs, "bt")}% · Speaker ${getDeviceCapPct(prefs, "speaker")}%"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(secondaryText)
            setPadding(0, dp(6), 0, 0)
        }
        remCard.addView(devCapsRow)
        root.addView(remCard)

        // Apply Now CTA
        root.addView(Button(activity).apply {
            text = "Done & Enforce Guard"
            isAllCaps = false
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#041218"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            background = GradientDrawable().apply {
                setColor(accentColor)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                onSettingsApplied()
                dialog.dismiss()
            }
        })

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        runCatching { dialog.show() }
        return dialog
    }
}
