package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import org.json.JSONArray
import java.util.Locale

/**
 * Pure-Kotlin global search index with exact, prefix, substring, acronym,
 * and bounded Damerau-Levenshtein (edit distance <= 2) fuzzy matching.
 */
object HeaderSearchIndex {
    const val KEY_HISTORY_JSON = "header_search_history_v1"
    const val MAX_HISTORY_ITEMS = 8

    const val CAT_ALL = "All"
    const val CAT_SETTINGS = "Settings"
    const val CAT_PRESETS = "Presets"
    const val CAT_LIBRARY = "Library"
    const val CAT_FILES = "Files"
    const val CAT_AI = "AI"

    val CATEGORIES = listOf(CAT_ALL, CAT_SETTINGS, CAT_PRESETS, CAT_LIBRARY, CAT_FILES, CAT_AI)

    data class SearchEntry(
        val id: String,
        val title: String,
        val subtitle: String,
        val category: String,
        val keywords: String = "",
        val targetType: String = "tab",
        val targetId: String = "0",
        val requiresFullEdition: Boolean = false,
        val duressSafe: Boolean = true
    )

    data class SearchHit(
        val entry: SearchEntry,
        val score: Int
    )

    fun availableCategories(isFullEdition: Boolean, isDuress: Boolean): List<String> {
        return CATEGORIES.filter { cat ->
            when {
                cat == CAT_AI && (!isFullEdition || isDuress) -> false
                (cat == CAT_LIBRARY || cat == CAT_FILES) && isDuress -> false
                else -> true
            }
        }
    }

    fun filterAndRank(
        entries: List<SearchEntry>,
        query: String,
        category: String = CAT_ALL,
        isFullEdition: Boolean = true,
        isDuress: Boolean = false,
        maxResults: Int = 24
    ): List<SearchHit> {
        val normQuery = query.trim().lowercase(Locale.US)
        val out = mutableListOf<SearchHit>()
        for (entry in entries) {
            if (entry.requiresFullEdition && !isFullEdition) continue
            if (isDuress && !entry.duressSafe) continue
            if (category != CAT_ALL && entry.category != category) continue
            if (normQuery.isEmpty()) {
                out.add(SearchHit(entry, 100))
            } else {
                val score = scoreEntry(entry, normQuery)
                if (score > 0) out.add(SearchHit(entry, score))
            }
        }
        return out
            .sortedWith(compareByDescending<SearchHit> { it.score }.thenBy { it.entry.title.lowercase(Locale.US) })
            .take(maxResults)
    }

    fun scoreEntry(entry: SearchEntry, rawQuery: String): Int {
        val q = rawQuery.trim().lowercase(Locale.US)
        if (q.isEmpty()) return 100
        val title = entry.title.lowercase(Locale.US)
        val subtitle = entry.subtitle.lowercase(Locale.US)
        val kw = entry.keywords.lowercase(Locale.US)
        val acronym = buildAcronym(title)

        return when {
            title == q -> 1000
            title.startsWith(q) -> 850
            acronym.isNotEmpty() && acronym == q -> 760
            acronym.isNotEmpty() && acronym.startsWith(q) && q.length >= 2 -> 680
            title.contains(q) -> 620
            subtitle.contains(q) || kw.contains(q) -> 460
            q.length >= 3 -> {
                val titleTokens = title.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
                val kwTokens = kw.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
                val allTokens = titleTokens + kwTokens
                var best = 0
                for (tok in allTokens) {
                    val maxDist = if (q.length <= 4) 1 else 2
                    val dist = damerauLevenshteinBounded(q, tok, maxDist)
                    val s = when (dist) {
                        0 -> 600
                        1 -> 340
                        2 -> 220
                        else -> 0
                    }
                    if (s > best) best = s
                }
                if (best == 0 && title.length <= 28) {
                    val fullDist = damerauLevenshteinBounded(q, title, 2)
                    best = when (fullDist) {
                        1 -> 300
                        2 -> 180
                        else -> 0
                    }
                }
                best
            }
            else -> 0
        }
    }

    private fun buildAcronym(title: String): String {
        val parts = title.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        if (parts.size < 2) return ""
        return parts.joinToString("") { it.first().toString() }
    }

