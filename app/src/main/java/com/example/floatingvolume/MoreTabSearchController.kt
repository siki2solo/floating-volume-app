package com.example.floatingvolume

import android.view.View
import java.util.Locale

/**
 * Pure-Kotlin sticky search keyword matcher & visual highlight pulse helper
 * powering MoreTabController real-time section filtering.
 */
object MoreTabSearchController {

    fun matchesQuery(keywords: String, rawQuery: String): Boolean {
        val q = rawQuery.trim().lowercase(Locale.US)
        if (q.isEmpty()) return true
        val hay = keywords.lowercase(Locale.US)
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return tokens.all { hay.contains(it) }
    }

    fun filterIndices(keywordEntries: List<String>, rawQuery: String): List<Int> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return keywordEntries.indices.toList()
        val matched = mutableListOf<Int>()
        keywordEntries.forEachIndexed { idx, kw ->
            if (matchesQuery(kw, q)) matched.add(idx)
        }
        return matched
    }

    fun pulseHighlightView(target: View?) {
        target ?: return
        target.animate().cancel()
        target.alpha = 0.65f
        target.animate().alpha(1f).setDuration(220L).start()
    }
}
