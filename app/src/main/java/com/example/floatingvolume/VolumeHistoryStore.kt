package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

object VolumeHistoryStore {

    private const val HISTORY_PREFS_NAME = "ferrite_volume_history_prefs"
    private const val KEY_ENTRIES_JSON = "entries_json"
    const val KEY_VOLUME_HISTORY_ENABLED = "volume_history_enabled"
    private const val MAX_ENTRIES = 200
    private const val COALESCE_WINDOW_MS = 1_200L

    data class VolumeHistoryEntry(
        val timestampMs: Long,
        val streamLabel: String,
        val oldPct: Int,
        val newPct: Int,
        val source: String,
        val detail: String
    )

    private fun openHistoryPrefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(HISTORY_PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun isEnabled(prefs: SharedPreferences): Boolean {
        return prefs.getBoolean(KEY_VOLUME_HISTORY_ENABLED, true)
    }

    fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOLUME_HISTORY_ENABLED, enabled).apply()
    }

    fun build24hSparklineBuckets(
        entries: List<VolumeHistoryEntry>,
        nowMs: Long = System.currentTimeMillis(),
        bucketCount: Int = 24
    ): List<VolumeHistoryEntry?> {
        val count = bucketCount.coerceIn(6, 48)
        val windowMs = 24L * 3600_000L
        val startMs = nowMs - windowMs
        val buckets = Array<VolumeHistoryEntry?>(count) { null }
        for (e in entries) {
            if (e.timestampMs < startMs || e.timestampMs > nowMs) continue
            val frac = ((e.timestampMs - startMs).toDouble() / windowMs.toDouble()).coerceIn(0.0, 0.9999)
            val idx = (frac * count).toInt().coerceIn(0, count - 1)
            val existing = buckets[idx]
            if (existing == null || e.timestampMs >= existing.timestampMs) {
                buckets[idx] = e
            }
        }
        return buckets.toList()
    }

    fun streamToLabel(stream: Int): String {
        return when (stream) {
            AudioManager.STREAM_RING -> "Ring"
            AudioManager.STREAM_ALARM -> "Alarm"
            AudioManager.STREAM_VOICE_CALL -> "Call"
            AudioManager.STREAM_NOTIFICATION -> "Notif"
            else -> "Media"
        }
    }

    @Synchronized
    fun record(
        context: Context,
        stream: Int,
        oldVol: Int,
        newVol: Int,
        maxVol: Int,
        source: String,
        detail: String = ""
    ) {
        val canonicalPrefs = FloatingVolumeService.openCanonicalPrefs(context)
        if (!isEnabled(canonicalPrefs)) return

        val safeMax = maxVol.coerceAtLeast(1)
        val oldPct = ((oldVol.toFloat() / safeMax) * 100f).roundToInt().coerceIn(0, 100)
        val newPct = ((newVol.toFloat() / safeMax) * 100f).roundToInt().coerceIn(0, 100)
        if (oldPct == newPct && source != "Mute" && source != "Unmute") return

        val streamLabel = streamToLabel(stream)
        val now = System.currentTimeMillis()
        val hp = openHistoryPrefs(context)
        val arr = runCatching { JSONArray(hp.getString(KEY_ENTRIES_JSON, "[]") ?: "[]") }.getOrElse { JSONArray() }

        // Coalesce burst scrubs/steps of the same stream + source within 1.2s
        val coalescible = source == "Edge Scrub" || source == "Step" || source == "System / Key"
        if (coalescible && arr.length() > 0) {
            val top = arr.optJSONObject(0)
            if (top != null &&
                top.optString("stream") == streamLabel &&
                top.optString("source") == source &&
                (now - top.optLong("ts", 0L)) in 0L..COALESCE_WINDOW_MS
            ) {
                top.put("ts", now)
                top.put("newPct", newPct)
                if (detail.isNotBlank()) top.put("detail", detail)
                hp.edit().putString(KEY_ENTRIES_JSON, arr.toString()).apply()
                return
            }
        }

        val entry = JSONObject().apply {
            put("ts", now)
            put("stream", streamLabel)
            put("oldPct", oldPct)
            put("newPct", newPct)
            put("source", source.ifBlank { "Manual" })
            put("detail", detail.take(48))
        }

        val next = JSONArray()
        next.put(entry)
        val keepCount = minOf(arr.length(), MAX_ENTRIES - 1)
        for (i in 0 until keepCount) {
            arr.optJSONObject(i)?.let { next.put(it) }
        }
        hp.edit().putString(KEY_ENTRIES_JSON, next.toString()).apply()
    }

    @Synchronized
    fun listEntries(context: Context): List<VolumeHistoryEntry> {
        val hp = openHistoryPrefs(context)
        val arr = runCatching { JSONArray(hp.getString(KEY_ENTRIES_JSON, "[]") ?: "[]") }.getOrNull() ?: return emptyList()
        val out = ArrayList<VolumeHistoryEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                VolumeHistoryEntry(
                    timestampMs = o.optLong("ts", 0L),
                    streamLabel = o.optString("stream", "Media"),
                    oldPct = o.optInt("oldPct", 0).coerceIn(0, 100),
                    newPct = o.optInt("newPct", 0).coerceIn(0, 100),
                    source = o.optString("source", "Manual"),
                    detail = o.optString("detail", "")
                )
            )
        }
        return out
    }

    @Synchronized
    fun getCount(context: Context): Int {
        val hp = openHistoryPrefs(context)
        val arr = runCatching { JSONArray(hp.getString(KEY_ENTRIES_JSON, "[]") ?: "[]") }.getOrNull() ?: return 0
        return arr.length()
    }

    @Synchronized
    fun clearAll(context: Context) {
        openHistoryPrefs(context).edit().remove(KEY_ENTRIES_JSON).apply()
    }

    fun showHistorySheet(
        activity: Activity,
        prefs: SharedPreferences,
        isDark: Boolean,
        canUndoLatest: Boolean,
        onUndoLatest: () -> Unit,
        onChanged: () -> Unit
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d + 0.5f).toInt()

        val cardBg = Color.parseColor(if (isDark) "#0E0E12" else "#FFFFFF")
        val subBg = Color.parseColor(if (isDark) "#16161D" else "#F1F5F9")
        val strokeColor = Color.parseColor(if (isDark) "#1E1E26" else "#CBD5E1")
        val primaryText = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val secondaryText = Color.parseColor(if (isDark) "#8A8A98" else "#475569")
        val accentHex = if (isDark) "#00E5FF" else "#0284C7"
        val accentColor = Color.parseColor(accentHex)
        val dangerColor = Color.parseColor(if (isDark) "#FCA5A5" else "#DC2626")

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
            text = "Private Volume History"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
        })
        titleCol.addView(TextView(activity).apply {
            text = "Stored on-device only · never included in backups"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(secondaryText)
            setPadding(0, dp(2), 0, 0)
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

        // Privacy Switch Card
        val switchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), strokeColor)
            }
        }
        val switchLabels = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        switchLabels.addView(TextView(activity).apply {
            text = "Record Volume Timeline"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
        })
        switchLabels.addView(TextView(activity).apply {
            text = "Tracks up to 200 recent volume changes & rule triggers"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(secondaryText)
        })
        switchRow.addView(switchLabels)

        val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val tvCountMeta = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(secondaryText)
        }

        fun rebuildEntries() {
            listHost.removeAllViews()
            val entries = listEntries(activity)
            val enabledNow = isEnabled(prefs)
            tvCountMeta.text = if (enabledNow) "${entries.size} / $MAX_ENTRIES logged" else "Recording paused · ${entries.size} saved"

            if (entries.isEmpty()) {
                listHost.addView(TextView(activity).apply {
                    text = if (enabledNow) {
                        "No volume changes recorded yet. Adjust volume or trigger a rule/preset to see entries here."
                    } else {
                        "Volume History is paused. Toggle 'Record Volume Timeline' ON above to start logging."
                    }
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(secondaryText)
                    setPadding(dp(12), dp(18), dp(12), dp(18))
                })
                return
            }

            val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            for (e in entries.take(80)) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    background = GradientDrawable().apply {
                        setColor(subBg)
                        cornerRadius = dp(10).toFloat()
                        setStroke(dp(1), strokeColor)
                    }
                }
                val top = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val deltaText = "${e.streamLabel}  ${e.oldPct}% → ${e.newPct}%"
                top.addView(TextView(activity).apply {
                    text = deltaText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    fontFeatureSettings = "tnum"
                    setTextColor(primaryText)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                top.addView(TextView(activity).apply {
                    text = if (e.timestampMs > 0L) fmt.format(Date(e.timestampMs)) else "--:--"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setTextColor(secondaryText)
                })
                row.addView(top)

                val metaText = if (e.detail.isNotBlank()) "${e.source} · ${e.detail}" else e.source
                row.addView(TextView(activity).apply {
                    text = metaText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(accentColor)
                    setPadding(0, dp(2), 0, 0)
                })
                listHost.addView(row)
            }
        }

        val toggle = Switch(activity).apply {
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
                setEnabled(prefs, checked)
                rebuildEntries()
                onChanged()
            }
        }
        switchRow.addView(toggle)
        root.addView(switchRow)

        // Action row: count + Undo + Clear All
        val actionBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(8)
            }
        }
        tvCountMeta.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        actionBar.addView(tvCountMeta)

        if (canUndoLatest) {
            actionBar.addView(TextView(activity).apply {
                text = "↩ Undo"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(accentColor)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                background = GradientDrawable().apply {
                    setColor(subBg)
                    cornerRadius = dp(8).toFloat()
                    setStroke(dp(1), accentColor)
                }
                setOnClickListener {
                    onUndoLatest()
                    rebuildEntries()
                    onChanged()
                }
            })
        }

        actionBar.addView(TextView(activity).apply {
            text = "Clear History"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(dangerColor)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), strokeColor)
            }
            setOnClickListener {
                clearAll(activity)
                rebuildEntries()
                onChanged()
                Toast.makeText(activity, "Volume history cleared", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(actionBar)

        val sparkCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), strokeColor)
            }
        }
        val tvSparkHint = TextView(activity).apply {
            text = "24h Volume Sparkline · Tap a dot to inspect"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentColor)
        }
        sparkCard.addView(tvSparkHint)

        val fmtShort = SimpleDateFormat("HH:mm", Locale.getDefault())
        var sparkBuckets: List<VolumeHistoryEntry?> = emptyList()
        var selectedBucketIdx = -1
        val sparkView = object : View(activity) {
            private val linePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(2).toFloat()
                color = accentColor
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            private val gridPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1f
                color = strokeColor
            }
            private val dotPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
            }
            private val linePath = android.graphics.Path()
            private val nodeXs = FloatArray(24)
            private val nodeYs = FloatArray(24)

            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val pad = dp(10).toFloat()
                val w = (width - pad * 2f).coerceAtLeast(10f)
                val h = (height - pad * 2f).coerceAtLeast(10f)
                canvas.drawLine(pad, pad + h * 0.5f, pad + w, pad + h * 0.5f, gridPaint)
                canvas.drawLine(pad, pad + h, pad + w, pad + h, gridPaint)
                linePath.reset()
                var started = false
                for (i in sparkBuckets.indices) {
                    val x = pad + (i / 23f) * w
                    nodeXs[i] = x
                    val e = sparkBuckets[i]
                    if (e != null) {
                        val y = pad + h * (1f - (e.newPct.coerceIn(0, 100) / 100f))
                        nodeYs[i] = y
                        if (!started) {
                            linePath.moveTo(x, y)
                            started = true
                        } else {
                            linePath.lineTo(x, y)
                        }
                    } else {
                        nodeYs[i] = -1f
                    }
                }
                if (started) canvas.drawPath(linePath, linePaint)
                for (i in sparkBuckets.indices) {
                    val e = sparkBuckets[i] ?: continue
                    val y = nodeYs[i]
                    if (y < 0f) continue
                    val isSel = i == selectedBucketIdx
                    dotPaint.color = if (isSel) Color.parseColor("#F59E0B") else accentColor
                    canvas.drawCircle(nodeXs[i], y, dp(if (isSel) 5 else 3).toFloat(), dotPaint)
                }
            }

            override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN || event.actionMasked == android.view.MotionEvent.ACTION_UP) {
                    var bestIdx = -1
                    var bestDist = Float.MAX_VALUE
                    for (i in sparkBuckets.indices) {
                        if (sparkBuckets[i] == null || nodeYs[i] < 0f) continue
                        val dist = kotlin.math.abs(event.x - nodeXs[i])
                        if (dist < bestDist) {
                            bestDist = dist
                            bestIdx = i
                        }
                    }
                    if (bestIdx >= 0 && bestDist <= dp(28)) {
                        selectedBucketIdx = bestIdx
                        val hit = sparkBuckets[bestIdx]
                        if (hit != null) {
                            val tsStr = if (hit.timestampMs > 0L) fmtShort.format(Date(hit.timestampMs)) else "--:--"
                            tvSparkHint.text = "$tsStr · ${hit.streamLabel} ${hit.oldPct}%→${hit.newPct}% (${hit.source})"
                        }
                        invalidate()
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(68)
            ).apply { topMargin = dp(4) }
        }
        sparkCard.addView(sparkView)
        root.addView(sparkCard)

        val maxH = (activity.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(dp(190))
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH)
        }
        scroll.addView(listHost)
        root.addView(scroll)

        fun refreshSparklineAndList() {
            val entries = listEntries(activity)
            sparkBuckets = build24hSparklineBuckets(entries)
            selectedBucketIdx = sparkBuckets.indexOfLast { it != null }
            sparkView.invalidate()
            rebuildEntries()
        }
        refreshSparklineAndList()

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