    fun damerauLevenshteinBounded(a: String, b: String, maxDist: Int): Int {
        if (a == b) return 0
        if (kotlin.math.abs(a.length - b.length) > maxDist) return maxDist + 1
        val m = a.length
        val n = b.length
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j
        for (i in 1..m) {
            var rowMin = Int.MAX_VALUE
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var value = minOf(
                    dp[i - 1][j] + 1,
                    dp[i][j - 1] + 1,
                    dp[i - 1][j - 1] + cost
                )
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    value = minOf(value, dp[i - 2][j - 2] + 1)
                }
                dp[i][j] = value
                if (value < rowMin) rowMin = value
            }
            if (rowMin > maxDist) return maxDist + 1
        }
        return if (dp[m][n] <= maxDist) dp[m][n] else maxDist + 1
    }

    fun pushHistory(current: List<String>, rawQuery: String, maxItems: Int = MAX_HISTORY_ITEMS): List<String> {
        val q = rawQuery.trim().take(64)
        if (q.length < 2) return current.take(maxItems)
        val out = mutableListOf(q)
        for (item in current) {
            if (!item.equals(q, ignoreCase = true) && out.size < maxItems) {
                out.add(item)
            }
        }
        return out
    }

    fun parseHistoryJson(rawJson: String?): List<String> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(rawJson)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val v = arr.optString(i, "").trim()
                if (v.isNotEmpty() && out.size < MAX_HISTORY_ITEMS) out.add(v)
            }
            out
        }.getOrDefault(emptyList())
    }

    fun serializeHistoryJson(items: List<String>): String {
        val arr = JSONArray()
        for (item in items.take(MAX_HISTORY_ITEMS)) {
            val v = item.trim()
            if (v.isNotEmpty()) arr.put(v)
        }
        return arr.toString()
    }

    fun loadHistory(prefs: SharedPreferences, isDuress: Boolean): List<String> {
        if (isDuress) return emptyList()
        return parseHistoryJson(prefs.getString(KEY_HISTORY_JSON, null))
    }

    fun saveHistoryQuery(prefs: SharedPreferences, query: String, isDuress: Boolean) {
        if (isDuress) return
        val next = pushHistory(loadHistory(prefs, false), query)
        prefs.edit().putString(KEY_HISTORY_JSON, serializeHistoryJson(next)).apply()
    }

    fun clearHistory(prefs: SharedPreferences) {
        prefs.edit().remove(KEY_HISTORY_JSON).apply()
    }

    fun buildDefaultEntries(presetPairs: List<Pair<String, String>> = emptyList()): List<SearchEntry> {
        val base = mutableListOf(
            SearchEntry("set_sleep", "Sleep Timer", "Auto-pause & fade out audio", CAT_SETTINGS, "timer bedtime fade sleep", "sheet", "sleep", false, true),
            SearchEntry("set_extradim", "Extra Dim", "Ultra-low night screen overlay", CAT_SETTINGS, "night dim brightness screen", "sheet", "extradim", false, true),
            SearchEntry("set_eq", "5-Band Equalizer", "Bass boost & hardware EQ", CAT_SETTINGS, "audio sound eq bass", "sheet", "eq", false, true),
            SearchEntry("set_bt", "Bluetooth Device Rules", "Per-headset volume & presets", CAT_SETTINGS, "headset bt earbuds audio", "sheet", "bt", false, true),
            SearchEntry("set_perapp", "Per-App Rules", "Auto-hide or switch presets by app", CAT_SETTINGS, "exclusion games youtube", "sheet", "perapp", false, true),
            SearchEntry("set_handle", "Edge Handle Controls", "Opacity, auto-dim & OLED shift", CAT_SETTINGS, "slider handle edge pill", "sheet", "handle", false, true),
            SearchEntry("set_safety", "Headphone Safety Cap", "Hard ceiling to protect hearing", CAT_SETTINGS, "hearing cap max volume protect", "sheet", "safety", false, true),
            SearchEntry("set_backup", "Backup & Restore JSON", "Export, validate & rollback", CAT_SETTINGS, "export import json reset", "sheet", "backup", false, false),
            SearchEntry("set_perms", "Permissions & Autostart", "Overlay, accessibility & boot recovery", CAT_SETTINGS, "boot fgs autostart battery fix", "tab", "4:1", false, true),
            SearchEntry("toggle_overlay", "Overlay Service On/Off", "Start or stop the floating volume handle", CAT_SETTINGS, "overlay service power toggle on off", "action", "toggle_overlay", false, true),
            SearchEntry("set_sketch", "Ferrite Sketch", "Drawing & annotation canvas", CAT_LIBRARY, "draw sketch canvas annotate", "activity", "sketch", false, false),
            SearchEntry("set_gamehub", "Game Hub", "Crosshair, Touch-Lock & mini-games", CAT_LIBRARY, "game crosshair touch lock", "activity", "gamehub", false, false),
            SearchEntry("lib_vault", "Unified Library", "Saved notes, images & snapshots", CAT_LIBRARY, "library vault saved media", "tab", "2:0:library", false, false),
            SearchEntry("files_browser", "Files & Archives", "Browse ZIP, 7z & device storage", CAT_FILES, "files zip archive extract storage", "tab", "2:2", false, false),
            SearchEntry("files_cleaner", "Storage Cleaner", "Prune staging & temp caches", CAT_FILES, "clean cache space disk", "tab", "2:0:disk", false, false),
            SearchEntry("ai_chat", "Local AI Chat", "Offline chat & reasoning", CAT_AI, "llm ai chat prompt assistant", "tab", "1", true, false),
            SearchEntry("ai_models", "Storage → Models", "Download, load & tune local models", CAT_AI, "gguf litert model download ram", "tab", "2:0:models", true, false)
        )
        for ((pid, pname) in presetPairs) {
            base.add(
                SearchEntry(
                    id = "preset_$pid",
                    title = pname,
                    subtitle = "Apply preset",
                    category = CAT_PRESETS,
                    keywords = "preset apply profile $pname",
                    targetType = "preset",
                    targetId = pid,
                    requiresFullEdition = false,
                    duressSafe = false
                )
            )
        }
        return base
    }
}

