package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.floatingvolume.sketch.SketchMiniActivity
import java.io.File

enum class StorageHubSubTab(val index: Int, val label: String) {
    MODELS(0, "Models"),
    CATALOG(1, "Catalog & Queue"),
    LIBRARY(2, "Library"),
    DISK(3, "Disk & Cleanup")
}

/**
 * Unified 4-sub-tab Storage Hub hosted in the 6th bottom tab.
 * In full flavor all 4 sub-tabs are active; in core flavor Models & Catalog show an
 * honest Lite notice while Library & Disk & Cleanup remain 100% functional.
 */
class StorageHubController(
    private val context: Context,
    private val container: LinearLayout,
    private val isDark: Boolean,
    private val isFullFlavor: Boolean,
    private val orchestrator: AsmModelOrchestrator,
    private val modelManager: LocalModelManager
) {
    private var activeTab: StorageHubSubTab = StorageHubSubTab.MODELS
    private var catalogFilter: String = "All"
    private var bodyBox: LinearLayout? = null
    private val tabButtons = mutableMapOf<StorageHubSubTab, Button>()

    fun render(initialTab: StorageHubSubTab = activeTab) {
        activeTab = initialTab
        container.removeAllViews()
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val bg = if (isDark) Color.parseColor("#000000") else Color.parseColor("#F8FAFC")
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        container.setBackgroundColor(bg)
        container.setPadding(dp(12), dp(12), dp(12), dp(12))

        val title = TextView(context).apply {
            text = "Storage Hub"
            setTextColor(fg)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(context).apply {
            text = if (isFullFlavor) {
                "Models · Catalog · Unified Library · Disk & Cleanup"
            } else {
                "Core Lite · Unified Library & Disk Cleanup"
            }
            setTextColor(muted)
            textSize = 11f
            setPadding(0, dp(2), 0, dp(10))
        }
        container.addView(title)
        container.addView(subtitle)

        // 4-pill sub-tab switcher
        val pillScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val pillRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        tabButtons.clear()
        StorageHubSubTab.values().forEach { tab ->
            val btn = Button(context).apply {
                text = tab.label
                textSize = 11f
                minHeight = dp(48)
                setTextColor(if (tab == activeTab) Color.WHITE else fg)
                setBackgroundColor(if (tab == activeTab) accent else card)
                setOnClickListener { switchTab(tab) }
            }
            tabButtons[tab] = btn
            pillRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(6) })
        }
        pillScroll.addView(pillRow)
        container.addView(pillScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(10) })

        val scroll = ScrollView(context)
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        bodyBox = content
        scroll.addView(content)
        container.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        renderActiveTabBody()
    }

    fun switchTab(tab: StorageHubSubTab) {
        activeTab = tab
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")
        tabButtons.forEach { (k, btn) ->
            btn.setTextColor(if (k == activeTab) Color.WHITE else fg)
            btn.setBackgroundColor(if (k == activeTab) accent else card)
        }
        renderActiveTabBody()
    }

    private fun renderActiveTabBody() {
        val box = bodyBox ?: return
        box.removeAllViews()
        when (activeTab) {
            StorageHubSubTab.MODELS -> renderModelsTab(box)
            StorageHubSubTab.CATALOG -> renderCatalogTab(box)
            StorageHubSubTab.LIBRARY -> renderLibraryTab(box)
            StorageHubSubTab.DISK -> renderDiskTab(box)
        }
    }

    private fun makeCard(): LinearLayout {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val card = if (isDark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (isDark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(card)
                setStroke(dp(1), border)
                cornerRadius = dp(10).toFloat()
            }
        }
    }

    private fun renderCoreLiteCard(box: LinearLayout) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val c = makeCard()
        c.addView(TextView(context).apply {
            text = "Core Lite — local AI excluded"
            setTextColor(fg)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        c.addView(TextView(context).apply {
            text = "Core Edition ships zero local AI runtimes or native .so weights. Use the Library and Disk & Cleanup tabs here freely, or switch to the Full AI APK for local models."
            setTextColor(muted)
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        })
        box.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun renderModelsTab(box: LinearLayout) {
        if (!isFullFlavor) {
            renderCoreLiteCard(box)
            return
        }
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        if (AppLockManager.isDuressSessionActive()) {
            box.addView(TextView(context).apply {
                text = "No models installed."
                setTextColor(muted)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(28), dp(16), dp(28))
            })
            return
        }

        val installed = modelManager.listInstalledModels()
        // Active Slots Card
        val slotsCard = makeCard()
        slotsCard.addView(TextView(context).apply {
            text = "Active Runtime Slots"
            setTextColor(accent)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        })
        slotsCard.addView(TextView(context).apply {
            text = orchestrator.getRuntimeCapabilitiesReadout()
            setTextColor(muted)
            textSize = 11f
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(6))
        })
        val btnCompare = Button(context).apply {
            text = "Sequential A/B Compare"
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setBackgroundColor(accent)
            setOnClickListener { ModelCompareSheet.show(context, installed, isDark, orchestrator) }
        }
        slotsCard.addView(btnCompare)
        box.addView(slotsCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        if (installed.isEmpty()) {
            val emptyCard = makeCard()
            emptyCard.addView(TextView(context).apply {
                text = "No local models downloaded yet. Open Catalog & Queue to browse verified models or paste a direct https:// URL."
                setTextColor(muted)
                textSize = 12f
            })
            box.addView(emptyCard)
            return
        }

        installed.forEach { m ->
            val file = File(m.path)
            val meta = LocalModelManager.inspectModelFile(file)
            val c = makeCard()
            c.addView(TextView(context).apply {
                text = m.name
                setTextColor(fg)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            })
            c.addView(TextView(context).apply {
                text = "${LocalModelManager.formatSize(m.sizeBytes)} · ${meta.quantLabel} · ${meta.chipTag.label} · ${meta.capabilities.ramTierGb}GB tier"
                setTextColor(muted)
                textSize = 11f
                fontFeatureSettings = "tnum"
            })
            if (meta.warning.isNotBlank()) {
                c.addView(TextView(context).apply {
                    text = meta.warning
                    setTextColor(Color.parseColor("#F59E0B"))
                    textSize = 11f
                })
            }
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(context).apply {
                text = "Studio Tune"
                minHeight = dp(48)
                textSize = 11f
                setTextColor(accent)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    ModelStudioSheet.show(
                        context = context,
                        modelTitle = m.name,
                        modelKey = m.name,
                        format = meta.format,
                        capabilities = meta.capabilities,
                        isDark = isDark,
                        orchestrator = orchestrator
                    )
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            row.addView(Button(context).apply {
                text = "Delete"
                minHeight = dp(48)
                textSize = 11f
                setTextColor(Color.parseColor("#EF4444"))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    if (file.delete()) {
                        FerriteBannerHost.show(context, "Deleted ${m.name}", tone = FerriteBannerHost.Tone.INFO, isDark = isDark)
                        renderActiveTabBody()
                    }
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
            c.addView(row)
            box.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }

    private fun renderCatalogTab(box: LinearLayout) {
        if (!isFullFlavor) {
            renderCoreLiteCard(box)
            return
        }
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        // BYOM Tightened URL importer
        val byomCard = makeCard()
        byomCard.addView(TextView(context).apply {
            text = "BYOM Direct URL Import (HTTPS or localhost only)"
            setTextColor(accent)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        })
        val etUrl = EditText(context).apply {
            hint = "https://.../model.gguf or http://localhost:8080/..."
            setTextColor(fg)
            setHintTextColor(muted)
            textSize = 12f
            minHeight = dp(48)
        }
        val etSha = EditText(context).apply {
            hint = "Optional expected SHA-256 (64 hex chars)"
            setTextColor(fg)
            setHintTextColor(muted)
            textSize = 12f
            minHeight = dp(48)
        }
        byomCard.addView(etUrl)
        byomCard.addView(etSha)
        byomCard.addView(Button(context).apply {
            text = "Validate & Queue Download"
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setBackgroundColor(accent)
            setOnClickListener {
                val url = etUrl.text.toString().trim()
                val sha = etSha.text.toString().trim()
                if (!ModelUrlPolicy.isValidOptionalSha256(sha)) {
                    FerriteBannerHost.show(context, "Invalid SHA-256 hex format", tone = FerriteBannerHost.Tone.ERROR, isDark = isDark)
                    return@setOnClickListener
                }
                val fileName = ModelUrlPolicy.sanitizeLocalFileName(url.substringAfterLast('/'))
                modelManager.downloadModelFromUrl(
                    fileName = fileName,
                    urlString = url,
                    onProgress = { _, _ -> },
                    onComplete = { ok, msg ->
                        FerriteBannerHost.show(context, msg, tone = if (ok) FerriteBannerHost.Tone.SUCCESS else FerriteBannerHost.Tone.ERROR, isDark = isDark)
                    }
                )
            }
        })
        box.addView(byomCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val filters = listOf("All", "Chat", "Vision", "Tools", "Embed", "Voice", "NPU")
        val chipScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val chipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        filters.forEach { f ->
            chipRow.addView(Button(context).apply {
                text = f
                textSize = 11f
                minHeight = dp(48)
                setTextColor(if (catalogFilter == f) Color.WHITE else fg)
                setBackgroundColor(if (catalogFilter == f) accent else Color.TRANSPARENT)
                setOnClickListener {
                    catalogFilter = f
                    renderActiveTabBody()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) })
        }
        chipScroll.addView(chipRow)
        box.addView(chipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) })

        val soc = orchestrator.getSocTopology()
        val presets = LocalModelManager.CURATED_PRESETS.filter { p ->
            when (catalogFilter) {
                "Vision" -> p.supportsVision
                "Tools" -> p.supportsTools
                "Embed" -> p.engineRoute == EngineRoute.MEDIAPIPE_EMBEDDER
                "Voice" -> p.roleTag.contains("Voice", ignoreCase = true)
                "NPU" -> p.chipTag != ChipTargetTag.GENERIC.id
                "Chat" -> p.engineRoute != EngineRoute.MEDIAPIPE_EMBEDDER && !p.roleTag.contains("Voice", ignoreCase = true)
                else -> true
            }
        }
        presets.forEach { preset ->
            val c = makeCard()
            c.addView(TextView(context).apply {
                text = preset.title
                setTextColor(fg)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            })
            val chipNote = if (preset.chipTag != ChipTargetTag.GENERIC.id) " · ${preset.chipTag}" else ""
            c.addView(TextView(context).apply {
                text = "${preset.roleTag} · ~${preset.estimatedRamMb} MB RAM$chipNote"
                setTextColor(accent)
                textSize = 11f
                fontFeatureSettings = "tnum"
            })
            c.addView(TextView(context).apply {
                text = preset.capabilities
                setTextColor(muted)
                textSize = 11f
                setPadding(0, dp(2), 0, dp(6))
            })
            if (preset.mirrorUrls.isNotEmpty()) {
                c.addView(Button(context).apply {
                    text = "Download (${preset.sizeLabel})"
                    minHeight = dp(48)
                    setTextColor(Color.WHITE)
                    setBackgroundColor(accent)
                    setOnClickListener {
                        modelManager.downloadModelAsync(
                            preset = preset,
                            onProgress = { _, _ -> },
                            onComplete = { ok, msg ->
                                FerriteBannerHost.show(context, msg, tone = if (ok) FerriteBannerHost.Tone.SUCCESS else FerriteBannerHost.Tone.ERROR, isDark = isDark)
                            }
                        )
                    }
                })
            } else if (preset.hfPageUrl.isNotBlank()) {
                c.addView(Button(context).apply {
                    text = "Open HF Card (Paste URL above)"
                    minHeight = dp(48)
                    setTextColor(fg)
                    setBackgroundColor(Color.TRANSPARENT)
                    setOnClickListener {
                        if (ModelUrlPolicy.isAllowedHfPageUrl(preset.hfPageUrl)) {
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(preset.hfPageUrl))) }
                        }
                    }
                })
            }
            val mismatch = ModelMetadataInspector.estimateChipMismatchWarning(
                ChipTargetTag.values().firstOrNull { it.id == preset.chipTag } ?: ChipTargetTag.GENERIC,
                soc.socName
            )
            if (mismatch.isNotBlank()) {
                c.addView(TextView(context).apply {
                    text = mismatch
                    setTextColor(Color.parseColor("#F59E0B"))
                    textSize = 10f
                })
            }
            box.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }

    private fun renderLibraryTab(box: LinearLayout) {
        val libViews = LibraryItemViews(
            context = context,
            libraryStore = orchestrator.libraryStore,
            isDark = isDark,
            isFullFlavor = isFullFlavor,
            onSendToChat = { entry ->
                FerriteBannerHost.show(context, "Ready in Chat: ${entry.title}", tone = FerriteBannerHost.Tone.INFO, isDark = isDark)
            },
            onOpenInSketch = { entry ->
                runCatching {
                    val intent = Intent(context, SketchMiniActivity::class.java).apply {
                        putExtra(SketchMiniActivity.EXTRA_SOURCE_URI, entry.canonicalPathOrUri)
                    }
                    context.startActivity(intent)
                }
            }
        )
        box.addView(libViews.buildView())
    }

    private fun renderDiskTab(box: LinearLayout) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val fg = if (isDark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (isDark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (isDark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        val modelsBytes = if (isFullFlavor && !AppLockManager.isDuressSessionActive()) dirSize(modelManager.getModelsDir()) else 0L
        val libraryBytes = orchestrator.libraryStore.totalBytes()
        val cacheBytes = dirSize(context.cacheDir)
        val backupsBytes = dirSize(File(context.filesDir, "backups"))
        val tempBytes = dirSize(File(context.cacheDir, "cutouts")) + dirSize(File(context.cacheDir, "speedpaint_frames"))
        val total = (modelsBytes + libraryBytes + cacheBytes + backupsBytes + tempBytes).coerceAtLeast(1L)

        val summary = makeCard()
        summary.addView(TextView(context).apply {
            text = "Storage Breakdown"
            setTextColor(accent)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        })
        // Proportional stacked horizontal bar
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
        fun addSeg(bytes: Long, colorHex: String) {
            val weight = (bytes.toFloat() / total.toFloat()).coerceAtLeast(0.02f)
            bar.addView(android.view.View(context).apply {
                setBackgroundColor(Color.parseColor(colorHex))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight))
        }
        addSeg(modelsBytes, "#06B6D4")
        addSeg(libraryBytes, "#22C55E")
        addSeg(backupsBytes, "#A855F7")
        addSeg(cacheBytes, "#F59E0B")
        addSeg(tempBytes, "#EF4444")
        summary.addView(bar)
        summary.addView(TextView(context).apply {
            text = "Models: ${LocalModelManager.formatSize(modelsBytes)} · Library: ${LocalModelManager.formatSize(libraryBytes)}\nBackups: ${LocalModelManager.formatSize(backupsBytes)} · Cache: ${LocalModelManager.formatSize(cacheBytes)} · Temp: ${LocalModelManager.formatSize(tempBytes)}"
            setTextColor(muted)
            textSize = 11f
            fontFeatureSettings = "tnum"
        })
        box.addView(summary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val cleanCard = makeCard()
        val cbParts = CheckBox(context).apply { text = "Stale .part downloads"; isChecked = true; setTextColor(fg); minHeight = dp(48) }
        val cbCache = CheckBox(context).apply { text = "App thumbnail & temp cache"; isChecked = true; setTextColor(fg); minHeight = dp(48) }
        val cbPrune = CheckBox(context).apply { text = "Prune missing Library index entries"; isChecked = true; setTextColor(fg); minHeight = dp(48) }
        cleanCard.addView(cbParts)
        cleanCard.addView(cbCache)
        cleanCard.addView(cbPrune)
        cleanCard.addView(Button(context).apply {
            text = "Run Safe Cleanup"
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setBackgroundColor(accent)
            setOnClickListener {
                var removed = 0
                if (cbParts.isChecked && isFullFlavor && !AppLockManager.isDuressSessionActive()) {
                    modelManager.getModelsDir().listFiles()?.filter { it.name.endsWith(".part") }?.forEach {
                        if (it.delete()) removed++
                    }
                }
                if (cbCache.isChecked) {
                    removed += cleanDirChildren(File(context.cacheDir, "cutouts"))
                    removed += cleanDirChildren(File(context.cacheDir, "speedpaint_frames"))
                }
                if (cbPrune.isChecked) {
                    removed += orchestrator.libraryStore.pruneMissingFiles()
                }
                FerriteBannerHost.show(context, "Cleanup finished ($removed items processed)", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
                renderActiveTabBody()
            }
        })
        box.addView(cleanCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        return runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    private fun cleanDirChildren(dir: File): Int {
        if (!dir.exists()) return 0
        var count = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.delete()) count++
        }
        return count
    }
}
