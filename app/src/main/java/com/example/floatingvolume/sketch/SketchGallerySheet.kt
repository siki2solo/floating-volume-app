package com.example.floatingvolume.sketch

import com.example.floatingvolume.AppLockManager
import android.app.Dialog
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService

/**
 * 2-column visual Saves & Autosaves Gallery, New Canvas preset picker, Search & Favorites ★.
 */
object SketchGallerySheet {

    private enum class GalleryTab { SAVES, FAVORITES, AUTOSAVES, NEW_CANVAS }

    fun show(
        context: Context,
        engine: SketchEngine,
        worker: ExecutorService,
        isDarkTheme: Boolean,
        duressDecoy: Boolean,
        activeProjectId: String?,
        activeProjectName: String,
        newCanvasPreset: String,
        onOpenProject: (meta: SketchStorage.SaveMeta, version: Int) -> Unit,
        onSaveCurrent: (name: String, saveHistory: Boolean, done: () -> Unit) -> Unit,
        onCreateNewCanvas: (w: Int, h: Int, presetName: String) -> Unit,
        onExportProjectZip: (meta: SketchStorage.SaveMeta) -> Unit,
        onExportProjectOra: (meta: SketchStorage.SaveMeta) -> Unit,
        registerDialog: (Dialog) -> Unit
    ) {
        val d = Dialog(context)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val secure = runCatching { AppLockManager.getInstance(context).shouldUseFlagSecure() }.getOrDefault(false)
        if (secure) d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")
        fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()
        fun pill(f: Int, s: Int, r: Float) = GradientDrawable().apply {
            setColor(f); setStroke(dp(1).coerceAtLeast(1), s); cornerRadius = r * context.resources.displayMetrics.density
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(bg, stroke, 16f)
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }

        val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(context).apply {
            text = "Sketch Gallery"
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Button(context).apply {
            text = "Close"; isAllCaps = false; textSize = 11.5f; setTextColor(fg)
            background = pill(card, stroke, 8f); setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { d.dismiss() }
        })
        root.addView(header)

        // Quick Save Row
        val saveRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }
        val nameEt = EditText(context).apply {
            setText(activeProjectName)
            hint = "Project title"
            setTextColor(fg); setHintTextColor(muted); textSize = 12.5f
            background = pill(card, stroke, 8f); setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val histCb = CheckBox(context).apply {
            text = "History"
            setTextColor(muted); textSize = 11f
            isChecked = false
        }
        val saveBtn = Button(context).apply {
            text = "Save"
            isAllCaps = false; textSize = 11.5f; setTextColor(Color.WHITE)
            background = pill(accent, accent, 8f); setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        saveRow.addView(nameEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        saveRow.addView(histCb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        saveRow.addView(saveBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginStart = dp(4) })
        root.addView(saveRow)

        // Filter tabs + Search
        var currentTab = GalleryTab.SAVES
        var searchQuery = ""
        val tabsRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(2), 0, dp(6)) }
        val searchEt = EditText(context).apply {
            hint = "Search sketches..."
            setTextColor(fg); setHintTextColor(muted); textSize = 12f
            background = pill(card, stroke, 8f); setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        root.addView(tabsRow)
        root.addView(searchEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val scroll = ScrollView(context)
        val gridContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(gridContainer)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(390)))

        fun formatRelTime(ms: Long): String {
            val diff = ((System.currentTimeMillis() - ms).coerceAtLeast(0L)) / 1000L
            return when {
                diff < 60L -> "just now"
                diff < 3600L -> "${diff / 60L}m ago"
                diff < 86400L -> "${diff / 3600L}h ago"
                else -> "${diff / 86400L}d ago"
            }
        }

        lateinit var renderContent: () -> Unit

        fun showCardMenuDialog(meta: SketchStorage.SaveMeta) {
            val md = Dialog(context)
            md.requestWindowFeature(Window.FEATURE_NO_TITLE)
            md.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val mCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = pill(bg, stroke, 14f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            mCard.addView(TextView(context).apply {
                text = meta.name; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg); setPadding(0, 0, 0, dp(8))
            })
            fun addOpt(label: String, destructive: Boolean = false, act: () -> Unit) {
                mCard.addView(Button(context).apply {
                    text = label; isAllCaps = false; textSize = 12f; gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(if (destructive) Color.parseColor("#EF4444") else fg)
                    background = pill(card, if (destructive) Color.parseColor("#EF4444") else stroke, 8f)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener { md.dismiss(); act() }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })
            }
            for (v in 1..meta.versionCount.coerceIn(1, 3)) {
                addOpt(if (v == 1) "Open Latest (v1)" else "Restore Backup Version v$v") {
                    d.dismiss(); onOpenProject(meta, v)
                }
            }
            if (!meta.isAutosave) {
                addOpt("Rename") {
                    val rd = Dialog(context); rd.requestWindowFeature(Window.FEATURE_NO_TITLE)
                    rd.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    val rBox = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL; background = pill(bg, stroke, 14f); setPadding(dp(14), dp(12), dp(14), dp(12))
                    }
                    val et = EditText(context).apply { setText(meta.name); setTextColor(fg); background = pill(card, stroke, 8f); setPadding(dp(8), dp(6), dp(8), dp(6)) }
                    rBox.addView(TextView(context).apply { text = "Rename Project"; textSize = 13.5f; setTextColor(fg); setPadding(0, 0, 0, dp(6)) })
                    rBox.addView(et)
                    rBox.addView(Button(context).apply {
                        text = "Save Name"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(accent, accent, 8f)
                        setOnClickListener {
                            SketchStorage.renameProject(context, meta.id, et.text.toString())
                            rd.dismiss(); renderContent()
                        }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
                    rd.setContentView(rBox); registerDialog(rd); rd.show()
                }
                addOpt("Duplicate") { SketchStorage.duplicateProject(context, meta.id); renderContent() }
                if (meta.hasHistory) {
                    addOpt("Clear Undo History (.fsh)") { SketchStorage.clearProjectHistory(context, meta.id); renderContent() }
                }
                addOpt("Export Project ZIP") { d.dismiss(); onExportProjectZip(meta) }
                addOpt("Export OpenRaster (.ora)") { d.dismiss(); onExportProjectOra(meta) }
            }
            addOpt("Delete Project", destructive = true) {
                val cd = Dialog(context); cd.requestWindowFeature(Window.FEATURE_NO_TITLE)
                cd.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val cBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; background = pill(bg, stroke, 14f); setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                cBox.addView(TextView(context).apply {
                    text = "Delete '${meta.name}' permanently?"; textSize = 13.5f; setTextColor(fg); setPadding(0, 0, 0, dp(10))
                })
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(Button(context).apply {
                    text = "Cancel"; isAllCaps = false; setTextColor(fg); background = pill(card, stroke, 8f)
                    setOnClickListener { cd.dismiss() }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                row.addView(Button(context).apply {
                    text = "Delete"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(Color.parseColor("#EF4444"), Color.parseColor("#EF4444"), 8f)
                    setOnClickListener { SketchStorage.deleteProject(context, meta.id, meta.isAutosave); cd.dismiss(); renderContent() }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                cBox.addView(row); cd.setContentView(cBox); registerDialog(cd); cd.show()
            }
            md.setContentView(mCard)
            md.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.86f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            registerDialog(md); md.show()
        }

        renderContent = render@{
            tabsRow.removeAllViews()
            listOf(
                GalleryTab.SAVES to "Saves",
                GalleryTab.FAVORITES to "Fav ★",
                GalleryTab.AUTOSAVES to "Auto",
                GalleryTab.NEW_CANVAS to "+ New"
            ).forEach { (tab, label) ->
                val sel = currentTab == tab
                tabsRow.addView(Button(context).apply {
                    text = label; isAllCaps = false; textSize = 11f
                    setTextColor(if (sel) Color.WHITE else fg)
                    background = pill(if (sel) accent else card, if (sel) accent else stroke, 8f)
                    setPadding(dp(4), dp(2), dp(4), dp(2))
                    setOnClickListener { currentTab = tab; renderContent() }
                }, LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(4) })
            }

            gridContainer.removeAllViews()
            if (currentTab == GalleryTab.NEW_CANVAS) {
                val dm = context.resources.displayMetrics
                val autoW = dm.widthPixels.coerceIn(512, 2400)
                val autoH = dm.heightPixels.coerceIn(512, 2400)
                val presets = listOf(
                    Triple("Auto (Screen Size)", autoW, autoH),
                    Triple("Auto Reduced (Fast RAM)", (autoW * 0.75f).toInt(), (autoH * 0.75f).toInt()),
                    Triple("Square HD (1080x1080)", 1080, 1080),
                    Triple("Portrait Story (1080x1920)", 1080, 1920),
                    Triple("Landscape HD (1920x1080)", 1920, 1080),
                    Triple("Print 2K (2048x2048)", 2048, 2048),
                    Triple("Pixel Art Sprite (64x64)", 64, 64),
                    Triple("Pixel Art Tile (128x128)", 128, 128)
                )
                presets.forEach { (label, pw, ph) ->
                    gridContainer.addView(Button(context).apply {
                        text = "$label · ${pw}x${ph} (${SketchMemoryBudget.formatBytes(pw.toLong() * ph * 8L)} min)"
                        isAllCaps = false; textSize = 12f; gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        setTextColor(fg); background = pill(card, stroke, 10f); setPadding(dp(12), dp(8), dp(12), dp(8))
                        setOnClickListener { d.dismiss(); onCreateNewCanvas(pw, ph, label) }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
                }
                val customRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val cwEt = EditText(context).apply { setText("1080"); hint = "W"; setTextColor(fg); background = pill(card, stroke, 8f); setPadding(dp(8), dp(6), dp(8), dp(6)) }
                val chEt = EditText(context).apply { setText("1080"); hint = "H"; setTextColor(fg); background = pill(card, stroke, 8f); setPadding(dp(8), dp(6), dp(8), dp(6)) }
                val goBtn = Button(context).apply {
                    text = "Create"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(accent, accent, 8f)
                    setOnClickListener {
                        val cw = (cwEt.text.toString().toIntOrNull() ?: 1080).coerceIn(8, 4096)
                        val ch = (chEt.text.toString().toIntOrNull() ?: 1080).coerceIn(8, 4096)
                        d.dismiss(); onCreateNewCanvas(cw, ch, "Manual")
                    }
                }
                customRow.addView(cwEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
                customRow.addView(chEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
                customRow.addView(goBtn)
                gridContainer.addView(customRow)
                return@render
            }

            if (duressDecoy) {
                gridContainer.addView(TextView(context).apply {
                    text = "No saved projects"
                    textSize = 13f; setTextColor(muted); gravity = Gravity.CENTER; setPadding(dp(12), dp(36), dp(12), dp(36))
                })
                return@render
            }

            val all = SketchStorage.listProjects(context, includeAutosaves = currentTab == GalleryTab.AUTOSAVES)
            val filtered = all.filter { m ->
                val tabMatch = when (currentTab) {
                    GalleryTab.SAVES -> !m.isAutosave
                    GalleryTab.FAVORITES -> !m.isAutosave && m.favorite
                    GalleryTab.AUTOSAVES -> m.isAutosave
                    GalleryTab.NEW_CANVAS -> false
                }
                val qMatch = searchQuery.isBlank() || m.name.contains(searchQuery, ignoreCase = true)
                tabMatch && qMatch
            }

            if (filtered.isEmpty()) {
                gridContainer.addView(TextView(context).apply {
                    text = "No sketches match this view"
                    textSize = 13f; setTextColor(muted); gravity = Gravity.CENTER; setPadding(dp(12), dp(32), dp(12), dp(32))
                })
                return@render
            }

            // 2-column card grid
            var i = 0
            while (i < filtered.size) {
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                for (col in 0 until 2) {
                    val item = filtered.getOrNull(i + col)
                    if (item == null) {
                        row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                    } else {
                        val isCur = item.id == activeProjectId && !item.isAutosave
                        val cBox = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            background = pill(card, if (isCur) accent else stroke, 12f)
                            setPadding(dp(8), dp(8), dp(8), dp(8))
                            setOnClickListener { d.dismiss(); onOpenProject(item, 1) }
                        }
                        val thumb = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            setBackgroundColor(Color.parseColor(if (isDarkTheme) "#050508" else "#E2E8F0"))
                        }
                        val tf = SketchStorage.loadThumbnailFile(context, item.id, item.isAutosave)
                        if (tf != null) {
                            worker.execute {
                                val bmp = runCatching { BitmapFactory.decodeFile(tf.absolutePath) }.getOrNull()
                                if (bmp != null) thumb.post { thumb.setImageBitmap(bmp) }
                            }
                        }
                        cBox.addView(thumb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(104)).apply { bottomMargin = dp(6) })

                        val titleRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                        titleRow.addView(TextView(context).apply {
                            text = item.name; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg); maxLines = 1
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        if (!item.isAutosave) {
                            titleRow.addView(TextView(context).apply {
                                text = if (item.favorite) "★" else "☆"
                                textSize = 15f
                                setTextColor(Color.parseColor(if (item.favorite) "#F59E0B" else "#64748B"))
                                setPadding(dp(4), 0, dp(2), 0)
                                setOnClickListener { SketchStorage.toggleFavorite(context, item.id); renderContent() }
                            })
                        }
                        cBox.addView(titleRow)
                        cBox.addView(TextView(context).apply {
                            text = "${item.width}x${item.height} · ${item.layerCount}L · ${SketchMemoryBudget.formatBytes(item.sizeBytes)}"
                            textSize = 10f; typeface = Typeface.MONOSPACE; setTextColor(muted); maxLines = 1
                        })
                        val foot = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, 0) }
                        foot.addView(TextView(context).apply {
                            text = (if (item.isAutosave) "AUTO · " else "v${item.versionCount} · ") + formatRelTime(item.updatedAtMs)
                            textSize = 9.5f; setTextColor(muted); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        foot.addView(Button(context).apply {
                            text = "⋮"; isAllCaps = false; textSize = 13f; setTextColor(fg)
                            background = pill(bg, stroke, 6f); setPadding(dp(6), 0, dp(6), 0)
                            setOnClickListener { showCardMenuDialog(item) }
                        }, LinearLayout.LayoutParams(dp(34), dp(28)))
                        cBox.addView(foot)

                        row.addView(cBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (col == 0) marginEnd = dp(6)
                        })
                    }
                }
                gridContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
                i += 2
            }
        }

        saveBtn.setOnClickListener {
            if (duressDecoy) {
                Toast.makeText(context, "Saved (read-only session)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val n = nameEt.text.toString().trim().ifBlank { "Untitled Sketch" }
            onSaveCurrent(n, histCb.isChecked) { renderContent() }
        }

        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim() ?: ""
                renderContent()
            }
        })

        renderContent()
        d.setContentView(root)
        d.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.95f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        registerDialog(d)
        d.show()
    }
}
