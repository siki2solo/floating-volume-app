package com.example.floatingvolume

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.example.floatingvolume.sketch.SketchMiniActivity
import com.example.floatingvolume.ui.theme.FerriteThemeTokens
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

enum class StorageHubSubTab(val index: Int, val label: String) {
    OVERVIEW(0, "Overview"),
    MODELS(1, "Models"),
    CATALOG(2, "Catalog"),
    LIBRARY(3, "Library"),
    DISK(4, "Disk")
}

/**
 * Unified 5-pill App Storage controller embedded inside Storage → App Storage.
 * Default landing pill is Overview (live RAM + local models + disk summary) with the
 * existing AppStorageManagerController mounted directly underneath.
 * In core flavor, Overview, Library & Disk remain 100% functional while Models & Catalog
 * display an honest Lite notice.
 */
class StorageHubController(
    private val context: Context,
    private val container: LinearLayout,
    private val isDark: Boolean,
    private val isFullFlavor: Boolean,
    private val orchestrator: AsmModelOrchestrator,
    private val modelManager: LocalModelManager,
    private val embedInParentScroll: Boolean = false,
    private val isDarkProvider: (() -> Boolean)? = null,
    private val onOverviewModeChanged: ((Boolean) -> Unit)? = null,
    private val onPickVoiceModelSaf: ((AsrModelPreset) -> Unit)? = null
) {
    private var activeTab: StorageHubSubTab = StorageHubSubTab.OVERVIEW
    private var catalogFilter: String = "All"
    private var bodyBox: LinearLayout? = null
    private val tabButtons = mutableMapOf<StorageHubSubTab, Button>()
    private val voiceFacade by lazy { NeuralVoiceFacade(context.applicationContext) }
    private val voiceModelManager by lazy { VoiceModelManager(context.applicationContext) }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun handleVoiceModelSafUri(preset: AsrModelPreset, uri: Uri) {
        if (AppLockManager.isDuressSessionActive()) return
        FerriteBannerHost.show(context, "Importing ${preset.title}...", tone = FerriteBannerHost.Tone.INFO, isDark = true)
        voiceModelManager.importFromUri(preset, uri) { result ->
            result.onSuccess { resolved ->
                FerriteBannerHost.show(
                    context,
                    "${preset.title} ready (${resolved.location.label}, ${LocalModelManager.formatSize(resolved.validation.totalBytes)})",
                    tone = FerriteBannerHost.Tone.SUCCESS,
                    isDark = true
                )
                renderActiveTabBody()
            }.onFailure { err ->
                FerriteBannerHost.show(
                    context,
                    "Import failed: ${LogScrubber.scrub(err.message ?: "error")}",
                    tone = FerriteBannerHost.Tone.ERROR,
                    isDark = true
                )
            }
        }
    }

    private fun isDarkNow(): Boolean = isDarkProvider?.invoke() ?: isDark

    fun getActiveTab(): StorageHubSubTab = activeTab

    fun render(initialTab: StorageHubSubTab = activeTab) {
        activeTab = initialTab
        container.removeAllViews()
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val dark = isDarkNow()
        val bg = if (dark) Color.parseColor("#000000") else Color.parseColor("#F8FAFC")
        val card = if (dark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (dark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
        val fg = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (dark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

        container.setBackgroundColor(bg)
        container.setPadding(dp(16), dp(10), dp(16), dp(6))

        val title = TextView(context).apply {
            text = "App Storage"
            setTextColor(fg)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(context).apply {
            text = if (isFullFlavor && !AppLockManager.isDuressSessionActive()) {
                "Overview · Models · Catalog · Library · Disk"
            } else if (!isFullFlavor) {
                "Core Lite · RAM Summary · Library · Disk & Cleanup"
            } else {
                "Protected session · Storage overview"
            }
            setTextColor(muted)
            textSize = 11f
            setPadding(0, dp(2), 0, dp(8))
        }
        container.addView(title)
        container.addView(subtitle)

        // 5-pill nested switcher inside App Storage
        val pillScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val pillRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        tabButtons.clear()
        StorageHubSubTab.values().forEach { tab ->
            val selected = tab == activeTab
            val btn = Button(context).apply {
                text = tab.label
                isAllCaps = false
                textSize = 12f
                minWidth = 0
                minHeight = dp(48)
                setPadding(dp(14), 0, dp(14), 0)
                setTextColor(if (selected) Color.WHITE else fg)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(if (selected) accent else card)
                    setStroke(dp(1), if (selected) accent else border)
                }
                setOnClickListener { switchTab(tab) }
            }
            tabButtons[tab] = btn
            pillRow.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(6)
                }
            )
        }
        pillScroll.addView(pillRow)
        container.addView(
            pillScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(10)
            }
        )

        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        bodyBox = content
        if (embedInParentScroll) {
            container.addView(
                content,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            val scroll = ScrollView(context)
            scroll.addView(content)
            container.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        }

        renderActiveTabBody()
    }

    fun switchTab(tab: StorageHubSubTab) {
        activeTab = tab
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val dark = isDarkNow()
        val card = if (dark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (dark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
        val fg = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val accent = if (dark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")
        tabButtons.forEach { (k, btn) ->
            val selected = k == activeTab
            btn.setTextColor(if (selected) Color.WHITE else fg)
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(if (selected) accent else card)
                setStroke(dp(1), if (selected) accent else border)
            }
        }
        renderActiveTabBody()
    }

    private fun renderActiveTabBody() {
        val box = bodyBox ?: return
        box.removeAllViews()
        onOverviewModeChanged?.invoke(activeTab == StorageHubSubTab.OVERVIEW)
        when (activeTab) {
            StorageHubSubTab.OVERVIEW -> renderOverviewTab(box)
            StorageHubSubTab.MODELS -> renderModelsTab(box)
            StorageHubSubTab.CATALOG -> renderCatalogTab(box)
            StorageHubSubTab.LIBRARY -> renderLibraryTab(box)
            StorageHubSubTab.DISK -> renderDiskTab(box)
        }
    }

    private fun renderOverviewTab(box: LinearLayout) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val dark = isDarkNow()
        val fg = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (dark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")
        val duress = AppLockManager.isDuressSessionActive()

        val availRamMb = MemoryCoordinator.availableRamMb(context)
        val availRamLabel = if (availRamMb >= 1024L) {
            String.format(java.util.Locale.US, "%.1f GB free RAM", availRamMb / 1024f)
        } else {
            "${availRamMb} MB free RAM"
        }
        val idleModelGb = if (isFullFlavor && !duress) MemoryCoordinator.idleAiModelRamGb(context) else 0f
        val installedCount = if (isFullFlavor && !duress) modelManager.listInstalledModels().size else 0
        val modelsBytes = if (isFullFlavor && !duress) dirSize(modelManager.getModelsDir()) else 0L
        val libraryBytes = if (!duress) orchestrator.libraryStore.totalBytes() else 0L
        val cacheBytes = dirSize(context.cacheDir)

        val summary = makeCard()
        summary.addView(TextView(context).apply {
            text = if (isFullFlavor) "Local Models & RAM Summary" else "RAM & Storage Summary"
            setTextColor(accent)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        })
        summary.addView(TextView(context).apply {
            text = if (duress) {
                availRamLabel
            } else if (!isFullFlavor) {
                "$availRamLabel · Core Lite (local AI excluded)"
            } else {
                val aiNote = if (idleModelGb > 0f) {
                    String.format(java.util.Locale.US, " · %.1f GB loaded", idleModelGb)
                } else {
                    ""
                }
                "$availRamLabel · $installedCount local model${if (installedCount == 1) "" else "s"}$aiNote"
            }
            setTextColor(fg)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(2))
        })
        summary.addView(TextView(context).apply {
            text = if (duress) {
                "Cache: ${LocalModelManager.formatSize(cacheBytes)}"
            } else if (isFullFlavor) {
                "Models: ${LocalModelManager.formatSize(modelsBytes)} · Library: ${LocalModelManager.formatSize(libraryBytes)} · Cache: ${LocalModelManager.formatSize(cacheBytes)}"
            } else {
                "Library: ${LocalModelManager.formatSize(libraryBytes)} · Cache: ${LocalModelManager.formatSize(cacheBytes)}"
            }
            setTextColor(muted)
            textSize = 11f
            fontFeatureSettings = "tnum"
        })

        val quickRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val jumps = if (isFullFlavor && !duress) {
            listOf(
                "Catalog" to StorageHubSubTab.CATALOG,
                "Library" to StorageHubSubTab.LIBRARY,
                "Clean Temp" to StorageHubSubTab.DISK
            )
        } else {
            listOf(
                "Library" to StorageHubSubTab.LIBRARY,
                "Clean Temp" to StorageHubSubTab.DISK
            )
        }
        jumps.forEachIndexed { idx, (label, dest) ->
            quickRow.addView(Button(context).apply {
                text = label
                isAllCaps = false
                textSize = 11f
                minWidth = 0
                minHeight = dp(48)
                setTextColor(fg)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(if (dark) Color.parseColor("#161A26") else Color.parseColor("#F1F5F9"))
                    setStroke(dp(1), if (dark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0"))
                }
                setOnClickListener { switchTab(dest) }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                if (idx < jumps.lastIndex) marginEnd = dp(6)
            })
        }
        summary.addView(quickRow)
        box.addView(
            summary,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        )
    }

    private fun makeCard(): LinearLayout {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val dark = isDarkNow()
        val card = if (dark) Color.parseColor("#0E0E12") else Color.parseColor("#FFFFFF")
        val border = if (dark) Color.parseColor("#262D40") else Color.parseColor("#E2E8F0")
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
        val dark = isDarkNow()
        val fg = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val c = makeCard()
        c.addView(TextView(context).apply {
            text = "Core Lite — local AI excluded"
            setTextColor(fg)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        c.addView(TextView(context).apply {
            text = "Core Edition ships zero local AI runtimes or native .so weights. Use Overview, Library, and Disk freely here, or switch to the Full AI APK for local models."
            setTextColor(muted)
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        })
        box.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun renderModelsTab(box: LinearLayout) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val dark = isDarkNow()
        val fg = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (dark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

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

        if (!isFullFlavor) {
            renderCoreLiteCard(box)
            renderVoiceAsrSection(box)
            return
        }

        renderVoiceAsrSection(box)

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
                text = "No local LLM models downloaded yet. Open Catalog & Queue to browse verified models or paste a direct https:// URL."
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
        val dark = isDarkNow()
        val fg = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (dark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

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
        val dark = isDarkNow()
        val fg = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#0F172A")
        val muted = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
        val accent = if (dark) Color.parseColor("#06B6D4") else Color.parseColor("#0891B2")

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

    private fun sharedAsrModelsDir(): File =
        File(Environment.getExternalStorageDirectory(), VoiceLabCore.SHARED_ASR_DIR_REL_PATH)

    private fun makeGlassButton(
        label: String,
        textColor: Int,
        fillColor: Int,
        strokeColor: Int,
        onClick: () -> Unit
    ): Button {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            minWidth = 0
            minHeight = dp(48)
            setPadding(dp(10), 0, dp(10), 0)
            setTextColor(textColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(fillColor)
                setStroke(dp(1), strokeColor)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun renderVoiceAsrSection(box: LinearLayout) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        if (AppLockManager.isDuressSessionActive()) {
            box.addView(TextView(context).apply {
                text = "No voice models installed."
                setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(18), dp(16), dp(18))
            })
            return
        }

        val inspected = VoiceLabCore.CURATED_PRESETS.associate { preset ->
            preset.id to voiceModelManager.inspectPreset(preset)
        }
        val readyCount = inspected.values.count { it.second.state == AsrInstallState.READY }
        val activeId = voiceFacade.activeAsrPresetId()
        val slotA = voiceFacade.activeAsrSlotA()
        val slotB = voiceFacade.activeAsrSlotB()

        val headerCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = FerriteThemeTokens.glassCardDrawable(
                density = density,
                radiusDp = 16f,
                denseForReading = true,
                purpleBias = true
            )
        }
        headerCard.addView(TextView(context).apply {
            text = "Voice (ASR)"
            setTextColor(FerriteThemeTokens.ACCENT_PURPLE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        headerCard.addView(TextView(context).apply {
            text = "$readyCount/${VoiceLabCore.CURATED_PRESETS.size} ready · Private noBackup + ${VoiceLabCore.SHARED_ASR_DIR_REL_PATH}"
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(2))
        })
        headerCard.addView(TextView(context).apply {
            text = "Active: ${activeId ?: "Android STT"} · ${voiceFacade.asrSlotSummary()}"
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(4))
        })
        if (!isFullFlavor) {
            headerCard.addView(TextView(context).apply {
                text = "Core Lite: built-in Android STT active. Native Whisper/Vosk/sherpa-onnx downloads are in Full edition."
                setTextColor(FerriteThemeTokens.STATUS_WARNING)
                textSize = 10f
                setPadding(0, 0, 0, dp(6))
            })
        }

        val headerActions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        headerActions.addView(
            makeGlassButton(
                label = "Copy Termux Script",
                textColor = FerriteThemeTokens.TEXT_PRIMARY,
                fillColor = FerriteThemeTokens.SURFACE_INSET,
                strokeColor = FerriteThemeTokens.STROKE_PURPLE_RIM
            ) {
                if (AppLockManager.isDuressSessionActive()) return@makeGlassButton
                val script = VoiceLabCore.buildTermuxSetupScript(activeId ?: "whisper-tiny-q5_1")
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Ferrite ASR Termux Worker", script))
                FerriteBannerHost.show(
                    context,
                    "Copied optional Termux 127.0.0.1:18423 worker script",
                    tone = FerriteBannerHost.Tone.SUCCESS,
                    isDark = true
                )
            },
            LinearLayout.LayoutParams(0, dp(48), 1.3f).apply { marginEnd = dp(6) }
        )
        headerActions.addView(
            makeGlassButton(
                label = "Refresh",
                textColor = FerriteThemeTokens.TEXT_PRIMARY,
                fillColor = FerriteThemeTokens.SURFACE_INSET,
                strokeColor = FerriteThemeTokens.STROKE_BLUE_RIM
            ) { renderActiveTabBody() },
            LinearLayout.LayoutParams(0, dp(48), 0.7f)
        )
        headerCard.addView(headerActions)
        box.addView(
            headerCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        )

        VoiceLabCore.CURATED_PRESETS.forEach { preset ->
            val pair = inspected[preset.id] ?: (AsrStorageLocation.NONE to VoiceLabCore.validatePresetInstall(preset, emptyMap()))
            val loc = pair.first
            val v = pair.second
            val prog = voiceModelManager.getProgress(preset.id)
            val isDownloading = voiceModelManager.isDownloading(preset.id)
            val isCoreBlocked = preset.nativeOnly && !isFullFlavor

            val stateColor = when {
                isCoreBlocked -> FerriteThemeTokens.STATUS_WARNING
                v.state == AsrInstallState.READY -> FerriteThemeTokens.STATUS_SUCCESS
                v.state == AsrInstallState.INCOMPLETE -> FerriteThemeTokens.STATUS_WARNING
                v.state == AsrInstallState.IMPORT_FIRST -> FerriteThemeTokens.ACCENT_PURPLE
                else -> FerriteThemeTokens.TEXT_TERTIARY
            }
            val pkgTag = when (preset.packageType) {
                AsrPackageType.SINGLE_FILE -> "SINGLE"
                AsrPackageType.ZIP_BUNDLE -> "ZIP_BUNDLE"
                AsrPackageType.MULTI_FILE_MANIFEST -> "MULTI_FILE"
            }
            val locTag = when {
                isCoreBlocked -> "Full edition native engine"
                preset.engineKind == EngineKind.LOOPBACK && v.state != AsrInstallState.READY -> "External runner"
                v.state == AsrInstallState.READY -> "${loc.label} · Ready"
                else -> v.state.label
            }
            val isSlotA = slotA == preset.id
            val isSlotB = slotB == preset.id
            val isActive = activeId == preset.id

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = FerriteThemeTokens.glassCardDrawable(
                    density = density,
                    radiusDp = 14f,
                    denseForReading = true,
                    purpleBias = isActive || isSlotB
                )
            }
            card.addView(TextView(context).apply {
                text = preset.title
                setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(TextView(context).apply {
                text = "${preset.family.label} · $pkgTag · ${preset.sizeLabel} · ~${preset.estimatedRamMb} MB · $locTag"
                setTextColor(stateColor)
                textSize = 10f
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setPadding(0, dp(2), 0, dp(2))
            })
            card.addView(TextView(context).apply {
                text = "${preset.languages.joinToString(", ")} · ${preset.notes}"
                setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
                textSize = 11f
                setPadding(0, 0, 0, dp(6))
            })

            if (isDownloading || prog?.phase == AsrDownloadPhase.PAUSED) {
                val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = prog?.percent ?: 0
                }
                card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply { bottomMargin = dp(4) })
                card.addView(TextView(context).apply {
                    val progText = SharedMicFanOutCore.formatDownloadProgressText(
                        downloadedBytes = prog?.downloadedBytes ?: 0L,
                        totalBytes = prog?.totalBytes ?: 0L,
                        speedMbPerSec = prog?.speedMbPerSec ?: 0.0
                    )
                    text = if (prog?.phase == AsrDownloadPhase.PAUSED) {
                        "Paused · $progText"
                    } else {
                        "${prog?.currentFileLabel.orEmpty()} · $progText"
                    }
                    setTextColor(FerriteThemeTokens.ACCENT_CYAN)
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(0, 0, 0, dp(6))
                })
            }

            if (v.state == AsrInstallState.INCOMPLETE && v.missingFiles.isNotEmpty()) {
                card.addView(TextView(context).apply {
                    text = "Missing: ${v.missingFiles.joinToString(", ")}"
                    setTextColor(FerriteThemeTokens.STATUS_WARNING)
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    setPadding(0, 0, 0, dp(6))
                })
            }

            val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row1.addView(
                makeGlassButton(
                    label = if (isSlotA) "Slot A [On]" else "Slot A",
                    textColor = if (isSlotA) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY,
                    fillColor = if (isSlotA) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.SURFACE_INSET,
                    strokeColor = if (isSlotA) FerriteThemeTokens.ACCENT_CYAN else FerriteThemeTokens.STROKE_SUBTLE
                ) {
                    if (AppLockManager.isDuressSessionActive()) return@makeGlassButton
                    voiceFacade.setActiveAsrSlotA(preset.id)
                    renderActiveTabBody()
                },
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) }
            )
            row1.addView(
                makeGlassButton(
                    label = if (isSlotB) "Slot B [On]" else "Slot B",
                    textColor = if (isSlotB) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.TEXT_PRIMARY,
                    fillColor = if (isSlotB) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.SURFACE_INSET,
                    strokeColor = if (isSlotB) FerriteThemeTokens.ACCENT_PURPLE else FerriteThemeTokens.STROKE_SUBTLE
                ) {
                    if (AppLockManager.isDuressSessionActive()) return@makeGlassButton
                    voiceFacade.setActiveAsrSlotB(preset.id)
                    renderActiveTabBody()
                },
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) }
            )
            row1.addView(
                makeGlassButton(
                    label = if (isActive) "Active" else "Use",
                    textColor = if (isActive) FerriteThemeTokens.TEXT_ON_ACCENT else FerriteThemeTokens.ACCENT_BLUE,
                    fillColor = if (isActive) FerriteThemeTokens.ACCENT_BLUE else FerriteThemeTokens.SURFACE_INSET,
                    strokeColor = FerriteThemeTokens.STROKE_BLUE_RIM
                ) {
                    if (AppLockManager.isDuressSessionActive()) return@makeGlassButton
                    voiceFacade.setActiveAsrPresetId(preset.id)
                    renderActiveTabBody()
                },
                LinearLayout.LayoutParams(0, dp(48), 0.9f)
            )
            card.addView(row1)

            val row2 = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, 0)
            }
            val canDownload = !preset.importFirst && !isCoreBlocked
            if (canDownload && v.state != AsrInstallState.READY) {
                val dlLabel = when {
                    isDownloading -> "Pause"
                    prog?.phase == AsrDownloadPhase.PAUSED -> "Resume"
                    else -> "Download"
                }
                row2.addView(
                    makeGlassButton(
                        label = dlLabel,
                        textColor = FerriteThemeTokens.TEXT_ON_ACCENT,
                        fillColor = if (isDownloading) FerriteThemeTokens.STATUS_WARNING else FerriteThemeTokens.ACCENT_CYAN,
                        strokeColor = FerriteThemeTokens.ACCENT_BLUE
                    ) {
                        if (AppLockManager.isDuressSessionActive()) return@makeGlassButton
                        if (isDownloading) {
                            voiceModelManager.pauseDownload(preset.id)
                            renderActiveTabBody()
                        } else {
                            voiceModelManager.startOrResumeDownload(preset, isFullFlavor) { p ->
                                if (p.phase == AsrDownloadPhase.COMPLETE) {
                                    FerriteBannerHost.show(context, "${preset.title} ready in Private storage", tone = FerriteBannerHost.Tone.SUCCESS, isDark = true)
                                    renderActiveTabBody()
                                } else if (p.phase == AsrDownloadPhase.ERROR) {
                                    FerriteBannerHost.show(context, "Download failed: ${p.error ?: "error"}", tone = FerriteBannerHost.Tone.ERROR, isDark = true)
                                    renderActiveTabBody()
                                } else if (p.phase == AsrDownloadPhase.PAUSED || p.phase == AsrDownloadPhase.CANCELLED) {
                                    renderActiveTabBody()
                                } else {
                                    renderActiveTabBody()
                                }
                            }
                        }
                    },
                    LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) }
                )
                if (isDownloading || prog?.phase == AsrDownloadPhase.PAUSED) {
                    row2.addView(
                        makeGlassButton(
                            label = "Cancel",
                            textColor = FerriteThemeTokens.STATUS_ERROR,
                            fillColor = FerriteThemeTokens.SURFACE_INSET,
                            strokeColor = FerriteThemeTokens.STATUS_ERROR
                        ) {
                            if (AppLockManager.isDuressSessionActive()) return@makeGlassButton
                            voiceModelManager.cancelDownload(preset.id)
                            renderActiveTabBody()
                        },
                        LinearLayout.LayoutParams(0, dp(48), 0.75f).apply { marginEnd = dp(4) }
                    )
                }
            } else if (isCoreBlocked) {
                row2.addView(
                    makeGlassButton(
                        label = "Full Edition Only",
                        textColor = FerriteThemeTokens.TEXT_TERTIARY,
                        fillColor = FerriteThemeTokens.SURFACE_INSET,
                        strokeColor = FerriteThemeTokens.STROKE_SUBTLE
                    ) {
                        FerriteBannerHost.show(context, "Install Full edition APK for native ${preset.family.label} downloads", tone = FerriteBannerHost.Tone.INFO, isDark = true)
                    },
                    LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) }
                )
            }

            val importLabel = if (preset.packageType == AsrPackageType.SINGLE_FILE) "Import" else "Import ZIP"
            row2.addView(
                makeGlassButton(
                    label = importLabel,
                    textColor = FerriteThemeTokens.TEXT_PRIMARY,
                    fillColor = FerriteThemeTokens.SURFACE_ELEVATED,
                    strokeColor = FerriteThemeTokens.STROKE_BLUE_RIM
                ) {
                    if (AppLockManager.isDuressSessionActive()) return@makeGlassButton
                    val safCb = onPickVoiceModelSaf
                    if (safCb != null) {
                        safCb(preset)
                    } else {
                        showAsrImportDialog(preset)
                    }
                },
                LinearLayout.LayoutParams(0, dp(48), 0.85f).apply {
                    if (v.state == AsrInstallState.READY || v.state == AsrInstallState.INCOMPLETE) marginEnd = dp(4)
                }
            )
            if (v.state == AsrInstallState.READY || v.state == AsrInstallState.INCOMPLETE) {
                row2.addView(
                    makeGlassButton(
                        label = "Delete",
                        textColor = FerriteThemeTokens.STATUS_ERROR,
                        fillColor = FerriteThemeTokens.SURFACE_INSET,
                        strokeColor = FerriteThemeTokens.STATUS_ERROR
                    ) {
                        voiceModelManager.deletePreset(preset) { deleted ->
                            FerriteBannerHost.show(
                                context,
                                if (deleted) "Deleted ${preset.title}" else "Could not delete ${preset.title}",
                                tone = if (deleted) FerriteBannerHost.Tone.INFO else FerriteBannerHost.Tone.ERROR,
                                isDark = true
                            )
                            renderActiveTabBody()
                        }
                    },
                    LinearLayout.LayoutParams(0, dp(48), 0.7f)
                )
            }
            card.addView(row2)
            box.addView(
                card,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            )
        }
    }

    private fun showAsrImportDialog(preset: AsrModelPreset) {
        if (AppLockManager.isDuressSessionActive()) return
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = FerriteThemeTokens.glassCardDrawable(
                density = density,
                radiusDp = 18f,
                denseForReading = true,
                purpleBias = true
            )
        }
        panel.addView(TextView(context).apply {
            text = "Import ${preset.title}"
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        })
        val hintText = if (preset.packageType == AsrPackageType.SINGLE_FILE) {
            "Local path to ${preset.localEntryName} (copied atomically via .tmp)"
        } else {
            "Local path to .zip archive or extracted folder containing ${preset.requiredFiles.joinToString(", ")}"
        }
        panel.addView(TextView(context).apply {
            text = hintText
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 11f
            setPadding(0, dp(4), 0, dp(8))
        })
        val etPath = EditText(context).apply {
            hint = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), preset.localEntryName).absolutePath
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            setHintTextColor(FerriteThemeTokens.TEXT_TERTIARY)
            textSize = 12f
            minHeight = dp(48)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(FerriteThemeTokens.SURFACE_INSET)
                setStroke(dp(1), FerriteThemeTokens.STROKE_BLUE_RIM)
                cornerRadius = dp(10).toFloat()
            }
        }
        panel.addView(etPath, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            makeGlassButton(
                label = "Cancel",
                textColor = FerriteThemeTokens.TEXT_SECONDARY,
                fillColor = FerriteThemeTokens.SURFACE_INSET,
                strokeColor = FerriteThemeTokens.STROKE_SUBTLE
            ) { dialog.dismiss() },
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) }
        )
        btnRow.addView(
            makeGlassButton(
                label = "Import & Verify",
                textColor = FerriteThemeTokens.TEXT_ON_ACCENT,
                fillColor = FerriteThemeTokens.ACCENT_CYAN,
                strokeColor = FerriteThemeTokens.ACCENT_BLUE
            ) {
                val rawPath = etPath.text.toString().trim()
                if (rawPath.isEmpty()) {
                    FerriteBannerHost.show(context, "Enter a source file or folder path", tone = FerriteBannerHost.Tone.ERROR, isDark = true)
                    return@makeGlassButton
                }
                dialog.dismiss()
                importAsrPresetAsync(preset, File(rawPath))
            },
            LinearLayout.LayoutParams(0, dp(48), 1.3f)
        )
        panel.addView(btnRow)
        dialog.setContentView(panel)
        dialog.show()
        dialog.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun importAsrPresetAsync(preset: AsrModelPreset, source: File) {
        if (AppLockManager.isDuressSessionActive()) return
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            val result = runCatching {
                if (AppLockManager.isDuressSessionActive()) {
                    throw IllegalStateException("Blocked in protected session")
                }
                require(source.exists()) { "Source path not found" }
                val baseDir = sharedAsrModelsDir()
                if (!baseDir.exists() && !baseDir.mkdirs()) {
                    throw IllegalStateException("Could not create ${VoiceLabCore.SHARED_ASR_DIR_REL_PATH}")
                }
                val baseCanonical = baseDir.canonicalPath
                require(VoiceLabCore.isSafeZipEntryPath(baseCanonical, preset.localEntryName)) {
                    "Invalid target entry name"
                }
                when (preset.packageType) {
                    AsrPackageType.SINGLE_FILE -> {
                        require(source.isFile) { "Expected a single model file" }
                        val dest = File(baseDir, preset.localEntryName)
                        val tmp = File(baseDir, "${preset.localEntryName}.tmp")
                        FileInputStream(source).use { inp ->
                            FileOutputStream(tmp).use { out ->
                                inp.copyTo(out)
                                out.fd.sync()
                            }
                        }
                        if (dest.exists()) dest.delete()
                        if (!tmp.renameTo(dest)) {
                            tmp.delete()
                            throw IllegalStateException("Atomic rename failed")
                        }
                    }
                    AsrPackageType.ZIP_BUNDLE, AsrPackageType.MULTI_FILE_MANIFEST -> {
                        val destDir = File(baseDir, preset.localEntryName)
                        if (destDir.exists()) destDir.deleteRecursively()
                        if (!destDir.mkdirs()) throw IllegalStateException("Could not create bundle directory")
                        val destCanonical = destDir.canonicalPath
                        if (source.isFile && source.name.endsWith(".zip", ignoreCase = true)) {
                            extractZipStrict(source, destDir, destCanonical)
                        } else if (source.isDirectory) {
                            copyDirStrict(source, destDir, destCanonical)
                        } else {
                            throw IllegalArgumentException("Expected a .zip archive or extracted directory")
                        }
                        // Flatten a single top-level wrapper folder commonly present in model archives
                        val children = destDir.listFiles().orEmpty()
                        if (children.size == 1 && children[0].isDirectory) {
                            val checkBefore = VoiceLabCore.validatePresetDirectory(preset, baseDir)
                            if (checkBefore.state != AsrInstallState.READY) {
                                val wrapper = children[0]
                                val wrapperCanonical = wrapper.canonicalPath
                                wrapper.walkTopDown().filter { it.isFile }.forEach { f ->
                                    val rel = f.canonicalPath.removePrefix(wrapperCanonical).trimStart(File.separatorChar)
                                    require(VoiceLabCore.isSafeZipEntryPath(destCanonical, rel)) { "Unsafe nested path" }
                                    val dst = File(destDir, rel)
                                    dst.parentFile?.mkdirs()
                                    f.copyTo(dst, overwrite = true)
                                }
                                wrapper.deleteRecursively()
                            }
                        }
                    }
                }
                VoiceLabCore.validatePresetDirectory(preset, baseDir)
            }
            mainHandler.post {
                result.onSuccess { validation ->
                    val ok = validation.state == AsrInstallState.READY
                    val msg = if (ok) {
                        "${preset.title} verified Ready (${LocalModelManager.formatSize(validation.totalBytes)})"
                    } else {
                        "${preset.title} incomplete; missing: ${validation.missingFiles.joinToString(", ")}"
                    }
                    FerriteBannerHost.show(
                        context,
                        msg,
                        tone = if (ok) FerriteBannerHost.Tone.SUCCESS else FerriteBannerHost.Tone.INFO,
                        isDark = true
                    )
                    renderActiveTabBody()
                }.onFailure { err ->
                    FerriteBannerHost.show(
                        context,
                        "Import failed: ${err.message ?: "error"}",
                        tone = FerriteBannerHost.Tone.ERROR,
                        isDark = true
                    )
                }
            }
        }
    }

    private fun extractZipStrict(zipFile: File, destDir: File, destCanonical: String) {
        var fileCount = 0
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            val buf = ByteArray(16 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                require(VoiceLabCore.isSafeZipEntryPath(destCanonical, name)) {
                    "Rejected unsafe archive entry"
                }
                val outFile = File(destDir, name)
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    fileCount++
                    require(fileCount <= VoiceLabCore.MAX_ARCHIVE_FILES) {
                        "Archive exceeds maximum file count"
                    }
                    outFile.parentFile?.mkdirs()
                    var written = 0L
                    FileOutputStream(outFile).use { fos ->
                        var read = zis.read(buf)
                        while (read > 0) {
                            written += read
                            require(written <= VoiceLabCore.MAX_ARCHIVE_ENTRY_BYTES) {
                                "Archive entry exceeds size cap"
                            }
                            fos.write(buf, 0, read)
                            read = zis.read(buf)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun copyDirStrict(srcDir: File, destDir: File, destCanonical: String) {
        val srcCanonical = srcDir.canonicalPath
        var count = 0
        srcDir.walkTopDown().filter { it.isFile }.forEach { f ->
            count++
            require(count <= VoiceLabCore.MAX_ARCHIVE_FILES) { "Directory exceeds maximum file count" }
            val rel = f.canonicalPath.removePrefix(srcCanonical).trimStart(File.separatorChar)
            require(VoiceLabCore.isSafeZipEntryPath(destCanonical, rel)) { "Unsafe relative path" }
            val target = File(destDir, rel)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            FileInputStream(f).use { inp ->
                FileOutputStream(tmp).use { out -> inp.copyTo(out) }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IllegalStateException("Atomic rename failed")
            }
        }
    }

    private fun deleteAsrPreset(preset: AsrModelPreset) {
        if (AppLockManager.isDuressSessionActive()) return
        FerriteExecutors.executeSafe(FerriteExecutors.ioPool) {
            val baseDir = sharedAsrModelsDir()
            val baseCanonical = runCatching { baseDir.canonicalPath }.getOrNull()
            val deleted = if (baseCanonical != null && VoiceLabCore.isSafeZipEntryPath(baseCanonical, preset.localEntryName)) {
                val target = File(baseDir, preset.localEntryName)
                if (target.isDirectory) target.deleteRecursively() else target.delete()
            } else {
                false
            }
            mainHandler.post {
                FerriteBannerHost.show(
                    context,
                    if (deleted) "Deleted ${preset.title}" else "Could not delete ${preset.title}",
                    tone = if (deleted) FerriteBannerHost.Tone.INFO else FerriteBannerHost.Tone.ERROR,
                    isDark = true
                )
                renderActiveTabBody()
            }
        }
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
