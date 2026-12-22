package com.example.floatingvolume

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AppStorageManagerController(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val modelManager: LocalModelManager,
    private val orchestrator: AsmModelOrchestrator,
    private val onModelsInventoryChanged: () -> Unit = {},
    private val onExportModelBinary: (sourceFile: File, pairedMmproj: File?, displayName: String, roleLabel: String) -> Unit = { _, _, _, _ -> }
) : AsmModelOrchestrator.StateListener {

    data class InstalledModelEntry(
        val displayName: String,
        val roleTag: String,
        val weightsFile: File,
        val pairedMmprojFile: File?,
        val weightsBytes: Long,
        val mmprojBytes: Long,
        val isActivePrimary: Boolean,
        val isActiveEmbedder: Boolean,
        val isDownloading: Boolean,
        val isImporting: Boolean = false,
        val isEmbedder: Boolean
    ) {
        val totalBytes: Long get() = weightsBytes + mmprojBytes
        val isTransferring: Boolean get() = isDownloading || isImporting
        val isActiveOrLocked: Boolean get() = isActivePrimary || isActiveEmbedder || isTransferring
    }

    data class OrphanMmprojEntry(
        val file: File,
        val sizeBytes: Long,
        val isLocked: Boolean
    )

    data class PartialFileEntry(
        val file: File,
        val sizeBytes: Long,
        val isLockedByActiveDownload: Boolean
    )

    data class StorageAuditSnapshot(
        val modelsDir: File,
        val deviceFreeBytes: Long,
        val downloadedModels: List<InstalledModelEntry>,
        val downloadedModelsBytes: Long,
        val orphanedMmproj: List<OrphanMmprojEntry>,
        val orphanedMmprojBytes: Long,
        val partialFiles: List<PartialFileEntry>,
        val partialBytes: Long,
        val cacheBytes: Long,
        val readOnlyDbAndPrefsBytes: Long
    ) {
        val unlockedPartialCount: Int get() = partialFiles.count { !it.isLockedByActiveDownload }
        val unlockedPartialBytes: Long get() = partialFiles.filter { !it.isLockedByActiveDownload }.sumOf { it.sizeBytes }
        val lockedPartialCount: Int get() = partialFiles.count { it.isLockedByActiveDownload }
        val reclaimableIdleBytes: Long
            get() = downloadedModels.filter { !it.isActiveOrLocked }.sumOf { it.totalBytes } +
                orphanedMmproj.filter { !it.isLocked }.sumOf { it.sizeBytes } +
                unlockedPartialBytes +
                cacheBytes
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AppStorageIo").apply { isDaemon = true }
    }
    private val activeDialogs = CopyOnWriteArrayList<Dialog>()
    private val unloadingPaths = mutableSetOf<String>()
    private val refreshQueued = AtomicBoolean(false)

    @Volatile
    private var isDetached = false

    @Volatile
    private var isDarkTheme: Boolean = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

    @Volatile
    private var latestAudit: StorageAuditSnapshot? = null

    private var summaryCardRoot: LinearLayout? = null
    private var tvCardTitle: TextView? = null
    private var tvCardFreeBadge: TextView? = null
    private var tvCardModelsLine: TextView? = null
    private var tvCardPartialsLine: TextView? = null
    private var tvCardCacheLine: TextView? = null
    private var tvCardReadOnlyLine: TextView? = null
    private var btnCardManage: TextView? = null
    private var btnCardClearCache: TextView? = null

    private var sheetDialog: Dialog? = null
    private var sheetRootView: LinearLayout? = null
    private var sheetHeaderTitle: TextView? = null
    private var sheetCloseBtn: TextView? = null
    private var sheetHandleBar: View? = null
    private var sheetBodyCol: LinearLayout? = null

    init {
        orchestrator.addListener(this)
    }

    private fun isUiAlive(): Boolean {
        if (isDetached) return false
        val act = context as? Activity ?: return true
        return !act.isFinishing && !act.isDestroyed
    }

    private fun postUiSafe(block: () -> Unit) {
        if (isDetached) return
        mainHandler.post {
            if (isUiAlive()) {
                runCatching(block)
            }
        }
    }

    private fun trackDialog(dialog: Dialog) {
        if (!isUiAlive()) {
            runCatching { dialog.dismiss() }
            return
        }
        activeDialogs.add(dialog)
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            if (sheetDialog === dialog) {
                sheetDialog = null
                sheetRootView = null
                sheetHeaderTitle = null
                sheetCloseBtn = null
                sheetHandleBar = null
                sheetBodyCol = null
            }
        }
    }

    private fun showTrackedAlert(dialog: AlertDialog) {
        if (!isUiAlive()) return
        trackDialog(dialog)
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    override fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot) {
        refresh()
    }

    fun applyTheme(dark: Boolean) {
        isDarkTheme = dark
        postUiSafe {
            applyThemeToSummaryCard()
            if (sheetDialog?.isShowing == true) {
                applyThemeToSheetChrome()
                latestAudit?.let { renderSheetBody(it) }
            }
        }
    }

    fun refresh() {
        if (isDetached || refreshQueued.getAndSet(true)) return
        runCatching {
            ioExecutor.execute {
                try {
                    if (isDetached) return@execute
                    val audit = performStorageAudit()
                    latestAudit = audit
                    postUiSafe {
                        bindSummaryCard(audit)
                        if (sheetDialog?.isShowing == true) {
                            renderSheetBody(audit)
                        }
                    }
                } finally {
                    refreshQueued.set(false)
                }
            }
        }.onFailure {
            refreshQueued.set(false)
        }
    }

    fun detach() {
        isDetached = true
        orchestrator.removeListener(this)
        runCatching { sheetDialog?.dismiss() }
        sheetDialog = null
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        unloadingPaths.clear()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { ioExecutor.shutdownNow() }
        summaryCardRoot = null
        tvCardTitle = null
        tvCardFreeBadge = null
        tvCardModelsLine = null
        tvCardPartialsLine = null
        tvCardCacheLine = null
        tvCardReadOnlyLine = null
        btnCardManage = null
        btnCardClearCache = null
        sheetRootView = null
        sheetHeaderTitle = null
        sheetCloseBtn = null
        sheetHandleBar = null
        sheetBodyCol = null
    }

    // -------------------------------------------------------------------------
    // COMPACT STORAGE SUMMARY CARD (Top of Models Tab)
    // -------------------------------------------------------------------------

    fun createOrBindSummaryCard(isDark: Boolean): LinearLayout {
        isDarkTheme = isDark
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        summaryCardRoot = card

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val titleView = TextView(context).apply {
            text = "App & AI Storage"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val freeBadge = TextView(context).apply {
            text = "Device Free: …"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        topRow.addView(titleView)
        topRow.addView(freeBadge)
        card.addView(topRow)
        tvCardTitle = titleView
        tvCardFreeBadge = freeBadge

        fun makeMetricLine(initial: String): TextView = TextView(context).apply {
            text = initial
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(2), 0, dp(2))
        }

        val modelsLine = makeMetricLine("Downloaded Models: scanning…")
        val partialsLine = makeMetricLine("Partial (.part) / Orphaned: scanning…")
        val cacheLine = makeMetricLine("Clearable App Cache: scanning…")
        val readOnlyLine = makeMetricLine("Local DB & Prefs (Read-Only): scanning…")
        card.addView(modelsLine)
        card.addView(partialsLine)
        card.addView(cacheLine)
        card.addView(readOnlyLine)
        tvCardModelsLine = modelsLine
        tvCardPartialsLine = partialsLine
        tvCardCacheLine = cacheLine
        tvCardReadOnlyLine = readOnlyLine

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val manageBtn = TextView(context).apply {
            text = "Manage Storage"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { openStorageManagerSheet() }
        }
        val clearCacheBtn = TextView(context).apply {
            text = "Clear Cache"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { confirmAndClearAppCache() }
        }
        btnRow.addView(manageBtn)
        btnRow.addView(clearCacheBtn)
        card.addView(btnRow)
        btnCardManage = manageBtn
        btnCardClearCache = clearCacheBtn

        applyThemeToSummaryCard()
        latestAudit?.let { bindSummaryCard(it) }
        refresh()
        return card
    }

    private fun applyThemeToSummaryCard() {
        summaryCardRoot?.background = makeRoundDrawable(colorCard, colorBorder, 16)
        tvCardTitle?.setTextColor(colorText)
        tvCardFreeBadge?.setTextColor(colorCyan)
        tvCardFreeBadge?.background = makeRoundDrawable(colorSurface, colorBorder, 10)
        tvCardModelsLine?.setTextColor(colorMutedBright)
        tvCardPartialsLine?.setTextColor(colorMuted)
        tvCardCacheLine?.setTextColor(colorMuted)
        tvCardReadOnlyLine?.setTextColor(colorMuted)
        btnCardManage?.apply {
            setTextColor(Color.WHITE)
            background = makeRoundDrawable(colorAccent, colorAccent, 12)
        }
        btnCardClearCache?.apply {
            setTextColor(colorCyan)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
        }
    }

    private fun bindSummaryCard(audit: StorageAuditSnapshot) {
        tvCardFreeBadge?.text = "Device Free: ${formatBytes(audit.deviceFreeBytes)}"
        val mCount = audit.downloadedModels.size
        val activeCount = audit.downloadedModels.count { it.isActiveOrLocked }
        val activeNote = if (activeCount > 0) " · $activeCount active" else ""
        tvCardModelsLine?.text = "Models ($mCount$activeNote): ${formatBytes(audit.downloadedModelsBytes)}"

        val orphanLabel = if (audit.orphanedMmproj.isNotEmpty()) {
            " · ${audit.orphanedMmproj.size} orphaned mmproj (${formatBytes(audit.orphanedMmprojBytes)})"
        } else {
            ""
        }
        val lockNote = if (audit.lockedPartialCount > 0) " [${audit.lockedPartialCount} active]" else ""
        tvCardPartialsLine?.text = "Partial .part (${audit.partialFiles.size}$lockNote): ${formatBytes(audit.partialBytes)}$orphanLabel"
        tvCardCacheLine?.text = "App Cache / Temp: ${formatBytes(audit.cacheBytes)} (keeps .part files)"
        tvCardReadOnlyLine?.text = "Local DB & Prefs (Read-Only): ${formatBytes(audit.readOnlyDbAndPrefsBytes)} · SAF backups external"
    }

    // -------------------------------------------------------------------------
    // BOTTOM-ALIGNED STORAGE MANAGER SHEET
    // -------------------------------------------------------------------------

    fun openStorageManagerSheet() {
        if (!isUiAlive()) return
        val existing = sheetDialog
        if (existing != null && existing.isShowing) {
            refresh()
            return
        }

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        sheetRootView = root

        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(baseLeft, baseTop, baseRight, baseBottom + bottomInset)
            insets
        }

        val handleBar = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        }
        root.addView(handleBar)
        sheetHandleBar = handleBar

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val titleView = TextView(context).apply {
            text = "Storage Manager"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            setOnClickListener { runCatching { dialog.dismiss() } }
        }
        headerRow.addView(titleView)
        headerRow.addView(closeBtn)
        root.addView(headerRow)
        sheetHeaderTitle = titleView
        sheetCloseBtn = closeBtn

        val scroll = ScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.72f).toInt()
            )
        }
        val bodyCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        sheetBodyCol = bodyCol
        scroll.addView(bodyCol)
        root.addView(scroll)

        dialog.setContentView(root)
        trackDialog(dialog)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        sheetDialog = dialog
        applyThemeToSheetChrome()
        latestAudit?.let { renderSheetBody(it) } ?: run {
            bodyCol.addView(TextView(context).apply {
                text = "Scanning app-private storage…"
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(12), 0, dp(12))
            })
        }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
        refresh()
    }

    private fun applyThemeToSheetChrome() {
        sheetRootView?.background = makeTopRoundedDrawable(colorCard, colorBorder, 20)
        sheetHandleBar?.background = makeRoundDrawable(colorBorder, colorBorder, 4)
        sheetHeaderTitle?.setTextColor(colorText)
        sheetCloseBtn?.apply {
            setTextColor(colorMutedBright)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
        }
    }

    private fun renderSheetBody(audit: StorageAuditSnapshot) {
        val body = sheetBodyCol ?: return
        body.removeAllViews()

        // Overview Banner
        val overviewCard = makeInnerCard().apply {
            orientation = LinearLayout.VERTICAL
        }
        overviewCard.addView(TextView(context).apply {
            text = "Device Free Space: ${formatBytes(audit.deviceFreeBytes)}"
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            fontFeatureSettings = "tnum"
        })
        overviewCard.addView(TextView(context).apply {
            text = "Idle Reclaimable: ${formatBytes(audit.reclaimableIdleBytes)} · Models Dir: ${audit.modelsDir.name}"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(3), 0, 0)
        })
        body.addView(overviewCard, marginBottom(12))

        // Section 1: Downloaded Models
        body.addView(makeSectionHeader("Downloaded Models (${audit.downloadedModels.size} · ${formatBytes(audit.downloadedModelsBytes)})"))
        if (audit.downloadedModels.isEmpty()) {
            body.addView(makeEmptyRow("No completed .gguf or .litertlm models stored locally."))
        } else {
            for (entry in audit.downloadedModels) {
                body.addView(buildModelRow(entry), marginBottom(8))
            }
        }

        // Section 2: Orphaned mmproj Files (only when parent .gguf is missing)
        body.addView(makeSectionHeader("Orphaned mmproj Vision Projectors (${audit.orphanedMmproj.size} · ${formatBytes(audit.orphanedMmprojBytes)})"))
        if (audit.orphanedMmproj.isEmpty()) {
            body.addView(makeEmptyRow("None — all mmproj files are paired cleanly with a parent .gguf."))
        } else {
            for (orphan in audit.orphanedMmproj) {
                body.addView(buildOrphanMmprojRow(orphan), marginBottom(8))
            }
        }

        // Section 3: Stale / Partial Downloads (.part)
        body.addView(makeSectionHeader("Stale & Partial Downloads (.part · ${audit.partialFiles.size} · ${formatBytes(audit.partialBytes)})"))
        if (audit.partialFiles.isEmpty()) {
            body.addView(makeEmptyRow("No .part files on disk."))
        } else {
            if (audit.unlockedPartialCount > 0) {
                body.addView(makeFullWidthButton(
                    label = "Clear ${audit.unlockedPartialCount} Stale .part File(s) (${formatBytes(audit.unlockedPartialBytes)})",
                    textColor = colorDangerMutedText,
                    fillColor = colorDangerMutedBg,
                    strokeColor = colorDangerMutedBorder
                ) {
                    confirmAndDeleteUnlockedPartials(audit.partialFiles.filter { !it.isLockedByActiveDownload })
                }, marginBottom(8))
            }
            for (part in audit.partialFiles) {
                body.addView(buildPartialRow(part), marginBottom(8))
            }
        }

        // Section 4: App Cache / Temp & Read-Only Store
        body.addView(makeSectionHeader("App Cache, Temp & Protected Store"))
        val cacheCard = makeInnerCard().apply { orientation = LinearLayout.VERTICAL }
        cacheCard.addView(TextView(context).apply {
            text = "App Cache & Cutout Temp: ${formatBytes(audit.cacheBytes)}"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        })
        cacheCard.addView(TextView(context).apply {
            text = "Clears cacheDir & externalCacheDir temp files only. Paused or active .part downloads are untouched."
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(3), 0, dp(8))
        })
        cacheCard.addView(makeFullWidthButton(
            label = if (audit.cacheBytes > 0L) "Clear App Cache (${formatBytes(audit.cacheBytes)})" else "Clear App Cache (0 B)",
            textColor = colorCyan,
            fillColor = colorCard,
            strokeColor = colorBorder
        ) {
            confirmAndClearAppCache()
        })
        body.addView(cacheCard, marginBottom(8))

        val dbCard = makeInnerCard().apply { orientation = LinearLayout.VERTICAL }
        dbCard.addView(TextView(context).apply {
            text = "Local DB, Preferences & History (Read-Only): ${formatBytes(audit.readOnlyDbAndPrefsBytes)}"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        })
        dbCard.addView(TextView(context).apply {
            text = "Active SQLite chat/RAG databases & SharedPreferences are protected from deletion here. SAF-exported JSON backups live in user-chosen folders outside app-private storage."
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(3), 0, 0)
        })
        body.addView(dbCard, marginBottom(12))

        // Footer: Android Storage Settings shortcut
        body.addView(makeFullWidthButton(
            label = "Android Storage Settings ↗",
            textColor = Color.WHITE,
            fillColor = colorAccent,
            strokeColor = colorAccent
        ) {
            openAndroidStorageSettings()
        }, marginBottom(8))
    }

    private fun buildModelRow(entry: InstalledModelEntry): LinearLayout {
        val row = makeInnerCard().apply {
            orientation = LinearLayout.VERTICAL
            if (entry.isActiveOrLocked) {
                background = makeRoundDrawable(colorActiveCardBg, colorAccent, 12)
            }
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(context).apply {
            text = entry.displayName
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val statusText = when {
            entry.isDownloading -> "DOWNLOADING"
            entry.isImporting -> "IMPORTING"
            entry.isActiveEmbedder -> "ACTIVE EMBEDDER"
            entry.isActivePrimary -> "ACTIVE"
            else -> entry.roleTag.uppercase(Locale.US)
        }
        val statusColor = when {
            entry.isTransferring -> colorWarning
            entry.isActiveOrLocked -> colorSuccess
            else -> colorMutedBright
        }
        val badge = TextView(context).apply {
            text = statusText
            setTextColor(statusColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = makeRoundDrawable(colorCard, statusColor, 8)
        }
        topRow.addView(titleView)
        topRow.addView(badge)
        row.addView(topRow)

        val pairSuffix = entry.pairedMmprojFile?.let {
            " + mmproj ${it.name} (${formatBytes(entry.mmprojBytes)})"
        }.orEmpty()
        row.addView(TextView(context).apply {
            text = "${entry.weightsFile.name} · ${formatBytes(entry.totalBytes)}$pairSuffix"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(8))
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pathKey = entry.weightsFile.absolutePath
        val isUnloading = unloadingPaths.contains(pathKey)

        if ((entry.isActivePrimary || entry.isActiveEmbedder) && !entry.isTransferring) {
            val unloadBtn = makeRowActionButton(
                label = if (isUnloading) "Unloading…" else "Unload",
                textColor = colorWarning,
                fillColor = colorCard,
                strokeColor = colorWarning,
                enabled = !isUnloading
            ) {
                triggerAsyncUnload(entry)
            }
            btnRow.addView(unloadBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
        }

        val deleteEnabled = !entry.isActiveOrLocked && !isUnloading
        val deleteLabel = when {
            isUnloading -> "Unloading…"
            entry.isDownloading -> "Downloading"
            entry.isImporting -> "Importing"
            entry.isActiveOrLocked -> "Active (Unload First)"
            else -> "Delete (${formatBytes(entry.totalBytes)})"
        }
        val deleteBtn = makeRowActionButton(
            label = deleteLabel,
            textColor = if (deleteEnabled) colorDangerMutedText else colorMuted,
            fillColor = if (deleteEnabled) colorDangerMutedBg else colorCard,
            strokeColor = if (deleteEnabled) colorDangerMutedBorder else colorBorder,
            enabled = deleteEnabled
        ) {
            confirmAndDeleteModel(entry)
        }
        btnRow.addView(deleteBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btnRow)

        val lowerName = entry.weightsFile.name.lowercase(Locale.US)
        val isExportableBinary = lowerName.endsWith(".gguf") || lowerName.endsWith(".litertlm")
        if (isExportableBinary) {
            val exportEnabled = !entry.isTransferring
            val exportRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            val pairedMm = entry.pairedMmprojFile?.takeIf { it.exists() && it.isFile }
            val exportBinaryBtn = makeRowActionButton(
                label = when {
                    entry.isDownloading -> "Downloading…"
                    entry.isImporting -> "Importing…"
                    else -> "Export Binary (${formatBytes(entry.weightsBytes)})"
                },
                textColor = if (exportEnabled) colorCyan else colorMuted,
                fillColor = if (exportEnabled) colorActiveCardBg else colorCard,
                strokeColor = if (exportEnabled) colorCyan else colorBorder,
                enabled = exportEnabled
            ) {
                onExportModelBinary(
                    entry.weightsFile,
                    pairedMm,
                    entry.displayName,
                    entry.roleTag
                )
            }
            if (pairedMm != null) {
                exportRow.addView(exportBinaryBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f).apply {
                    marginEnd = dp(8)
                })
                val mmTransferring = modelManager.isTargetTransferActive(pairedMm.name)
                val mmExportBtn = makeRowActionButton(
                    label = if (mmTransferring) "mmproj Busy…" else "Export Paired mmproj",
                    textColor = if (!mmTransferring) colorCyan else colorMuted,
                    fillColor = colorCard,
                    strokeColor = if (!mmTransferring) colorCyan else colorBorder,
                    enabled = !mmTransferring
                ) {
                    onExportModelBinary(
                        pairedMm,
                        null,
                        "${entry.displayName} (mmproj)",
                        "Vision Projector"
                    )
                }
                exportRow.addView(mmExportBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.95f))
            } else {
                exportRow.addView(exportBinaryBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            row.addView(exportRow)
        }
        return row
    }

    private fun buildOrphanMmprojRow(orphan: OrphanMmprojEntry): LinearLayout {
        val row = makeInnerCard().apply { orientation = LinearLayout.VERTICAL }
        row.addView(TextView(context).apply {
            text = orphan.file.name
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        row.addView(TextView(context).apply {
            text = "Orphaned projector · ${formatBytes(orphan.sizeBytes)}"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(3), 0, dp(8))
        })
        val enabled = !orphan.isLocked
        row.addView(makeFullWidthButton(
            label = if (enabled) "Delete Orphaned mmproj (${formatBytes(orphan.sizeBytes)})" else "Locked (In Use / Downloading)",
            textColor = if (enabled) colorDangerMutedText else colorMuted,
            fillColor = if (enabled) colorDangerMutedBg else colorCard,
            strokeColor = if (enabled) colorDangerMutedBorder else colorBorder,
            enabled = enabled
        ) {
            confirmAndDeleteSingleFile(
                title = "Delete Orphaned mmproj?",
                file = orphan.file,
                note = "Parent .gguf model is not present."
            )
        })
        return row
    }

    private fun buildPartialRow(part: PartialFileEntry): LinearLayout {
        val row = makeInnerCard().apply { orientation = LinearLayout.VERTICAL }
        row.addView(TextView(context).apply {
            text = part.file.name
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        row.addView(TextView(context).apply {
            text = if (part.isLockedByActiveDownload) {
                "Downloading (Locked) · ${formatBytes(part.sizeBytes)}"
            } else {
                "Incomplete partial download · ${formatBytes(part.sizeBytes)}"
            }
            setTextColor(if (part.isLockedByActiveDownload) colorWarning else colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(3), 0, dp(8))
        })
        val enabled = !part.isLockedByActiveDownload
        row.addView(makeFullWidthButton(
            label = if (enabled) "Delete .part (${formatBytes(part.sizeBytes)})" else "Downloading (Locked)",
            textColor = if (enabled) colorDangerMutedText else colorMuted,
            fillColor = if (enabled) colorDangerMutedBg else colorCard,
            strokeColor = if (enabled) colorDangerMutedBorder else colorBorder,
            enabled = enabled
        ) {
            confirmAndDeleteSingleFile(
                title = "Delete Partial Download?",
                file = part.file,
                note = "Future downloads of this model will restart from 0 bytes."
            )
        })
        return row
    }

    // -------------------------------------------------------------------------
    // ASYNC UNLOAD, SAFE DELETION & AUDIT ACTIONS
    // -------------------------------------------------------------------------

    private fun triggerAsyncUnload(entry: InstalledModelEntry) {
        if (!isUiAlive()) return
        val pathKey = entry.weightsFile.absolutePath
        if (unloadingPaths.contains(pathKey)) return
        unloadingPaths.add(pathKey)
        latestAudit?.let { renderSheetBody(it) }

        val onUnloadDone: () -> Unit = {
            unloadingPaths.remove(pathKey)
            if (isUiAlive()) {
                Toast.makeText(context, "Unloaded ${entry.displayName}", Toast.LENGTH_SHORT).show()
                onModelsInventoryChanged()
                refresh()
            }
        }
        if (entry.isActiveEmbedder && !entry.isActivePrimary) {
            orchestrator.unloadEmbedderAsync { postUiSafe(onUnloadDone) }
        } else {
            orchestrator.unloadModelAsync("Unloaded from Storage Manager") { postUiSafe(onUnloadDone) }
        }
    }

    private fun confirmAndDeleteModel(entry: InstalledModelEntry) {
        if (!isUiAlive()) return
        val snap = orchestrator.getSnapshot()
        val nowActive = entry.isActiveOrLocked ||
            (snap.status != AsmRuntimeStatus.IDLE && snap.activeFileName == entry.weightsFile.name) ||
            modelManager.isTargetTransferActive(entry.weightsFile.name)
        if (nowActive) {
            Toast.makeText(context, "Unload or wait for transfer to finish before deleting.", Toast.LENGTH_SHORT).show()
            refresh()
            return
        }

        val targetNames = buildString {
            append("• ${entry.weightsFile.name} (${formatBytes(entry.weightsBytes)})")
            entry.pairedMmprojFile?.let { mm ->
                append("\n• ${mm.name} (${formatBytes(entry.mmprojBytes)})")
            }
        }
        val dialog = AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Delete ${entry.displayName}?")
            .setMessage("This will permanently remove:\n$targetNames\n\nReclaimable: ${formatBytes(entry.totalBytes)}")
            .setPositiveButton("Delete") { _, _ ->
                executeDeleteFilesAsync(
                    filesToDelete = listOfNotNull(entry.weightsFile, entry.pairedMmprojFile),
                    clearActiveIfMatchedPath = entry.weightsFile.absolutePath,
                    actionTitle = entry.displayName
                )
            }
            .setNegativeButton("Cancel", null)
            .create()
        showTrackedAlert(dialog)
    }

    private fun confirmAndDeleteSingleFile(title: String, file: File, note: String) {
        if (!isUiAlive()) return
        if (file.name.endsWith(".part", true) && modelManager.getActiveDownloadPartNames().contains(file.name)) {
            Toast.makeText(context, "Cannot delete ${file.name}: active download in progress.", Toast.LENGTH_SHORT).show()
            refresh()
            return
        }
        val size = file.length().coerceAtLeast(0L)
        val dialog = AlertDialog.Builder(context, alertDialogTheme())
            .setTitle(title)
            .setMessage("File: ${file.name} (${formatBytes(size)})\n\n$note")
            .setPositiveButton("Delete") { _, _ ->
                executeDeleteFilesAsync(
                    filesToDelete = listOf(file),
                    clearActiveIfMatchedPath = null,
                    actionTitle = file.name
                )
            }
            .setNegativeButton("Cancel", null)
            .create()
        showTrackedAlert(dialog)
    }

    private fun confirmAndDeleteUnlockedPartials(entries: List<PartialFileEntry>) {
        if (!isUiAlive() || entries.isEmpty()) return
        val activeParts = modelManager.getActiveDownloadPartNames()
        val deletable = entries.filter { !activeParts.contains(it.file.name) }
        if (deletable.isEmpty()) {
            Toast.makeText(context, "All .part files are currently locked by active downloads.", Toast.LENGTH_SHORT).show()
            refresh()
            return
        }
        val total = deletable.sumOf { it.sizeBytes }
        val previewNames = deletable.take(4).joinToString("\n") { "• ${it.file.name} (${formatBytes(it.sizeBytes)})" }
        val moreLine = if (deletable.size > 4) "\n• +${deletable.size - 4} more" else ""
        val dialog = AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Clear ${deletable.size} Stale .part File(s)?")
            .setMessage("$previewNames$moreLine\n\nActive downloads stay locked. Reclaimable: ${formatBytes(total)}")
            .setPositiveButton("Delete Stale .part") { _, _ ->
                executeDeleteFilesAsync(
                    filesToDelete = deletable.map { it.file },
                    clearActiveIfMatchedPath = null,
                    actionTitle = "${deletable.size} stale .part file(s)"
                )
            }
            .setNegativeButton("Cancel", null)
            .create()
        showTrackedAlert(dialog)
    }

    private fun confirmAndClearAppCache() {
        if (!isUiAlive()) return
        val cacheEstimate = latestAudit?.cacheBytes ?: 0L
        val dialog = AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Clear App Cache & Temp?")
            .setMessage(
                "Removes cached temporary files and screenshot cutouts inside cacheDir / externalCacheDir (~${formatBytes(cacheEstimate)}).\n\n" +
                    "Downloaded models, .part files, databases, and presets are NOT touched."
            )
            .setPositiveButton("Clear Cache") { _, _ ->
                runCatching {
                    ioExecutor.execute {
                        if (isDetached) return@execute
                        var freed = 0L
                        val failed = mutableListOf<String>()
                        clearDirChildrenSafe(context.cacheDir, freedOut = { freed += it }, failedOut = failed)
                        clearDirChildrenSafe(context.externalCacheDir, freedOut = { freed += it }, failedOut = failed)
                        postUiSafe {
                            if (failed.isEmpty()) {
                                Toast.makeText(context, "Cleared App Cache (${formatBytes(freed)})", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(
                                    context,
                                    "Cleared ${formatBytes(freed)}; skipped ${failed.take(2).joinToString(", ")}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            refresh()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        showTrackedAlert(dialog)
    }

    private fun executeDeleteFilesAsync(
        filesToDelete: List<File>,
        clearActiveIfMatchedPath: String?,
        actionTitle: String
    ) {
        runCatching {
            ioExecutor.execute {
                if (isDetached) return@execute
                val activeParts = modelManager.getActiveDownloadPartNames()
                val activeTargets = modelManager.activeDownloadTargetNames
                var freed = 0L
                val failedNames = mutableListOf<String>()
                var mainDeleted = false

                for (f in filesToDelete) {
                    if (!f.exists()) continue
                    if (activeParts.contains(f.name) || activeTargets.contains(f.name)) {
                        failedNames.add("${f.name} (downloading)")
                        continue
                    }
                    val len = f.length().coerceAtLeast(0L)
                    val ok = runCatching { f.delete() }.getOrDefault(false)
                    if (ok) {
                        freed += len
                        if (clearActiveIfMatchedPath != null && f.absolutePath == clearActiveIfMatchedPath) {
                            mainDeleted = true
                        }
                    } else {
                        failedNames.add(f.name)
                    }
                }

                if (clearActiveIfMatchedPath != null && mainDeleted) {
                    if (prefs.getString(LocalModelManager.KEY_ACTIVE_MODEL_PATH, "") == clearActiveIfMatchedPath) {
                        val next = modelManager.listInstalledModels().firstOrNull()
                        if (next != null) {
                            modelManager.setActiveModel(next.path, next.name)
                        } else {
                            modelManager.clearActiveModel()
                        }
                    }
                }

                postUiSafe {
                    if (failedNames.isEmpty()) {
                        Toast.makeText(context, "Deleted $actionTitle (freed ${formatBytes(freed)})", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(
                            context,
                            "Partial delete (${formatBytes(freed)} freed); failed: ${failedNames.joinToString(", ")}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    onModelsInventoryChanged()
                    refresh()
                }
            }
        }
    }

    private fun openAndroidStorageSettings() {
        val candidates = listOf(
            Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS,
            Settings.ACTION_SETTINGS
        )
        for (action in candidates) {
            try {
                val intent = Intent(action).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            } catch (_: Exception) {
                // Fall through to next safe Android Settings screen
            }
        }
        Toast.makeText(context, "Unable to open Android Storage Settings on this device.", Toast.LENGTH_SHORT).show()
    }

    // -------------------------------------------------------------------------
    // OFF-MAIN STORAGE AUDIT ENGINE
    // -------------------------------------------------------------------------

    private fun performStorageAudit(): StorageAuditSnapshot {
        val modelsDir = modelManager.getModelsDir()
        val allFiles = modelsDir.listFiles()?.filter { it.isFile }.orEmpty()
        val activePartNames = modelManager.getActiveDownloadPartNames()
        val activeDownloadNames = modelManager.activeDownloadTargetNames
        val presets = modelManager.getAllModelsIncludingByom()
        val snap = orchestrator.getSnapshot()

        val partialEntries = allFiles
            .filter { it.name.endsWith(".part", ignoreCase = true) }
            .sortedByDescending { it.length() }
            .map { pf ->
                PartialFileEntry(
                    file = pf,
                    sizeBytes = pf.length().coerceAtLeast(0L),
                    isLockedByActiveDownload = activePartNames.contains(pf.name)
                )
            }

        val curatedNames = presets.filter { !it.isByom }.map { it.fileName }.toSet()
        val parentWeightFiles = allFiles
            .filter { f ->
                !f.name.endsWith(".part", ignoreCase = true) &&
                    !f.name.contains("mmproj", ignoreCase = true) &&
                    isModelExtension(f.name)
            }
            .sortedWith(
                compareByDescending<File> { curatedNames.contains(it.name) }
                    .thenByDescending { it.length() }
            )

        val claimedMmprojNames = mutableSetOf<String>()
        val modelEntries = mutableListOf<InstalledModelEntry>()

        for (wf in parentWeightFiles) {
            val preset = presets.firstOrNull { it.fileName == wf.name }
            val candidateMmproj = if (preset != null) modelManager.getMmprojFile(preset) else null
            val pairedMmproj = if (candidateMmproj != null &&
                candidateMmproj.exists() &&
                claimedMmprojNames.add(candidateMmproj.name)
            ) {
                candidateMmproj
            } else {
                null
            }

            val route = preset?.engineRoute ?: ModelProfileRegistry.detectEngineRoute(wf.name)
            val isEmbedder = route == EngineRoute.MEDIAPIPE_EMBEDDER
            val isActivePrimary = snap.status != AsmRuntimeStatus.IDLE && (
                snap.activeFileName == wf.name ||
                    (preset != null && snap.activeModelId == preset.id) ||
                    (pairedMmproj != null && snap.activeMmprojFileName == pairedMmproj.name)
                )
            val baseName = wf.name.removeSuffix(".litertlm").removeSuffix(".gguf")
            val isActiveEmbedder = isEmbedder && snap.embedderReady && (
                snap.activeEmbedderName?.contains(baseName, ignoreCase = true) == true ||
                    (preset != null && snap.activeEmbedderName == preset.title)
                )
            val isDownloadingThis = activeDownloadNames.contains(wf.name) ||
                (pairedMmproj != null && activeDownloadNames.contains(pairedMmproj.name))
            val activeImportName = modelManager.activeImportTargetName
            val isImportingThis = activeImportName == wf.name ||
                (pairedMmproj != null && activeImportName == pairedMmproj.name)

            modelEntries.add(
                InstalledModelEntry(
                    displayName = preset?.title ?: baseName,
                    roleTag = preset?.roleTag ?: if (route == EngineRoute.LITERT_CHAT) "LiteRT" else "GGUF",
                    weightsFile = wf,
                    pairedMmprojFile = pairedMmproj,
                    weightsBytes = wf.length().coerceAtLeast(0L),
                    mmprojBytes = pairedMmproj?.length()?.coerceAtLeast(0L) ?: 0L,
                    isActivePrimary = isActivePrimary,
                    isActiveEmbedder = isActiveEmbedder,
                    isDownloading = isDownloadingThis,
                    isImporting = isImportingThis,
                    isEmbedder = isEmbedder
                )
            )
        }

        val sortedModels = modelEntries.sortedWith(
            compareByDescending<InstalledModelEntry> { it.isActiveOrLocked }
                .thenByDescending { it.totalBytes }
        )

        val orphanEntries = allFiles
            .filter { f ->
                !f.name.endsWith(".part", ignoreCase = true) &&
                    f.name.contains("mmproj", ignoreCase = true) &&
                    !claimedMmprojNames.contains(f.name)
            }
            .sortedByDescending { it.length() }
            .map { mf ->
                val locked = activeDownloadNames.contains(mf.name) ||
                    (snap.status != AsmRuntimeStatus.IDLE && snap.activeMmprojFileName == mf.name)
                OrphanMmprojEntry(
                    file = mf,
                    sizeBytes = mf.length().coerceAtLeast(0L),
                    isLocked = locked
                )
            }

        val deviceFreeBytes = runCatching {
            StatFs(context.filesDir.path).availableBytes
        }.getOrDefault(0L)

        val cacheBytes = sumDirSize(context.cacheDir) + sumDirSize(context.externalCacheDir)
        val dataRoot = context.filesDir.parentFile
        val dbBytes = if (dataRoot != null) sumDirSize(File(dataRoot, "databases")) else 0L
        val prefsBytes = if (dataRoot != null) sumDirSize(File(dataRoot, "shared_prefs")) else 0L

        return StorageAuditSnapshot(
            modelsDir = modelsDir,
            deviceFreeBytes = deviceFreeBytes,
            downloadedModels = sortedModels,
            downloadedModelsBytes = sortedModels.sumOf { it.totalBytes },
            orphanedMmproj = orphanEntries,
            orphanedMmprojBytes = orphanEntries.sumOf { it.sizeBytes },
            partialFiles = partialEntries,
            partialBytes = partialEntries.sumOf { it.sizeBytes },
            cacheBytes = cacheBytes,
            readOnlyDbAndPrefsBytes = dbBytes + prefsBytes
        )
    }

    private fun isModelExtension(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".gguf") ||
            lower.endsWith(".litertlm") ||
            lower.endsWith(".task") ||
            lower.endsWith(".tflite")
    }

    private fun sumDirSize(dir: File?): Long {
        if (dir == null || !dir.exists() || AdbKeyStore.isExcludedPath(dir.path) || BrokerAuthRegistry.isExcludedPath(dir.path) || AppLockManager.isExcludedPath(dir.path)) return 0L
        if (dir.isFile) return dir.length().coerceAtLeast(0L)
        var total = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            if (child.name == "no_backup" || AdbKeyStore.isExcludedPath(child.path) || BrokerAuthRegistry.isExcludedPath(child.path) || AppLockManager.isExcludedPath(child.path)) continue
            total += if (child.isDirectory) sumDirSize(child) else child.length().coerceAtLeast(0L)
        }
        return total
    }

    private fun clearDirChildrenSafe(
        dir: File?,
        freedOut: (Long) -> Unit,
        failedOut: MutableList<String>
    ) {
        if (dir == null || !dir.exists() || !dir.isDirectory || AdbKeyStore.isExcludedPath(dir.path) || BrokerAuthRegistry.isExcludedPath(dir.path) || AppLockManager.isExcludedPath(dir.path)) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.name == "no_backup" || AdbKeyStore.isExcludedPath(child.path) || BrokerAuthRegistry.isExcludedPath(child.path) || AppLockManager.isExcludedPath(child.path)) continue
            if (child.isDirectory) {
                clearDirChildrenSafe(child, freedOut, failedOut)
                runCatching { child.delete() }
            } else {
                val len = child.length().coerceAtLeast(0L)
                if (runCatching { child.delete() }.getOrDefault(false)) {
                    freedOut(len)
                } else {
                    failedOut.add(child.name)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // UI STYLING HELPERS (AMOLED / Light Parity + 48dp Touch Targets)
    // -------------------------------------------------------------------------

    private val colorCard: Int get() = if (isDarkTheme) 0xFF0E0E12.toInt() else 0xFFFFFFFF.toInt()
    private val colorSurface: Int get() = if (isDarkTheme) 0xFF16161D.toInt() else 0xFFF1F5F9.toInt()
    private val colorBorder: Int get() = if (isDarkTheme) 0xFF1E1E26.toInt() else 0xFFE2E8F0.toInt()
    private val colorText: Int get() = if (isDarkTheme) 0xFFF2F2F5.toInt() else 0xFF0F172A.toInt()
    private val colorMuted: Int get() = if (isDarkTheme) 0xFF9CA3AF.toInt() else 0xFF64748B.toInt()
    private val colorMutedBright: Int get() = if (isDarkTheme) 0xFFD1D5DB.toInt() else 0xFF334155.toInt()
    private val colorAccent: Int get() = if (isDarkTheme) 0xFF1D4ED8.toInt() else 0xFF2563EB.toInt()
    private val colorCyan: Int get() = if (isDarkTheme) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()
    private val colorSuccess: Int get() = 0xFF10B981.toInt()
    private val colorWarning: Int get() = 0xFFF59E0B.toInt()
    private val colorActiveCardBg: Int get() = if (isDarkTheme) 0xFF0A1220.toInt() else 0xFFEFF6FF.toInt()
    private val colorDangerMutedText: Int get() = if (isDarkTheme) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
    private val colorDangerMutedBg: Int get() = if (isDarkTheme) 0xFF1A1114.toInt() else 0xFFFEF2F2.toInt()
    private val colorDangerMutedBorder: Int get() = if (isDarkTheme) 0xFF3F1D24.toInt() else 0xFFFECACA.toInt()

    private fun alertDialogTheme(): Int =
        if (isDarkTheme) android.R.style.Theme_DeviceDefault_Dialog_Alert
        else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert

    private fun makeInnerCard(): LinearLayout = LinearLayout(context).apply {
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = makeRoundDrawable(colorSurface, colorBorder, 12)
    }

    private fun makeSectionHeader(label: String): TextView = TextView(context).apply {
        text = label
        setTextColor(colorMutedBright)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = "tnum"
        setPadding(0, dp(8), 0, dp(6))
    }

    private fun makeEmptyRow(label: String): TextView = TextView(context).apply {
        text = label
        setTextColor(colorMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = makeRoundDrawable(colorSurface, colorBorder, 10)
        layoutParams = marginBottom(8)
    }

    private fun makeRowActionButton(
        label: String,
        textColor: Int,
        fillColor: Int,
        strokeColor: Int,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = makeRoundDrawable(fillColor, strokeColor, 10)
        isEnabled = enabled
        alpha = if (enabled) 1.0f else 0.65f
        if (enabled) setOnClickListener { onClick() }
    }

    private fun makeFullWidthButton(
        label: String,
        textColor: Int,
        fillColor: Int,
        strokeColor: Int,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = makeRoundDrawable(fillColor, strokeColor, 12)
        isEnabled = enabled
        alpha = if (enabled) 1.0f else 0.65f
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (enabled) setOnClickListener { onClick() }
    }

    private fun marginBottom(dpVal: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(dpVal) }

    private fun makeRoundDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun makeTopRoundedDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        val r = dp(radiusDp).toFloat()
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.0f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