/**
 * In-app Global Search bottom sheet wired to Header Slot 1.
 * Includes predictive back dismissal (API 33+) and AMOLED/Light styling.
 */
class HeaderSearchSheet(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val isDarkProvider: () -> Boolean,
    private val presetPairsProvider: () -> List<Pair<String, String>>,
    private val onSelectHit: (HeaderSearchIndex.SearchEntry) -> Unit
) {
    private var activeDialog: Dialog? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var selectedCategory: String = HeaderSearchIndex.CAT_ALL

    fun show() {
        dismiss()
        val dark = isDarkProvider()
        val duress = AppLockManager.isDuressSessionActive()
        val bgHex = if (dark) "#0E0E12" else "#FFFFFF"
        val strokeHex = if (dark) "#262D40" else "#E2E8F0"
        val textHex = if (dark) "#F2F2F5" else "#0F172A"
        val mutedHex = if (dark) "#94A3B8" else "#64748B"
        val accentHex = if (dark) "#06B6D4" else "#0891B2"
        val fieldHex = if (dark) "#000000" else "#F8FAFC"

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadii = floatArrayOf(dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), 0f, 0f, 0f, 0f)
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(activity).apply {
            text = "Search Ferrite"
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(activity).apply {
            text = "Close"
            setTextColor(Color.parseColor(accentHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(4), dp(8))
            setOnClickListener { dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        val searchBox = EditText(activity).apply {
            hint = "Search settings, presets, files, AI..."
            setHintTextColor(Color.parseColor(mutedHex))
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(fieldHex))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        root.addView(searchBox)

        val cats = HeaderSearchIndex.availableCategories(BuildConfig.IS_FULL_EDITION, duress)
        if (!cats.contains(selectedCategory)) selectedCategory = HeaderSearchIndex.CAT_ALL

        val chipRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(6))
        }
        val chipScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        root.addView(chipScroll)

        val historyRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val historyScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(historyRow)
        }
        root.addView(historyScroll)

        val resultsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val resultsScroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(320)
            )
            addView(resultsContainer)
        }
        root.addView(resultsScroll)

        val allEntries = HeaderSearchIndex.buildDefaultEntries(
            if (duress) emptyList() else presetPairsProvider()
        )

        lateinit var renderAll: () -> Unit

        fun renderChips() {
            chipRow.removeAllViews()
            for (cat in cats) {
                val active = cat == selectedCategory
                val chip = TextView(activity).apply {
                    text = cat
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor(if (active) "#000000" else mutedHex))
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (active) accentHex else fieldHex))
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), Color.parseColor(if (active) accentHex else strokeHex))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        selectedCategory = cat
                        renderAll()
                    }
                }
                chipRow.addView(chip)
            }
        }

        fun renderHistory() {
            historyRow.removeAllViews()
            val items = HeaderSearchIndex.loadHistory(prefs, duress)
            if (items.isEmpty() || searchBox.text.toString().isNotBlank()) {
                historyScroll.visibility = View.GONE
                return
            }
            historyScroll.visibility = View.VISIBLE
            for (h in items) {
                val chip = TextView(activity).apply {
                    text = "↺ $h"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(Color.parseColor(mutedHex))
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(fieldHex))
                        cornerRadius = dp(10).toFloat()
                        setStroke(dp(1), Color.parseColor(strokeHex))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        searchBox.setText(h)
                        searchBox.setSelection(h.length)
                    }
                }
                historyRow.addView(chip)
            }
            val clearChip = TextView(activity).apply {
                text = "Clear"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.parseColor(accentHex))
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    HeaderSearchIndex.clearHistory(prefs)
                    renderHistory()
                }
            }
            historyRow.addView(clearChip)
        }

        fun renderResults() {
            resultsContainer.removeAllViews()
            val q = searchBox.text?.toString().orEmpty()
            val hits = HeaderSearchIndex.filterAndRank(
                entries = allEntries,
                query = q,
                category = selectedCategory,
                isFullEdition = BuildConfig.IS_FULL_EDITION,
                isDuress = duress
            )
            if (hits.isEmpty()) {
                resultsContainer.addView(TextView(activity).apply {
                    text = "No matches for \"$q\""
                    setTextColor(Color.parseColor(mutedHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(8), dp(24), dp(8), dp(24))
                    gravity = Gravity.CENTER
                })
                return
            }
            for (hit in hits) {
                val e = hit.entry
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(fieldHex))
                        cornerRadius = dp(10).toFloat()
                        setStroke(dp(1), Color.parseColor(strokeHex))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        if (q.trim().length >= 2) {
                            HeaderSearchIndex.saveHistoryQuery(prefs, q, duress)
                        }
                        dismiss()
                        onSelectHit(e)
                    }
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = e.title
                    setTextColor(Color.parseColor(textHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.DEFAULT_BOLD
                })
                col.addView(TextView(activity).apply {
                    text = e.subtitle
                    setTextColor(Color.parseColor(mutedHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                })
                val badge = TextView(activity).apply {
                    text = e.category.uppercase(Locale.US)
                    setTextColor(Color.parseColor(accentHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                }
                row.addView(col)
                row.addView(badge)
                resultsContainer.addView(row)
            }
        }

        renderAll = {
            renderChips()
            renderHistory()
            renderResults()
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                renderHistory()
                renderResults()
            }
        })

        renderAll()
        dialog.setContentView(root)
        dialog.window?.let { win ->
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.setGravity(Gravity.BOTTOM)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback { dismiss() }
            backCallback = cb
            dialog.setOnDismissListener {
                runCatching {
                    activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                }
                if (activeDialog === dialog) activeDialog = null
            }
            runCatching {
                activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    cb
                )
            }
        } else {
            dialog.setOnDismissListener {
                if (activeDialog === dialog) activeDialog = null
            }
        }

        activeDialog = dialog
        dialog.show()
    }

    fun dismiss() {
        val dlg = activeDialog
        activeDialog = null
        val cb = backCallback
        backCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && cb != null) {
            runCatching {
                activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            }
        }
        if (dlg != null && dlg.isShowing) {
            runCatching { dlg.dismiss() }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            activity.resources.displayMetrics
        ).toInt()
    }
}
