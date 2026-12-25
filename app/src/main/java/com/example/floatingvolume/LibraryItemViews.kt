package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File

/**
 * Unified zero-duplication Library UI (Docs, Images, Video, Audio, AI Gen).
 * Enforces strict empty decoy state during AppLockManager.isDuressSessionActive().
 */
class LibraryItemViews(
    private val context: Context,
    private val libraryStore: LibraryStore,
    private val isDark: Boolean,
    private val isFullFlavor: Boolean,
    private val onSendToChat: (LibraryEntry) -> Unit = {},
    private val onOpenInSketch: (LibraryEntry) -> Unit = {}
) {
    private var selectedCategory: LibraryCategory? = null
    private var searchQuery: String = ""
    private var favoritesOnly: Boolean = false
    private var privateVaultMode: Boolean = false
    private var sortMode: LibrarySortMode = LibrarySortMode.NEWEST
    private var gridMode: Boolean = false
    private var listContainer: LinearLayout? = null

    fun buildView(): LinearLayout {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (isDark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        // Search input
        val etSearch = EditText(context).apply {
            hint = "Search Docs, Images, Video, Audio, AI Gen..."
            setTextColor(fg)
            setHintTextColor(muted)
            textSize = 13f
            minHeight = dp(48)
            background = GradientDrawable().apply {
                setColor(card)
                setStroke(dp(1), border)
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty()
                    refreshList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(etSearch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) })

        // Category pills (All + 5 categories)
        val catScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val catRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun addCatPill(label: String, cat: LibraryCategory?) {
            catRow.addView(Button(context).apply {
                text = label
                textSize = 11f
                minHeight = dp(48)
                setTextColor(if (selectedCategory == cat) Color.WHITE else fg)
                setBackgroundColor(if (selectedCategory == cat) accent else card)
                setOnClickListener {
                    selectedCategory = cat
                    refreshList()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) })
        }
        addCatPill("All", null)
        LibraryCategory.values().forEach { addCatPill(it.label, it) }
        catScroll.addView(catRow)
        root.addView(catScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        // Controls row: Favorites, Sort, Grid/List, Private Vault
        val ctrlRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val btnFav = Button(context).apply {
            text = "★ Fav"
            textSize = 11f
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener {
                favoritesOnly = !favoritesOnly
                text = if (favoritesOnly) "★ On" else "★ Fav"
                refreshList()
            }
        }
        val btnSort = Button(context).apply {
            text = sortMode.label
            textSize = 11f
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener {
                val all = LibrarySortMode.values()
                sortMode = all[(sortMode.ordinal + 1) % all.size]
                text = sortMode.label
                refreshList()
            }
        }
        val btnLayout = Button(context).apply {
            text = "List"
            textSize = 11f
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener {
                gridMode = !gridMode
                text = if (gridMode) "Grid" else "List"
                refreshList()
            }
        }
        val btnVault = Button(context).apply {
            text = "Vault"
            textSize = 11f
            minHeight = dp(48)
            setTextColor(fg)
            setBackgroundColor(card)
            setOnClickListener {
                if (AppLockManager.isDuressSessionActive()) {
                    FerriteBannerHost.show(context, "Vault empty", tone = FerriteBannerHost.Tone.INFO, isDark = isDark)
                    return@setOnClickListener
                }
                privateVaultMode = !privateVaultMode
                text = if (privateVaultMode) "Vault*" else "Vault"
                refreshList()
            }
        }
        listOf(btnFav, btnSort, btnLayout, btnVault).forEach {
            ctrlRow.addView(it, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        }
        root.addView(ctrlRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) })

        val itemsBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        listContainer = itemsBox
        root.addView(itemsBox)

        refreshList()
        return root
    }

    fun refreshList() {
        val box = listContainer ?: return
        box.removeAllViews()
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (isDark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        if (AppLockManager.isDuressSessionActive()) {
            box.addView(TextView(context).apply {
                text = "Library is empty."
                setTextColor(muted)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(28), dp(16), dp(28))
            })
            return
        }

        val items = libraryStore.query(
            category = selectedCategory,
            searchQuery = searchQuery,
            favoritesOnly = favoritesOnly,
            includePrivate = privateVaultMode,
            privateOnly = privateVaultMode,
            sortMode = sortMode
        )

        if (items.isEmpty()) {
            box.addView(TextView(context).apply {
                text = "No matching items yet. Exports from Sketch, Smart Screenshot, Chat, and Game Hub register here automatically without duplicating files."
                setTextColor(muted)
                textSize = 12f
                setPadding(dp(12), dp(20), dp(12), dp(20))
            })
            return
        }

        items.forEach { entry ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(card)
                    setStroke(dp(1), border)
                    cornerRadius = dp(10).toFloat()
                }
            }
            val topLine = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            topLine.addView(TextView(context).apply {
                text = "${if (entry.isFavorite) "★ " else ""}${entry.title}"
                setTextColor(fg)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            topLine.addView(TextView(context).apply {
                text = entry.category.label
                setTextColor(accent)
                textSize = 10f
            })
            row.addView(topLine)

            val metaParts = mutableListOf(entry.sourceModule, LocalModelManager.formatSize(entry.sizeBytes))
            if (entry.ragIndexed) metaParts.add("RAG · ${entry.ragChunkCount} chunks")
            if (entry.durationMs > 0L) metaParts.add("${entry.durationMs / 1000L}s")
            row.addView(TextView(context).apply {
                text = metaParts.joinToString(" · ")
                setTextColor(muted)
                textSize = 11f
                fontFeatureSettings = "tnum"
                setPadding(0, dp(2), 0, dp(6))
            })

            val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(Button(context).apply {
                text = if (entry.isFavorite) "Unfav" else "Fav"
                textSize = 11f
                minHeight = dp(48)
                setTextColor(fg)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    libraryStore.setFavorite(entry.canonicalPathOrUri, !entry.isFavorite)
                    refreshList()
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            if (isFullFlavor) {
                actions.addView(Button(context).apply {
                    text = "Chat"
                    textSize = 11f
                    minHeight = dp(48)
                    setTextColor(accent)
                    setBackgroundColor(Color.TRANSPARENT)
                    setOnClickListener { onSendToChat(entry) }
                }, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            if (entry.category == LibraryCategory.IMAGES) {
                actions.addView(Button(context).apply {
                    text = "Sketch"
                    textSize = 11f
                    minHeight = dp(48)
                    setTextColor(fg)
                    setBackgroundColor(Color.TRANSPARENT)
                    setOnClickListener { onOpenInSketch(entry) }
                }, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            actions.addView(Button(context).apply {
                text = "Share"
                textSize = 11f
                minHeight = dp(48)
                setTextColor(fg)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { shareEntry(entry) }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            row.addView(actions)

            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
    }

    private fun shareEntry(entry: LibraryEntry) {
        if (AppLockManager.isDuressSessionActive()) return
        runCatching {
            val uri = if (entry.canonicalPathOrUri.startsWith("content://")) {
                Uri.parse(entry.canonicalPathOrUri)
            } else {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(entry.canonicalPathOrUri))
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = entry.mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share ${entry.title}"))
        }
    }
}
