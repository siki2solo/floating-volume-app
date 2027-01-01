package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.DocumentsContract
import android.text.TextUtils
import android.util.JsonWriter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DataExportHubController(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val modelManager: LocalModelManager,
    private val orchestrator: AsmModelOrchestrator,
    private val isAccessibilityEnabled: () -> Boolean,
    private val buildSettingsBackupJson: () -> JSONObject,
    private val launchSafCreateDocument: (mimeType: String, suggestedFileName: String) -> Unit
) {

    enum class SingleChatFormat(val extension: String, val mimeType: String, val label: String) {
        MARKDOWN("md", "text/markdown", "Markdown (.md)"),
        JSON("json", "application/json", "Structured JSON (.json)")
    }

    data class ExportOptions(
        val includeSettings: Boolean = true,
        val includeChats: Boolean = true,
        val includeMemory: Boolean = true,
        val includeSkillPacksAndSlime: Boolean = true,
        val includeModelsManifest: Boolean = true,
        val includeReports: Boolean = true,
        val includeClipboardVault: Boolean = false,
        val includeVolumeHistory: Boolean = false,
        val includeModelWeights: Boolean = false
    ) {
        fun anyCategorySelected(): Boolean =
            includeSettings ||
                includeChats ||
                includeMemory ||
                includeSkillPacksAndSlime ||
                includeModelsManifest ||
                includeReports ||
                includeClipboardVault ||
                includeVolumeHistory ||
                includeModelWeights

        fun selectedStandardCount(): Int =
            listOf(
                includeSettings,
                includeChats,
                includeMemory,
                includeSkillPacksAndSlime,
                includeModelsManifest,
                includeReports
            ).count { it }

        fun selectedPrivateCount(): Int =
            listOf(includeClipboardVault, includeVolumeHistory).count { it }

        fun selectedHeavyCount(): Int = if (includeModelWeights) 1 else 0
    }

    data class ExportInventorySnapshot(
        val sessionCount: Int,
        val messageCount: Int,
        val estChatsBytes: Long,
        val ragDocCount: Int,
        val ragChunkCount: Int,
        val coreFactCount: Int,
        val estMemoryBytes: Long,
        val skillPackCount: Int,
        val slimeXp: Int,
        val estSkillSlimeBytes: Long,
        val installedModelCount: Int,
        val catalogModelCount: Int,
        val estModelsManifestBytes: Long,
        val estSettingsBytes: Long,
        val estReportsBytes: Long,
        val clipboardVaultCount: Int?,
        val estClipboardVaultBytes: Long,
        val volumeHistoryCount: Int?,
        val estVolumeHistoryBytes: Long,
        val installedWeightFileCount: Int = 0,
        val installedMmprojFileCount: Int = 0,
        val estModelWeightsBytes: Long = 0L,
        val activeTransferModelCount: Int = 0
    ) {
        fun estimateSelectedBytes(opts: ExportOptions): Long {
            var total = 2048L // manifest.json overhead
            if (opts.includeSettings) total += estSettingsBytes
            if (opts.includeChats) total += estChatsBytes
            if (opts.includeMemory) total += estMemoryBytes
            if (opts.includeSkillPacksAndSlime) total += estSkillSlimeBytes
            if (opts.includeModelsManifest) total += estModelsManifestBytes
            if (opts.includeReports) total += estReportsBytes
            if (opts.includeClipboardVault) total += estClipboardVaultBytes
            if (opts.includeVolumeHistory) total += estVolumeHistoryBytes
            if (opts.includeModelWeights) total += estModelWeightsBytes
            return total.coerceAtLeast(1024L)
        }
    }

    data class ModelWeightExportItem(
        val file: File,
        val zipPath: String = "models/weights/${file.name}",
        val isMmproj: Boolean = false,
        val skippedBecauseActiveTransfer: Boolean = false
    )

    data class RagExportDocItem(
        val doc: AsmRagDocument,
        val contentSha256: String?,
        val chunks: List<AsmChatRagStore.RagChunkExportRecord>
    )

    data class WrittenEntryRecord(
        val path: String,
        val bytes: Long,
        val sha256: String
    )

    data class BundleWriteSummary(
        val entries: List<WrittenEntryRecord>,
        val totalUncompressedBytes: Long,
        val sessionCount: Int,
        val messageCount: Int,
        val ragDocCount: Int,
        val coreFactCount: Int,
        val modelManifestCount: Int,
        val modelWeightFileCount: Int = 0,
        val modelMmprojFileCount: Int = 0,
        val skippedActiveWeightFiles: List<String> = emptyList()
    )

    interface ExportJsonSink {
        fun beginObject(): ExportJsonSink
        fun endObject(): ExportJsonSink
        fun beginArray(): ExportJsonSink
        fun endArray(): ExportJsonSink
        fun name(name: String): ExportJsonSink
        fun value(value: String?): ExportJsonSink
        fun value(value: Long): ExportJsonSink
        fun value(value: Double): ExportJsonSink
        fun value(value: Boolean): ExportJsonSink
        fun nullValue(): ExportJsonSink
        fun flush()
    }

    class AndroidJsonWriterSink(writer: Writer) : ExportJsonSink {
        private val delegate = JsonWriter(writer).apply { setIndent("  ") }

        override fun beginObject(): ExportJsonSink { delegate.beginObject(); return this }
        override fun endObject(): ExportJsonSink { delegate.endObject(); return this }
        override fun beginArray(): ExportJsonSink { delegate.beginArray(); return this }
        override fun endArray(): ExportJsonSink { delegate.endArray(); return this }
        override fun name(name: String): ExportJsonSink { delegate.name(name); return this }
        override fun value(value: String?): ExportJsonSink {
            if (value == null) delegate.nullValue() else delegate.value(value)
            return this
        }
        override fun value(value: Long): ExportJsonSink { delegate.value(value); return this }
        override fun value(value: Double): ExportJsonSink { delegate.value(value); return this }
        override fun value(value: Boolean): ExportJsonSink { delegate.value(value); return this }
        override fun nullValue(): ExportJsonSink { delegate.nullValue(); return this }
        override fun flush() { delegate.flush() }
    }

    interface BundleDataSource {
        val appVersion: String
        val versionCode: Int
        val packageName: String
        fun getSettingsBackupJson(): JSONObject
        fun listChatSessions(): List<AsmChatSession>
        fun getSessionMessages(sessionId: String): List<AsmChatMessageRecord>
        fun listRagDocumentsForExport(): List<RagExportDocItem>
        fun listCoreFacts(): List<CoreFactRecord>
        fun buildSkillPacksAndSlimeJson(): JSONObject
        fun buildModelsManifestJson(): JSONObject
        fun buildDiagnosticsReportText(): String
        fun buildStorageSummaryJson(): JSONObject
        fun listClipboardVaultEntries(): List<ClipboardVaultEntry>
        fun listVolumeHistoryEntries(): List<VolumeHistoryStore.VolumeHistoryEntry>
        fun listModelWeightFilesForExport(): List<ModelWeightExportItem> = emptyList()
    }

    private sealed class PendingSafOperation {
        data class ZipBundle(val options: ExportOptions) : PendingSafOperation()
        data class SingleChat(val session: AsmChatSession, val format: SingleChatFormat) : PendingSafOperation()
        data class RawBinaryFile(
            val sourceFile: File,
            val pairedMmproj: File?,
            val displayName: String,
            val roleLabel: String
        ) : PendingSafOperation()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DataExportHubIo").apply { isDaemon = true }
    }
    private val ragStore by lazy { AsmChatRagStore(activity.applicationContext) }
    private val activeDialogs = CopyOnWriteArrayList<Dialog>()
    private val exportInProgress = AtomicBoolean(false)
    private val activeCancelFlag = AtomicBoolean(false)

    @Volatile
    private var isDetached = false

    @Volatile
    private var isDarkTheme: Boolean = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

    @Volatile
    private var latestInventory: ExportInventorySnapshot? = null

    @Volatile
    private var pendingSafOperation: PendingSafOperation? = null

    private var currentOptions = ExportOptions()

    // Hub Sheet UI references
    private var hubDialog: Dialog? = null
    private var hubRootView: LinearLayout? = null
    private var hubHandleBar: View? = null
    private var hubTitleView: TextView? = null
    private var hubSubtitleView: TextView? = null
    private var hubCloseBtn: TextView? = null
    private var hubBodyCol: LinearLayout? = null
    private var hubExportBtn: TextView? = null

    private fun isUiAlive(): Boolean =
        !isDetached && !activity.isFinishing && !activity.isDestroyed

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
            if (hubDialog === dialog) {
                hubDialog = null
                clearHubViews()
            }
        }
    }

    fun attach() {
        isDetached = false
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
    }

    fun refresh() {
        if (!isUiAlive()) return
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        if (hubDialog?.isShowing == true) {
            scanInventoryAsync(includePrivateCounts = currentOptions.includeClipboardVault || currentOptions.includeVolumeHistory)
        }
    }

    fun applyTheme(dark: Boolean) {
        isDarkTheme = dark
        postUiSafe {
            if (hubDialog?.isShowing == true) {
                applyThemeToHubChrome()
                renderHubBody()
            }
        }
    }

    fun detach() {
        isDetached = true
        activeCancelFlag.set(true)
        pendingSafOperation = null
        runCatching { hubDialog?.dismiss() }
        hubDialog = null
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        clearHubViews()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { ioExecutor.shutdownNow() }
    }

    private fun clearHubViews() {
        hubRootView = null
        hubHandleBar = null
        hubTitleView = null
        hubSubtitleView = null
        hubCloseBtn = null
        hubBodyCol = null
        hubExportBtn = null
    }

    // -------------------------------------------------------------------------
    // PRIMARY ENTRY POINT: EXPORT DATA HUB BOTTOM SHEET
    // -------------------------------------------------------------------------

    fun openExportHubSheet() {
        if (!isUiAlive()) return
        val existing = hubDialog
        if (existing != null && existing.isShowing) {
            scanInventoryAsync(includePrivateCounts = currentOptions.includeClipboardVault || currentOptions.includeVolumeHistory)
            return
        }

        // Strict privacy & lightweight default on every hub open: opt-in toggles start unchecked
        currentOptions = ExportOptions(
            includeSettings = true,
            includeChats = true,
            includeMemory = true,
            includeSkillPacksAndSlime = true,
            includeModelsManifest = true,
            includeReports = true,
            includeClipboardVault = false,
            includeVolumeHistory = false,
            includeModelWeights = false
        )

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        hubRootView = root

        val baseL = root.paddingLeft
        val baseT = root.paddingTop
        val baseR = root.paddingRight
        val baseB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(baseL, baseT, baseR, baseB + bottomInset)
            insets
        }

        val handleBar = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        }
        root.addView(handleBar)
        hubHandleBar = handleBar

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val titleView = TextView(activity).apply {
            text = "Export Data Hub"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitleView = TextView(activity).apply {
            text = "Streaming .zip archive · No duplicates in cacheDir · Secrets redacted"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        titleCol.addView(titleView)
        titleCol.addView(subtitleView)
        hubTitleView = titleView
        hubSubtitleView = subtitleView

        val closeBtn = TextView(activity).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            setOnClickListener { runCatching { dialog.dismiss() } }
        }
        hubCloseBtn = closeBtn
        headerRow.addView(titleCol)
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.60f).toInt()
            )
        }
        val bodyCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        hubBodyCol = bodyCol
        scroll.addView(bodyCol)
        root.addView(scroll)

        val exportBtn = TextView(activity).apply {
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(50)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                if (!currentOptions.anyCategorySelected()) return@setOnClickListener
                if (!checkSingleFlightAvailable()) return@setOnClickListener
                showPreExportConfirmationDialog(currentOptions, latestInventory)
            }
        }
        hubExportBtn = exportBtn
        root.addView(exportBtn)

        dialog.setContentView(root)
        trackDialog(dialog)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            FerritePlatformCompat.setSoftInputAdjustResizeCompat(this)
        }
        hubDialog = dialog
        applyThemeToHubChrome()
        renderHubBody()
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
        scanInventoryAsync(includePrivateCounts = false)
    }

    private fun applyThemeToHubChrome() {
        hubRootView?.background = makeTopRoundedDrawable(colorCard, colorBorder, 20)
        hubHandleBar?.background = makeRoundDrawable(colorBorder, colorBorder, 4)
        hubTitleView?.setTextColor(colorText)
        hubSubtitleView?.setTextColor(colorMuted)
        hubCloseBtn?.apply {
            setTextColor(colorMutedBright)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
        }
        updateExportButtonState()
    }

    private fun updateExportButtonState() {
        val btn = hubExportBtn ?: return
        val enabled = currentOptions.anyCategorySelected() && !exportInProgress.get()
        btn.isEnabled = enabled
        val inv = latestInventory
        val estStr = if (inv != null && enabled) {
            " (~" + formatBytes(inv.estimateSelectedBytes(currentOptions)) + ")"
        } else {
            ""
        }
        btn.text = when {
            exportInProgress.get() -> "Exporting…"
            !currentOptions.anyCategorySelected() -> "Select at least 1 category"
            else -> "Export Bundle (.zip)$estStr"
        }
        if (enabled) {
            btn.setTextColor(if (isDarkTheme) 0xFF041218.toInt() else Color.WHITE)
            btn.background = makeRoundDrawable(colorCyan, colorCyan, 12)
        } else {
            btn.setTextColor(colorMuted)
            btn.background = makeRoundDrawable(colorSurface, colorBorder, 12)
        }
    }

    private fun renderHubBody() {
        val body = hubBodyCol ?: return
        body.removeAllViews()
        val inv = latestInventory

        // Redaction & weights banner
        val redactionCard = makeInnerCard(colorActiveCardBg, colorCyanStroke).apply {
            orientation = LinearLayout.VERTICAL
        }
        redactionCard.addView(TextView(activity).apply {
            text = "Secrets Always Redacted · Weights Optional"
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        redactionCard.addView(TextView(activity).apply {
            text = "mcp_bearer_token and Hugging Face Bearer tokens are never exported. Downloaded .gguf/.litertlm weights stay excluded unless opted in below (uncompressed STORED mode)."
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(3), 0, 0)
        })
        body.addView(redactionCard, marginBottom(12))

        body.addView(makeSectionHeader("STANDARD EXPORT CATEGORIES"))

        body.addView(
            buildCategoryToggleRow(
                title = "Settings, Presets & Rules",
                subtitle = "Overlay geometry, gestures, EQ, BT/App rules & toolbox favorites",
                metric = if (inv != null) "JSON · ${formatBytes(inv.estSettingsBytes)}" else "scanning…",
                checked = currentOptions.includeSettings,
                isPrivate = false
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeSettings = isChecked)
                updateExportButtonState()
            },
            marginBottom(8)
        )

        body.addView(
            buildCategoryToggleRow(
                title = "Offline Chats (JSON & Markdown)",
                subtitle = "All sessions streamed to chats.json + readable .md transcripts",
                metric = if (inv != null) "${inv.sessionCount} chats · ${inv.messageCount} msgs · ~${formatBytes(inv.estChatsBytes)}" else "scanning…",
                checked = currentOptions.includeChats,
                isPrivate = false
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeChats = isChecked)
                updateExportButtonState()
            },
            marginBottom(8)
        )

        body.addView(
            buildCategoryToggleRow(
                title = "RAG Documents & Core Brain Facts",
                subtitle = "Indexed text chunks + Mem0 Core Brain pinned facts",
                metric = if (inv != null) "${inv.ragDocCount} docs (${inv.ragChunkCount} chunks) · ${inv.coreFactCount} facts · ~${formatBytes(inv.estMemoryBytes)}" else "scanning…",
                checked = currentOptions.includeMemory,
                isPrivate = false
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeMemory = isChecked)
                updateExportButtonState()
            },
            marginBottom(8)
        )

        body.addView(
            buildCategoryToggleRow(
                title = "Skill Packs & Slime Evolution",
                subtitle = "Custom Skill Packs, Slime XP, active minutes & form state",
                metric = if (inv != null) "${inv.skillPackCount} packs · ${inv.slimeXp} XP · ~${formatBytes(inv.estSkillSlimeBytes)}" else "scanning…",
                checked = currentOptions.includeSkillPacksAndSlime,
                isPrivate = false
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeSkillPacksAndSlime = isChecked)
                updateExportButtonState()
            },
            marginBottom(8)
        )

        body.addView(
            buildCategoryToggleRow(
                title = "Model Inventory Manifest",
                subtitle = "IDs, filenames, sizes, paired mmproj & URLs (no heavy weights)",
                metric = if (inv != null) "${inv.installedModelCount} installed / ${inv.catalogModelCount} total · ~${formatBytes(inv.estModelsManifestBytes)}" else "scanning…",
                checked = currentOptions.includeModelsManifest,
                isPrivate = false
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeModelsManifest = isChecked)
                updateExportButtonState()
            },
            marginBottom(8)
        )

        body.addView(
            buildCategoryToggleRow(
                title = "Diagnostics & Storage Reports",
                subtitle = "Device/RAM/thermal report + app-private storage summary",
                metric = if (inv != null) "2 reports · ~${formatBytes(inv.estReportsBytes)}" else "scanning…",
                checked = currentOptions.includeReports,
                isPrivate = false
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeReports = isChecked)
                updateExportButtonState()
            },
            marginBottom(12)
        )

        body.addView(makeSectionHeader("PRIVATE DATA (EXPLICIT OPT-IN)"))

        body.addView(
            buildCategoryToggleRow(
                title = "Clipboard Vault",
                subtitle = "Captured clips, extracted links, phone numbers & emails",
                metric = when {
                    !currentOptions.includeClipboardVault -> "Excluded by default · Tap to opt in"
                    inv?.clipboardVaultCount != null -> "${inv.clipboardVaultCount} clips · ~${formatBytes(inv.estClipboardVaultBytes)}"
                    else -> "scanning…"
                },
                checked = currentOptions.includeClipboardVault,
                isPrivate = true
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeClipboardVault = isChecked)
                updateExportButtonState()
                if (isChecked && latestInventory?.clipboardVaultCount == null) {
                    scanInventoryAsync(includePrivateCounts = true)
                } else {
                    renderHubBody()
                }
            },
            marginBottom(8)
        )

        body.addView(
            buildCategoryToggleRow(
                title = "Volume History Timeline",
                subtitle = "Timestamped volume triggers, streams & foreground app details",
                metric = when {
                    !currentOptions.includeVolumeHistory -> "Excluded by default · Tap to opt in"
                    inv?.volumeHistoryCount != null -> "${inv.volumeHistoryCount} events · ~${formatBytes(inv.estVolumeHistoryBytes)}"
                    else -> "scanning…"
                },
                checked = currentOptions.includeVolumeHistory,
                isPrivate = true
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeVolumeHistory = isChecked)
                updateExportButtonState()
                if (isChecked && latestInventory?.volumeHistoryCount == null) {
                    scanInventoryAsync(includePrivateCounts = true)
                } else {
                    renderHubBody()
                }
            },
            marginBottom(12)
        )

        body.addView(makeSectionHeader("HEAVY BINARY OPT-IN (UNCOMPRESSED STORED ZIP)"))

        val totalExportableWeights = inv?.installedWeightFileCount ?: 0
        val hasExportableWeights = inv == null || totalExportableWeights > 0
        val weightsMetric = when {
            inv == null -> "scanning downloaded models…"
            totalExportableWeights == 0 && inv.activeTransferModelCount > 0 ->
                "${inv.activeTransferModelCount} model transfer active · wait to export"
            totalExportableWeights == 0 -> "No installed models on disk"
            else -> {
                val mmNote = if (inv.installedMmprojFileCount > 0) " + ${inv.installedMmprojFileCount} mmproj" else ""
                val skipNote = if (inv.activeTransferModelCount > 0) " (${inv.activeTransferModelCount} active skipped)" else ""
                if (currentOptions.includeModelWeights) {
                    "Included (STORED) · ${inv.installedWeightFileCount} models$mmNote · ~${formatBytes(inv.estModelWeightsBytes)}$skipNote"
                } else {
                    "Excluded by default · ${inv.installedWeightFileCount} models$mmNote (${formatBytes(inv.estModelWeightsBytes)})$skipNote"
                }
            }
        }
        body.addView(
            buildCategoryToggleRow(
                title = "Downloaded Model Weights",
                subtitle = "All installed .gguf/.litertlm weights + paired mmproj (active downloads & .part skipped)",
                metric = weightsMetric,
                checked = currentOptions.includeModelWeights && hasExportableWeights,
                isPrivate = true,
                badgeLabel = "STORED · Uncompressed",
                enabled = hasExportableWeights
            ) { isChecked ->
                currentOptions = currentOptions.copy(includeModelWeights = isChecked && hasExportableWeights)
                updateExportButtonState()
                renderHubBody()
            },
            marginBottom(4)
        )

        updateExportButtonState()
    }

    private fun buildCategoryToggleRow(
        title: String,
        subtitle: String,
        metric: String,
        checked: Boolean,
        isPrivate: Boolean,
        badgeLabel: String = "Private · Plain-text",
        enabled: Boolean = true,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val card = makeInnerCard(
            fillColor = if (isPrivate && checked) colorWarningBg else colorSurface,
            strokeColor = if (isPrivate && checked) colorWarning else colorBorder
        ).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            alpha = if (enabled) 1f else 0.62f
        }

        val checkBox = CheckBox(activity).apply {
            isChecked = checked
            isEnabled = enabled
            minWidth = dp(48)
            minHeight = dp(48)
            gravity = Gravity.CENTER
            setOnCheckedChangeListener { _, next ->
                onToggle(next)
            }
        }
        card.addView(checkBox)

        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
        }

        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(activity).apply {
            text = title
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        })
        if (isPrivate) {
            titleRow.addView(TextView(activity).apply {
                text = badgeLabel
                setTextColor(colorWarning)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = makeRoundDrawable(colorCard, colorWarning, 8)
            })
        }
        textCol.addView(titleRow)

        textCol.addView(TextView(activity).apply {
            text = subtitle
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, dp(3))
        })

        textCol.addView(TextView(activity).apply {
            text = metric
            setTextColor(if (isPrivate) colorWarning else colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        })

        card.addView(textCol)
        if (enabled) {
            card.setOnClickListener {
                checkBox.isChecked = !checkBox.isChecked
            }
        }
        return card
    }

    // -------------------------------------------------------------------------
    // OFF-MAIN INVENTORY SCANNER
    // -------------------------------------------------------------------------

    private fun scanInventoryAsync(includePrivateCounts: Boolean) {
        if (isDetached) return
        runCatching {
            ioExecutor.execute {
                if (isDetached) return@execute
                val sessions = runCatching { ragStore.listSessions() }.getOrDefault(emptyList())
                val msgCount = sessions.sumOf { it.messageCount }
                val estChats = (sessions.size * 640L) + (msgCount * 520L)

                val ragDocs = runCatching { ragStore.listRagDocuments() }.getOrDefault(emptyList())
                val ragChunks = runCatching { ragStore.getRagChunkCount() }.getOrDefault(0)
                val coreFacts = runCatching { ragStore.listCoreFacts() }.getOrDefault(emptyList())
                val estMemory = (ragDocs.sumOf { it.charCount.toLong() } * 2L) + (coreFacts.size * 220L) + 512L

                val packs = runCatching { SkillPackRepository.loadAll(prefs) }.getOrDefault(emptyList())
                val slimeXp = prefs.getInt(SlimeEvolutionManager.KEY_XP_POINTS, 0)
                val estSkills = (packs.size * 380L) + 320L

                val presets = runCatching { modelManager.getAllModelsIncludingByom() }.getOrDefault(emptyList())
                val installedModels = runCatching { modelManager.listInstalledModels() }.getOrDefault(emptyList())
                val estManifest = (presets.size * 460L) + 512L

                val exportableWeightItems = runCatching { collectExportableModelWeightFiles() }.getOrDefault(emptyList())
                val readyWeights = exportableWeightItems.filter { !it.skippedBecauseActiveTransfer }
                val readyWeightCount = readyWeights.count { !it.isMmproj }
                val readyMmprojCount = readyWeights.count { it.isMmproj }
                val estWeightsBytes = readyWeights.sumOf { it.file.length().coerceAtLeast(0L) }
                val activeTransferWeightsCount = exportableWeightItems.count { it.skippedBecauseActiveTransfer }

                if (readyWeightCount == 0 && currentOptions.includeModelWeights) {
                    currentOptions = currentOptions.copy(includeModelWeights = false)
                }

                val estSettings = runCatching { buildSettingsBackupJson().toString().length.toLong() }.getOrDefault(4096L)
                val estReports = 4096L

                val clipCount = if (includePrivateCounts) runCatching { ragStore.getClipboardVaultCount() }.getOrNull() else null
                val volCount = if (includePrivateCounts) runCatching { VolumeHistoryStore.getCount(activity.applicationContext) }.getOrNull() else null

                val snapshot = ExportInventorySnapshot(
                    sessionCount = sessions.size,
                    messageCount = msgCount,
                    estChatsBytes = estChats.coerceAtLeast(if (sessions.isEmpty()) 256L else 512L),
                    ragDocCount = ragDocs.size,
                    ragChunkCount = ragChunks,
                    coreFactCount = coreFacts.size,
                    estMemoryBytes = estMemory.coerceAtLeast(512L),
                    skillPackCount = packs.size,
                    slimeXp = slimeXp,
                    estSkillSlimeBytes = estSkills,
                    installedModelCount = installedModels.size,
                    catalogModelCount = presets.size,
                    estModelsManifestBytes = estManifest,
                    estSettingsBytes = estSettings,
                    estReportsBytes = estReports,
                    clipboardVaultCount = clipCount,
                    estClipboardVaultBytes = ((clipCount ?: 0) * 320L) + 128L,
                    volumeHistoryCount = volCount,
                    estVolumeHistoryBytes = ((volCount ?: 0) * 180L) + 128L,
                    installedWeightFileCount = readyWeightCount,
                    installedMmprojFileCount = readyMmprojCount,
                    estModelWeightsBytes = estWeightsBytes,
                    activeTransferModelCount = activeTransferWeightsCount
                )
                latestInventory = snapshot
                postUiSafe {
                    if (hubDialog?.isShowing == true) {
                        renderHubBody()
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // PRE-EXPORT CONFIRMATION SUMMARY DIALOG
    // -------------------------------------------------------------------------

    private fun showPreExportConfirmationDialog(
        options: ExportOptions,
        inventory: ExportInventorySnapshot?
    ) {
        if (!isUiAlive()) return
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = makeRoundDrawable(colorCard, colorBorder, 18)
        }

        root.addView(TextView(activity).apply {
            text = "Confirm Bundle Export"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val estText = if (inventory != null) formatBytes(inventory.estimateSelectedBytes(options)) else "Calculating…"
        root.addView(TextView(activity).apply {
            text = "Estimated size: ~$estText · Standard: ${options.selectedStandardCount()}/6 · Opt-ins: ${options.selectedPrivateCount() + options.selectedHeavyCount()}/3"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(12))
        })

        val summaryCard = makeInnerCard(colorSurface, colorBorder).apply {
            orientation = LinearLayout.VERTICAL
        }
        val rows = buildList {
            if (options.includeSettings) add("Settings & Rules" to "settings_backup.json")
            if (options.includeChats) add("Chats (JSON + .md)" to "${inventory?.sessionCount ?: 0} chats / ${inventory?.messageCount ?: 0} msgs")
            if (options.includeMemory) add("RAG & Core Brain" to "${inventory?.ragDocCount ?: 0} docs / ${inventory?.coreFactCount ?: 0} facts")
            if (options.includeSkillPacksAndSlime) add("Skill Packs & Slime" to "${inventory?.skillPackCount ?: 0} packs")
            if (options.includeModelsManifest) add("Model Manifest" to "${inventory?.installedModelCount ?: 0} installed")
            if (options.includeReports) add("Diagnostics & Storage" to "2 reports")
            if (options.includeClipboardVault) add("Clipboard Vault (Private)" to "${inventory?.clipboardVaultCount ?: 0} clips")
            if (options.includeVolumeHistory) add("Volume History (Private)" to "${inventory?.volumeHistoryCount ?: 0} events")
            if (options.includeModelWeights) {
                val wCount = inventory?.installedWeightFileCount ?: 0
                val mmCount = inventory?.installedMmprojFileCount ?: 0
                val mmSuffix = if (mmCount > 0) " + $mmCount mmproj" else ""
                add("Model Weights (STORED)" to "$wCount models$mmSuffix · ${formatBytes(inventory?.estModelWeightsBytes ?: 0L)}")
            }
        }
        rows.forEachIndexed { idx, (label, valText) ->
            val r = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, if (idx == 0) 0 else dp(5), 0, 0)
            }
            r.addView(TextView(activity).apply {
                text = label
                setTextColor(colorMutedBright)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            })
            r.addView(TextView(activity).apply {
                text = valText
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            })
            summaryCard.addView(r)
        }
        root.addView(summaryCard, marginBottom(10))

        val hasOptInNotes = options.selectedPrivateCount() > 0 || options.includeModelWeights
        root.addView(TextView(activity).apply {
            text = "🔒 mcp_bearer_token and Hugging Face Bearer tokens remain strictly redacted across every file."
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeRoundDrawable(colorActiveCardBg, colorCyanStroke, 10)
        }, marginBottom(if (hasOptInNotes) 8 else 14))

        if (options.selectedPrivateCount() > 0) {
            root.addView(TextView(activity).apply {
                text = "⚠ Private plain-text opt-in enabled: selected Clipboard Vault / Volume History entries will be written unencrypted into the ZIP."
                setTextColor(colorWarning)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = makeRoundDrawable(colorWarningBg, colorWarning, 10)
            }, marginBottom(if (options.includeModelWeights) 8 else 14))
        }

        if (options.includeModelWeights) {
            root.addView(TextView(activity).apply {
                text = "📦 Uncompressed STORED weights: streams straight to SAF with zero cacheDir copies. Active downloads & .part files are skipped; legacy FAT32 USB drives cap single files at 4 GB."
                setTextColor(colorWarning)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = makeRoundDrawable(colorWarningBg, colorWarning, 10)
            }, marginBottom(14))
        }

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnRow.addView(TextView(activity).apply {
            text = "Back"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { runCatching { dialog.dismiss() } }
        })
        btnRow.addView(TextView(activity).apply {
            text = "Choose Location"
            setTextColor(if (isDarkTheme) 0xFF041218.toInt() else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorCyan, colorCyan, 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f)
            setOnClickListener {
                if (!checkSingleFlightAvailable()) return@setOnClickListener
                runCatching { dialog.dismiss() }
                pendingSafOperation = PendingSafOperation.ZipBundle(options)
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                launchSafCreateDocument("application/zip", "ferrite-export-$stamp.zip")
            }
        })
        root.addView(btnRow)

        val scroller = ScrollView(activity).apply { addView(root) }
        dialog.setContentView(scroller)
        trackDialog(dialog)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.66f)
        }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    // -------------------------------------------------------------------------
    // WAVE 2 ENTRY POINTS: SINGLE-CHAT EXPORT & STREAMING MODEL BINARY EXPORT
    // -------------------------------------------------------------------------

    private fun checkSingleFlightAvailable(): Boolean {
        if (exportInProgress.get()) {
            postUiSafe {
                Toast.makeText(activity, "Export already in progress", Toast.LENGTH_SHORT).show()
            }
            return false
        }
        return true
    }

    fun startSingleChatSafExport(session: AsmChatSession, format: SingleChatFormat) {
        if (!isUiAlive() || !checkSingleFlightAvailable()) return
        val suggestedName = buildSingleChatFileName(session.title, format, System.currentTimeMillis())
        pendingSafOperation = PendingSafOperation.SingleChat(session, format)
        launchSafCreateDocument(format.mimeType, suggestedName)
    }

    fun startModelBinarySafExport(
        sourceFile: File,
        pairedMmproj: File? = null,
        displayName: String = sourceFile.name,
        roleLabel: String = "Model"
    ) {
        if (!isUiAlive() || !checkSingleFlightAvailable()) return
        if (!sourceFile.exists() || !sourceFile.isFile) {
            Toast.makeText(activity, "Model file not found on disk: ${sourceFile.name}", Toast.LENGTH_SHORT).show()
            return
        }
        if (modelManager.isTargetTransferActive(sourceFile.name)) {
            Toast.makeText(activity, "Wait for active download or import of ${sourceFile.name} to finish.", Toast.LENGTH_SHORT).show()
            return
        }
        val validPair = pairedMmproj?.takeIf { it.exists() && it.isFile }
        if (validPair != null) {
            showPairedModelBinaryChooserDialog(sourceFile, validPair, displayName, roleLabel)
            return
        }
        launchModelBinarySafPicker(sourceFile, pairedMmproj = null, displayName = displayName, roleLabel = roleLabel)
    }

    private fun launchModelBinarySafPicker(
        sourceFile: File,
        pairedMmproj: File?,
        displayName: String,
        roleLabel: String
    ) {
        if (!isUiAlive() || !checkSingleFlightAvailable()) return
        if (!sourceFile.exists() || !sourceFile.isFile) {
            Toast.makeText(activity, "Source file missing: ${sourceFile.name}", Toast.LENGTH_SHORT).show()
            return
        }
        if (modelManager.isTargetTransferActive(sourceFile.name)) {
            Toast.makeText(activity, "Cannot export ${sourceFile.name} while transfer is active.", Toast.LENGTH_SHORT).show()
            return
        }
        pendingSafOperation = PendingSafOperation.RawBinaryFile(
            sourceFile = sourceFile,
            pairedMmproj = pairedMmproj,
            displayName = displayName,
            roleLabel = roleLabel
        )
        launchSafCreateDocument("application/octet-stream", sourceFile.name)
    }

    private fun showPairedModelBinaryChooserDialog(
        weightsFile: File,
        pairedMmproj: File,
        displayName: String,
        roleLabel: String
    ) {
        if (!isUiAlive()) return
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = makeRoundDrawable(colorCard, colorBorder, 18)
        }
        root.addView(TextView(activity).apply {
            text = "Export Vision Model Pair"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(activity).apply {
            text = "$displayName · Read-only SAF stream (safe while model is loaded)"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(12))
        })

        val pairCard = makeInnerCard(colorSurface, colorBorder).apply {
            orientation = LinearLayout.VERTICAL
        }
        pairCard.addView(TextView(activity).apply {
            text = "Weights: ${weightsFile.name} (${formatBytes(weightsFile.length())})"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        })
        pairCard.addView(TextView(activity).apply {
            text = "Paired mmproj: ${pairedMmproj.name} (${formatBytes(pairedMmproj.length())})"
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(5), 0, 0)
        })
        pairCard.addView(TextView(activity).apply {
            text = "Vision GGUF models require both files when restored. Export weights first, then tap Export Paired mmproj."
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(pairCard, marginBottom(14))

        root.addView(TextView(activity).apply {
            text = "Export Model Weights (${formatBytes(weightsFile.length())})"
            setTextColor(if (isDarkTheme) 0xFF041218.toInt() else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = makeRoundDrawable(colorCyan, colorCyan, 12)
            setOnClickListener {
                runCatching { dialog.dismiss() }
                launchModelBinarySafPicker(
                    sourceFile = weightsFile,
                    pairedMmproj = pairedMmproj,
                    displayName = displayName,
                    roleLabel = roleLabel
                )
            }
        }, marginBottom(8))

        val mmBusy = modelManager.isTargetTransferActive(pairedMmproj.name)
        root.addView(TextView(activity).apply {
            text = if (mmBusy) "mmproj Transferring…" else "Export Paired mmproj (${formatBytes(pairedMmproj.length())})"
            setTextColor(if (mmBusy) colorMuted else colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = makeRoundDrawable(colorSurface, if (mmBusy) colorBorder else colorCyanStroke, 12)
            isEnabled = !mmBusy
            alpha = if (mmBusy) 0.6f else 1f
            if (!mmBusy) {
                setOnClickListener {
                    runCatching { dialog.dismiss() }
                    launchModelBinarySafPicker(
                        sourceFile = pairedMmproj,
                        pairedMmproj = null,
                        displayName = "$displayName (mmproj)",
                        roleLabel = "Vision Projector"
                    )
                }
            }
        }, marginBottom(8))

        root.addView(TextView(activity).apply {
            text = "Cancel"
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorCard, colorBorder, 12)
            setOnClickListener { runCatching { dialog.dismiss() } }
        })

        val scroller = ScrollView(activity).apply { addView(root) }
        dialog.setContentView(scroller)
        trackDialog(dialog)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.66f)
        }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    private fun showPairedMmprojFollowupDialog(
        weightsName: String,
        copiedBytes: Long,
        pairedMmproj: File,
        displayName: String
    ) {
        if (!isUiAlive() || !pairedMmproj.exists()) return
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = makeRoundDrawable(colorCard, colorBorder, 18)
        }
        root.addView(TextView(activity).apply {
            text = "Weights Exported (${formatMb(copiedBytes)})"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(activity).apply {
            text = "$weightsName saved safely. Also export its paired vision projector (${pairedMmproj.name}, ${formatBytes(pairedMmproj.length())}) so image inputs work cleanly?"
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(6), 0, dp(14))
        })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnRow.addView(TextView(activity).apply {
            text = "Done"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { runCatching { dialog.dismiss() } }
        })
        btnRow.addView(TextView(activity).apply {
            text = "Export Paired mmproj"
            setTextColor(if (isDarkTheme) 0xFF041218.toInt() else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorCyan, colorCyan, 12)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f)
            setOnClickListener {
                runCatching { dialog.dismiss() }
                launchModelBinarySafPicker(
                    sourceFile = pairedMmproj,
                    pairedMmproj = null,
                    displayName = "$displayName (mmproj)",
                    roleLabel = "Vision Projector"
                )
            }
        })
        root.addView(btnRow)

        val scroller = ScrollView(activity).apply { addView(root) }
        dialog.setContentView(scroller)
        trackDialog(dialog)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.90f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.66f)
        }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    // -------------------------------------------------------------------------
    // DYNAMIC SAF CALLBACK HANDLERS & STREAMING PROGRESS SHEET
    // -------------------------------------------------------------------------

    fun handleCreateDocumentResult(uri: Uri) {
        val op = pendingSafOperation
        pendingSafOperation = null
        if (op == null || !isUiAlive()) return
        when (op) {
            is PendingSafOperation.ZipBundle -> startStreamingZipExport(uri, op.options)
            is PendingSafOperation.SingleChat -> startStreamingSingleChatExport(uri, op.session, op.format)
            is PendingSafOperation.RawBinaryFile -> startStreamingBinaryCopy(
                uri = uri,
                sourceFile = op.sourceFile,
                pairedMmproj = op.pairedMmproj,
                displayName = op.displayName,
                roleLabel = op.roleLabel
            )
        }
    }

    fun handleCreateDocumentCanceled() {
        pendingSafOperation = null
    }

    private data class ProgressDialogHandles(
        val dialog: Dialog,
        val tvStage: TextView,
        val progressBar: ProgressBar,
        val tvMetrics: TextView
    )

    private fun showStreamingProgressDialog(
        titleText: String,
        initialStage: String,
        initialMetrics: String
    ): ProgressDialogHandles {
        val progressDialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(false)
            setCanceledOnTouchOutside(false)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = makeRoundDrawable(colorCard, colorBorder, 18)
        }
        val tvTitle = TextView(activity).apply {
            text = titleText
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvStage = TextView(activity).apply {
            text = initialStage
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(6), 0, dp(10))
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 2
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val tvMetrics = TextView(activity).apply {
            text = initialMetrics
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(12))
        }
        val btnCancel = TextView(activity).apply {
            text = "Cancel Export"
            setTextColor(colorDangerText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorDangerBg, colorDangerBorder, 12)
        }
        btnCancel.setOnClickListener {
            activeCancelFlag.set(true)
            btnCancel.isEnabled = false
            btnCancel.text = "Canceling…"
            tvStage.text = "Stopping safely & removing partial file…"
        }

        root.addView(tvTitle)
        root.addView(tvStage)
        root.addView(progressBar)
        root.addView(tvMetrics)
        root.addView(btnCancel)

        progressDialog.setContentView(root)
        trackDialog(progressDialog)
        progressDialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.90f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.68f)
        }
        runCatching { progressDialog.show() }.onFailure { activeDialogs.remove(progressDialog) }
        return ProgressDialogHandles(progressDialog, tvStage, progressBar, tvMetrics)
    }

    private fun deletePartialSafUriQuietly(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(activity.contentResolver, uri) }
            .onFailure {
                runCatching { activity.contentResolver.delete(uri, null, null) }
            }
    }

    private fun formatActionableIoHint(t: Throwable?): String {
        val msg = t?.message.orEmpty()
        return if (msg.contains("ENOSPC", ignoreCase = true) || msg.contains("space", ignoreCase = true)) {
            "Storage full — free space or choose an exFAT/external drive (FAT32 caps single files at 4 GB) and try again."
        } else {
            "Export failed (${msg.ifBlank { "I/O error" }}). Verify destination free space (note FAT32 4 GB file limit) and folder write access."
        }
    }

    private fun startStreamingSingleChatExport(
        uri: Uri,
        session: AsmChatSession,
        format: SingleChatFormat
    ) {
        if (!isUiAlive()) return
        if (exportInProgress.getAndSet(true)) {
            Toast.makeText(activity, "Export already in progress", Toast.LENGTH_SHORT).show()
            return
        }
        activeCancelFlag.set(false)
        updateExportButtonState()

        val ui = showStreamingProgressDialog(
            titleText = "Exporting Chat (${format.label})",
            initialStage = session.title.ifBlank { "Offline Chat" },
            initialMetrics = "0 B written"
        )

        ioExecutor.execute {
            var rawOut: OutputStream? = null
            var bufferedWriter: BufferedWriter? = null
            var exportedMsgs = 0
            var writtenBytes = 0L
            var canceled = false
            var failureError: Throwable? = null

            try {
                if (activeCancelFlag.get() || isDetached) throw CancellationException("Export canceled")
                val messages = ragStore.getMessages(session.id)
                exportedMsgs = messages.size
                postUiSafe {
                    ui.progressBar.progress = 35
                    ui.tvStage.text = "Streaming ${messages.size} message(s)…"
                }

                val opened = activity.contentResolver.openOutputStream(uri, "w")
                    ?: activity.contentResolver.openOutputStream(uri)
                    ?: throw IOException("Unable to open chosen SAF destination.")
                rawOut = opened
                val countingOut = DigestCountingOutputStream(BufferedOutputStream(opened, 16 * 1024))
                val writer = BufferedWriter(OutputStreamWriter(countingOut, Charsets.UTF_8))
                bufferedWriter = writer

                if (activeCancelFlag.get() || isDetached) throw CancellationException("Export canceled")
                when (format) {
                    SingleChatFormat.MARKDOWN -> {
                        val md = formatSessionMarkdown(session, messages)
                        writer.write(md)
                        writer.flush()
                    }
                    SingleChatFormat.JSON -> {
                        val jw = AndroidJsonWriterSink(writer)
                        writeSingleChatJson(
                            jw = jw,
                            session = session,
                            messages = messages,
                            cancelCheck = { activeCancelFlag.get() || isDetached }
                        )
                        jw.flush()
                        writer.flush()
                    }
                }
                countingOut.flush()
                writtenBytes = countingOut.byteCount
                if (activeCancelFlag.get() || isDetached) throw CancellationException("Export canceled")

                postUiSafe {
                    ui.progressBar.progress = 100
                    ui.tvStage.text = "Finalizing SAF file…"
                    ui.tvMetrics.text = "${formatBytes(writtenBytes)} written"
                }
            } catch (ce: CancellationException) {
                canceled = true
                failureError = ce
            } catch (t: Throwable) {
                failureError = t
                if (activeCancelFlag.get()) canceled = true
            } finally {
                // Guard #3: ALWAYS close SAF OutputStream BEFORE DocumentsContract.deleteDocument
                runCatching { bufferedWriter?.flush() }
                runCatching { bufferedWriter?.close() }
                runCatching { rawOut?.close() }

                if (canceled || failureError != null) {
                    deletePartialSafUriQuietly(uri)
                }
            }

            exportInProgress.set(false)
            postUiSafe {
                runCatching { ui.dialog.dismiss() }
                updateExportButtonState()
                when {
                    canceled -> Toast.makeText(activity, "Chat export canceled — partial file removed.", Toast.LENGTH_SHORT).show()
                    failureError != null -> Toast.makeText(activity, formatActionableIoHint(failureError), Toast.LENGTH_LONG).show()
                    else -> {
                        val countNote = if (exportedMsgs == 0) "empty session" else "$exportedMsgs messages"
                        Toast.makeText(
                            activity,
                            "Exported '${session.title.ifBlank { "Offline Chat" }}' ($countNote · ${formatBytes(writtenBytes)})",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun startStreamingBinaryCopy(
        uri: Uri,
        sourceFile: File,
        pairedMmproj: File?,
        displayName: String,
        roleLabel: String
    ) {
        if (!isUiAlive()) return
        if (exportInProgress.getAndSet(true)) {
            Toast.makeText(activity, "Export already in progress", Toast.LENGTH_SHORT).show()
            return
        }
        activeCancelFlag.set(false)
        updateExportButtonState()

        val totalBytes = sourceFile.length().coerceAtLeast(0L)
        val ui = showStreamingProgressDialog(
            titleText = "Exporting $roleLabel Binary",
            initialStage = sourceFile.name,
            initialMetrics = "0.0 MB / ${formatMb(totalBytes)} (0%) · 0.0 MB/s"
        )

        ioExecutor.execute {
            var inStream: InputStream? = null
            var outStream: OutputStream? = null
            var copiedBytes = 0L
            var canceled = false
            var failureError: Throwable? = null

            try {
                if (!sourceFile.exists() || !sourceFile.isFile) {
                    throw IOException("Source binary no longer exists: ${sourceFile.name}")
                }
                val openedOut = activity.contentResolver.openOutputStream(uri, "w")
                    ?: activity.contentResolver.openOutputStream(uri)
                    ?: throw IOException("Unable to open chosen SAF destination.")
                outStream = openedOut
                inStream = FileInputStream(sourceFile)

                copiedBytes = copyStreamChunkedWithProgress(
                    input = inStream,
                    output = openedOut,
                    totalBytes = totalBytes,
                    chunkSizeBytes = DEFAULT_BINARY_CHUNK_BYTES,
                    minNotifyIntervalMs = PROGRESS_THROTTLE_MS,
                    cancelCheck = { activeCancelFlag.get() || isDetached }
                ) { copied, total, pct, mbPerSec ->
                    postUiSafe {
                        ui.progressBar.progress = pct
                        ui.tvMetrics.text = String.format(
                            Locale.US,
                            "%s / %s (%d%%) · %.1f MB/s",
                            formatMb(copied),
                            formatMb(total),
                            pct,
                            mbPerSec
                        )
                    }
                }
            } catch (ce: CancellationException) {
                canceled = true
                failureError = ce
            } catch (t: Throwable) {
                failureError = t
                if (activeCancelFlag.get()) canceled = true
            } finally {
                // Guard #3: ALWAYS close SAF OutputStream BEFORE DocumentsContract.deleteDocument
                runCatching { outStream?.flush() }
                runCatching { outStream?.close() }
                runCatching { inStream?.close() }

                if (canceled || failureError != null) {
                    deletePartialSafUriQuietly(uri)
                }
            }

            exportInProgress.set(false)
            postUiSafe {
                runCatching { ui.dialog.dismiss() }
                updateExportButtonState()
                when {
                    canceled -> Toast.makeText(activity, "Binary export canceled — partial file removed.", Toast.LENGTH_SHORT).show()
                    failureError != null -> Toast.makeText(activity, formatActionableIoHint(failureError), Toast.LENGTH_LONG).show()
                    else -> {
                        val validPair = pairedMmproj?.takeIf { it.exists() && it.isFile }
                        if (validPair != null) {
                            showPairedMmprojFollowupDialog(
                                weightsName = sourceFile.name,
                                copiedBytes = copiedBytes,
                                pairedMmproj = validPair,
                                displayName = displayName
                            )
                        } else {
                            Toast.makeText(
                                activity,
                                "Exported ${sourceFile.name} (${formatMb(copiedBytes)})",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
    }

    private fun startStreamingZipExport(uri: Uri, options: ExportOptions) {
        if (!isUiAlive()) return
        if (exportInProgress.getAndSet(true)) {
            Toast.makeText(activity, "Export already in progress", Toast.LENGTH_SHORT).show()
            return
        }
        activeCancelFlag.set(false)
        updateExportButtonState()

        val progressDialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(false)
            setCanceledOnTouchOutside(false)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = makeRoundDrawable(colorCard, colorBorder, 18)
        }
        val tvTitle = TextView(activity).apply {
            text = "Exporting Data Bundle…"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvStage = TextView(activity).apply {
            text = "Preparing SAF stream…"
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(6), 0, dp(10))
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 4
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val tvBytes = TextView(activity).apply {
            text = "0 B written"
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(12))
        }
        val btnCancel = TextView(activity).apply {
            text = "Cancel Export"
            setTextColor(colorDangerText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorDangerBg, colorDangerBorder, 12)
        }
        btnCancel.setOnClickListener {
            activeCancelFlag.set(true)
            btnCancel.isEnabled = false
            btnCancel.text = "Canceling…"
            tvStage.text = "Stopping safely & removing partial archive…"
        }

        root.addView(tvTitle)
        root.addView(tvStage)
        root.addView(progressBar)
        root.addView(tvBytes)
        root.addView(btnCancel)

        progressDialog.setContentView(root)
        trackDialog(progressDialog)
        progressDialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.90f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.68f)
        }
        runCatching { progressDialog.show() }.onFailure { activeDialogs.remove(progressDialog) }

        ioExecutor.execute {
            var rawOut: OutputStream? = null
            var zos: ZipOutputStream? = null
            var summary: BundleWriteSummary? = null
            var canceled = false
            var failureError: Throwable? = null

            try {
                val dataSource = createAndroidBundleDataSource()
                val opened = activity.contentResolver.openOutputStream(uri, "w")
                    ?: activity.contentResolver.openOutputStream(uri)
                    ?: throw IOException("Unable to open chosen SAF destination.")
                rawOut = opened
                zos = ZipOutputStream(BufferedOutputStream(opened, 32 * 1024))

                summary = writeBundleToZip(
                    zos = zos,
                    options = options,
                    dataSource = dataSource,
                    cancelCheck = { activeCancelFlag.get() || isDetached },
                    onProgress = { pct, stage, bytesSoFar ->
                        postUiSafe {
                            progressBar.progress = pct.coerceIn(0, 100)
                            tvStage.text = stage
                            tvBytes.text = "${formatBytes(bytesSoFar)} written"
                        }
                    }
                )
                zos.finish()
            } catch (ce: CancellationException) {
                canceled = true
                failureError = ce
            } catch (t: Throwable) {
                failureError = t
                if (activeCancelFlag.get()) canceled = true
            } finally {
                // Guard #5: ALWAYS close streams cleanly BEFORE deleting partial/canceled SAF document!
                runCatching { zos?.flush() }
                runCatching { zos?.close() }
                runCatching { rawOut?.close() }

                if (canceled || failureError != null) {
                    runCatching { DocumentsContract.deleteDocument(activity.contentResolver, uri) }
                        .onFailure {
                            runCatching { activity.contentResolver.delete(uri, null, null) }
                        }
                }
            }

            exportInProgress.set(false)
            postUiSafe {
                runCatching { progressDialog.dismiss() }
                updateExportButtonState()
                when {
                    canceled -> {
                        Toast.makeText(activity, "Export canceled — partial file removed.", Toast.LENGTH_SHORT).show()
                    }
                    failureError != null -> {
                        Toast.makeText(activity, formatActionableIoHint(failureError), Toast.LENGTH_LONG).show()
                    }
                    summary != null -> {
                        val s = summary ?: return@postUiSafe
                        val weightNote = if (s.modelWeightFileCount > 0) {
                            " · ${s.modelWeightFileCount} model weights"
                        } else {
                            ""
                        }
                        Toast.makeText(
                            activity,
                            "Exported ${s.entries.size} files (${formatBytes(s.totalUncompressedBytes)}$weightNote) to .zip",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun collectExportableModelWeightFiles(): List<ModelWeightExportItem> {
        val byName = LinkedHashMap<String, ModelWeightExportItem>()
        val presets = runCatching { modelManager.getAllModelsIncludingByom() }.getOrDefault(emptyList())

        fun registerCandidate(file: File, isMmproj: Boolean) {
            if (!file.exists() || !file.isFile || file.name.endsWith(".part", ignoreCase = true)) return
            if (byName.containsKey(file.name)) return
            val busy = modelManager.isTargetTransferActive(file.name)
            byName[file.name] = ModelWeightExportItem(
                file = file,
                zipPath = "models/weights/${file.name}",
                isMmproj = isMmproj,
                skippedBecauseActiveTransfer = busy
            )
        }

        for (preset in presets) {
            if (modelManager.isModelInstalled(preset)) {
                registerCandidate(modelManager.getModelFile(preset), isMmproj = false)
                modelManager.getMmprojFile(preset)?.let { mmFile ->
                    registerCandidate(mmFile, isMmproj = true)
                }
            }
        }

        val dirFiles = runCatching { modelManager.getModelsDir().listFiles()?.toList().orEmpty() }.getOrDefault(emptyList())
        for (f in dirFiles) {
            if (!f.isFile || f.name.endsWith(".part", ignoreCase = true)) continue
            if (f.name.contains("mmproj", ignoreCase = true)) continue
            if (!byName.containsKey(f.name) && modelManager.isValidModelPayload(f)) {
                registerCandidate(f, isMmproj = false)
            }
        }

        return byName.values.toList()
    }

    // -------------------------------------------------------------------------
    // ANDROID RUNTIME DATA SOURCE
    // -------------------------------------------------------------------------

    private fun createAndroidBundleDataSource(): BundleDataSource {
        val pkgInfo = runCatching {
            val pm = activity.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(activity.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(activity.packageName, 0)
            }
        }.getOrNull()
        val appVer = pkgInfo?.versionName ?: "6.3"
        val verCode = if (pkgInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pkgInfo.versionCode
        } else 31

        return object : BundleDataSource {
            override val appVersion: String = appVer
            override val versionCode: Int = verCode
            override val packageName: String = activity.packageName

            override fun getSettingsBackupJson(): JSONObject = buildSettingsBackupJson()

            override fun listChatSessions(): List<AsmChatSession> = ragStore.listSessions()

            override fun getSessionMessages(sessionId: String): List<AsmChatMessageRecord> =
                ragStore.getMessages(sessionId)

            override fun listRagDocumentsForExport(): List<RagExportDocItem> {
                val docs = ragStore.listRagDocuments()
                return docs.map { d ->
                    RagExportDocItem(
                        doc = d,
                        contentSha256 = ragStore.getDocumentSha256(d.id),
                        chunks = ragStore.listChunksForDocumentExport(d.id)
                    )
                }
            }

            override fun listCoreFacts(): List<CoreFactRecord> = ragStore.listCoreFacts()

            override fun buildSkillPacksAndSlimeJson(): JSONObject {
                val packsArr = runCatching {
                    JSONArray(SkillPackRepository.exportJson(prefs))
                }.getOrElse { JSONArray() }
                val slimeObj = JSONObject().apply {
                    put("activeSeconds", prefs.getLong(SlimeEvolutionManager.KEY_ACTIVE_SECONDS, 0L))
                    put("xpPoints", prefs.getInt(SlimeEvolutionManager.KEY_XP_POINTS, 0))
                    put(
                        "activeForm",
                        prefs.getString(
                            SlimeEvolutionManager.KEY_ACTIVE_FORM,
                            SlimeEvolutionManager.SlimeForm.PLAYFUL_L1.id
                        )
                    )
                    put("unlockAll", prefs.getBoolean(SlimeEvolutionManager.KEY_UNLOCK_ALL, false))
                    put("pokeQuipsEnabled", prefs.getBoolean(SlimeEvolutionManager.KEY_POKE_QUIPS_ENABLED, true))
                }
                return JSONObject().apply {
                    put("exportedAtMs", System.currentTimeMillis())
                    put("skillPackCount", packsArr.length())
                    put("skillPacks", packsArr)
                    put("slimeEvolution", slimeObj)
                }
            }

            override fun buildModelsManifestJson(): JSONObject {
                val allPresets = modelManager.getAllModelsIncludingByom()
                val activePath = modelManager.getActiveModelPath()
                val pinnedId = modelManager.getPinnedModelId()
                val hfConfigured = NoBackupSecretStore.readSecret("hf_bearer_token", prefs, ModelProfileRegistry.PREF_HF_TOKEN).isNotBlank()
                val modelsArr = JSONArray()

                for (preset in allPresets) {
                    val weightFile = modelManager.getModelFile(preset)
                    val installed = modelManager.isModelInstalled(preset)
                    val mmprojFile = if (installed) modelManager.getMmprojFile(preset) else null
                    val checksumNote = if (installed && weightFile.length() in 1L..(32L * 1024L * 1024L)) {
                        computeFileSha256(weightFile)
                    } else null

                    val obj = JSONObject().apply {
                        put("id", preset.id)
                        put("title", preset.title)
                        put("fileName", preset.fileName)
                        put("engineRoute", preset.engineRoute.name)
                        put("workspaceTier", preset.workspaceTier)
                        put("roleTag", preset.roleTag)
                        put("sizeLabel", preset.sizeLabel)
                        put("estimatedRamMb", preset.estimatedRamMb)
                        put("contextWindow", preset.contextWindow)
                        put("supportsVision", preset.supportsVision)
                        put("supportsAudio", preset.supportsAudio)
                        put("supportsTools", preset.supportsTools)
                        put("requiresHfToken", preset.requiresHfToken)
                        put("isByom", preset.isByom)
                        put("installed", installed)
                        put("active", installed && weightFile.absolutePath == activePath)
                        put("pinned", preset.id == pinnedId)
                        if (installed) {
                            put("installedBytes", weightFile.length())
                            put("lastModifiedMs", weightFile.lastModified())
                            if (checksumNote != null) put("sha256", checksumNote)
                        }
                        if (mmprojFile != null) {
                            put("pairedMmprojFileName", mmprojFile.name)
                            put("pairedMmprojBytes", mmprojFile.length())
                        } else if (!preset.mmprojFileName.isNullOrBlank()) {
                            put("expectedMmprojFileName", preset.mmprojFileName)
                        }
                        val urls = JSONArray()
                        preset.mirrorUrls.forEach { urls.put(sanitizeUrlForExport(it)) }
                        put("mirrorUrls", urls)
                    }
                    modelsArr.put(obj)
                }

                return JSONObject().apply {
                    put("exportedAtMs", System.currentTimeMillis())
                    put("modelsDirectoryName", modelManager.getModelsDir().name)
                    put("hfTokenConfigured", hfConfigured)
                    put("pinnedModelId", pinnedId)
                    put("installedCount", modelManager.listInstalledModels().size)
                    put("catalogCount", allPresets.size)
                    put("models", modelsArr)
                }
            }

            override fun buildDiagnosticsReportText(): String {
                val snap = orchestrator.getSnapshot()
                val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.currentThermalStatus?.toString() ?: "0"
                } else "n/a"
                val hfConfigured = NoBackupSecretStore.readSecret("hf_bearer_token", prefs, ModelProfileRegistry.PREF_HF_TOKEN).isNotBlank()
                val mcpRedacted = LocalMcpBridgeClient.redactedDiagnosticsSummary(prefs)
                val ftsLabel = runCatching { ragStore.getFtsModeLabel() }.getOrDefault("BM25+RRF")
                val ragCount = runCatching { ragStore.getDocumentCount() }.getOrDefault(0)
                val factCount = runCatching { ragStore.getCoreFactCount() }.getOrDefault(0)

                return LogScrubber.scrub(buildString {
                    appendLine("Ferrite Export Diagnostics v$appVersion (build $verCode)")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})")
                    appendLine("Service Running: ${FloatingVolumeService.isInstanceRunning}")
                    appendLine("Accessibility Enabled: ${isAccessibilityEnabled()}")
                    appendLine("AI Runtime: ${snap.status} | Model: ${snap.activeModelName ?: "none"} | Backend: ${snap.backendLabel}")
                    appendLine("RAM: free=${snap.freeOsRamMb}MB / total=${snap.totalOsRamMb}MB | ceiling=${snap.ramCeilingMb}MB | thermal=$thermal")
                    appendLine("RAG Docs: $ragCount | Core Facts: $factCount | Search Engine: $ftsLabel")
                    appendLine(mcpRedacted)
                    appendLine("Hugging Face Token: ${if (hfConfigured) "configured (redacted)" else "not set"}")
                    appendLine("LogScrubber Self-Test: ${if (LogScrubber.selfTest()) "OK" else "FAIL"}")
                })
            }

            override fun buildStorageSummaryJson(): JSONObject {
                val modelsDir = modelManager.getModelsDir()
                val modelFiles = modelsDir.listFiles()?.filter { it.isFile }.orEmpty()
                val completedBytes = modelFiles.filter { !it.name.endsWith(".part", true) }.sumOf { it.length() }
                val partialBytes = modelFiles.filter { it.name.endsWith(".part", true) }.sumOf { it.length() }
                val cacheBytes = sumDirBytes(activity.cacheDir) + sumDirBytes(activity.externalCacheDir)
                val dataRoot = activity.filesDir.parentFile
                val dbBytes = if (dataRoot != null) sumDirBytes(File(dataRoot, "databases")) else 0L
                val prefsBytes = if (dataRoot != null) sumDirBytes(File(dataRoot, "shared_prefs")) else 0L
                val deviceFreeBytes = runCatching { StatFs(activity.filesDir.path).availableBytes }.getOrDefault(0L)
                return JSONObject().apply {
                    put("exportedAtMs", System.currentTimeMillis())
                    put("deviceAvailableBytes", deviceFreeBytes)
                    put("completedModelsAndMmprojBytes", completedBytes)
                    put("partialDownloadsBytes", partialBytes)
                    put("cacheBytes", cacheBytes)
                    put("sqliteDatabasesBytes", dbBytes)
                    put("sharedPrefsBytes", prefsBytes)
                }
            }

            override fun listClipboardVaultEntries(): List<ClipboardVaultEntry> =
                ragStore.listClipboardVault(AsmChatRagStore.MAX_CLIPBOARD_VAULT)

            override fun listVolumeHistoryEntries(): List<VolumeHistoryStore.VolumeHistoryEntry> =
                VolumeHistoryStore.listEntries(activity.applicationContext)

            override fun listModelWeightFilesForExport(): List<ModelWeightExportItem> =
                collectExportableModelWeightFiles()
        }
    }

    // -------------------------------------------------------------------------
    // THEME TOKENS & VIEW HELPERS
    // -------------------------------------------------------------------------

    private val colorCard: Int get() = if (isDarkTheme) 0xFF0E0E12.toInt() else 0xFFFFFFFF.toInt()
    private val colorSurface: Int get() = if (isDarkTheme) 0xFF16161D.toInt() else 0xFFF1F5F9.toInt()
    private val colorBorder: Int get() = if (isDarkTheme) 0xFF1E1E26.toInt() else 0xFFCBD5E1.toInt()
    private val colorText: Int get() = if (isDarkTheme) 0xFFF2F2F5.toInt() else 0xFF0F172A.toInt()
    private val colorMuted: Int get() = if (isDarkTheme) 0xFF9CA3AF.toInt() else 0xFF64748B.toInt()
    private val colorMutedBright: Int get() = if (isDarkTheme) 0xFFD1D5DB.toInt() else 0xFF334155.toInt()
    private val colorCyan: Int get() = if (isDarkTheme) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()
    private val colorCyanStroke: Int get() = if (isDarkTheme) 0xFF1E3A47.toInt() else 0xFF7DD3FC.toInt()
    private val colorActiveCardBg: Int get() = if (isDarkTheme) 0xFF0A1220.toInt() else 0xFFEFF6FF.toInt()
    private val colorWarning: Int get() = if (isDarkTheme) 0xFFF59E0B.toInt() else 0xFFB45309.toInt()
    private val colorWarningBg: Int get() = if (isDarkTheme) 0xFF1F170B.toInt() else 0xFFFFFBEB.toInt()
    private val colorDangerText: Int get() = if (isDarkTheme) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
    private val colorDangerBg: Int get() = if (isDarkTheme) 0xFF1A1114.toInt() else 0xFFFEF2F2.toInt()
    private val colorDangerBorder: Int get() = if (isDarkTheme) 0xFF3F1D24.toInt() else 0xFFFECACA.toInt()

    private fun makeInnerCard(fillColor: Int = colorSurface, strokeColor: Int = colorBorder): LinearLayout =
        LinearLayout(activity).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundDrawable(fillColor, strokeColor, 12)
        }

    private fun makeSectionHeader(label: String): TextView = TextView(activity).apply {
        text = label
        setTextColor(colorMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(2), dp(2), dp(2), dp(6))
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

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()

    private class DigestCountingOutputStream(target: OutputStream) : FilterOutputStream(target) {
        private val digest = MessageDigest.getInstance("SHA-256")
        var byteCount: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            digest.update(b.toByte())
            byteCount++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            out.write(b, off, len)
            digest.update(b, off, len)
            byteCount += len.toLong()
        }

        override fun close() {
            // Flush buffered bytes WITHOUT closing underlying ZipOutputStream
            out.flush()
        }

        fun sha256Hex(): String = digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val BUNDLE_SCHEMA_VERSION = 1
        const val DEFAULT_BINARY_CHUNK_BYTES = 1024 * 1024 // 1 MiB streaming buffer
        const val PROGRESS_THROTTLE_MS = 120L

        private val SENSITIVE_KEY_TOKENS = listOf(
            "bearer_token",
            "hf_token",
            "auth_token",
            "api_key",
            "access_token",
            "refresh_token",
            "client_secret",
            "password"
        )

        private val SAFE_STATUS_KEYS = setOf(
            "hfTokenConfigured",
            "mcpTokenStatus",
            "requiresHfToken"
        )

        fun sanitizeFileComponent(raw: String, fallback: String = "chat", maxLen: Int = 44): String {
            val cleaned = raw.trim()
                .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
                .replace(Regex("""_+"""), "_")
                .trim('_', '.')
            return if (cleaned.isEmpty()) fallback else cleaned.take(maxLen)
        }

        /**
         * Guard #2: Collision-free ZIP entry path for every Markdown transcript.
         */
        fun buildMarkdownZipPath(indexOneBased: Int, sessionId: String, title: String): String {
            val idxStr = String.format(Locale.US, "%03d", indexOneBased.coerceAtLeast(1))
            val safeId = sanitizeFileComponent(sessionId, fallback = "session", maxLen = 36)
            val safeTitle = sanitizeFileComponent(title, fallback = "chat", maxLen = 40)
            return "chats/markdown/${idxStr}_${safeId}_${safeTitle}.md"
        }

        fun formatSessionMarkdown(
            session: AsmChatSession,
            messages: List<AsmChatMessageRecord>
        ): String {
            val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            return buildString {
                appendLine("# ${session.title.ifBlank { "Offline Chat" }}")
                appendLine()
                appendLine("- **Session ID:** `${session.id}`")
                appendLine("- **Created:** ${df.format(Date(session.createdAtMs))}")
                appendLine("- **Updated:** ${df.format(Date(session.updatedAtMs))}")
                appendLine("- **Messages:** ${messages.size}")
                appendLine()
                appendLine("---")
                appendLine()
                if (messages.isEmpty()) {
                    appendLine("_No messages recorded in this session._")
                } else {
                    for (m in messages) {
                        val roleLabel = when (m.role.lowercase(Locale.US)) {
                            "user" -> "User"
                            "assistant" -> "Assistant"
                            "system" -> "System"
                            else -> m.role.replaceFirstChar { it.uppercase() }
                        }
                        val meta = buildList {
                            add(df.format(Date(m.createdAtMs)))
                            m.modelLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
                            if (m.tokensPerSec > 0f) add(String.format(Locale.US, "%.1f tok/s", m.tokensPerSec))
                        }.joinToString(" · ")
                        appendLine("## $roleLabel ($meta)")
                        appendLine()
                        if (!m.attachmentLabel.isNullOrBlank()) {
                            appendLine("> Attachment: ${m.attachmentLabel}")
                            appendLine()
                        }
                        if (!m.thinking.isNullOrBlank()) {
                            appendLine("<details>")
                            appendLine("<summary>Reasoning Trace</summary>")
                            appendLine()
                            appendLine(m.thinking.trim())
                            appendLine()
                            appendLine("</details>")
                            appendLine()
                        }
                        appendLine(m.content.trim())
                        if (m.ragSources.isNotEmpty()) {
                            appendLine()
                            appendLine("_Sources: ${m.ragSources.joinToString(", ")}_")
                        }
                        appendLine()
                        appendLine("---")
                        appendLine()
                    }
                }
            }
        }

        fun buildSingleChatFileName(
            title: String,
            format: SingleChatFormat,
            nowMs: Long = System.currentTimeMillis()
        ): String {
            val safeTitle = sanitizeFileComponent(title, fallback = "chat", maxLen = 36)
                .replace('_', '-')
                .trim('-')
                .ifEmpty { "chat" }
            val dayStamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(nowMs))
            return "ferrite-chat-$safeTitle-$dayStamp.${format.extension}"
        }

        fun writeChatSessionToSink(
            jw: ExportJsonSink,
            session: AsmChatSession,
            messages: List<AsmChatMessageRecord>,
            cancelCheck: () -> Boolean = { false }
        ) {
            jw.beginObject()
            jw.name("id").value(session.id)
            jw.name("title").value(session.title)
            jw.name("createdAtMs").value(session.createdAtMs)
            jw.name("updatedAtMs").value(session.updatedAtMs)
            jw.name("messageCount").value(messages.size.toLong())
            jw.name("messages").beginArray()
            for (m in messages) {
                if (cancelCheck()) throw CancellationException("Export canceled")
                jw.beginObject()
                jw.name("id").value(m.id)
                jw.name("role").value(m.role)
                jw.name("content").value(m.content)
                if (m.thinking != null) jw.name("thinking").value(m.thinking) else jw.name("thinking").nullValue()
                if (m.attachmentLabel != null) jw.name("attachmentLabel").value(m.attachmentLabel) else jw.name("attachmentLabel").nullValue()
                jw.name("ragSources").beginArray()
                for (src in m.ragSources) jw.value(src)
                jw.endArray()
                if (m.modelLabel != null) jw.name("modelLabel").value(m.modelLabel) else jw.name("modelLabel").nullValue()
                jw.name("tokensPerSec").value(m.tokensPerSec.toDouble())
                jw.name("createdAtMs").value(m.createdAtMs)
                jw.endObject()
            }
            jw.endArray()
            jw.endObject()
        }

        fun writeSingleChatJson(
            jw: ExportJsonSink,
            session: AsmChatSession,
            messages: List<AsmChatMessageRecord>,
            exportedAtMs: Long = System.currentTimeMillis(),
            cancelCheck: () -> Boolean = { false }
        ) {
            jw.beginObject()
            jw.name("schemaVersion").value(BUNDLE_SCHEMA_VERSION.toLong())
            jw.name("exportedAtMs").value(exportedAtMs)
            jw.name("session")
            writeChatSessionToSink(jw, session, messages, cancelCheck)
            jw.endObject()
            jw.flush()
        }

        fun copyStreamChunkedWithProgress(
            input: InputStream,
            output: OutputStream,
            totalBytes: Long,
            chunkSizeBytes: Int = DEFAULT_BINARY_CHUNK_BYTES,
            minNotifyIntervalMs: Long = PROGRESS_THROTTLE_MS,
            cancelCheck: () -> Boolean = { false },
            clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
            onProgress: (copiedBytes: Long, totalBytes: Long, pct: Int, mbPerSec: Double) -> Unit = { _, _, _, _ -> }
        ): Long {
            val safeChunk = chunkSizeBytes.coerceAtLeast(4096)
            val buffer = ByteArray(safeChunk)
            val startMs = clockMs()
            var lastNotifyMs = startMs
            var copied = 0L

            while (true) {
                if (cancelCheck()) throw CancellationException("Export canceled")
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                if (cancelCheck()) throw CancellationException("Export canceled")
                output.write(buffer, 0, read)
                copied += read.toLong()

                val nowMs = clockMs()
                if (nowMs - lastNotifyMs >= minNotifyIntervalMs) {
                    lastNotifyMs = nowMs
                    val elapsedSec = ((nowMs - startMs).coerceAtLeast(1L)) / 1000.0
                    val mbPerSec = (copied / (1024.0 * 1024.0)) / elapsedSec
                    val pct = if (totalBytes > 0L) ((copied * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                    onProgress(copied, totalBytes, pct, mbPerSec)
                }
            }

            if (cancelCheck()) throw CancellationException("Export canceled")
            output.flush()
            val endMs = clockMs()
            val elapsedSec = ((endMs - startMs).coerceAtLeast(1L)) / 1000.0
            val finalMbPerSec = (copied / (1024.0 * 1024.0)) / elapsedSec
            onProgress(copied, totalBytes, 100, finalMbPerSec)
            return copied
        }

        fun formatMb(bytes: Long): String {
            val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
            return String.format(Locale.US, "%.1f MB", mb)
        }

        fun sanitizeUrlForExport(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            val withoutUserInfo = trimmed.replace(Regex("""^(https?://)[^/@]+@"""), "$1")
            return withoutUserInfo.replace(Regex("""([?&](?:token|key|secret|auth|bearer)=)[^&]+""", RegexOption.IGNORE_CASE), "$1REDACTED")
        }

        fun redactSecretsFromJsonObject(source: JSONObject): JSONObject {
            val out = JSONObject()
            val keys = source.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (isSensitiveSecretKey(k)) continue
                val v = source.opt(k)
                when (v) {
                    is JSONObject -> out.put(k, redactSecretsFromJsonObject(v))
                    is JSONArray -> out.put(k, redactSecretsFromJsonArray(v))
                    else -> out.put(k, v)
                }
            }
            return out
        }

        private fun redactSecretsFromJsonArray(source: JSONArray): JSONArray {
            val out = JSONArray()
            for (i in 0 until source.length()) {
                val v = source.opt(i)
                when (v) {
                    is JSONObject -> out.put(redactSecretsFromJsonObject(v))
                    is JSONArray -> out.put(redactSecretsFromJsonArray(v))
                    else -> out.put(v)
                }
            }
            return out
        }

        private fun isSensitiveSecretKey(key: String): Boolean {
            if (SAFE_STATUS_KEYS.contains(key)) return false
            val lower = key.lowercase(Locale.US)
            if (lower == "local_adb_last_host" || lower == "local_adb_last_port" ||
                lower.contains("adb_identity") || lower.contains("adb_rsa") ||
                lower.contains("broker_registry") || lower.contains("termux_bridge_token") ||
                lower.contains("voice_asr_token") || lower.contains("asr_models") ||
                lower.contains("authorized_apps") || lower.contains("app_lock") ||
                lower.contains("applock") || lower.contains("duress_secret") ||
                lower.contains("master_secret")
            ) return true
            return SENSITIVE_KEY_TOKENS.any { lower.contains(it) }
        }

        fun redactSecretsFromText(text: String): String {
            var res = text
            res = res.replace(Regex("""(mcp_bearer_token|asm_hf_bearer_token|termux_bridge_token|voice_asr_token|adb_rsa_priv|local_adb_last_host|local_adb_last_port|app_lock_secret|duress_secret)\s*[:=]\s*[^\s,;]+""", RegexOption.IGNORE_CASE), "$1=[REDACTED]")
            res = res.replace(Regex("""Bearer\s+[A-Za-z0-9._~+/=-]{6,}""", RegexOption.IGNORE_CASE), "Bearer [REDACTED]")
            return res
        }

        /**
         * Pure streaming ZIP writer reusable by both Android runtime (AndroidJsonWriterSink)
         * and JVM unit tests (custom ExportJsonSink) without requiring Robolectric.
         * Writes manifest.json strictly LAST with exact entry byte totals and SHA-256 digests.
         */
        fun writeBundleToZip(
            zos: ZipOutputStream,
            options: ExportOptions,
            dataSource: BundleDataSource,
            cancelCheck: () -> Boolean = { false },
            onProgress: (pct: Int, stage: String, bytesSoFar: Long) -> Unit = { _, _, _ -> },
            jsonSinkFactory: (Writer) -> ExportJsonSink = { writer -> AndroidJsonWriterSink(writer) }
        ): BundleWriteSummary {
            val entries = mutableListOf<WrittenEntryRecord>()
            var totalUncompressed = 0L

            fun checkCancel() {
                if (cancelCheck()) throw CancellationException("Export canceled")
            }

            fun writeStreamedEntry(path: String, writerBlock: (OutputStream) -> Unit) {
                checkCancel()
                zos.putNextEntry(ZipEntry(path))
                val digestOut = DigestCountingOutputStream(zos)
                writerBlock(digestOut)
                digestOut.flush()
                zos.closeEntry()
                totalUncompressed += digestOut.byteCount
                entries.add(
                    WrittenEntryRecord(
                        path = path,
                        bytes = digestOut.byteCount,
                        sha256 = digestOut.sha256Hex()
                    )
                )
            }

            fun writeUtf8TextEntry(path: String, text: String) {
                writeStreamedEntry(path) { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                }
            }

            onProgress(8, "Preparing export…", totalUncompressed)

            // 1. Settings Backup
            if (options.includeSettings) {
                onProgress(16, "Writing settings_backup.json…", totalUncompressed)
                val sanitizedSettings = redactSecretsFromJsonObject(dataSource.getSettingsBackupJson())
                writeUtf8TextEntry("settings/settings_backup.json", sanitizedSettings.toString(2))
            }

            // 2. Offline Chats (streamed chats.json + collision-free Markdown transcripts)
            var exportedSessionsCount = 0
            var exportedMessagesCount = 0
            if (options.includeChats) {
                val sessions = dataSource.listChatSessions()
                exportedSessionsCount = sessions.size
                onProgress(28, "Streaming chats/chats.json…", totalUncompressed)

                val allMessagesBySession = LinkedHashMap<String, List<AsmChatMessageRecord>>(sessions.size)
                for (session in sessions) {
                    checkCancel()
                    val msgs = dataSource.getSessionMessages(session.id)
                    exportedMessagesCount += msgs.size
                    allMessagesBySession[session.id] = msgs
                }

                writeStreamedEntry("chats/chats.json") { out ->
                    val writer = OutputStreamWriter(out, Charsets.UTF_8)
                    val jw = jsonSinkFactory(writer)
                    jw.beginObject()
                    jw.name("exportedAtMs").value(System.currentTimeMillis())
                    jw.name("sessionCount").value(sessions.size.toLong())
                    jw.name("messageCount").value(exportedMessagesCount.toLong())
                    jw.name("sessions").beginArray()
                    for (session in sessions) {
                        checkCancel()
                        val msgs = allMessagesBySession[session.id].orEmpty()
                        writeChatSessionToSink(jw, session, msgs)
                    }
                    jw.endArray()
                    jw.endObject()
                    jw.flush()
                    writer.flush()
                }

                sessions.forEachIndexed { idx, session ->
                    checkCancel()
                    val pct = 32 + (((idx + 1).toFloat() / sessions.size.coerceAtLeast(1)) * 16f).toInt()
                    onProgress(pct, "Writing Markdown transcript ${idx + 1}/${sessions.size}…", totalUncompressed)
                    val mdPath = buildMarkdownZipPath(idx + 1, session.id, session.title)
                    val mdBody = formatSessionMarkdown(session, allMessagesBySession[session.id].orEmpty())
                    writeUtf8TextEntry(mdPath, mdBody)
                }
            }

            // 3. RAG Documents + Core Brain Facts
            var exportedRagCount = 0
            var exportedFactCount = 0
            if (options.includeMemory) {
                onProgress(52, "Streaming memory/rag_documents.json…", totalUncompressed)
                val ragDocs = dataSource.listRagDocumentsForExport()
                exportedRagCount = ragDocs.size
                writeStreamedEntry("memory/rag_documents.json") { out ->
                    val writer = OutputStreamWriter(out, Charsets.UTF_8)
                    val jw = jsonSinkFactory(writer)
                    jw.beginObject()
                    jw.name("exportedAtMs").value(System.currentTimeMillis())
                    jw.name("documentCount").value(ragDocs.size.toLong())
                    jw.name("documents").beginArray()
                    for (item in ragDocs) {
                        checkCancel()
                        val d = item.doc
                        jw.beginObject()
                        jw.name("id").value(d.id)
                        jw.name("title").value(d.title)
                        jw.name("docType").value(d.docType)
                        jw.name("enabled").value(d.enabled)
                        jw.name("chunkCount").value(d.chunkCount.toLong())
                        jw.name("charCount").value(d.charCount.toLong())
                        jw.name("createdAtMs").value(d.createdAtMs)
                        if (item.contentSha256 != null) jw.name("contentSha256").value(item.contentSha256) else jw.name("contentSha256").nullValue()
                        jw.name("chunks").beginArray()
                        for (c in item.chunks) {
                            jw.beginObject()
                            jw.name("chunkIndex").value(c.chunkIndex.toLong())
                            jw.name("hasEmbedding").value(c.hasEmbedding)
                            jw.name("body").value(c.body)
                            jw.endObject()
                        }
                        jw.endArray()
                        jw.endObject()
                    }
                    jw.endArray()
                    jw.endObject()
                    jw.flush()
                    writer.flush()
                }

                onProgress(62, "Writing memory/core_facts.json…", totalUncompressed)
                val facts = dataSource.listCoreFacts()
                exportedFactCount = facts.size
                val factsArr = JSONArray()
                for (f in facts) {
                    factsArr.put(JSONObject().apply {
                        put("id", f.id)
                        put("category", f.category)
                        put("factText", f.factText)
                        put("pinned", f.pinned)
                        put("createdAtMs", f.createdAtMs)
                        put("updatedAtMs", f.updatedAtMs)
                    })
                }
                val factsJson = JSONObject().apply {
                    put("exportedAtMs", System.currentTimeMillis())
                    put("factCount", facts.size)
                    put("facts", factsArr)
                }
                writeUtf8TextEntry("memory/core_facts.json", factsJson.toString(2))
            }

            // 4. Skill Packs & Slime Evolution
            if (options.includeSkillPacksAndSlime) {
                onProgress(68, "Writing memory/skill_packs_and_slime.json…", totalUncompressed)
                val sanitizedSkills = redactSecretsFromJsonObject(dataSource.buildSkillPacksAndSlimeJson())
                writeUtf8TextEntry("memory/skill_packs_and_slime.json", sanitizedSkills.toString(2))
            }

            // 5. Model Inventory Manifest (no binaries, redacted tokens)
            var exportedModelsCount = 0
            if (options.includeModelsManifest) {
                onProgress(74, "Writing models/models_manifest.json…", totalUncompressed)
                val rawManifest = dataSource.buildModelsManifestJson()
                val sanitizedManifest = redactSecretsFromJsonObject(rawManifest)
                exportedModelsCount = sanitizedManifest.optJSONArray("models")?.length() ?: 0
                writeUtf8TextEntry("models/models_manifest.json", sanitizedManifest.toString(2))
            }

            // 6. Diagnostics & Storage Reports
            if (options.includeReports) {
                onProgress(82, "Writing diagnostics & storage reports…", totalUncompressed)
                val diagText = redactSecretsFromText(dataSource.buildDiagnosticsReportText())
                writeUtf8TextEntry("reports/diagnostics_report.txt", diagText)
                val storageSummary = redactSecretsFromJsonObject(dataSource.buildStorageSummaryJson())
                writeUtf8TextEntry("reports/storage_summary.json", storageSummary.toString(2))
            }

            // 7. Strict Opt-In Private Categories
            var exportedClipsCount = 0
            if (options.includeClipboardVault) {
                onProgress(88, "Writing private/clipboard_vault.json…", totalUncompressed)
                val clips = dataSource.listClipboardVaultEntries()
                exportedClipsCount = clips.size
                val clipsArr = JSONArray()
                for (c in clips) {
                    clipsArr.put(JSONObject().apply {
                        put("id", c.id)
                        put("sourceLabel", c.sourceLabel)
                        put("kind", c.kind)
                        put("rawText", c.rawText)
                        put("links", JSONArray(c.links))
                        put("numbers", JSONArray(c.numbers))
                        put("emails", JSONArray(c.emails))
                        put("createdAtMs", c.createdAtMs)
                    })
                }
                val clipsJson = JSONObject().apply {
                    put("exportedAtMs", System.currentTimeMillis())
                    put("clipCount", clips.size)
                    put("clips", clipsArr)
                }
                writeUtf8TextEntry("private/clipboard_vault.json", clipsJson.toString(2))
            }

            var exportedVolEventsCount = 0
            if (options.includeVolumeHistory) {
                onProgress(92, "Writing private/volume_history.json…", totalUncompressed)
                val hist = dataSource.listVolumeHistoryEntries()
                exportedVolEventsCount = hist.size
                val histArr = JSONArray()
                for (h in hist) {
                    histArr.put(JSONObject().apply {
                        put("timestampMs", h.timestampMs)
                        put("streamLabel", h.streamLabel)
                        put("oldPct", h.oldPct)
                        put("newPct", h.newPct)
                        put("source", h.source)
                        put("detail", h.detail)
                    })
                }
                val histJson = JSONObject().apply {
                    put("exportedAtMs", System.currentTimeMillis())
                    put("eventCount", hist.size)
                    put("events", histArr)
                }
                writeUtf8TextEntry("private/volume_history.json", histJson.toString(2))
            }

            // 7b. Heavy Binary Opt-In: All Installed Model Weights + Paired mmproj (Uncompressed ZipEntry.STORED)
            var exportedWeightFilesCount = 0
            var exportedMmprojFilesCount = 0
            val skippedActiveTransfers = mutableListOf<String>()
            if (options.includeModelWeights) {
                val rawWeightCandidates = dataSource.listModelWeightFilesForExport()
                val seenPaths = HashSet<String>()
                val readyItems = mutableListOf<ModelWeightExportItem>()
                for (item in rawWeightCandidates) {
                    if (item.skippedBecauseActiveTransfer) {
                        skippedActiveTransfers.add(item.file.name)
                        continue
                    }
                    if (!item.file.exists() || !item.file.isFile || item.file.name.endsWith(".part", ignoreCase = true)) {
                        continue
                    }
                    if (seenPaths.add(item.zipPath)) {
                        readyItems.add(item)
                    }
                }

                val totalWeightsBytes = readyItems.sumOf { it.file.length().coerceAtLeast(0L) }.coerceAtLeast(1L)
                var processedPassUnits = 0L
                val totalPassUnits = totalWeightsBytes * 2L // Pass 1 (CRC-32) + Pass 2 (STORED write)

                readyItems.forEachIndexed { idx, item ->
                    checkCancel()
                    val file = item.file
                    val labelIndex = "${idx + 1}/${readyItems.size}"
                    val baseUnits = processedPassUnits

                    // Pass 1: Chunked CRC-32 calculation (constant 1 MiB RAM, cancel-aware)
                    onProgress(
                        (25 + ((processedPassUnits * 70L) / totalPassUnits)).toInt().coerceIn(25, 94),
                        "CRC-32 verify ($labelIndex): ${file.name}",
                        totalUncompressed
                    )
                    val (crcValue, verifiedSize) = computeFileCrc32AndSize(
                        file = file,
                        cancelCheck = cancelCheck
                    ) { readBytes, fileBytes ->
                        val curUnits = baseUnits + readBytes.coerceAtMost(fileBytes)
                        val pct = (25 + ((curUnits * 70L) / totalPassUnits)).toInt().coerceIn(25, 94)
                        onProgress(
                            pct,
                            "CRC-32 verify ($labelIndex): ${file.name} (${formatMb(readBytes)} / ${formatMb(fileBytes)})",
                            totalUncompressed
                        )
                    }
                    processedPassUnits += verifiedSize

                    // Pass 2: Stream uncompressed ZipEntry.STORED directly through DigestCountingOutputStream
                    val pass2Base = processedPassUnits
                    val entry = ZipEntry(item.zipPath).apply {
                        method = ZipEntry.STORED
                        size = verifiedSize
                        compressedSize = verifiedSize
                        crc = crcValue
                    }
                    checkCancel()
                    if (!file.exists() || !file.isFile || file.length() != verifiedSize) {
                        throw IOException("Model file changed during export: ${file.name}")
                    }
                    zos.putNextEntry(entry)
                    val digestOut = DigestCountingOutputStream(zos)
                    FileInputStream(file).use { fis ->
                        copyStreamChunkedWithProgress(
                            input = fis,
                            output = digestOut,
                            totalBytes = verifiedSize,
                            chunkSizeBytes = DEFAULT_BINARY_CHUNK_BYTES,
                            minNotifyIntervalMs = PROGRESS_THROTTLE_MS,
                            cancelCheck = cancelCheck
                        ) { copied, total, _, mbPerSec ->
                            val curUnits = pass2Base + copied.coerceAtMost(total)
                            val pct = (25 + ((curUnits * 70L) / totalPassUnits)).toInt().coerceIn(25, 95)
                            onProgress(
                                pct,
                                String.format(
                                    Locale.US,
                                    "Storing (%s): %s · %s / %s · %.1f MB/s",
                                    labelIndex,
                                    file.name,
                                    formatMb(copied),
                                    formatMb(total),
                                    mbPerSec
                                ),
                                totalUncompressed + copied
                            )
                        }
                    }
                    digestOut.flush()
                    zos.closeEntry()
                    if (digestOut.byteCount != verifiedSize) {
                        throw IOException("Stored size mismatch for ${file.name}")
                    }
                    processedPassUnits += verifiedSize
                    totalUncompressed += digestOut.byteCount
                    entries.add(
                        WrittenEntryRecord(
                            path = item.zipPath,
                            bytes = digestOut.byteCount,
                            sha256 = digestOut.sha256Hex()
                        )
                    )
                    if (item.isMmproj) {
                        exportedMmprojFilesCount++
                    } else {
                        exportedWeightFilesCount++
                    }
                }
            }

            // 8. Guard #3 & #4: Write manifest.json STRICTLY LAST with exact written counts, bytes, and SHA-256 checksums.
            // Unchecked opt-in categories report {"included": false} with ZERO private/binary metadata.
            onProgress(97, "Finalizing manifest.json checksums…", totalUncompressed)
            val entriesSnapshot = entries.toList()
            val entriesArr = JSONArray()
            for (rec in entriesSnapshot) {
                entriesArr.put(JSONObject().apply {
                    put("path", rec.path)
                    put("bytes", rec.bytes)
                    put("sha256", rec.sha256)
                })
            }

            val categoriesObj = JSONObject().apply {
                put("settings", JSONObject().put("included", options.includeSettings))
                put(
                    "chats",
                    if (options.includeChats) JSONObject().apply {
                        put("included", true)
                        put("sessionCount", exportedSessionsCount)
                        put("messageCount", exportedMessagesCount)
                    } else JSONObject().put("included", false)
                )
                put(
                    "memory",
                    if (options.includeMemory) JSONObject().apply {
                        put("included", true)
                        put("ragDocumentCount", exportedRagCount)
                        put("coreFactCount", exportedFactCount)
                    } else JSONObject().put("included", false)
                )
                put("skillPacksAndSlime", JSONObject().put("included", options.includeSkillPacksAndSlime))
                put(
                    "modelsManifest",
                    if (options.includeModelsManifest) JSONObject().apply {
                        put("included", true)
                        put("modelCount", exportedModelsCount)
                        put("weightsBinariesIncluded", options.includeModelWeights && exportedWeightFilesCount > 0)
                    } else JSONObject().put("included", false)
                )
                put(
                    "modelWeights",
                    if (options.includeModelWeights) JSONObject().apply {
                        put("included", true)
                        put("packagingMode", "STORED")
                        put("weightFileCount", exportedWeightFilesCount)
                        put("pairedMmprojCount", exportedMmprojFilesCount)
                        put("skippedActiveTransfers", JSONArray(skippedActiveTransfers))
                    } else JSONObject().put("included", false)
                )
                put("reports", JSONObject().put("included", options.includeReports))
                put(
                    "clipboardVault",
                    if (options.includeClipboardVault) JSONObject().apply {
                        put("included", true)
                        put("clipCount", exportedClipsCount)
                    } else JSONObject().put("included", false)
                )
                put(
                    "volumeHistory",
                    if (options.includeVolumeHistory) JSONObject().apply {
                        put("included", true)
                        put("eventCount", exportedVolEventsCount)
                    } else JSONObject().put("included", false)
                )
            }

            val manifestJson = JSONObject().apply {
                put("bundleSchemaVersion", BUNDLE_SCHEMA_VERSION)
                put("appVersion", dataSource.appVersion)
                put("versionCode", dataSource.versionCode)
                put("packageName", dataSource.packageName)
                put("exportedAtMs", System.currentTimeMillis())
                put("redactionApplied", true)
                put("totalFiles", entriesSnapshot.size + 1)
                put("totalUncompressedBytes", totalUncompressed)
                put("categories", categoriesObj)
                put("entries", entriesArr)
            }
            writeUtf8TextEntry("manifest.json", manifestJson.toString(2))
            onProgress(100, "Export complete", totalUncompressed)

            return BundleWriteSummary(
                entries = entries,
                totalUncompressedBytes = totalUncompressed,
                sessionCount = exportedSessionsCount,
                messageCount = exportedMessagesCount,
                ragDocCount = exportedRagCount,
                coreFactCount = exportedFactCount,
                modelManifestCount = exportedModelsCount,
                modelWeightFileCount = exportedWeightFilesCount,
                modelMmprojFileCount = exportedMmprojFilesCount,
                skippedActiveWeightFiles = skippedActiveTransfers
            )
        }

        fun computeFileCrc32AndSize(
            file: File,
            chunkSizeBytes: Int = DEFAULT_BINARY_CHUNK_BYTES,
            minNotifyIntervalMs: Long = PROGRESS_THROTTLE_MS,
            cancelCheck: () -> Boolean = { false },
            clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
            onProgress: (readBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
        ): Pair<Long, Long> {
            val safeChunk = chunkSizeBytes.coerceAtLeast(4096)
            val totalBytes = file.length().coerceAtLeast(0L)
            val buf = ByteArray(safeChunk)
            val crc = CRC32()
            var totalRead = 0L
            var lastNotifyMs = clockMs()

            FileInputStream(file).use { fis ->
                while (true) {
                    if (cancelCheck()) throw CancellationException("Export canceled")
                    val r = fis.read(buf)
                    if (r < 0) break
                    if (r == 0) continue
                    if (cancelCheck()) throw CancellationException("Export canceled")
                    crc.update(buf, 0, r)
                    totalRead += r.toLong()
                    val nowMs = clockMs()
                    if (nowMs - lastNotifyMs >= minNotifyIntervalMs) {
                        lastNotifyMs = nowMs
                        onProgress(totalRead, totalBytes)
                    }
                }
            }
            if (cancelCheck()) throw CancellationException("Export canceled")
            onProgress(totalRead, totalBytes)
            return crc.value to totalRead
        }

        private fun computeFileSha256(file: File): String? = runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            file.inputStream().use { fis ->
                var r = fis.read(buf)
                while (r > 0) {
                    md.update(buf, 0, r)
                    r = fis.read(buf)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()

        private fun sumDirBytes(dir: File?): Long {
            if (dir == null || !dir.exists() || SecretBoundaryGuard.isExcludedPath(dir.path)) return 0L
            if (dir.isFile) return dir.length().coerceAtLeast(0L)
            var total = 0L
            val children = dir.listFiles() ?: return 0L
            for (c in children) {
                if (c.name == "no_backup" || c.name == "asr_models" || SecretBoundaryGuard.isExcludedPath(c.path)) continue
                total += if (c.isDirectory) sumDirBytes(c) else c.length().coerceAtLeast(0L)
            }
            return total
        }

        fun formatBytes(bytes: Long): String {
            if (bytes < 1024L) return "${bytes.coerceAtLeast(0L)} B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
            val gb = mb / 1024.0
            return String.format(Locale.US, "%.2f GB", gb)
        }
    }
}
